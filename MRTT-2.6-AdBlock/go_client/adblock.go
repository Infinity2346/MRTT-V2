package main

// DNS-based AdBlock, ported from MRTT 2.5.1 Rust client (adblock.rs + tun.rs).
// Pure Go: the same code builds into the Android libclient.so (cgo) and the
// Linux server/cascade binaries (CGO_ENABLED=0).

import (
	"context"
	"encoding/binary"
	"fmt"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type adRules struct {
	exact  map[string]struct{}
	suffix map[string]struct{}
	allow  map[string]struct{}
}

func newAdRules() adRules {
	return adRules{
		exact:  make(map[string]struct{}),
		suffix: make(map[string]struct{}),
		allow:  make(map[string]struct{}),
	}
}

func adSuffixIn(set map[string]struct{}, domain string) bool {
	for {
		if _, ok := set[domain]; ok {
			return true
		}
		i := strings.IndexByte(domain, '.')
		if i < 0 {
			return false
		}
		domain = domain[i+1:]
	}
}

func parseAdRules(text string) adRules {
	rules := newAdRules()
	for _, raw := range strings.Split(text, "\n") {
		line := strings.TrimSpace(strings.TrimSuffix(raw, "\r"))
		if line == "" {
			continue
		}
		switch {
		case strings.HasPrefix(line, "@@"):
			rules.allow[strings.ToLower(line[2:])] = struct{}{}
		case strings.HasPrefix(line, "+."):
			rules.suffix[strings.ToLower(line[2:])] = struct{}{}
		default:
			rules.exact[strings.ToLower(line)] = struct{}{}
		}
	}
	return rules
}

func (r adRules) matches(domain string) bool {
	if len(r.allow) > 0 && adSuffixIn(r.allow, domain) {
		return false
	}
	if _, ok := r.exact[domain]; ok {
		return true
	}
	return adSuffixIn(r.suffix, domain)
}

const adRefreshInterval = 500 * time.Millisecond

// AdFilter reloads rules whenever the active list file is atomically replaced.
type AdFilter struct {
	path     string
	perApp   bool
	disabled atomic.Bool

	mu        sync.RWMutex
	modTime   time.Time
	fileSize  int64
	checkedAt time.Time
	hasStamp  bool
	rules     adRules
}

// adFilter is enabled by MRTT_ADBLOCK (path to the merged rule file).
// MRTT_ADBLOCK_ENABLED=0 starts with filtering disabled until ADBLOCK_ON is received.
// MRTT_ADBLOCK_UID turns on per-app decisions via DNS_OWNER commands.
var adFilter *AdFilter

var smartAIEnabled atomic.Bool

var smartAIDedup = struct {
	mu   sync.Mutex
	seen map[string]time.Time
}{
	seen: make(map[string]time.Time),
}

func init() {
	if os.Getenv("MRTT_SMART_AI") == "1" {
		smartAIEnabled.Store(true)
	}
	if path := os.Getenv("MRTT_ADBLOCK"); path != "" {
		f := &AdFilter{path: path, perApp: os.Getenv("MRTT_ADBLOCK_UID") != ""}
		if os.Getenv("MRTT_ADBLOCK_ENABLED") == "0" {
			f.disabled.Store(true)
		}
		adFilter = f
	}
}

func NewAdFilter(path string, perApp bool) *AdFilter {
	return &AdFilter{path: path, perApp: perApp}
}

// SetEnabled immediately enables or disables DNS filtering without waiting for adRefreshInterval.
func (f *AdFilter) SetEnabled(enabled bool) {
	f.disabled.Store(!enabled)
	f.mu.Lock()
	f.checkedAt = time.Time{}
	if !enabled {
		f.hasStamp = false
		f.rules = newAdRules()
	}
	f.mu.Unlock()
}

func adblockSetEnabled(enabled bool) {
	if adFilter != nil {
		adFilter.SetEnabled(enabled)
	}
}

func smartAISetEnabled(enabled bool) {
	smartAIEnabled.Store(enabled)
}

func extractDNSQueryDomain(p []byte) string {
	if !IsDNS(p) {
		return ""
	}
	offset := 40
	var domain strings.Builder
	for {
		if offset >= len(p) {
			return ""
		}
		size := int(p[offset])
		offset++
		if size == 0 {
			break
		}
		if size > 63 || offset+size >= 295 || offset+size > len(p) {
			return ""
		}
		label := p[offset : offset+size]
		for _, b := range label {
			if b < 0x20 || b > 0x7e || b == '.' {
				return ""
			}
		}
		if domain.Len() > 0 {
			domain.WriteByte('.')
		}
		domain.Write(label)
		offset += size
	}
	if domain.Len() == 0 {
		return ""
	}
	return strings.ToLower(domain.String())
}

func observeSmartAIDNS(pkt []byte, blocked bool) {
	if !smartAIEnabled.Load() {
		return
	}
	domain := extractDNSQueryDomain(pkt)
	if domain == "" {
		return
	}
	now := time.Now()
	smartAIDedup.mu.Lock()
	if prev, ok := smartAIDedup.seen[domain]; ok && now.Sub(prev) < 30*time.Second {
		smartAIDedup.mu.Unlock()
		return
	}
	if len(smartAIDedup.seen) > 2048 {
		clear(smartAIDedup.seen)
	}
	smartAIDedup.seen[domain] = now
	smartAIDedup.mu.Unlock()

	flag := "0"
	if blocked {
		flag = "1"
	}
	fmt.Printf("MRTT_AI_DNS|%s|%s\n", domain, flag)
}

func observeSmartAIDomain(domain string, blocked bool) {
	if !smartAIEnabled.Load() || domain == "" {
		return
	}
	now := time.Now()
	smartAIDedup.mu.Lock()
	if prev, ok := smartAIDedup.seen[domain]; ok && now.Sub(prev) < 30*time.Second {
		smartAIDedup.mu.Unlock()
		return
	}
	if len(smartAIDedup.seen) > 2048 {
		clear(smartAIDedup.seen)
	}
	smartAIDedup.seen[domain] = now
	smartAIDedup.mu.Unlock()

	flag := "0"
	if blocked {
		flag = "1"
	}
	fmt.Printf("MRTT_AI_DNS|%s|%s\n", domain, flag)
}

// extractTLSSNI extracts the plaintext SNI hostname from an IPv4/TCP TLS ClientHello packet
// so Smart AI observes visited HTTPS websites even when apps use DoH, DoT, or cached DNS.
func extractTLSSNI(p []byte) string {
	if len(p) < 60 || p[0]>>4 != 4 || p[9] != 6 {
		return ""
	}
	ipLen := int(p[0]&0x0f) * 4
	if ipLen < 20 || len(p) < ipLen+20 {
		return ""
	}
	tcpLen := int(p[ipLen+12]>>4) * 4
	if tcpLen < 20 || len(p) < ipLen+tcpLen+43 {
		return ""
	}
	data := p[ipLen+tcpLen:]
	// TLS record: Handshake (0x16), major version 0x03, Handshake type ClientHello (0x01).
	if data[0] != 0x16 || data[1] != 0x03 || data[5] != 0x01 {
		return ""
	}
	// Skip record header (5) + handshake header (4) + client version (2) + random (32) = 43.
	pos := 43
	if pos >= len(data) {
		return ""
	}
	// Session ID
	sidLen := int(data[pos])
	pos += 1 + sidLen
	if pos+2 > len(data) {
		return ""
	}
	// Cipher Suites
	csLen := int(binary.BigEndian.Uint16(data[pos : pos+2]))
	pos += 2 + csLen
	if pos+1 > len(data) {
		return ""
	}
	// Compression Methods
	cmLen := int(data[pos])
	pos += 1 + cmLen
	if pos+2 > len(data) {
		return ""
	}
	// Extensions
	extTotal := int(binary.BigEndian.Uint16(data[pos : pos+2]))
	pos += 2
	extEnd := pos + extTotal
	if extEnd > len(data) {
		extEnd = len(data)
	}
	for pos+4 <= extEnd {
		extType := binary.BigEndian.Uint16(data[pos : pos+2])
		extLen := int(binary.BigEndian.Uint16(data[pos+2 : pos+4]))
		pos += 4
		if pos+extLen > extEnd {
			break
		}
		if extType == 0x0000 && extLen >= 5 { // server_name
			listLen := int(binary.BigEndian.Uint16(data[pos : pos+2]))
			sPos := pos + 2
			sEnd := min(pos+2+listLen, pos+extLen)
			for sPos+3 <= sEnd {
				nameType := data[sPos]
				nameLen := int(binary.BigEndian.Uint16(data[sPos+1 : sPos+3]))
				sPos += 3
				if sPos+nameLen > sEnd {
					break
				}
				if nameType == 0x00 && nameLen > 0 && nameLen <= 253 {
					host := strings.ToLower(string(data[sPos : sPos+nameLen]))
					if strings.Contains(host, ".") {
						return host
					}
				}
				sPos += nameLen
			}
		}
		pos += extLen
	}
	return ""
}

func observeSmartAITLSSNI(pkt []byte) {
	if !smartAIEnabled.Load() {
		return
	}
	if sni := extractTLSSNI(pkt); sni != "" {
		observeSmartAIDomain(sni, false)
	}
}

func (f *AdFilter) refresh() bool {
	if f.disabled.Load() {
		return false
	}
	now := time.Now()
	f.mu.RLock()
	if f.hasStamp && now.Sub(f.checkedAt) < adRefreshInterval {
		hasRules := len(f.rules.exact) > 0 || len(f.rules.suffix) > 0
		f.mu.RUnlock()
		return hasRules
	}
	f.mu.RUnlock()

	info, err := os.Stat(f.path)
	if err != nil {
		f.mu.Lock()
		f.hasStamp = false
		f.rules = newAdRules()
		f.mu.Unlock()
		return false
	}
	mod := info.ModTime()
	size := info.Size()

	f.mu.Lock()
	defer f.mu.Unlock()
	if f.disabled.Load() {
		f.hasStamp = false
		f.rules = newAdRules()
		return false
	}
	if size == 0 {
		f.rules = newAdRules()
		f.modTime = mod
		f.fileSize = 0
		f.checkedAt = now
		f.hasStamp = true
		return false
	}
	if f.hasStamp && f.modTime.Equal(mod) && f.fileSize == size {
		f.checkedAt = now
		return len(f.rules.exact) > 0 || len(f.rules.suffix) > 0
	}
	data, err := os.ReadFile(f.path)
	if err != nil {
		f.hasStamp = false
		f.rules = newAdRules()
		return false
	}
	f.rules = parseAdRules(string(data))
	f.modTime = mod
	f.fileSize = size
	f.checkedAt = now
	f.hasStamp = true
	return len(f.rules.exact) > 0 || len(f.rules.suffix) > 0
}

// IsDNS recognizes the IPv4/UDP query packets emitted by apps into the TUN.
func IsDNS(p []byte) bool {
	if len(p) < 45 ||
		p[0] != 0x45 || p[9] != 17 ||
		p[6]&0x3f != 0 || p[7] != 0 ||
		p[22] != 0 || p[23] != 53 ||
		p[30]&0xf8 != 0 ||
		p[32] != 0 || p[33] != 1 {
		return false
	}
	ipLen := int(binary.BigEndian.Uint16(p[2:4]))
	udpLen := int(binary.BigEndian.Uint16(p[24:26]))
	return ipLen == len(p) && udpLen == len(p)-20
}

// BlockedEnd returns the end offset of the DNS question when the name matches.
func (f *AdFilter) BlockedEnd(p []byte) (int, bool) {
	if !IsDNS(p) || !f.refresh() {
		return 0, false
	}
	offset := 40
	var domain strings.Builder
	for {
		if offset >= len(p) {
			return 0, false
		}
		size := int(p[offset])
		offset++
		if size == 0 {
			break
		}
		if size > 63 || offset+size >= 295 || offset+size > len(p) {
			return 0, false
		}
		label := p[offset : offset+size]
		for _, b := range label {
			if b < 0x20 || b > 0x7e || b == '.' {
				return 0, false
			}
		}
		if domain.Len() > 0 {
			domain.WriteByte('.')
		}
		domain.Write(label)
		offset += size
	}
	end := offset + 4
	if domain.Len() == 0 || end > len(p) || p[offset+2] != 0 || p[offset+3] != 1 {
		return 0, false
	}
	name := strings.ToLower(domain.String())
	f.mu.RLock()
	blocked := f.rules.matches(name)
	f.mu.RUnlock()
	if !blocked {
		return 0, false
	}
	return end, true
}

// writeDNSBlockReply turns a validated IPv4/UDP DNS query into an NXDOMAIN response in place.
func writeDNSBlockReply(p []byte, end int) (int, bool) {
	if end < 45 || end > len(p) {
		return 0, false
	}
	p[6] = 0x40 // DF
	p[7] = 0
	p[8] = 64 // TTL
	p[30] = 0x80 | (p[30] & 1)
	p[31] = 0x83
	for i := 34; i < 40; i++ {
		p[i] = 0
	}
	// Swap IPv4 source (12..15) and destination (16..19).
	for i := 0; i < 4; i++ {
		p[12+i], p[16+i] = p[16+i], p[12+i]
	}
	// Swap UDP source (20..21) and destination (22..23) ports.
	for i := 0; i < 2; i++ {
		p[20+i], p[22+i] = p[22+i], p[20+i]
	}
	binary.BigEndian.PutUint16(p[24:26], uint16(end-20))
	p[26] = 0
	p[27] = 0
	binary.BigEndian.PutUint16(p[2:4], uint16(end))
	p[10] = 0
	p[11] = 0
	sum := ipChecksum(p[:20])
	binary.BigEndian.PutUint16(p[10:12], sum)
	return end, true
}

// Reply turns a matched query into a NXDOMAIN response in place.
func (f *AdFilter) Reply(p []byte) (int, bool) {
	end, ok := f.BlockedEnd(p)
	if !ok {
		return 0, false
	}
	return writeDNSBlockReply(p, end)
}

func ipChecksum(header []byte) uint16 {
	var sum uint32
	for i := 0; i+1 < len(header); i += 2 {
		sum += uint32(binary.BigEndian.Uint16(header[i : i+2]))
	}
	for sum > 0xffff {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}

// Per-app decisions: Kotlin resolves the owning UID and answers on stdin.
type dnsOwnerInfo struct {
	wantsFilter bool
	dnsArg      string
}

const dnsOwnerResponseTimeout = 1500 * time.Millisecond

var (
	ownerNextID  uint64 = 1
	ownerMu      sync.Mutex
	ownerPending = make(map[uint64]chan dnsOwnerInfo)
)

func adblockAnswerOwner(line string) {
	parts := strings.SplitN(strings.TrimSpace(line), "|", 3)
	if len(parts) < 2 {
		return
	}
	id, err := strconv.ParseUint(strings.TrimSpace(parts[0]), 10, 64)
	if err != nil {
		return
	}
	info := dnsOwnerInfo{
		wantsFilter: strings.TrimSpace(parts[1]) == "1",
	}
	if len(parts) >= 3 {
		info.dnsArg = strings.TrimSpace(parts[2])
	}
	ownerMu.Lock()
	ch := ownerPending[id]
	delete(ownerPending, id)
	ownerMu.Unlock()
	if ch != nil {
		select {
		case ch <- info:
		default:
		}
	}
}

func queryDNSOwner(ctx context.Context, p []byte) (dnsOwnerInfo, bool) {
	if ctx.Err() != nil {
		return dnsOwnerInfo{}, false
	}
	id := atomic.AddUint64(&ownerNextID, 1)
	ch := make(chan dnsOwnerInfo, 1)
	ownerMu.Lock()
	ownerPending[id] = ch
	ownerMu.Unlock()
	fmt.Printf("DNS_OWNER|%d|%d.%d.%d.%d|%d|%d.%d.%d.%d|%d\n",
		id, p[12], p[13], p[14], p[15],
		binary.BigEndian.Uint16(p[20:22]),
		p[16], p[17], p[18], p[19],
		binary.BigEndian.Uint16(p[22:24]))
	// Android может выполнять несколько netlink lookup для UDP-сокета.
	// Ответ больше не блокирует log reader, но все равно нужен запас на
	// загруженную систему; 1,5 с остаётся ниже типичного DNS-таймаута приложения.
	timer := time.NewTimer(dnsOwnerResponseTimeout)
	defer timer.Stop()
	select {
	case info := <-ch:
		return info, true
	case <-ctx.Done():
		ownerMu.Lock()
		delete(ownerPending, id)
		ownerMu.Unlock()
		return dnsOwnerInfo{}, false
	case <-timer.C:
		ownerMu.Lock()
		delete(ownerPending, id)
		ownerMu.Unlock()
		return dnsOwnerInfo{}, false
	}
}

func (f *AdFilter) ownerWantsFilter(ctx context.Context, p []byte) bool {
	if f.disabled.Load() {
		return false
	}
	info, ok := queryDNSOwner(ctx, p)
	if !ok {
		return ctx.Err() != nil
	}
	return info.wantsFilter && !f.disabled.Load()
}
