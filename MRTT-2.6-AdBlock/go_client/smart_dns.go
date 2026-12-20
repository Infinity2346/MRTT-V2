package main

import (
	"context"
	"encoding/binary"
	"net"
	"strings"
	"sync"
	"time"
)

// SmartDNSRouter implements:
// 1. Per-Domain Split-DNS (RU -> Yandex/NSDI, Geo-AI -> Xbox/Comss, Global -> Cloudflare/Google)
// 2. Hedged DNS Racing (fires concurrently to 2 upstreams, returns first valid answer)
// 3. Fast in-memory TTL DNS Cache (~0.05 ms hit latency)
// Fully inert when smartAIEnabled is false.
type SmartDNSRouter struct {
	mu          sync.RWMutex
	cache       map[string]cachedDNSReply
	upstreamsRU []string
	upstreamsAI []string
	upstreamsGL []string
	timeout     time.Duration
}

type cachedDNSReply struct {
	payload   []byte
	expiresAt time.Time
}

var defaultSmartDNS = NewSmartDNSRouter(
	[]string{"77.88.8.8:53", "195.208.4.1:53"},
	[]string{"111.88.96.54:53", "83.220.169.155:53"},
	[]string{"1.1.1.1:53", "8.8.8.8:53"},
	1200*time.Millisecond,
)

func NewSmartDNSRouter(ru, ai, global []string, timeout time.Duration) *SmartDNSRouter {
	return &SmartDNSRouter{
		cache:       make(map[string]cachedDNSReply, 512),
		upstreamsRU: ru,
		upstreamsAI: ai,
		upstreamsGL: global,
		timeout:     timeout,
	}
}

var smartDNSGeoAIDomains = []string{
	"gemini.google.com",
	"aistudio.google.com",
	"generativelanguage.googleapis.com",
	"alkalimakersuite-pa.clients6.google.com",
	"chatgpt.com",
	"openai.com",
	"claude.ai",
	"anthropic.com",
	"copilot.microsoft.com",
}

var smartDNSRussianDomains = []string{
	"vk.com", "vkvideo.ru", "ya.ru", "yandex.ru", "yandex.net", "yastatic.net",
	"ozon.ru", "wildberries.ru", "avito.ru", "gosuslugi.ru", "sberbank.ru",
	"tbank.ru", "alfabank.ru", "vtb.ru", "kinopoisk.ru", "rutube.ru",
	"dzen.ru", "mail.ru", "ok.ru", "rustore.ru", "nalog.gov.ru",
}

func (r *SmartDNSRouter) selectUpstreams(domain string) []string {
	d := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(domain), "."))
	for _, ai := range smartDNSGeoAIDomains {
		if d == ai || strings.HasSuffix(d, "."+ai) {
			return r.upstreamsAI
		}
	}
	if strings.HasSuffix(d, ".ru") || strings.HasSuffix(d, ".su") || strings.HasSuffix(d, ".xn--p1ai") {
		return r.upstreamsRU
	}
	for _, ru := range smartDNSRussianDomains {
		if d == ru || strings.HasSuffix(d, "."+ru) {
			return r.upstreamsRU
		}
	}
	return r.upstreamsGL
}

func (r *SmartDNSRouter) cacheKey(domain string, dnsPayload []byte) string {
	qtype := uint16(1)
	if len(dnsPayload) >= 16 {
		// Find end of QNAME to read QTYPE
		pos := 12
		for pos < len(dnsPayload) && dnsPayload[pos] != 0 {
			pos += int(dnsPayload[pos]) + 1
		}
		if pos+3 < len(dnsPayload) {
			qtype = binary.BigEndian.Uint16(dnsPayload[pos+1 : pos+3])
		}
	}
	return domain + "|" + string(rune('0'+qtype%60))
}

func (r *SmartDNSRouter) lookupCache(key string, txID uint16) []byte {
	now := time.Now()
	r.mu.RLock()
	entry, ok := r.cache[key]
	r.mu.RUnlock()
	if !ok || now.After(entry.expiresAt) {
		return nil
	}
	out := make([]byte, len(entry.payload))
	copy(out, entry.payload)
	if len(out) >= 2 {
		binary.BigEndian.PutUint16(out[0:2], txID)
	}
	return out
}

func (r *SmartDNSRouter) storeCache(key string, reply []byte) {
	if len(reply) < 12 {
		return
	}
	ttl := 60 * time.Second
	r.mu.Lock()
	if len(r.cache) > 4096 {
		clear(r.cache)
	}
	cp := make([]byte, len(reply))
	copy(cp, reply)
	r.cache[key] = cachedDNSReply{
		payload:   cp,
		expiresAt: time.Now().Add(ttl),
	}
	r.mu.Unlock()
}

