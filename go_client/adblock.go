package main

import (
	_ "embed"
	"encoding/binary"
	"os"
	"strings"
	"sync/atomic"
)

//go:embed adblock_domains.txt
var adblockDomainsRaw string

type adblockFilter struct {
	exact   map[string]struct{}
	suffix  map[string]struct{}
	blocked atomic.Uint64
}

var globalAdblock *adblockFilter

func initAdblock(enabled bool, filePath string) {
	if !enabled {
		globalAdblock = nil
		return
	}
	raw := adblockDomainsRaw
	if filePath != "" {
		if data, err := os.ReadFile(filePath); err == nil && len(data) > 0 {
			raw = string(data)
		}
	}
	f := &adblockFilter{
		exact:  make(map[string]struct{}),
		suffix: make(map[string]struct{}),
	}
	for _, line := range strings.Split(raw, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		line = strings.ToLower(line)
		if strings.HasPrefix(line, "+.") {
			dom := strings.TrimPrefix(line, "+.")
			if dom != "" {
				f.suffix[dom] = struct{}{}
			}
		} else if strings.HasPrefix(line, "*.") {
			dom := strings.TrimPrefix(line, "*.")
			if dom != "" {
				f.suffix[dom] = struct{}{}
			}
		} else {
			f.exact[line] = struct{}{}
		}
	}
	globalAdblock = f
}

func (f *adblockFilter) match(domain string) bool {
	if f == nil || domain == "" {
		return false
	}
	d := strings.ToLower(strings.TrimSuffix(domain, "."))
	if _, ok := f.exact[d]; ok {
		return true
	}
	if _, ok := f.suffix[d]; ok {
		return true
	}
	for {
		idx := strings.IndexByte(d, '.')
		if idx < 0 || idx+1 >= len(d) {
			break
		}
		d = d[idx+1:]
		if _, ok := f.suffix[d]; ok {
			return true
		}
	}
	return false
}

// maybeHandleAdblockDNS checks if pkt is an IPv4 UDP DNS query for a blocked domain.
// If so, it returns a synthesized IPv4+UDP+DNS NXDOMAIN response packet and true.
func (f *adblockFilter) maybeHandleAdblockDNS(pkt []byte) ([]byte, bool) {
	if f == nil || len(pkt) < 28 {
		return nil, false
	}
	if pkt[0]>>4 != 4 {
		return nil, false
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl+8+12 {
		return nil, false
	}
	if pkt[9] != 17 { // UDP
		return nil, false
	}
	udp := pkt[ihl:]
	dstPort := binary.BigEndian.Uint16(udp[2:4])
	if dstPort != 53 {
		return nil, false
	}
	dns := udp[8:]
	if len(dns) < 12 {
		return nil, false
	}
	// QR bit must be 0 (query), QDCOUNT >= 1
	if dns[2]&0x80 != 0 {
		return nil, false
	}
	qdCount := binary.BigEndian.Uint16(dns[4:6])
	if qdCount == 0 {
		return nil, false
	}
	qname, qend := parseDNSName(dns, 12)
	if qname == "" || qend+4 > len(dns) {
		return nil, false
	}
	if !f.match(qname) {
		return nil, false
	}
	f.blocked.Add(1)

	// Build DNS NXDOMAIN response (header + question)
	dnsRespLen := qend + 4
	respLen := 20 + 8 + dnsRespLen
	resp := make([]byte, respLen)

	// IPv4 header (20 bytes)
	resp[0] = 0x45
	resp[1] = 0x00
	binary.BigEndian.PutUint16(resp[2:4], uint16(respLen))
	binary.BigEndian.PutUint16(resp[4:6], 0x1234)
	resp[6] = 0x40 // DF
	resp[8] = 64   // TTL
	resp[9] = 17   // UDP
	copy(resp[12:16], pkt[16:20]) // src = original dst
	copy(resp[16:20], pkt[12:16]) // dst = original src
	binary.BigEndian.PutUint16(resp[10:12], ipv4Checksum(resp[:20]))

	// UDP header (8 bytes)
	copy(resp[20:22], udp[2:4]) // srcPort = 53
	copy(resp[22:24], udp[0:2]) // dstPort = original srcPort
	binary.BigEndian.PutUint16(resp[24:26], uint16(8+dnsRespLen))

	// DNS payload
	copy(resp[28:], dns[:dnsRespLen])
	resp[28+2] = 0x81 // QR=1, RD=1
	resp[28+3] = 0x83 // RA=1, RCODE=3 (NXDOMAIN)
	binary.BigEndian.PutUint16(resp[28+6:28+8], 0)  // ANCOUNT = 0
	binary.BigEndian.PutUint16(resp[28+8:28+10], 0) // NSCOUNT = 0
	binary.BigEndian.PutUint16(resp[28+10:28+12], 0) // ARCOUNT = 0

	// UDP checksum (optional for IPv4, 0 = disabled, or compute)
	binary.BigEndian.PutUint16(resp[26:28], 0)
	return resp, true
}

func parseDNSName(dns []byte, offset int) (string, int) {
	var b strings.Builder
	pos := offset
	for pos < len(dns) {
		l := int(dns[pos])
		if l == 0 {
			return b.String(), pos + 1
		}
		if l&0xc0 != 0 || pos+1+l > len(dns) {
			return "", 0
		}
		if b.Len() > 0 {
			b.WriteByte('.')
		}
		b.Write(dns[pos+1 : pos+1+l])
		pos += 1 + l
	}
	return "", 0
}

func ipv4Checksum(hdr []byte) uint16 {
	var sum uint32
	for i := 0; i < len(hdr); i += 2 {
		sum += uint32(binary.BigEndian.Uint16(hdr[i : i+2]))
	}
	for sum > 0xffff {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}
