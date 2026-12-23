package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// okMock — ok.ru и API звонков в одном сервере; повторяет обмен веб-версии.
type okMock struct {
	*httptest.Server
	needFreshCookie bool // токен выдаётся только с кукой, обновлённой через GET /
	turnByLinkOnly  bool // TURN приходит только при входе по ссылке
	savedCallGone   bool // сохранённый звонок получает отказ (не 951)
	pages, tokens   atomic.Int32
	starts, logins  atomic.Int32
	lastSession     atomic.Value
}

func newOKMock(t *testing.T) *okMock {
	t.Helper()
	m := &okMock{}
	turn := map[string]any{"username": "u", "credential": "p", "urls": []string{"turn:185.16.148.52:3478?transport=udp"}}
	m.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		answer := func(v map[string]any) { _ = json.NewEncoder(w).Encode(v) }
		switch r.URL.Path {
		case "/", "/messages":
			m.pages.Add(1)
			http.SetCookie(w, &http.Cookie{Name: "JSESSIONID", Value: "fresh"})
			http.SetCookie(w, &http.Cookie{Name: "AUTHCODE", Value: "", MaxAge: -1})
		case "/web-api/v2/videochat/getCallToken":
			m.tokens.Add(1)
			body, _ := io.ReadAll(r.Body)
			cookie := r.Header.Get("Cookie")
			if string(body) != `{"id":30}` || !strings.Contains(cookie, "AUTHCODE=secret") ||
				m.needFreshCookie && !strings.Contains(cookie, "JSESSIONID=fresh") {
				answer(map[string]any{"success": false})
				return
			}
			answer(map[string]any{"success": true, "result": map[string]any{"token": "call-token"}})
		case "/fb.do":
			_ = r.ParseForm()
			if r.Form.Get("application_key") != okPortalKey {
				answer(map[string]any{"error_code": 100, "error_msg": "PARAM : Invalid parameter"})
				return
			}
			switch r.Form.Get("method") {
			case "auth.anonymLogin":
				m.logins.Add(1)
				m.lastSession.Store(r.Form.Get("session_data"))
				answer(map[string]any{"session_key": "sk"})
			case "vchat.startConversation":
				m.starts.Add(1)
				answer(map[string]any{"id": r.Form.Get("conversationId"), "join_link": "https://ok.ru/joincall/LinkCode?x=1"})
			case "vchat.getConversationParams":
				if m.savedCallGone && m.starts.Load() == 0 {
					answer(map[string]any{"error_code": 1101, "error_msg": "call is closed"})
				} else if m.turnByLinkOnly {
					answer(map[string]any{"endpoint": "wss://x"})
				} else {
					answer(map[string]any{"turn_server": turn})
				}
			case "vchat.joinConversationByLink":
				if r.Form.Get("joinLink") != "LinkCode" || r.Form.Get("anonymToken") != "call-token" {
					answer(map[string]any{"error_code": 100, "error_msg": "PARAM"})
					return
				}
				answer(map[string]any{"turn_server": turn})
			}
		}
	}))
	t.Cleanup(m.Close)
	return m
}

func (m *okMock) provider() *accountBindingProvider {
	return &accountBindingProvider{
		calls: m.URL + "/fb.do", okAPI: m.URL + "/web-api/v2/videochat/getCallToken", http: m.Client(),
	}
}

func TestOKLeaseFollowsPortalExchange(t *testing.T) {
	grant := bindingGrant{Provider: "ok", Account: "ok-main", Peer: "1.2.3.4:56000", ExpiresAt: time.Now().Add(time.Hour).Unix()}
	account := maxAccount{Transport: "ok", Cookies: "AUTHCODE=secret; JSESSIONID=old", DeviceID: "not-a-uuid", GroupID: "505"}
	saved := "11111111-1111-1111-1111-111111111111"
	for _, tc := range []struct {
		name   string
		setup  func(*okMock)
		call   string
		starts int32
		pages  int32
	}{
		{"first call", func(*okMock) {}, "", 1, 0},
		{"saved call", func(*okMock) {}, saved, 0, 0},
		{"rotated session cookie", func(m *okMock) { m.needFreshCookie = true }, "", 1, 2},
		{"TURN only by join link", func(m *okMock) { m.turnByLinkOnly = true }, "", 1, 0},
		{"saved call refused", func(m *okMock) { m.savedCallGone = true }, saved, 1, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			mock := newOKMock(t)
			tc.setup(mock)
			prov := mock.provider()
			call := vkCallState{ID: tc.call}
			lease, err := prov.okLeaseForCall(context.Background(), grant, account, &call)
			if err != nil || lease.Username != "u" || len(lease.URLs) != 1 {
				t.Fatalf("lease=%+v err=%v", lease, err)
			}
			if !maxConversationID.MatchString(call.ID) || mock.starts.Load() != tc.starts || mock.pages.Load() != tc.pages {
				t.Fatalf("call=%q starts=%d pages=%d", call.ID, mock.starts.Load(), mock.pages.Load())
			}
			var session struct {
				Version       int     `json:"version"`
				DeviceID      string  `json:"device_id"`
				ClientVersion float64 `json:"client_version"`
				ClientType    string  `json:"client_type"`
				AuthToken     string  `json:"auth_token"`
			}
			if err := json.Unmarshal([]byte(mock.lastSession.Load().(string)), &session); err != nil ||
				session.Version != 3 || session.ClientVersion != 1.1 || session.ClientType != "SDK_JS" ||
				session.AuthToken != "call-token" || !maxConversationID.MatchString(session.DeviceID) {
				t.Fatalf("session_data=%+v err=%v", session, err)
			}
			// Второй слот берёт токен из кэша и не трогает ok.ru.
			tokens := mock.tokens.Load()
			if _, err := prov.okLeaseForCall(context.Background(), grant, account, &vkCallState{}); err != nil || mock.tokens.Load() != tokens {
				t.Fatalf("second slot: err=%v tokens %d -> %d", err, tokens, mock.tokens.Load())
			}
			if tc.pages > 0 {
				if got := prov.okCookies(grant.Account, account); got != "AUTHCODE=secret; JSESSIONID=fresh" {
					t.Fatalf("cookies after rotation: %q", got)
				}
				relogin := account
				relogin.Cookies = "AUTHCODE=new"
				if got := prov.okCookies(grant.Account, relogin); got != "AUTHCODE=new" {
					t.Fatalf("a new login must replace rotated cookies, got %q", got)
				}
			}
		})
	}
}

func TestOKLoginReportsRefusal(t *testing.T) {
	mock := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"error_code":100,"error_msg":"PARAM : Invalid parameter session_data"}`))
	}))
	defer mock.Close()
	prov := &accountBindingProvider{http: mock.Client()}
	_, _, err := prov.okCallsLogin(context.Background(), mock.URL+"/fb.do", newCallID(), "secret-token")
	if err == nil || !strings.Contains(err.Error(), "Invalid parameter session_data") || strings.Contains(err.Error(), "secret-token") {
		t.Fatalf("refusal must be complete and carry no token: %v", err)
	}
}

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
				// Как настоящий сервис: чужой ключ приложения — отказ 100 PARAM.
				if r.Form.Get("application_key") != okPortalKey {
					_ = json.NewEncoder(w).Encode(map[string]any{"error_code": 100, "error_msg": "PARAM : Invalid parameter"})
					return
				}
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
}
