package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func buildTestDNSQuery(domain string, txID uint16, srcIP, dstIP [4]byte, srcPort uint16, extra int) []byte {
	var qname []byte
	for _, label := range strings.Split(domain, ".") {
		qname = append(qname, byte(len(label)))
		qname = append(qname, label...)
	}
	qname = append(qname, 0)
	dnsLen := 12 + len(qname) + 4 + extra
	total := 20 + 8 + dnsLen
	pkt := make([]byte, total)
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], uint16(total))
	pkt[8] = 48
	pkt[9] = 17
	copy(pkt[12:16], srcIP[:])
	copy(pkt[16:20], dstIP[:])
	binary.BigEndian.PutUint16(pkt[10:12], ipChecksum(pkt[:20]))
	binary.BigEndian.PutUint16(pkt[20:22], srcPort)
	binary.BigEndian.PutUint16(pkt[22:24], 53)
	binary.BigEndian.PutUint16(pkt[24:26], uint16(8+dnsLen))
	binary.BigEndian.PutUint16(pkt[28:30], txID)
	pkt[30] = 0x01 // RD
	pkt[33] = 1    // QDCOUNT = 1
	if extra > 0 {
		pkt[39] = 1 // ARCOUNT = 1 (simulated EDNS0)
	}
	copy(pkt[40:], qname)
	qend := 40 + len(qname)
	binary.BigEndian.PutUint16(pkt[qend:qend+2], 1)   // A
	binary.BigEndian.PutUint16(pkt[qend+2:qend+4], 1) // IN
	return pkt
}

func TestAdFilterReplyHeadersAndEDNSStrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "rules.txt")
	if err := os.WriteFile(path, []byte("+.ads.example\nexact.test\n@@ok.ads.example\n"), 0600); err != nil {
		t.Fatal(err)
	}
	f := NewAdFilter(path, false)

	src := [4]byte{10, 77, 0, 5}
	dst := [4]byte{1, 1, 1, 1}
	pkt := buildTestDNSQuery("Sub.Ads.Example", 0x1234, src, dst, 54321, 11)
	if !IsDNS(pkt) {
		t.Fatal("expected valid DNS query")
	}
	wantLen := len(pkt) - 11
	n, ok := f.Reply(pkt)
	if !ok {
		t.Fatal("expected query to be blocked")
	}
	if n != wantLen {
		t.Fatalf("reply len = %d, want %d", n, wantLen)
	}
	if !bytes.Equal(pkt[12:16], dst[:]) || !bytes.Equal(pkt[16:20], src[:]) {
		t.Fatalf("IPv4 swap wrong: src=%v dst=%v", pkt[12:16], pkt[16:20])
	}
	if got := binary.BigEndian.Uint16(pkt[20:22]); got != 53 {
		t.Fatalf("UDP sport = %d, want 53", got)
	}
	if got := binary.BigEndian.Uint16(pkt[22:24]); got != 54321 {
		t.Fatalf("UDP dport = %d, want 54321", got)
	}
	if got := binary.BigEndian.Uint16(pkt[24:26]); got != uint16(wantLen-20) {
		t.Fatalf("UDP len = %d, want %d", got, wantLen-20)
	}
	if got := binary.BigEndian.Uint16(pkt[26:28]); got != 0 {
		t.Fatalf("UDP checksum = %#x, want 0", got)
	}
	if got := binary.BigEndian.Uint16(pkt[2:4]); got != uint16(wantLen) {
		t.Fatalf("IPv4 total len = %d, want %d", got, wantLen)
	}
	if pkt[6] != 0x40 || pkt[7] != 0 || pkt[8] != 64 {
		t.Fatalf("IPv4 flags/ttl = (%#x, %#x, %d), want (0x40, 0x0, 64)", pkt[6], pkt[7], pkt[8])
	}
	if sum := ipChecksum(pkt[:20]); sum != 0 {
		t.Fatalf("invalid IPv4 checksum residual = %#x", sum)
	}
	if got := binary.BigEndian.Uint16(pkt[28:30]); got != 0x1234 {
		t.Fatalf("txID = %#x, want 0x1234", got)
	}
	if pkt[30] != 0x81 || pkt[31] != 0x83 {
		t.Fatalf("DNS flags = (%#x, %#x), want (0x81, 0x83)", pkt[30], pkt[31])
	}
	if !bytes.Equal(pkt[32:40], []byte{0, 1, 0, 0, 0, 0, 0, 0}) {
		t.Fatalf("DNS counts = %v, want [0 1 0 0 0 0 0 0]", pkt[32:40])
	}

	for _, tc := range []struct {
		domain  string
		blocked bool
	}{
		{"ok.ads.example", false},
		{"example.org", false},
		{"exact.test", true},
		{"sub.exact.test", false},
	} {
		q := buildTestDNSQuery(tc.domain, 0x4321, src, dst, 40000, 0)
		if _, got := f.BlockedEnd(q); got != tc.blocked {
			t.Errorf("BlockedEnd(%q) = %v, want %v", tc.domain, got, tc.blocked)
		}
	}
}

