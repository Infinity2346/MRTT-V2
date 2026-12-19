package main

import (
	"log"
	"net/netip"
	"os"
	"strings"
	"sync"
)

type domainDNSRule struct {
	domain string // normalized lowercase without leading/trailing dot
	dnsArg string // normalized arg for buildAppDNSUpstreams (e.g. "custom:1.2.3.4", "google", "doh:https://...")
}

var (
	domainDNSMu    sync.RWMutex
	domainDNSRules []domainDNSRule
)

func init() {
	if raw := strings.TrimSpace(os.Getenv("MRTT_DOMAIN_DNS")); raw != "" {
		n := setDomainDNSRules(raw)
		if n > 0 {
			appDNSEnabled.Store(true)
			log.Printf("[DNS-DOMAIN] Включён отдельный DNS для %d доменов", n)
		}
	}
}

func normalizeDomainDNSArg(raw string) string {
	v := strings.TrimSpace(raw)
	if v == "" {
		return ""
	}
	low := strings.ToLower(v)
	if strings.HasPrefix(low, "https://") {
		return "doh:" + v
	}
	if strings.HasPrefix(low, "custom:") || strings.HasPrefix(low, "doh:") ||
		low == "google" || low == "cloudflare" || low == "yandex" || low == "quad9" ||
		low == "adguard" || low == "xbox" || low == "doh-xbox" || low == "operator" {
		return v
	}
	// Bare IPv4/IPv6 (single or comma-separated list, optionally with :port) -> wrap as custom:<addrs>
	first := strings.TrimSpace(strings.Split(v, ",")[0])
	host := strings.Trim(first, "[]")
	if idx := strings.LastIndexByte(host, ':'); idx > 0 && strings.Count(host, ":") == 1 {
		host = host[:idx]
	}
	if _, err := netip.ParseAddr(host); err == nil {
		return "custom:" + v
	}
	return v
}

// setDomainDNSRules parses rules separated by ';' or '\n' in the format:
//   domain=dns   (e.g. "xbox.com=176.99.11.77;gemini.google.com=153.80.200.170")
func setDomainDNSRules(raw string) int {
	var parsed []domainDNSRule
	fields := strings.FieldsFunc(raw, func(r rune) bool { return r == ';' || r == '\n' || r == '\r' })
	for _, entry := range fields {
		entry = strings.TrimSpace(entry)
		if entry == "" || strings.HasPrefix(entry, "#") {
			continue
		}
		eq := strings.IndexByte(entry, '=')
		if eq <= 0 || eq >= len(entry)-1 {
			continue
		}
		dom := strings.ToLower(strings.TrimSpace(entry[:eq]))
		dom = strings.TrimPrefix(dom, "*.")
		dom = strings.Trim(dom, ".")
		dnsArg := normalizeDomainDNSArg(entry[eq+1:])
		if dom == "" || dnsArg == "" || strings.ContainsAny(dom, " \t/") {
			continue
		}
		parsed = append(parsed, domainDNSRule{domain: dom, dnsArg: dnsArg})
	}
	domainDNSMu.Lock()
	domainDNSRules = parsed
	domainDNSMu.Unlock()
	return len(parsed)
}

func hasDomainDNSRules() bool {
	domainDNSMu.RLock()
	n := len(domainDNSRules)
	domainDNSMu.RUnlock()
	return n > 0
}

// extractIPv4UDPDNSQName extracts the lowercased QNAME from an IPv4 UDP/53 DNS query packet.
func extractIPv4UDPDNSQName(pkt []byte) string {
	if len(pkt) < 20+8+12 || pkt[0]>>4 != 4 || pkt[9] != 17 {
		return ""
	}
	ihl := int(pkt[0]&0x0F) * 4
	if ihl < 20 || len(pkt) < ihl+8+12 {
		return ""
	}
	// Check UDP destination port == 53.
	if pkt[ihl+2] != 0 || pkt[ihl+3] != 53 {
		return ""
	}
	dns := pkt[ihl+8:]
	// Must be a query (QR bit == 0) with QDCOUNT >= 1.
	if dns[2]&0x80 != 0 || (dns[4] == 0 && dns[5] == 0) {
		return ""
	}
	pos := 12
	var b strings.Builder
	for pos < len(dns) {
		l := int(dns[pos])
		if l == 0 {
			break
		}
		if l&0xC0 != 0 || pos+1+l > len(dns) {
			return ""
		}
		if b.Len() > 0 {
			b.WriteByte('.')
		}
		for i := 0; i < l; i++ {
			c := dns[pos+1+i]
			if c >= 'A' && c <= 'Z' {
				c += 'a' - 'A'
			}
			b.WriteByte(c)
		}
		pos += 1 + l
	}
	return b.String()
}

// lookupDomainDNS matches a DNS query packet against configured domain->DNS rules.
// Matches both the exact domain and any subdomain (*.domain), preferring the
// longest matching suffix.
func lookupDomainDNS(pkt []byte) (dnsArg string, matchedDomain string, ok bool) {
	domainDNSMu.RLock()
	rules := domainDNSRules
	domainDNSMu.RUnlock()
	if len(rules) == 0 {
		return "", "", false
	}
	qname := extractIPv4UDPDNSQName(pkt)
	if qname == "" {
		return "", "", false
	}
	bestLen := -1
	for _, r := range rules {
		if qname == r.domain || (len(qname) > len(r.domain) && strings.HasSuffix(qname, "."+r.domain)) {
			if len(r.domain) > bestLen {
				bestLen = len(r.domain)
				dnsArg = r.dnsArg
				matchedDomain = r.domain
				ok = true
			}
		}
	}
	return dnsArg, matchedDomain, ok
}
