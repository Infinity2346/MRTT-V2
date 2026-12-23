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

// Этап отказа сервиса доходит до клиента и по запасному пути без HTTP.
func TestBindingProxyKeepsRefusalStage(t *testing.T) {
	defer setActiveTurnBindingHandler(nil)
	setActiveTurnBindingHandler(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("MRTT-VK-Stage", "token-ip")
		w.WriteHeader(http.StatusBadGateway)
	}))
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()
	go handleBindingProxy(context.Background(), c2, `{"grant":"stage-grant-token","body":{}}`)
	buf := make([]byte, 2048)
	n, err := c1.Read(buf)
	if err != nil {
		t.Fatal(err)
	}
	if got := string(buf[:n]); got != "BINDING_OK:502:\nMRTT-VK-Stage: token-ip" {
		t.Fatalf("unexpected reply: %q", got)
	}
}

// Запрос с тремя сервисами должен помещаться в первый пакет (raw.go читает 1600 байт).
func TestBindingProxyRequestWithThreeGrantsFits(t *testing.T) {
	grant := strings.Repeat("g", 43)
	body, _ := json.Marshal(map[string]any{
		"provider": "vk", "peer": "[2001:db8:1111:2222:3333:4444:5555:6666]:56000",
		"alt_provider": "max", "alt_grant": grant, "alt2_provider": "ok", "alt2_grant": grant,
		"worker_device": strings.Repeat("d", 64), "worker_demand": 100, "worker_active": 100,
		"worker_quota": true, "worker_budget_only": true, "call_slot": 10, "call_session": strings.Repeat("s", 64),
	})
	payload, _ := json.Marshal(bindingProxyRequest{Grant: grant, Body: body})
	if size := len("BINDING:") + len(payload); size > 1200 {
		t.Fatalf("request is %d bytes", size)
	}
}
