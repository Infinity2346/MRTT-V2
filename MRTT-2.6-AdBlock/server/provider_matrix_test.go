package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

// Проверяет настоящий обработчик /api/turn-binding для всех сочетаний:
// сервис по умолчанию (VK / MAX / OK / VK+MAX) x запрошенный клиентом сервис.
// Выданный TURN должен принадлежать именно тому сервису, который выбран на сервере.
func TestProviderSelectionMatrix(t *testing.T) {
	store, regPath := newTestAccountStore(t)
	if err := writeBindingRegistry(regPath, bindingRegistry{Grants: map[string]bindingGrant{}}); err != nil {
		t.Fatal(err)
	}
	importTestAccount(t, store, "vk1", "vk")
	importTestAccount(t, store, "max1", "max")
	okJSON := `{"transport":"ok","cookies":"AUTHCODE=ok-secret-cookie","device_id":"ok-dev","group_id":"50582132228315"}`
	if err := store.importAccount("ok1", strings.NewReader(okJSON)); err != nil {
		t.Fatalf("import ok: %v", err)
	}
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	secrets, err := store.issueBindings(regPath, strings.NewReader(
		`{"accounts":["vk1","max1","ok1","wb1"],"peer":"1.2.3.4:56000","days":30,"password":"cfg-matrix"}`))
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range bindingProviders {
		if secrets[p] == "" {
			t.Fatalf("нет секрета привязки для %s: %v", p, secrets)
		}
	}
	wlPath := filepath.Join(filepath.Dir(regPath), "worker-limits.json")

	previousDB := db
	t.Cleanup(func() { db = previousDB })
	db = &Database{Passwords: map[string]*PasswordEntry{"cfg-matrix": {}}}

	mock := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		text := string(body) + " " + r.URL.RawQuery
		w.Header().Set("Content-Type", "application/json")
		switch {
		case strings.Contains(r.URL.Path, "messages.getCallToken"):
			_, _ = w.Write([]byte(`{"response":{"token":"vk-calltok"}}`))
		case strings.Contains(r.URL.Path, "videochat/getCallToken"):
			if !strings.Contains(r.Header.Get("Cookie"), "AUTHCODE=ok-secret-cookie") {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_, _ = w.Write([]byte(`{"token":"ok-calltok"}`))
		case strings.Contains(text, "auth.anonymLogin"):
			_, _ = w.Write([]byte(`{"session_key":"sk"}`))
		case strings.Contains(text, "startConversation"):
			_, _ = w.Write([]byte(`{"id":"11111111-2222-3333-4444-555555555555"}`))
		default:
			_, _ = w.Write([]byte(`{"turn_server":{"urls":["turn:95.163.34.170:19302"],"username":"u","credential":"p"}}`))
		}
	}))
	defer mock.Close()

	provider := newAccountBindingProvider(store)
	provider.vkAPI = mock.URL + "/method/messages.getCallToken?v=5.285"
	provider.calls = mock.URL + "/fb.do"
	provider.okAPI = mock.URL + "/web-api/v2/videochat/getCallToken"
	provider.putCachedMaxToken("max1", "max-calltok")
	provider.wbAPI = newFakeWB(t).URL
	provider.wbProbe = func(_ context.Context, c wbTURN, _ net.IP) (wbRoute, error) {
		return wbRoute{urls: c.urls}, nil
	}
	handler := turnBindingHandler(regPath, provider)

	lease := func(reqProv, altProv string) (int, bindingLease) {
		payload := map[string]any{"provider": reqProv, "peer": "1.2.3.4:56000", "call_slot": 0}
		if reqProv == "vk" || reqProv == "ok" {
			payload["call_session"] = "AAAAAAAAAAAAAAAAAAAAAA"
		}
		if altProv != "" {
			payload["alt_provider"] = altProv
			payload["alt_grant"] = secrets[altProv]
		}
		b, _ := json.Marshal(payload)
		req := httptest.NewRequest(http.MethodPost, "/api/turn-binding", bytes.NewReader(b))
		req.Header.Set("Authorization", "Bearer "+secrets[reqProv])
		rec := httptest.NewRecorder()
		handler(rec, req)
		var l bindingLease
		_ = json.Unmarshal(rec.Body.Bytes(), &l)
		return rec.Code, l
	}

	providers := bindingProviders
	for _, def := range append([]string{"both"}, providers...) {
		if _, err := manageWorkerLimits(wlPath, strings.NewReader(
			`{"op":"default","password":"cfg-matrix","provider":"`+def+`"}`)); err != nil {
			t.Fatalf("default=%s: %v", def, err)
		}
		if got := readDefaultProvider(wlPath, wrapKeyID("cfg-matrix")); got != def {
			t.Fatalf("сервис по умолчанию: записали %s, прочитали %q", def, got)
		}
		for _, req := range providers {
			for _, alt := range append([]string{""}, providers...) {
				if alt == req {
					continue
				}
				code, l := lease(req, alt)
				name := "default=" + def + " req=" + req + " alt=" + alt
				// Если сервис по умолчанию доступен клиенту (он основной или запасной),
				// сервер обязан выдать именно его.
				single := def != "both"
				reachable := def == req || def == alt
				if single && reachable {
					if code != 200 || l.Provider != def {
						t.Errorf("%s: код=%d выдан=%q, ожидался %s", name, code, l.Provider, def)
					}
				}
				if code == 200 && l.DefaultProvider != def {
					t.Errorf("%s: сервер сообщил сервис по умолчанию %q, ожидался %s", name, l.DefaultProvider, def)
				}
				if code == 200 && l.Username == "" {
					t.Errorf("%s: пустой TURN", name)
				}
				t.Logf("%s -> код=%d выдан=%s", name, code, l.Provider)
			}
		}
	}
}
