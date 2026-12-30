package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// Клиент должен прийти к тому сервису, который выбран на сервере (VK / MAX / OK / VK+MAX),
// и получать TURN именно от него, с какого бы сервиса он ни стартовал.
func TestClientFollowsServerProviderMatrix(t *testing.T) {
	grants := map[string]string{}
	for _, p := range []string{"vk", "max", "ok"} {
		var raw [32]byte
		_, _ = rand.Read(raw[:])
		grants[p] = base64.RawURLEncoding.EncodeToString(raw[:])
	}
	serverDefault := ""
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			Provider    string `json:"provider"`
			AltProvider string `json:"alt_provider"`
			AltGrant    string `json:"alt_grant"`
		}
		if json.NewDecoder(r.Body).Decode(&req) != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		primaryOK := r.Header.Get("Authorization") == "Bearer "+grants[req.Provider]
		altOK := req.AltProvider != "" && req.AltGrant == grants[req.AltProvider]
		served := req.Provider
		switch {
		case !primaryOK && !altOK:
			w.WriteHeader(http.StatusForbidden)
			return
		case !primaryOK:
			served = req.AltProvider
		case altOK && serverDefault != "both" && serverDefault == req.AltProvider:
			served = req.AltProvider
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"username":         served + "-user",
			"password":         served + "-pass",
			"urls":             []string{"turn:95.163.34.170:19302"},
			"expires_at":       time.Now().Add(3 * time.Minute).Unix(),
			"vk_call_slots":    10,
			"max_lease_slots":  10,
			"provider":         served,
			"default_provider": serverDefault,
			"bound_providers":  []string{"vk", "max", "ok"},
		})
	}))
	defer srv.Close()

	for _, def := range []string{"vk", "max", "ok", "both"} {
		for _, start := range []string{"vk", "max", "ok"} {
			for _, alt := range []string{"vk", "max", "ok"} {
				if alt == start {
					continue
				}
				single := def != "both"
				reachable := def == start || def == alt
				bothPossible := (start == "vk" && alt == "max") || (start == "max" && alt == "vk")
				if single && !reachable || !single && !bothPossible {
					continue
				}
				serverDefault = def
				var sess [16]byte
				_, _ = rand.Read(sess[:])
				b := &turnBinding{
					provider:    start,
					endpoint:    srv.URL + "/api/turn-binding",
					grant:       grants[start],
					altProvider: alt,
					altGrant:    grants[alt],
					bothMode:    def == "both",
					peer:        "1.2.3.4:56000",
					callSession: base64.RawURLEncoding.EncodeToString(sess[:]),
					client:      srv.Client(),
					requestSlot: make(chan struct{}, 4),
				}
				name := "сервер=" + def + " старт=" + start + " запасной=" + alt
				user, _, _, err := b.requestCallCredentials(context.Background(), false, 0)
				if err != nil {
					t.Errorf("%s: %v", name, err)
					continue
				}
				if def == "both" {
					if !b.isBothMode() {
						t.Errorf("%s: режим VK+MAX не включился", name)
					}
					continue
				}
				if b.isBothMode() || b.currentProvider() != def || user != def+"-user" {
					t.Errorf("%s: клиент на %s (both=%v), TURN от %q, ожидался %s",
						name, b.currentProvider(), b.isBothMode(), user, def)
				}
			}
		}
	}
}