func TestAdFilterReloadsOnSizeChangeSameMtime(t *testing.T) {
	path := filepath.Join(t.TempDir(), "rules.txt")
	ts := time.Unix(1700000000, 0)
	if err := os.WriteFile(path, []byte("a.example\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, ts, ts); err != nil {
		t.Fatal(err)
	}
	f := NewAdFilter(path, false)
	src, dst := [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}
	if _, ok := f.BlockedEnd(buildTestDNSQuery("a.example", 1, src, dst, 50000, 0)); !ok {
		t.Fatal("expected initial rule to match")
	}
	if _, ok := f.BlockedEnd(buildTestDNSQuery("new.example", 2, src, dst, 50001, 0)); ok {
		t.Fatal("unexpected match before reload")
	}
	if err := os.WriteFile(path, []byte("a.example\nnew.example\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, ts, ts); err != nil {
		t.Fatal(err)
	}
	f.mu.Lock()
	f.checkedAt = time.Time{}
	f.mu.Unlock()
	if _, ok := f.BlockedEnd(buildTestDNSQuery("new.example", 3, src, dst, 50002, 0)); !ok {
		t.Fatal("expected reloaded rule to match when size changed with same mtime")
	}
}

func TestOwnerWantsFilterStopsOnContextCancel(t *testing.T) {
	f := NewAdFilter(filepath.Join(t.TempDir(), "rules.txt"), true)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	q := buildTestDNSQuery("ads.example", 9, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 51000, 0)
	if !f.ownerWantsFilter(ctx, q) {
		t.Fatal("expected fail-closed true when context is canceled")
	}
}

func TestAdFilterSetEnabledAndRemovedFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "rules.txt")
	if err := os.WriteFile(path, []byte("ads.example\n"), 0600); err != nil {
		t.Fatal(err)
	}
	f := NewAdFilter(path, false)
	src, dst := [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}
	q := buildTestDNSQuery("ads.example", 10, src, dst, 51001, 0)

	if _, ok := f.BlockedEnd(q); !ok {
		t.Fatal("expected initial rule to match")
	}
	f.SetEnabled(false)
	if _, ok := f.BlockedEnd(q); ok {
		t.Fatal("expected disabled filter to stop blocking immediately")
	}
	f.SetEnabled(true)
	if _, ok := f.BlockedEnd(q); !ok {
		t.Fatal("expected re-enabled filter to block immediately")
	}

	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	f.mu.Lock()
	f.checkedAt = time.Time{}
	f.mu.Unlock()
	if _, ok := f.BlockedEnd(q); ok {
		t.Fatal("expected removed rules file to stop blocking")
	}

	if err := os.WriteFile(path, nil, 0600); err != nil {
		t.Fatal(err)
	}
	f.mu.Lock()
	f.checkedAt = time.Time{}
	f.mu.Unlock()
	if _, ok := f.BlockedEnd(q); ok {
		t.Fatal("expected empty rules file to stop blocking")
	}
}

