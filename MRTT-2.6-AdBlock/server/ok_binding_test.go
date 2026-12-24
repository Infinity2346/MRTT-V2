package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestOKBetaAccountImportLeaseAndCallRecovery(t *testing.T) {
	dir := t.TempDir()
	accDir := filepath.Join(dir, "accounts")
	if err := os.MkdirAll(accDir, 0700); err != nil {
		t.Fatal(err)
	}
	key := make([]byte, 32)
	_, _ = rand.Read(key)
	keyFile := filepath.Join(dir, "key")
	if err := os.WriteFile(keyFile, []byte(base64.StdEncoding.EncodeToString(key)), 0600); err != nil {
		t.Fatal(err)
	}
	store, err := openMAXAccountStore(accDir, keyFile)
	if err != nil {
		t.Fatal(err)
	}

	var tokenCalls atomic.Int32
	var startCalls atomic.Int32
	var paramCalls atomic.Int32
	var failFirstParam atomic.Bool

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/web-api/v2/videochat/getCallToken":
			if !strings.Contains(r.Header.Get("Cookie"), "AUTHCODE=ok-secret-cookie") {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			tokenCalls.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"token": "ok-call-token-123",
			})
		case "/fb.do":
			_ = r.ParseForm()
			switch r.Form.Get("method") {
			case "auth.anonymLogin":
				_ = json.NewEncoder(w).Encode(map[string]any{"session_key": "ok-sess-key"})
			case "vchat.startConversation":
				n := startCalls.Add(1)
				id := "11111111-1111-1111-1111-111111111111"
				if n > 1 {
					id = "22222222-2222-2222-2222-222222222222"
				}
				_ = json.NewEncoder(w).Encode(map[string]any{"conversationId": id})
			case "vchat.getConversationParams":
				paramCalls.Add(1)
				if failFirstParam.CompareAndSwap(true, false) {
					_ = json.NewEncoder(w).Encode(map[string]any{
						"error_code": 951,
						"error_msg":  "conversation.not.found",
					})
					return
				}
				_ = json.NewEncoder(w).Encode(map[string]any{
					"turn_server": map[string]any{
						"username":   "ok-turn-user",
						"credential": "ok-turn-pass",
						"urls":       []string{"turn:185.16.148.52:3478?transport=udp"},
					},
				})
			default:
				w.WriteHeader(http.StatusBadRequest)
			}
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	// 1. Import OK (Beta) account with session cookies + group ID.
	accJSON := `{"transport":"ok","cookies":"AUTHCODE=ok-secret-cookie; JSESSIONID=abc","device_id":"ok-dev-1","group_id":"50582132228315"}`
	if err := store.importAccount("ok-main", strings.NewReader(accJSON)); err != nil {
		t.Fatalf("import OK account: %v", err)
	}
	listed, err := store.listAccounts()
	if err != nil {
		t.Fatal(err)
	}
	if listed["ok-main"] != "ok" {
		t.Fatalf("expected listed provider ok, got %q", listed["ok-main"])
	}

	// 2. Bind OK account to config via issueBindings.
	bindingsPath := filepath.Join(dir, "turn-bindings.json")
	if err := os.WriteFile(bindingsPath, []byte(`{"grants":{}}`), 0600); err != nil {
		t.Fatal(err)
	}
	grants, err := store.issueBindings(bindingsPath, strings.NewReader(`{"accounts":["ok-main"],"peer":"1.2.3.4:56000","days":30,"password":"cfg-ok-pass"}`))
	if err != nil {
		t.Fatalf("issueBindings ok: %v", err)
	}
	if grants["ok"] == "" {
		t.Fatalf("expected ok grant secret, got %v", grants)
	}

	// 3. Fetch TURN lease through OK provider.
	prov := &accountBindingProvider{
		store: store,
		calls: srv.URL + "/fb.do",
		okAPI: srv.URL + "/web-api/v2/videochat/getCallToken",
		http:  srv.Client(),
	}
	grant := bindingGrant{
		Provider:  "ok",
		Account:   "ok-main",
		Accounts:  []string{"ok-main"},
		Peer:      "1.2.3.4:56000",
		ExpiresAt: time.Now().Add(time.Hour).Unix(),
	}
	lease, err := prov.lease(context.Background(), grant)
	if err != nil {
		t.Fatalf("ok lease failed: %v", err)
	}
	if lease.Username != "ok-turn-user" || lease.Password != "ok-turn-pass" || len(lease.URLs) != 1 {
		t.Fatalf("unexpected ok lease: %+v", lease)
	}
	if startCalls.Load() != 1 || tokenCalls.Load() != 1 {
		t.Fatalf("expected 1 start call and 1 token call, got start=%d token=%d", startCalls.Load(), tokenCalls.Load())
	}

	// 4. Simulate expired OK call (error 951) -> automatic fresh call recovery.
	failFirstParam.Store(true)
	lease2, err := prov.lease(context.Background(), grant)
	if err != nil {
		t.Fatalf("ok lease recovery failed: %v", err)
	}
	if lease2.Username != "ok-turn-user" || startCalls.Load() != 2 {
		t.Fatalf("expected automatic call recreation on 951, startCalls=%d lease=%+v", startCalls.Load(), lease2)
	}

	// 5. Slot zero also works through the in-memory call-session path. The first
	// request creates a call; the second reuses it instead of starting another one.
	sessionGrant := grant
	sessionGrant.callSession = "ok-slot-zero-session"
	if _, err := prov.lease(context.Background(), sessionGrant); err != nil {
		t.Fatalf("ok slot zero call-session lease failed: %v", err)
	}
	if startCalls.Load() != 3 {
		t.Fatalf("expected slot zero to create one in-memory call, startCalls=%d", startCalls.Load())
	}
	if _, err := prov.lease(context.Background(), sessionGrant); err != nil {
		t.Fatalf("ok slot zero call-session reuse failed: %v", err)
	}
	if startCalls.Load() != 3 {
		t.Fatalf("slot zero call session was not reused, startCalls=%d", startCalls.Load())
	}
}
