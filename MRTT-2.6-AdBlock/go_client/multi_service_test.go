package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func testGrant(t *testing.T) string {
	t.Helper()
	var raw [32]byte
	if _, err := rand.Read(raw[:]); err != nil {
		t.Fatal(err)
	}
	return base64.RawURLEncoding.EncodeToString(raw[:])
}

// VK + MAX + OK: группы делятся между тремя сервисами, сервер получает все три
// привязки, а его ответ с другим сервисом виден в подписи группы.
func TestThreeServiceMode(t *testing.T) {
	grants := map[string]string{"vk": testGrant(t), "max": testGrant(t), "ok": testGrant(t)}
	mode, refuse := "all", ""
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req bindingWorkerRequest
		if json.NewDecoder(r.Body).Decode(&req) != nil || r.Header.Get("Authorization") != "Bearer "+grants[req.Provider] ||
			req.AltGrant != grants[req.AltProvider] || req.Alt2Grant != grants[req.Alt2Provider] ||
			(req.Provider == "max") != (req.CallSession == "") {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		served := req.Provider
		if served == refuse {
			served = req.AltProvider
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"username": served + "-user", "password": "p", "urls": []string{"turn:95.163.34.170:19302"},
			"expires_at": time.Now().Add(3 * time.Minute).Unix(), "vk_call_slots": 10, "max_lease_slots": 10,
			"provider": served, "default_provider": mode, "bound_providers": []string{"vk", "max", "ok"},
		})
	}))
	defer srv.Close()
	newBinding := func() *turnBinding {
		return &turnBinding{
			provider: "ok", grant: grants["ok"], altProvider: "vk", altGrant: grants["vk"],
			alt2Provider: "max", alt2Grant: grants["max"], endpoint: srv.URL + "/api/turn-binding",
			bothMode: true, allMode: true, peer: "1.2.3.4:56000", callSession: "AAAAAAAAAAAAAAAAAAAAAA",
			client: srv.Client(), requestSlot: make(chan struct{}, 4),
		}
	}
	b := newBinding()
	if got := b.modeTitle(); got != "VK + MAX + OK (Beta)" {
		t.Fatalf("название режима: %q", got)
	}
	counts := map[string]int{}
	for slot := 0; slot < 10; slot++ {
		user, _, _, err := b.requestCallCredentials(context.Background(), false, slot)
		if err != nil {
			t.Fatalf("группа %d: %v", slot+1, err)
		}
		want := []string{"vk", "max", "ok"}[slot%3]
		if user != want+"-user" {
			t.Fatalf("группа %d: %q, ожидался %s", slot+1, user, want)
		}
		if service, call := b.groupService(slot); service != want || call != slot/3 {
			t.Fatalf("группа %d подписана %s, звонок %d", slot+1, service, call)
		}
		counts[want]++
	}
	if counts["vk"] != 4 || counts["max"] != 3 || counts["ok"] != 3 {
		t.Fatalf("делёж групп: %v", counts)
	}

	refuse = "vk"
	b = newBinding()
	if user, _, _, err := b.requestCallCredentials(context.Background(), false, 0); err != nil || user == "vk-user" {
		t.Fatalf("замена VK: %q %v", user, err)
	}
	if service, _ := b.groupService(0); service == "vk" {
		t.Fatal("группа подписана VK, хотя TURN выдал другой сервис")
	}

	// Сервер переключил конфиг на один сервис, потом на VK + MAX.
	refuse, mode = "", "max"
	b.applyServerSync("max", "max", []string{"vk", "max", "ok"})
	if b.isBothMode() || b.currentProvider() != "max" {
		t.Fatalf("после выбора MAX: %s", b.modeTitle())
	}
	b.applyServerSync("max", "both", []string{"vk", "max", "ok"})
	if got := b.modeTitle(); got != "VK + MAX" {
		t.Fatalf("после выбора VK + MAX: %q", got)
	}
	if seen := b.servicesLocked(); len(seen) != 3 {
		t.Fatalf("привязки потерялись при переключении: %v", seen)
	}
}

