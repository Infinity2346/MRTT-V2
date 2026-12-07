package main

import (
	"fmt"
	"net"
	"strings"
	"testing"
)

func TestRequestConfigReassemblesDatagramsOutOfOrder(t *testing.T) {
	local, peer := net.Pipe()
	defer local.Close()
	defer peer.Close()
	body := "[Interface]\n" + strings.Repeat("x", 1800)
	go func() {
		buf := make([]byte, 4096)
		if _, err := peer.Read(buf); err != nil {
			return
		}
		fmt.Fprintf(peer, "WGCONF2|2|3|%s", body[1600:])
		fmt.Fprintf(peer, "WGCONF2|0|3|%s", body[:800])
		fmt.Fprintf(peer, "WGCONF2|0|3|%s", body[:800])
		fmt.Fprintf(peer, "WGCONF2|1|3|%s", body[800:1600])
	}()
	got, err := RequestConfig(local, "9000", "test-device", "test-password")
	if err != nil || got != body {
		t.Fatalf("configuration reassembly failed: %v", err)
	}
}

func TestNativeRawConfigKeepsPanelRouting(t *testing.T) {
	local, peer := net.Pipe()
	defer local.Close()
	defer peer.Close()
	rule := strings.Repeat("a", 1000)
	config := "RAWCONF:10.70.0.2|1.1.1.1|1300|" + rule
	go func() {
		buf := make([]byte, 4096)
		n, err := peer.Read(buf)
		if err != nil {
			return
		}
		if string(buf[:n]) != "GETCONF_RAW:device|password|app-routing2" {
			_ = peer.Close()
			return
		}
		fmt.Fprintf(peer, "WGCONF2|1|2|%s", config[800:])
		fmt.Fprintf(peer, "WGCONF2|0|2|%s", config[:800])
	}()
	ip, dns, mtu, gotRule, err := requestRawConfig(local, "device", "password", true)
	if err != nil || ip != "10.70.0.2" || dns != "1.1.1.1" || mtu != 1300 || gotRule != rule {
		t.Fatalf("failed to parse native configuration: %v", err)
	}
}