// ResolveHedged fires the DNS query concurrently to the selected Split-DNS upstreams
// and returns the first valid answer, caching it in RAM.
func (r *SmartDNSRouter) ResolveHedged(ctx context.Context, domain string, dnsQuery []byte) ([]byte, bool) {
	if len(dnsQuery) < 12 {
		return nil, false
	}
	txID := binary.BigEndian.Uint16(dnsQuery[0:2])
	key := r.cacheKey(domain, dnsQuery)
	if cached := r.lookupCache(key, txID); cached != nil {
		return cached, true
	}

	upstreams := r.selectUpstreams(domain)
	if len(upstreams) == 0 {
		return nil, false
	}
	raceCtx, cancel := context.WithTimeout(ctx, r.timeout)
	defer cancel()

	resCh := make(chan []byte, len(upstreams))
	for _, up := range upstreams {
		target := up
		go func() {
			resp := queryUDPUpstream(raceCtx, target, dnsQuery)
			if len(resp) >= 12 {
				select {
				case resCh <- resp:
				default:
				}
			}
		}()
	}

	select {
	case ans := <-resCh:
		r.storeCache(key, ans)
		return ans, true
	case <-raceCtx.Done():
		return nil, false
	}
}

func queryUDPUpstream(ctx context.Context, addr string, query []byte) []byte {
	d := net.Dialer{}
	conn, err := d.DialContext(ctx, "udp4", addr)
	if err != nil {
		return nil
	}
	defer conn.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	}
	if _, err := conn.Write(query); err != nil {
		return nil
	}
	buf := make([]byte, 1400)
	n, err := conn.Read(buf)
	if err != nil || n < 12 {
		return nil
	}
	// Verify TX ID matches and response flag QR=1
	if buf[0] != query[0] || buf[1] != query[1] || (buf[2]&0x80) == 0 {
		return nil
	}
	return buf[:n]
}

// buildIPv4UDPDNSReply wraps a raw DNS response into a valid IPv4/UDP packet replying to reqPkt.
func buildIPv4UDPDNSReply(reqPkt []byte, dnsResp []byte) []byte {
	if len(reqPkt) < 28 || len(dnsResp) < 12 {
		return nil
	}
	ipLen := int(reqPkt[0]&0x0f) * 4
	if ipLen < 20 || len(reqPkt) < ipLen+8 {
		return nil
	}
	totalLen := 20 + 8 + len(dnsResp)
	out := make([]byte, totalLen)
	// IPv4 header
	out[0] = 0x45
	binary.BigEndian.PutUint16(out[2:4], uint16(totalLen))
	out[6] = 0x40 // DF
	out[8] = 64   // TTL
	out[9] = 17   // UDP
	copy(out[12:16], reqPkt[16:20]) // src = original dst
	copy(out[16:20], reqPkt[12:16]) // dst = original src
	binary.BigEndian.PutUint16(out[10:12], ipChecksum(out[:20]))
	// UDP header
	copy(out[20:22], reqPkt[ipLen+2:ipLen+4]) // sport = 53
	copy(out[22:24], reqPkt[ipLen:ipLen+2])   // dport = original sport
	binary.BigEndian.PutUint16(out[24:26], uint16(8+len(dnsResp)))
	// UDP checksum 0 (valid in IPv4)
	copy(out[28:], dnsResp)
	return out
}

// handleSmartSplitDNS resolves non-blocked DNS queries via per-domain Split-DNS +
// hedged racing + RAM TTL cache when Smart AI is enabled.
func (d *Dispatcher) handleSmartSplitDNS(pkt []byte) bool {
	if !smartAIEnabled.Load() || d.tunFile == nil {
		return false
	}
	domain := extractDNSQueryDomain(pkt)
	if domain == "" {
		return false
	}
	ipLen := int(pkt[0]&0x0f) * 4
	if len(pkt) <= ipLen+8 {
		return false
	}
	reqCopy := append([]byte(nil), pkt...)
	dnsQuery := append([]byte(nil), pkt[ipLen+8:]...)
	go func() {
		ans, hit := defaultSmartDNS.ResolveHedged(context.Background(), domain, dnsQuery)
		if !hit {
			return
		}
		replyPkt := buildIPv4UDPDNSReply(reqCopy, ans)
		if len(replyPkt) > 0 {
			_, _ = d.tunFile.Write(replyPkt)
		}
	}()
	return true
}