func TestBeaconOrderAlternatesServices(t *testing.T) {
	var entries []yandexBeaconEntry
	for _, service := range []string{"vk", "max", "ok"} {
		for range 6 {
			entries = append(entries, yandexBeaconEntry{Service: service})
		}
	}
	order := beaconOrder(entries)
	if len(order) != 18 {
		t.Fatalf("кредов %d", len(order))
	}
	for i := 0; i < 18; i += 3 {
		seen := map[string]bool{}
		for _, e := range order[i : i+3] {
			seen[e.Service] = true
		}
		if len(seen) != 3 {
			t.Fatalf("тройка %d не из трёх сервисов: %v", i/3, seen)
		}
	}
}

// Неподходящие креды заменяются следующими, пока сервер не ответит, а
// зависший не держит остальных.
func TestBeaconRaceTakesNextEntry(t *testing.T) {
	var entries []yandexBeaconEntry
	for i := range 12 {
		entries = append(entries, yandexBeaconEntry{User: string(rune('a' + i)), Service: "vk"})
	}
	started := time.Now()
	response, err := raceBeaconEntries(context.Background(), entries, func(ctx context.Context, e yandexBeaconEntry) (*http.Response, error) {
		switch {
		case e.User == "a":
			<-ctx.Done()
			return nil, ctx.Err()
		case e.User < "k":
			return nil, errors.New("квота")
		}
		return &http.Response{StatusCode: 200}, nil
	})
	if err != nil || response == nil {
		t.Fatalf("ответ не получен: %v", err)
	}
	if spent := time.Since(started); spent > 3*time.Second {
		t.Fatalf("ждали зависший кред: %v", spent)
	}
	if _, err := raceBeaconEntries(context.Background(), entries[:3], func(context.Context, yandexBeaconEntry) (*http.Response, error) {
		return nil, errors.New("отказ")
	}); err == nil || !strings.Contains(err.Error(), "отказ") {
		t.Fatalf("все отказали, а ошибка %v", err)
	}
}

func TestWorkerServicesText(t *testing.T) {
	s := NewStats()
	s.wanted = 100
	s.noteWorker("vk", 1, 1)
	s.noteWorker("ok", 1, 2)
	if got := s.noteWorker("max", 1, 3); got != "работает 3 из 100 (VK 1, MAX 1, OK (Beta) 1)" {
		t.Fatalf("%q", got)
	}
}

func TestProviderPushFromTunnel(t *testing.T) {
	b := &turnBinding{provider: "vk", grant: "a", altProvider: "max", altGrant: "b", alt2Provider: "ok", alt2Grant: "c"}
	b.applyProviderPush("|vk,max,ok")
	if b.currentProvider() != "vk" {
		t.Fatal("сервер сервис не выбирал: выбор телефона остаётся")
	}
	b.applyProviderPush("ok|vk,max,ok")
	if b.currentProvider() != "ok" || b.grant != "c" {
		t.Fatalf("после выбора OK: %s", b.currentProvider())
	}
	b.applyProviderPush("all|vk,max,ok")
	if !b.isBothMode() || !b.allMode {
		t.Fatalf("после выбора трёх сервисов: %s", b.modeTitle())
	}
	b.applyProviderPush("max|max")
	if b.isBothMode() || b.currentProvider() != "max" {
		t.Fatalf("после выбора MAX: %s", b.modeTitle())
	}
	b.applyProviderPush("|ok")
	if b.currentProvider() != "ok" {
		t.Fatal("сервис телефона отвязали: нужен оставшийся")
	}
	for _, bad := range []string{"", "ok", "ok|", "|", "bad|vk"} {
		b.applyProviderPush(bad)
	}
	if b.currentProvider() != "ok" {
		t.Fatalf("испорченный кадр сменил сервис на %s", b.currentProvider())
	}
}
