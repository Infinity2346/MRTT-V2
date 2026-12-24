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
	"sync/atomic"
	"testing"
	"time"
)

type multiFixture struct {
	handler  http.HandlerFunc
	provider *accountBindingProvider
	regPath  string
	wlPath   string
	secrets  map[string]string
	broken   atomic.Pointer[string] // сервис, который сейчас не выдаёт TURN
}

// newMultiFixture поднимает настоящий обработчик привязки с имитацией API трёх сервисов.
func newMultiFixture(t *testing.T, accounts ...string) *multiFixture {
	t.Helper()
	store, regPath := newTestAccountStore(t)
	if err := writeBindingRegistry(regPath, bindingRegistry{Grants: map[string]bindingGrant{}}); err != nil {
		t.Fatal(err)
	}
	for _, id := range accounts {
		switch {
		case strings.HasPrefix(id, "ok"):
			if err := store.importAccount(id, strings.NewReader(`{"transport":"ok","cookies":"AUTHCODE=ok-secret-cookie","device_id":"ok-dev","group_id":"50582132228315"}`)); err != nil {
				t.Fatal(err)
			}
		case strings.HasPrefix(id, "vk"):
			importTestAccount(t, store, id, "vk")
		default:
			importTestAccount(t, store, id, "max")
		}
	}
	list, _ := json.Marshal(accounts)
	secrets, err := store.issueBindings(regPath, strings.NewReader(
		`{"accounts":`+string(list)+`,"peer":"1.2.3.4:56000","days":30,"password":"cfg-all"}`))
	if err != nil {
		t.Fatal(err)
	}
	f := &multiFixture{secrets: secrets, regPath: regPath, wlPath: filepath.Join(filepath.Dir(regPath), "worker-limits.json")}
	none := ""
	f.broken.Store(&none)
	previousDB := db
	t.Cleanup(func() { db = previousDB })
	db = &Database{Passwords: map[string]*PasswordEntry{"cfg-all": {}}}

	var users atomic.Int64
	mock := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		text := string(body) + " " + r.URL.RawQuery
		broken := *f.broken.Load()
		reply := func(s string) { _, _ = w.Write([]byte(s)) }
		switch {
		case strings.Contains(r.URL.Path, "messages.getCallToken"):
			if broken == "vk" {
				reply(`{"error":{"error_code":5,"error_msg":"User authorization failed"}}`)
				return
			}
			reply(`{"response":{"token":"vk-calltok"}}`)
		case strings.Contains(r.URL.Path, "videochat/getCallToken"):
			reply(`{"token":"ok-calltok"}`)
		case strings.Contains(text, "auth.anonymLogin"):
			reply(`{"session_key":"sk"}`)
		case strings.Contains(text, "startConversation"):
			reply(`{"id":"11111111-2222-3333-4444-555555555555"}`)
		default:
			user, _ := json.Marshal("u" + string(rune('a'+users.Add(1)%26)) + "-" + newCallID())
			reply(`{"turn_server":{"urls":["turn:95.163.34.170:19302"],"username":` + string(user) + `,"credential":"p"}}`)
		}
	}))
	t.Cleanup(mock.Close)
	provider := newAccountBindingProvider(store)
	provider.vkAPI = mock.URL + "/method/messages.getCallToken?v=5.285"
	provider.calls = mock.URL + "/fb.do"
	provider.okAPI = mock.URL + "/web-api/v2/videochat/getCallToken"
	provider.putCachedMaxToken("max1", "max-calltok")
	f.provider = provider
	f.handler = turnBindingHandler(regPath, provider)
	return f
}

func (f *multiFixture) lease(want string, alternates ...string) (int, bindingLease) {
	payload := map[string]any{"provider": want, "peer": "1.2.3.4:56000", "call_slot": 1, "call_session": "AAAAAAAAAAAAAAAAAAAAAA"}
	for i, alt := range alternates {
		prefix := "alt"
		if i == 1 {
			prefix = "alt2"
		}
		payload[prefix+"_provider"], payload[prefix+"_grant"] = alt, f.secrets[alt]
	}
	b, _ := json.Marshal(payload)
	req := httptest.NewRequest(http.MethodPost, "/api/turn-binding", bytes.NewReader(b))
	req.Header.Set("Authorization", "Bearer "+f.secrets[want])
	rec := httptest.NewRecorder()
	f.handler(rec, req)
	var l bindingLease
	_ = json.Unmarshal(rec.Body.Bytes(), &l)
	return rec.Code, l
}

func (f *multiFixture) setMode(t *testing.T, mode string) {
	t.Helper()
	if _, err := manageWorkerLimits(f.wlPath, strings.NewReader(`{"op":"default","password":"cfg-all","provider":"`+mode+`"}`)); err != nil {
		t.Fatal(err)
	}
}

