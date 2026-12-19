package main

import (
	"context"
	"encoding/binary"
	"log"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

func init() {
	if os.Getenv("MRTT_AUTO_DNS") == "1" {
		autoDNSEnabled.Store(true)
		appDNSEnabled.Store(true)
		log.Printf("[DNS-AUTO] Умный Авто DNS включён (.ru/.su → Яндекс, остальные → Cloudflare, мгновенный fallback)")
	}
}

// autoDNSEnabled is set when the user chooses "Авто DNS (умный)" (MRTT_AUTO_DNS=1).
// In this mode every DNS query not matched by an explicit per-domain or per-app
// rule is routed smartly:
//   - .ru / .su / .рф (xn--p1ai) and major Russian services try Yandex DNS first,
//     with instant hedged fallback to Cloudflare -> Google if Yandex fails,
//     returns an error/empty/sinkhole (0.0.0.0 / 127.0.0.1), or lags > 250ms.
//   - All other global domains try Cloudflare first, with instant hedged fallback
//     to Google -> Yandex.
//   - Whenever a fallback provider succeeds where the primary failed, the winning
//     provider is cached for that domain for 10 minutes so subsequent requests
//     hit the working DNS immediately with zero delay.
var autoDNSEnabled atomic.Bool

const (
	autoDNSHedgeDelay   = 250 * time.Millisecond
	autoDNSCacheTTL     = 10 * time.Minute
	autoDNSCacheMaxSize = 1024
)

type autoDNSCacheEntry struct {
	provider  string
	expiresAt time.Time
}

var (
	autoDNSCacheMu sync.RWMutex
	autoDNSCache   = map[string]autoDNSCacheEntry{}
)

var autoDNSRussianDomains = []string{
	"vk.com",
	"vk.me",
	"vkvideo.ru",
	"max.ru",
	"yandex.com",
	"yandex.net",
	"yastatic.net",
	"ozon.com",
	"wildberries.by",
	"sberbank.com",
	"gosuslugi.ru",
}

// isRussianDomain reports whether qname should prefer Yandex DNS first.
func isRussianDomain(qname string) bool {
	d := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(qname)), ".")
	if d == "" {
		return false
	}
	for _, tld := range []string{".ru", ".su", ".xn--p1ai", ".moscow", ".tatar", ".ru.com"} {
		if strings.HasSuffix(d, tld) {
			return true
		}
	}
	for _, dom := range autoDNSRussianDomains {
		if d == dom || strings.HasSuffix(d, "."+dom) {
			return true
		}
	}
	return false
}

// autoDNSOrder returns the ordered provider list for qname, promoting any
// recently learned working provider to the front.
func autoDNSOrder(qname string) []string {
	var base []string
	if isRussianDomain(qname) {
		base = []string{"yandex", "cloudflare", "google"}
	} else {
		base = []string{"cloudflare", "google", "yandex"}
	}

	d := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(qname)), ".")
	if d == "" {
		return base
	}
	autoDNSCacheMu.RLock()
	entry, ok := autoDNSCache[d]
	autoDNSCacheMu.RUnlock()
	if !ok || time.Now().After(entry.expiresAt) || entry.provider == base[0] {
		return base
	}
	out := make([]string, 0, len(base))
	out = append(out, entry.provider)
	for _, p := range base {
		if p != entry.provider {
			out = append(out, p)
		}
	}
	return out
}

func rememberAutoDNSWinner(qname, provider string) {
	d := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(qname)), ".")
	if d == "" || provider == "" {
		return
	}
	autoDNSCacheMu.Lock()
	if len(autoDNSCache) >= autoDNSCacheMaxSize {
		now := time.Now()
		for k, v := range autoDNSCache {
			if now.After(v.expiresAt) || len(autoDNSCache) >= autoDNSCacheMaxSize {
				delete(autoDNSCache, k)
			}
		}
	}
	autoDNSCache[d] = autoDNSCacheEntry{
		provider:  provider,
		expiresAt: time.Now().Add(autoDNSCacheTTL),
	}
	autoDNSCacheMu.Unlock()
}