func TestAdFilterDisabledSkipsOwnerLookup(t *testing.T) {
	f := NewAdFilter(filepath.Join(t.TempDir(), "rules.txt"), true)
	f.SetEnabled(false)
	q := buildTestDNSQuery("ads.example", 11, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 51002, 0)
	if f.ownerWantsFilter(context.Background(), q) {
		t.Fatal("expected disabled filter to return false without blocking")
	}
}

func TestExtractTLSSNI(t *testing.T) {
	host := "gemini.google.com"
	// Build minimal TLS ClientHello with SNI extension
	sniEntry := append([]byte{0x00, 0x00, byte(len(host))}, []byte(host)...)
	sniList := append([]byte{0x00, byte(len(sniEntry))}, sniEntry...)
	sniExt := append([]byte{0x00, 0x00, 0x00, byte(len(sniList))}, sniList...)
	exts := append([]byte{0x00, byte(len(sniExt))}, sniExt...)

	body := make([]byte, 0, 128)
	body = append(body, 0x03, 0x03)       // TLS 1.2
	body = append(body, make([]byte, 32)...) // random
	body = append(body, 0x00)             // session id len = 0
	body = append(body, 0x00, 0x02, 0x13, 0x01) // 1 cipher suite
	body = append(body, 0x01, 0x00)       // compression null
	body = append(body, exts...)

	hs := append([]byte{0x01, 0x00, byte(len(body) >> 8), byte(len(body))}, body...)
	rec := append([]byte{0x16, 0x03, 0x01, byte(len(hs) >> 8), byte(len(hs))}, hs...)

	ip := make([]byte, 20)
	ip[0] = 0x45
	ip[9] = 6 // TCP
	tcp := make([]byte, 20)
	tcp[12] = 0x50 // 20-byte TCP header
	pkt := append(append(ip, tcp...), rec...)

	if got := extractTLSSNI(pkt); got != host {
		t.Fatalf("extractTLSSNI() = %q, want %q", got, host)
	}
}

func TestExtractHTTPHostAndIdentifyServiceByIP(t *testing.T) {
	// Plain HTTP Host extraction (no ClientHello)
	ip := make([]byte, 20)
	ip[0] = 0x45
	ip[9] = 6
	tcp := make([]byte, 20)
	binary.BigEndian.PutUint16(tcp[2:4], 80)
	tcp[12] = 0x50
	httpPayload := []byte("GET / HTTP/1.1\r\nHost: disk.yandex.ru\r\n\r\n")
	httpPkt := append(append(ip, tcp...), httpPayload...)
	if got := extractHTTPHost(httpPkt); got != "disk.yandex.ru" {
		t.Fatalf("extractHTTPHost() = %q, want disk.yandex.ru", got)
	}

	// Destination IP fallback (QUIC / MTProto without ClientHello)
	for _, tc := range []struct {
		dst  [4]byte
		want string
	}{
		{[4]byte{149, 154, 167, 50}, "telegram.org"},
		{[4]byte{142, 250, 74, 14}, "google.com"},
		{[4]byte{77, 88, 55, 80}, "yandex.ru"},
		{[4]byte{87, 240, 137, 164}, "vk.com"},
		{[4]byte{128, 116, 12, 34}, "roblox.com"},
	} {
		p := make([]byte, 28)
		p[0] = 0x45
		p[9] = 17 // UDP (QUIC)
		copy(p[16:20], tc.dst[:])
		if got := identifyServiceByIP(p); got != tc.want {
			t.Fatalf("identifyServiceByIP(%v) = %q, want %q", tc.dst, got, tc.want)
		}
	}
}