// В режиме VK + MAX + OK каждый слот получает свой сервис, а сбой одного
// заменяется любым из двух остальных.
func TestAllProvidersMode(t *testing.T) {
	f := newMultiFixture(t, "vk1", "max1", "ok1")
	f.setMode(t, providerAll)
	order := map[string][]string{"vk": {"max", "ok"}, "max": {"vk", "ok"}, "ok": {"vk", "max"}}
	for want, alts := range order {
		code, l := f.lease(want, alts...)
		if code != 200 || l.Provider != want || l.DefaultProvider != providerAll {
			t.Fatalf("%s: код=%d выдан=%q режим=%q", want, code, l.Provider, l.DefaultProvider)
		}
	}
	broken := "vk"
	f.broken.Store(&broken)
	f.provider.leaseMu.Lock()
	f.provider.leaseCache = nil
	f.provider.leaseMu.Unlock()
	if code, l := f.lease("vk", "ok", "max"); code != 200 || l.Provider != "ok" {
		t.Fatalf("при сбое VK ожидался OK: код=%d выдан=%q", code, l.Provider)
	}
	// VK + MAX при трёх привязках на OK сам не переходит.
	f.setMode(t, providerBoth)
	if code, l := f.lease("vk", "ok", "max"); code != 200 || l.Provider != "max" {
		t.Fatalf("при сбое VK в режиме VK + MAX ожидался MAX: код=%d выдан=%q", code, l.Provider)
	}
}

func TestAllModeShrinksToBoundServices(t *testing.T) {
	for _, tc := range []struct {
		def   string
		bound []string
		want  string
	}{
		{providerAll, []string{"vk", "max", "ok"}, providerAll},
		{providerAll, []string{"max", "ok"}, providerBoth},
		{providerAll, []string{"ok"}, "ok"},
		{providerBoth, []string{"vk", "max", "ok"}, providerBoth},
	} {
		if got := multiProviderFor(tc.def, tc.bound); got != tc.want {
			t.Errorf("%s при %v: %q, ожидался %q", tc.def, tc.bound, got, tc.want)
		}
	}
}

// Маяк: по шесть кредов каждого привязанного сервиса и ни одного чужого.
func TestBeaconPoolFollowsBoundServices(t *testing.T) {
	for _, tc := range []struct {
		accounts []string
		want     map[string]int
	}{
		{[]string{"vk1"}, map[string]int{"vk": 6}},
		{[]string{"max1"}, map[string]int{"max": 6}},
		{[]string{"ok1"}, map[string]int{"ok": 6}},
		{[]string{"vk1", "max1", "ok1"}, map[string]int{"vk": 6, "max": 6, "ok": 6}},
	} {
		f := newMultiFixture(t, tc.accounts...)
		m := &yandexBeaconManager{bindingsPath: f.regPath, accountProvider: f.provider}
		pool, err := m.fetchBootstrapPool(context.Background())
		if err != nil {
			t.Fatalf("%v: %v", tc.accounts, err)
		}
		got := countBeaconServices(pool)
		if len(got) != len(tc.want) {
			t.Fatalf("%v: в файле %v, ожидалось %v", tc.accounts, got, tc.want)
		}
		for service, n := range tc.want {
			if got[service] != n {
				t.Errorf("%v: %s — %d, ожидалось %d", tc.accounts, service, got[service], n)
			}
		}
	}
}

// Сбой одного сервиса не лишает Маяк остальных.
func TestBeaconPoolSurvivesBrokenService(t *testing.T) {
	f := newMultiFixture(t, "vk1", "max1", "ok1")
	broken := "vk"
	f.broken.Store(&broken)
	m := &yandexBeaconManager{bindingsPath: f.regPath, accountProvider: f.provider}
	pool, err := m.fetchBootstrapPool(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	got := countBeaconServices(pool)
	if got["vk"] != 0 || got["max"] != 6 || got["ok"] != 6 {
		t.Fatalf("в файле %v", got)
	}
}

func TestWorkerSessionLogText(t *testing.T) {
	noteTurnHosts("max", []string{"turn:10.9.8.7:3478?transport=udp"})
	worker := &downlinkWorker{}
	worker.noteRx(time.Now())
	s := startWorkerSession("raw:0123456789abcdef", "10.77.0.2", workerTestConn{addr: &net.UDPAddr{IP: net.IPv4(10, 9, 8, 7), Port: 5000}}, worker)
	if s.provider != "max" {
		t.Fatalf("сервис по relay: %q", s.provider)
	}
	s.applyInfo("WORKERINFO:12|ok|3")
	if got := s.titleLocked(); got != "воркер #12 | OK (Beta), звонок 3" {
		t.Fatalf("подпись: %q", got)
	}
	if got := deviceWorkersText("01234567"); got != "воркеров 1 (OK (Beta) 1)" {
		t.Fatalf("счёт: %q", got)
	}
	s.applyInfo("WORKERINFO:evil|<x>|9")
	s.finish()
	if got := deviceWorkersText("01234567"); got != "воркеров 0" {
		t.Fatalf("после закрытия: %q", got)
	}
}