// isUsableDNSResponse verifies that a raw DNS reply wire payload is a clean
// NOERROR response and not a sinkhole (0.0.0.0 / 127.0.0.1) or error RCODE.
func isUsableDNSResponse(resp []byte) bool {
	if len(resp) < 12 {
		return false
	}
	flags := binary.BigEndian.Uint16(resp[2:4])
	rcode := flags & 0x000F
	if rcode != 0 { // NXDOMAIN, SERVFAIL, REFUSED, etc. -> try fallback DNS
		return false
	}
	qdCount := int(binary.BigEndian.Uint16(resp[4:6]))
	anCount := int(binary.BigEndian.Uint16(resp[6:8]))
	if anCount == 0 {
		// Valid NODATA (e.g. AAAA when only A exists) is acceptable only if no
		// sinkhole is present; return true so we don't stall AAAA lookups,
		// unless another provider gave a faster NOERROR.
		return true
	}

	// Skip questions to inspect A answer records for sinkhole IPs.
	off := 12
	for i := 0; i < qdCount; i++ {
		next, ok := autoDNSSkipName(resp, off)
		if !ok || next+4 > len(resp) {
			return true
		}
		off = next + 4
	}
	sawA := false
	usableA := false
	for i := 0; i < anCount; i++ {
		next, ok := autoDNSSkipName(resp, off)
		if !ok || next+10 > len(resp) {
			break
		}
		rtype := binary.BigEndian.Uint16(resp[next : next+2])
		rdlen := int(binary.BigEndian.Uint16(resp[next+8 : next+10]))
		rdataStart := next + 10
		if rdataStart+rdlen > len(resp) {
			break
		}
		if rtype == 1 && rdlen == 4 { // A record
			sawA = true
			b0, b1, b2, b3 := resp[rdataStart], resp[rdataStart+1], resp[rdataStart+2], resp[rdataStart+3]
			isSinkhole := (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 0) ||
				(b0 == 127 && b1 == 0 && b2 == 0 && b3 == 1)
			if !isSinkhole {
				usableA = true
			}
		}
		off = rdataStart + rdlen
	}
	if sawA && !usableA {
		return false
	}
	return true
}

func autoDNSSkipName(msg []byte, off int) (int, bool) {
	for steps := 0; steps < 64 && off < len(msg); steps++ {
		l := int(msg[off])
		if l == 0 {
			return off + 1, true
		}
		if l&0xC0 == 0xC0 {
			if off+2 > len(msg) {
				return 0, false
			}
			return off + 2, true
		}
		off += 1 + l
	}
	return 0, false
}

// resolveAutoDNS resolves queryPkt using the smart provider order with hedged
// parallel fallback so switching to a working DNS happens with minimal latency.
func (d *Dispatcher) resolveAutoDNS(queryPkt []byte) [][]byte {
	if len(queryPkt) < 40 {
		return nil
	}
	qname := extractIPv4UDPDNSQName(queryPkt)
	order := autoDNSOrder(qname)

	ctx, cancel := context.WithTimeout(d.ctx, appDNSResolveTimeout)
	defer cancel()

	type probeRes struct {
		idx      int
		provider string
		resp     []byte
		usable   bool
		err      error
	}

	resCh := make(chan probeRes, len(order))
	launched := 0
	launch := func(idx int) {
		if idx >= len(order) {
			return
		}
		prov := order[idx]
		launched++
		go func() {
			chain := d.getAppDNSChain(prov)
			if chain == nil {
				resCh <- probeRes{idx: idx, provider: prov, err: context.Canceled}
				return
			}
			resp, err := chain.resolve(ctx, queryPkt[28:])
			resCh <- probeRes{
				idx:      idx,
				provider: prov,
				resp:     resp,
				usable:   err == nil && isUsableDNSResponse(resp),
				err:      err,
			}
		}()
	}

	// Start primary provider immediately.
	launch(0)

	var fallbackResp []byte
	var fallbackProv string
	received := 0

	hedgeTimer := time.NewTimer(autoDNSHedgeDelay)
	defer hedgeTimer.Stop()

	for received < len(order) {
		select {
		case r := <-resCh:
			received++
			if r.usable {
				if r.idx > 0 && qname != "" {
					rememberAutoDNSWinner(qname, r.provider)
					log.Printf("[DNS-AUTO] %s → %s (автопереключение с %s) ✓", qname, r.provider, order[0])
				}
				return d.wrapDNSReplyPackets(queryPkt, r.resp)
			}
			if r.err == nil && len(r.resp) >= 12 && fallbackResp == nil {
				fallbackResp = r.resp
				fallbackProv = r.provider
			}
			// Primary failed or returned NXDOMAIN/SERVFAIL/sinkhole -> launch
			// remaining providers immediately without waiting for hedgeTimer.
			for launched < len(order) {
				launch(launched)
			}
		case <-hedgeTimer.C:
			// Primary is slow (>250ms) -> race remaining providers in parallel.
			for launched < len(order) {
				launch(launched)
			}
		case <-ctx.Done():
			if fallbackResp != nil {
				_ = fallbackProv
				return d.wrapDNSReplyPackets(queryPkt, fallbackResp)
			}
			if d.ctx.Err() != nil {
				return nil
			}
			if p := buildDNSServFailPacket(queryPkt); p != nil {
				return [][]byte{p}
			}
			return nil
		}
	}

	if fallbackResp != nil {
		return d.wrapDNSReplyPackets(queryPkt, fallbackResp)
	}
	if p := buildDNSServFailPacket(queryPkt); p != nil {
		return [][]byte{p}
	}
	return nil
}

func (d *Dispatcher) wrapDNSReplyPackets(queryPkt, resp []byte) [][]byte {
	mtu := int(d.tunMTU.Load())
	if mtu <= 0 {
		mtu = appDNSDefaultMTU
	}
	maxPayload := mtu - 28
	if maxPayload < 512 {
		maxPayload = 512
	} else if maxPayload > 1472 {
		maxPayload = 1472
	}
	return buildDNSReplyPackets(queryPkt, resp, maxPayload)
}
