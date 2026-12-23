package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"testing"
)

func TestBindingOverConnRestoresRefusalStage(t *testing.T) {
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	go func() {
		buf := make([]byte, 4096)
		_, _ = server.Read(buf)
		_, _ = io.WriteString(server, "BINDING_OK:502:\nMRTT-VK-Stage: token-ip")
	}()
	resp, err := exchangeBindingOverConn(context.Background(), client, "grant", []byte("{}"), "test")
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusBadGateway || resp.Header.Get("MRTT-VK-Stage") != "token-ip" {
		t.Fatalf("status %d, stage %q", resp.StatusCode, resp.Header.Get("MRTT-VK-Stage"))
	}
}
