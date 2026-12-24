package main

import (
	"context"
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func startMockDNSServer(t *testing.T, delay time.Duration, answerIP [4]byte) string {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pc.Close() })
	go func() {
		buf := make([]byte, 512)
		for {
			n, addr, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			req := append([]byte(nil), buf[:n]...)
			go func() {
				if delay > 0 {
					time.Sleep(delay)
				}
				if len(req) < 12 {
					return
				}
				resp := make([]byte, len(req)+16)
				copy(resp, req)
				resp[2] = 0x81
				resp[3] = 0x80
				resp[7] = 1 // ANCOUNT=1
				// Minimal A record answer pointer
				off := len(req)
				resp[off] = 0xc0
				resp[off+1] = 0x0c
				resp[off+3] = 1
				resp[off+5] = 1
				resp[off+9] = 60
				resp[off+11] = 4
				copy(resp[off+12:off+16], answerIP[:])
				_, _ = pc.WriteTo(resp, addr)
			}()
		}
	}()
	return pc.LocalAddr().String()
}

func TestSmartDNSSplitRoutingAndHedgedRaceAndCache(t *testing.T) {
	slowRU := startMockDNSServer(t, 400*time.Millisecond, [4]byte{77, 88, 1, 1})
	fastRU := startMockDNSServer(t, 5*time.Millisecond, [4]byte{77, 88, 8, 8})
	fastAI := startMockDNSServer(t, 5*time.Millisecond, [4]byte{111, 88, 96, 54})
	fastGL := startMockDNSServer(t, 5*time.Millisecond, [4]byte{1, 1, 1, 1})

	router := NewSmartDNSRouter(
		[]string{slowRU, fastRU},
		[]string{fastAI},
		[]string{fastGL},
		1*time.Second,
	)

	// 1. Russian domain races slowRU vs fastRU and picks fastRU in < 150ms!
	ruPkt := buildTestDNSQuery("gosuslugi.ru", 0x1111, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 50000, 0)
	t0 := time.Now()
	ansRU, ok := router.ResolveHedged(context.Background(), "gosuslugi.ru", ruPkt[28:])
	elapsed := time.Since(t0)
	if !ok || len(ansRU) < 16 {
		t.Fatal("expected Russian Split-DNS hedged resolution to succeed")
	}
	if elapsed > 200*time.Millisecond {
		t.Fatalf("hedged race took %v, expected fast server to win", elapsed)
	}
	if ansRU[len(ansRU)-1] != 8 {
		t.Fatalf("expected fastRU answer (.8), got %v", ansRU[len(ansRU)-4:])
	}

	// 2. Second lookup hits RAM TTL cache with patched TX ID (< 1ms)!
	ruPkt2 := buildTestDNSQuery("gosuslugi.ru", 0x2222, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 50001, 0)
	t1 := time.Now()
	ansCached, ok := router.ResolveHedged(context.Background(), "gosuslugi.ru", ruPkt2[28:])
	if !ok || binary.BigEndian.Uint16(ansCached[0:2]) != 0x2222 {
		t.Fatalf("expected cached reply with patched txID 0x2222, got ok=%v txID=%#x", ok, binary.BigEndian.Uint16(ansCached[0:2]))
	}
	if time.Since(t1) > 10*time.Millisecond {
		t.Fatalf("cache hit was too slow: %v", time.Since(t1))
	}

	// 3. Gemini routes to Geo-AI Xbox DNS upstream!
	aiPkt := buildTestDNSQuery("gemini.google.com", 0x3333, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 50002, 0)
	ansAI, ok := router.ResolveHedged(context.Background(), "gemini.google.com", aiPkt[28:])
	if !ok || ansAI[len(ansAI)-1] != 54 {
		t.Fatalf("expected Gemini to resolve via AI upstream (.54), got ok=%v tail=%v", ok, ansAI)
	}

	// 4. Global domain routes to Global upstream!
	glPkt := buildTestDNSQuery("github.com", 0x4444, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 50003, 0)
	ansGL, ok := router.ResolveHedged(context.Background(), "github.com", glPkt[28:])
	if !ok || ansGL[len(ansGL)-1] != 1 {
		t.Fatalf("expected github.com to resolve via Global upstream (.1), got ok=%v tail=%v", ok, ansGL)
	}
}
