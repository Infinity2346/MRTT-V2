package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestSimulationGoClientDualModeAndSync(t *testing.T) {
	var rawVK, rawMAX [32]byte
	_, _ = rand.Read(rawVK[:])
	_, _ = rand.Read(rawMAX[:])
	vkGrant := base64.RawURLEncoding.EncodeToString(rawVK[:])
	maxGrant := base64.RawURLEncoding.EncodeToString(rawMAX[:])

	var mu sync.Mutex
	serverDefault := "both"
	seenByProvider := map[string][]int{}

	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Provider    string `json:"provider"`
			Peer        string `json:"peer"`
			AltProvider string `json:"alt_provider"`
			AltGrant    string `json:"alt_grant"`
			CallSlot    int    `json:"call_slot"`
			CallSession string `json:"call_session"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		auth := r.Header.Get("Authorization")
		if req.Provider == "vk" && auth != "Bearer "+vkGrant {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if req.Provider == "max" && auth != "Bearer "+maxGrant {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if req.Provider == "vk" && req.CallSession == "" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if req.Provider == "max" && req.CallSession != "" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}

		mu.Lock()
		def := serverDefault
		seenByProvider[req.Provider] = append(seenByProvider[req.Provider], req.CallSlot)
		mu.Unlock()

		resp := map[string]any{
			"username":         req.Provider + "-user",
			"password":         req.Provider + "-pass",
			"urls":             []string{"turn:95.163.34.170:19302"},
			"expires_at":       time.Now().Add(3 * time.Minute).Unix(),
			"vk_call_slots":    10,
			"max_lease_slots":  10,
			"provider":         req.Provider,
			"default_provider": def,
			"bound_providers":  []string{"vk", "max"},
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(resp)
	}))
	defer srv.Close()

	var sess [16]byte
	_, _ = rand.Read(sess[:])
	b := &turnBinding{
		provider:    "vk",
		endpoint:    srv.URL + "/api/turn-binding",
		grant:       vkGrant,
		altProvider: "max",
		altGrant:    maxGrant,
		bothMode:    true,
		peer:        "1.2.3.4:56000",
		callSession: base64.RawURLEncoding.EncodeToString(sess[:]),
		client:      srv.Client(),
		requestSlot: make(chan struct{}, 4),
	}

	// Request slots 0..7 in bothMode: even slots -> VK, odd slots -> MAX.
	for slot := 0; slot < 8; slot++ {
		user, _, _, err := b.requestCallCredentials(context.Background(), false, slot)
		if err != nil {
			t.Fatalf("slot %d failed: %v", slot, err)
		}
		want := "vk-user"
		if slot%2 == 1 {
			want = "max-user"
		}
		if user != want {
			t.Fatalf("slot %d: got user %q, want %q", slot, user, want)
		}
	}

	mu.Lock()
	vkCount := len(seenByProvider["vk"])
	maxCount := len(seenByProvider["max"])
	mu.Unlock()
	if vkCount != 4 || maxCount != 4 {
		t.Fatalf("expected 4 VK and 4 MAX requests, got vk=%d max=%d", vkCount, maxCount)
	}

	// Server switches default_provider to "max" -> client disables bothMode and switches to MAX!
	mu.Lock()
	serverDefault = "max"
	mu.Unlock()
	if _, _, _, err := b.requestCallCredentials(context.Background(), true, 0); err != nil {
		t.Fatalf("sync switch to max failed: %v", err)
	}
	if b.isBothMode() || b.currentProvider() != "max" {
		t.Fatalf("expected single max mode after sync, got both=%v provider=%s", b.isBothMode(), b.currentProvider())
	}

	// Server switches back to "both" -> client re-enables bothMode!
	// Clear slot 0's 15s fresh cooldown to simulate the next lease cycle.
	b.leases[0].mu.Lock()
	b.leases[0].refreshUntil = time.Time{}
	b.leases[0].reuseUntil = time.Time{}
	b.leases[0].mu.Unlock()
	mu.Lock()
	serverDefault = "both"
	mu.Unlock()
	if _, _, _, err := b.requestCallCredentials(context.Background(), true, 0); err != nil {
		t.Fatalf("sync switch back to both failed: %v", err)
	}
	if !b.isBothMode() {
		t.Fatal("expected bothMode=true after server sync to 'both'")
	}
}

func TestSimulationRawConfPacketLossRecovery(t *testing.T) {
	clientConn, serverConn := net.Pipe()
	defer clientConn.Close()
	defer serverConn.Close()

	var attempts atomic.Int32
	go func() {
		buf := make([]byte, 2048)
		for {
			n, err := serverConn.Read(buf)
			if err != nil {
				return
			}
			_ = n
			try := attempts.Add(1)
			// Drop the first 2 replies to simulate heavy UDP loss on TURN, reply on attempt #3.
			if try >= 3 {
				_, _ = serverConn.Write([]byte("RAWCONF:10.77.0.9|8.8.8.8,8.8.4.4|1300"))
				return
			}
		}
	}()

	ip, dns, mtu, err := RequestRawConfig(clientConn, "dev-sim", "pass-sim")
	if err != nil {
		t.Fatalf("RequestRawConfig failed under packet loss: %v", err)
	}
	if ip != "10.77.0.9" || dns != "8.8.8.8,8.8.4.4" || mtu != 1300 {
		t.Fatalf("unexpected RAWCONF: ip=%q dns=%q mtu=%d", ip, dns, mtu)
	}
	if attempts.Load() != 3 {
		t.Fatalf("expected 3 attempts before success, got %d", attempts.Load())
	}
}
