package main

import (
	"context"
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func buildMockDNSReply(query []byte, rcode uint16, ip [4]byte, withAnswer bool) []byte {
	resp := make([]byte, 0, len(query)+16)
	resp = append(resp, query...)
	// QR=1, RD=1, RA=1 | rcode
	binary.BigEndian.PutUint16(resp[2:4], 0x8180|(rcode&0x000F))
	if !withAnswer {
		binary.BigEndian.PutUint16(resp[6:8], 0)
		return resp
	}
	binary.BigEndian.PutUint16(resp[6:8], 1)
	// Pointer to QNAME at offset 12, Type A, Class IN, TTL 60, RDLEN 4, IP
	resp = append(resp, 0xC0, 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04)
	resp = append(resp, ip[0], ip[1], ip[2], ip[3])
	return resp
}

func TestAutoDNSOrderAndRussianDetection(t *testing.T) {
	autoDNSCacheMu.Lock()
	autoDNSCache = map[string]autoDNSCacheEntry{}
	autoDNSCacheMu.Unlock()

	if !isRussianDomain("gosuslugi.ru") || !isRussianDomain("site.su") || !isRussianDomain("vk.com") || !isRussianDomain("test.xn--p1ai") {
		t.Fatalf("expected Russian domains to match")
	}
	if isRussianDomain("openai.com") || isRussianDomain("youtube.com") {
		t.Fatalf("global domains must not match as Russian")
	}

	ruOrder := autoDNSOrder("kinopoisk.ru")
	if ruOrder[0] != "yandex" || ruOrder[1] != "cloudflare" {
		t.Fatalf("unexpected RU order: %v", ruOrder)
	}
	globOrder := autoDNSOrder("openai.com")
	if globOrder[0] != "cloudflare" || globOrder[1] != "google" {
		t.Fatalf("unexpected global order: %v", globOrder)
	}

	rememberAutoDNSWinner("kinopoisk.ru", "cloudflare")
	ruCached := autoDNSOrder("kinopoisk.ru")
	if ruCached[0] != "cloudflare" {
		t.Fatalf("expected cached winner cloudflare first, got %v", ruCached)
	}
}

func TestAutoDNSUsableResponseChecksSinkholeAndRcode(t *testing.T) {
	pkt := buildTestIPv4UDPDNSQuery("blocked.example.com")
	dnsReq := pkt[28:]

	if isUsableDNSResponse(buildMockDNSReply(dnsReq, 3, [4]byte{}, false)) {
		t.Fatalf("NXDOMAIN must not be considered usable")
	}
	if isUsableDNSResponse(buildMockDNSReply(dnsReq, 0, [4]byte{0, 0, 0, 0}, true)) {
		t.Fatalf("0.0.0.0 sinkhole must not be considered usable")
	}
	if isUsableDNSResponse(buildMockDNSReply(dnsReq, 0, [4]byte{127, 0, 0, 1}, true)) {
		t.Fatalf("127.0.0.1 sinkhole must not be considered usable")
	}
	if !isUsableDNSResponse(buildMockDNSReply(dnsReq, 0, [4]byte{104, 18, 22, 1}, true)) {
		t.Fatalf("clean NOERROR A reply must be usable")
	}
}

func TestAutoDNSInstantFallbackOnSinkhole(t *testing.T) {
	autoDNSCacheMu.Lock()
	autoDNSCache = map[string]autoDNSCacheEntry{}
	autoDNSCacheMu.Unlock()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	d := &Dispatcher{ctx: ctx}

	// Mock Yandex returning 0.0.0.0 sinkhole and Cloudflare returning real IP 93.184.216.34.
	d.appDNSDial = func(ctx context.Context, proto, addr string, direct bool) (net.Conn, error) {
		c1, c2 := net.Pipe()
		go func() {
			defer c2.Close()
			buf := make([]byte, 512)
			n, err := c2.Read(buf)
			if err != nil {
				return
			}
			var reply []byte
			if addr == "77.88.8.8:53" || addr == "77.88.8.1:53" {
				reply = buildMockDNSReply(buf[:n], 0, [4]byte{0, 0, 0, 0}, true)
			} else {
				reply = buildMockDNSReply(buf[:n], 0, [4]byte{93, 184, 216, 34}, true)
			}
			_, _ = c2.Write(reply)
		}()
		return c1, nil
	}

	q := buildTestIPv4UDPDNSQuery("blocked-site.ru")
	start := time.Now()
	replies := d.resolveAutoDNS(q)
	if len(replies) != 1 {
		t.Fatalf("expected 1 reply packet, got %d", len(replies))
	}
	// Verify real IP 93.184.216.34 came back and Cloudflare was learned for blocked-site.ru.
	raw := replies[0]
	if raw[len(raw)-4] != 93 || raw[len(raw)-3] != 184 || raw[len(raw)-2] != 216 || raw[len(raw)-1] != 34 {
		t.Fatalf("expected fallback IP 93.184.216.34, got %d.%d.%d.%d",
			raw[len(raw)-4], raw[len(raw)-3], raw[len(raw)-2], raw[len(raw)-1])
	}
	if time.Since(start) > 2*time.Second {
		t.Fatalf("fallback took too long: %v", time.Since(start))
	}
	if ord := autoDNSOrder("blocked-site.ru"); ord[0] != "cloudflare" && ord[0] != "google" {
		t.Fatalf("expected cloudflare or google to be cached as winner, got %v", ord)
	}
}
