package main

import (
	"encoding/binary"
	"strings"
	"testing"
)

func buildTestIPv4UDPDNSQuery(domain string) []byte {
	var q []byte
	for _, label := range strings.Split(domain, ".") {
		q = append(q, byte(len(label)))
		q = append(q, label...)
	}
	q = append(q, 0x00, 0x00, 0x01, 0x00, 0x01) // root, QTYPE=A, QCLASS=IN

	dns := make([]byte, 12+len(q))
	binary.BigEndian.PutUint16(dns[0:2], 0x1234)
	binary.BigEndian.PutUint16(dns[4:6], 1) // QDCOUNT=1
	copy(dns[12:], q)

	udpLen := 8 + len(dns)
	totalLen := 20 + udpLen
	pkt := make([]byte, totalLen)
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], uint16(totalLen))
	pkt[9] = 17 // UDP
	binary.BigEndian.PutUint16(pkt[20:22], 54321)
	binary.BigEndian.PutUint16(pkt[22:24], 53)
	binary.BigEndian.PutUint16(pkt[24:26], uint16(udpLen))
	copy(pkt[28:], dns)
	return pkt
}

func TestDomainDNSLookupAndQName(t *testing.T) {
	defer setDomainDNSRules("")
	n := setDomainDNSRules("xbox.com=176.99.11.77;gemini.google.com=153.80.200.170;google.com=google")
	if n != 3 {
		t.Fatalf("expected 3 rules, got %d", n)
	}

	// Exact match
	arg, dom, ok := lookupDomainDNS(buildTestIPv4UDPDNSQuery("Xbox.Com"))
	if !ok || arg != "custom:176.99.11.77" || dom != "xbox.com" {
		t.Fatalf("unexpected xbox.com match: ok=%v arg=%q dom=%q", ok, arg, dom)
	}
	// Subdomain match
	arg, dom, ok = lookupDomainDNS(buildTestIPv4UDPDNSQuery("api.auth.xbox.com"))
	if !ok || arg != "custom:176.99.11.77" || dom != "xbox.com" {
		t.Fatalf("unexpected subdomain match: ok=%v arg=%q dom=%q", ok, arg, dom)
	}
	// Longest suffix wins (gemini.google.com beats google.com)
	arg, dom, ok = lookupDomainDNS(buildTestIPv4UDPDNSQuery("gemini.google.com"))
	if !ok || arg != "custom:153.80.200.170" || dom != "gemini.google.com" {
		t.Fatalf("expected longest suffix gemini.google.com, got ok=%v arg=%q dom=%q", ok, arg, dom)
	}
	// Unrelated domain does not match
	if _, _, ok := lookupDomainDNS(buildTestIPv4UDPDNSQuery("notxbox.com")); ok {
		t.Fatalf("notxbox.com must not match xbox.com")
	}
}
