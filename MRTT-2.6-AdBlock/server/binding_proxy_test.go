package main

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"strings"
	"testing"
)

func TestBindingProxyRoundTrip(t *testing.T) {
	defer setActiveTurnBindingHandler(nil)
	setActiveTurnBindingHandler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer test-grant-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		writeAdminJSON(w, http.StatusOK, map[string]any{
			"username":     "turn-user",
			"password":     "turn-pass",
			"urls":         []string{"turn:1.2.3.4:19302"},
			"workers":      100,
			"fair_workers": 100,
			"provider":     "max",
		})
	}))

	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	payload, _ := json.Marshal(bindingProxyRequest{
		Grant: "test-grant-token",
		Body:  json.RawMessage(`{"worker_demand":100}`),
	})
	go handleBindingProxy(context.Background(), c2, string(payload))

	buf := make([]byte, 2048)
	n, err := c1.Read(buf)
	if err != nil {
		t.Fatalf("read proxy response: %v", err)
	}
	got := string(buf[:n])
	if !strings.HasPrefix(got, "BINDING_OK:200:") {
		t.Fatalf("unexpected proxy response: %q", got)
	}
	var parsed map[string]any
	if err := json.Unmarshal([]byte(strings.TrimPrefix(got, "BINDING_OK:200:")), &parsed); err != nil {
		t.Fatalf("unmarshal response JSON: %v", err)
	}
	if parsed["username"] != "turn-user" || parsed["provider"] != "max" {
		t.Fatalf("unexpected response fields: %#v", parsed)
	}
}
