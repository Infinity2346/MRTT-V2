package main

import (
	"context"
	"testing"
)

func TestDNSChainDefeatsUDPNXDomainSpoofViaDoH(t *testing.T) {
	qPkt := buildTestDNSQuery("youtube.com", 0x5555, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 51234, 0)
	query := qPkt[28:]

	chain := newDNSChain("cloudflare", []dnsUpstream{{kind: "udp", addr: "1.1.1.1:53"}})
	var sawDoH bool
	chain.exchangeFn = func(ctx context.Context, u dnsUpstream, q []byte) ([]byte, error) {
		if u.kind == "udp" {
			// Simulate ТСПУ forged NXDOMAIN on plain UDP 1.1.1.1:53!
			spoof := append([]byte(nil), q...)
			spoof[2] = 0x81
			spoof[3] = 0x83 // RCODE=3 (NXDOMAIN)
			return spoof, nil
		}
		if u.kind == "doh" {
			sawDoH = true
			// Real encrypted DoH answer: NOERROR + 142.250.74.14
			real := make([]byte, len(q)+16)
			copy(real, q)
			real[2] = 0x81
			real[3] = 0x80 // NOERROR
			real[7] = 1    // ANCOUNT=1
			off := len(q)
			real[off] = 0xc0
			real[off+1] = 0x0c
			real[off+3] = 1
			real[off+5] = 1
			real[off+9] = 60
			real[off+11] = 4
			copy(real[off+12:off+16], []byte{142, 250, 74, 14})
			return real, nil
		}
		return nil, context.DeadlineExceeded
	}

	resp, err := chain.resolve(context.Background(), query)
	if err != nil {
		t.Fatalf("resolve failed: %v", err)
	}
	if !sawDoH {
		t.Fatal("expected anti-spoof guard to verify forged UDP NXDOMAIN via encrypted DoH")
	}
	if resp[3]&0x0F != 0 {
		t.Fatalf("expected unspoofed NOERROR (0), got rcode=%d", resp[3]&0x0F)
	}
	if resp[len(resp)-4] != 142 || resp[len(resp)-1] != 14 {
		t.Fatalf("expected real IP 142.250.74.14, got %v", resp[len(resp)-4:])
	}
}
