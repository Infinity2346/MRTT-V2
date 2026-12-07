package main

import (
	"context"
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

func resetTelemostAccount(token, cache string) {
	telemostAcctMu.Lock()
	telemostToken, telemostCachePath, telemostMeeting = token, cache, ""
	telemostMeetingAt = time.Time{}
	telemostAcctMu.Unlock()
}

func TestCreateTelemostMeeting(t *testing.T) {
	var gotAuth string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		if r.Method != "POST" || r.URL.Path != "/v1/telemost-api/conferences" {
			t.Errorf("bad request %s %s", r.Method, r.URL.Path)
		}
		w.WriteHeader(201)
		_ = json.NewEncoder(w).Encode(map[string]string{"id": "12345678901234", "join_url": "https://telemost.yandex.ru/j/12345678901234"})
	}))
	defer srv.Close()
	old := telemostCreateBase
	telemostCreateBase = srv.URL
	defer func() { telemostCreateBase = old }()

	id, err := createTelemostMeeting(context.Background(), "tok")
	if err != nil || id != "12345678901234" || gotAuth != "OAuth tok" {
		t.Fatalf("%q %v %q", id, err, gotAuth)
	}
}

func TestCreateTelemostMeetingErrors(t *testing.T) {
	for code, want := range map[int]string{401: "недействителен", 403: "conferences.create"} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(code) }))
		old := telemostCreateBase
		telemostCreateBase = srv.URL
		_, err := createTelemostMeeting(context.Background(), "tok")
		telemostCreateBase = old
		srv.Close()
		if !isCallLinkError(err) || !strings.Contains(err.Error(), want) {
			t.Errorf("%d: %v", code, err)
		}
	}
}

func TestTelemostAutoReusesCacheAndRecreatesOn404(t *testing.T) {
	var created atomic.Int32
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := created.Add(1)
		w.WriteHeader(201)
		_ = json.NewEncoder(w).Encode(map[string]string{"join_url": "https://telemost.yandex.ru/j/1234567890" + string(rune('0'+n))})
	}))
	defer api.Close()
	old := telemostCreateBase
	telemostCreateBase = api.URL
	defer func() { telemostCreateBase = old; resetTelemostAccount("", "") }()

	cache := filepath.Join(t.TempDir(), "meeting.json")
	resetTelemostAccount("tok", cache)
	a, err := resolveTelemostAuto(context.Background())
	if err != nil || created.Load() != 1 {
		t.Fatal(a, err)
	}
	// Новый «процесс»: память пуста, кэш на диске.
	resetTelemostAccount("tok", cache)
	b, err := resolveTelemostAuto(context.Background())
	if err != nil || b != a || created.Load() != 1 {
		t.Fatalf("cache must be reused: %q %q created=%d %v", a, b, created.Load(), err)
	}
	forgetTelemostMeeting(a)
	if _, err := os.Stat(cache); !os.IsNotExist(err) {
		t.Fatal("cache must be dropped")
	}
	c, err := resolveTelemostAuto(context.Background())
	if err != nil || c == a || created.Load() != 2 {
		t.Fatalf("new meeting expected: %q %v", c, err)
	}
}

func TestTelemostAutoNeedsToken(t *testing.T) {
	resetTelemostAccount("", "")
	_, err := fetchTelemostCredentials(context.Background(), "tm:auto", 0)
	if !isCallLinkError(err) || !strings.Contains(err.Error(), "OAuth") {
		t.Fatal(err)
	}
}

func TestLoadTelemostAccountClearsEnv(t *testing.T) {
	t.Setenv(telemostTokenEnv, " secret ")
	t.Setenv(telemostCacheEnv, "/tmp/x.json")
	loadTelemostAccount()
	defer resetTelemostAccount("", "")
	if telemostToken != "secret" || os.Getenv(telemostTokenEnv) != "" {
		t.Fatal("token must be read and removed from env")
	}
}
