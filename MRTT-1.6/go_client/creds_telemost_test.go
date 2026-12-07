package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/websocket"
)

type fakeTelemost struct {
	srv       *httptest.Server
	httpHits  atomic.Int32
	gotLeave  chan struct{}
	gotPing   chan struct{}
	gotHello  chan map[string]any
	status    int
	iceInHTTP bool
}

func newFakeTelemost(t *testing.T) *fakeTelemost {
	f := &fakeTelemost{gotLeave: make(chan struct{}, 4), gotPing: make(chan struct{}, 8), gotHello: make(chan map[string]any, 4), status: 200}
	mux := http.NewServeMux()
	mux.Handle("/ws", websocket.Handler(func(ws *websocket.Conn) {
		for {
			var data []byte
			if websocket.Message.Receive(ws, &data) != nil {
				return
			}
			var m map[string]any
			_ = json.Unmarshal(data, &m)
			uid, _ := m["uid"].(string)
			switch {
			case m["hello"] != nil:
				f.gotHello <- m["hello"].(map[string]any)
				_ = websocket.JSON.Send(ws, map[string]any{"uid": "srv-1", "serverHello": map[string]any{
					"rtcConfiguration":      map[string]any{"iceServers": []any{map[string]any{"urls": []string{"stun:9.9.9.9:3478", "turn:9.9.9.9:3478?transport=udp"}, "username": "wsuser", "credential": "wspass"}}},
					"pingPongConfiguration": map[string]any{"pingInterval": 30, "ackTimeout": 2000},
				}})
			case m["ping"] != nil:
				f.gotPing <- struct{}{}
				_ = websocket.JSON.Send(ws, map[string]any{"uid": uid, "ack": map[string]any{"status": map[string]any{"code": "OK"}}})
			case m["leave"] != nil:
				f.gotLeave <- struct{}{}
				_ = websocket.JSON.Send(ws, map[string]any{"uid": uid, "ack": map[string]any{}})
			}
		}
	}))
	mux.HandleFunc("/telemost_front/", func(w http.ResponseWriter, r *http.Request) {
		f.httpHits.Add(1)
		if !strings.HasSuffix(r.URL.Path, "/connection") || r.Header.Get("Origin") != telemostOrigin {
			t.Errorf("bad request %s origin=%q", r.URL.Path, r.Header.Get("Origin"))
		}
		if !strings.Contains(r.URL.EscapedPath(), "https%3A%2F%2Ftelemost.yandex.ru%2Fj%2F12345678") {
			t.Errorf("meeting url not encoded: %s", r.URL.EscapedPath())
		}
		if f.status != 200 {
			w.WriteHeader(f.status)
			_, _ = w.Write([]byte(`{"error":"nope"}`))
			return
		}
		cfg := map[string]any{"media_server_url": "ws://" + r.Host + "/ws"}
		if f.iceInHTTP {
			cfg["ice_servers"] = []any{map[string]any{"urls": []string{"turn:4.4.4.4:3478"}, "username": "httpuser", "credential": "httppass"}}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"room_id": "room", "peer_id": "peer", "credentials": "cr", "media_platform": "goloom",
			"client_configuration": cfg,
		})
	})
	f.srv = httptest.NewServer(mux)
	return f
}

func setupTelemostTest(t *testing.T, f *fakeTelemost) {
	oldBase, oldThr, oldDelay := telemostAPIBase, telemostThrottle, telemostRetryDelay
	telemostAPIBase, telemostThrottle, telemostRetryDelay = f.srv.URL, newCallThrottle(0), time.Millisecond
	t.Cleanup(func() {
		telemostAPIBase, telemostThrottle, telemostRetryDelay = oldBase, oldThr, oldDelay
		closeAllTelemostSessions()
		f.srv.Close()
	})
}

func TestTelemostCredsViaSessionAndLeave(t *testing.T) {
	f := newFakeTelemost(t)
	setupTelemostTest(t, f)

	creds, err := fetchTelemostCredentials(context.Background(), "tm:12345678", 100)
	if err != nil {
		t.Fatal(err)
	}
	if creds.Username != "wsuser" || creds.Password != "wspass" || len(creds.ServerAddrs) != 1 || creds.ServerAddrs[0] != "9.9.9.9:3478" {
		t.Fatalf("%+v", creds)
	}
	hello := <-f.gotHello
	if hello["serviceName"] != "telemost" || hello["roomId"] != "room" || hello["participantId"] != "peer" || hello["credentials"] != "cr" {
		t.Fatalf("hello: %v", hello)
	}
	select { // keepalive работает
	case <-f.gotPing:
	case <-time.After(3 * time.Second):
		t.Fatal("no ping")
	}
	closeTelemostSession(100)
	select {
	case <-f.gotLeave:
	case <-time.After(3 * time.Second):
		t.Fatal("participant did not leave")
	}
}

func TestTelemostFallsBackToHTTPIce(t *testing.T) {
	f := newFakeTelemost(t)
	f.iceInHTTP = true
	setupTelemostTest(t, f)
	old := telemostWSHandshakeTO
	defer func() { telemostWSHandshakeTO = old }()
	// Ломаем сокет: адрес без сервера.
	telemostAPIBase = f.srv.URL
	srv2 := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"room_id": "r", "peer_id": "p", "credentials": "c",
			"client_configuration": map[string]any{"media_server_url": "ws://127.0.0.1:1/ws",
				"ice_servers": []any{map[string]any{"urls": []string{"turn:4.4.4.4:3478"}, "username": "httpuser", "credential": "httppass"}}}})
	}))
	defer srv2.Close()
	telemostAPIBase = srv2.URL
	creds, err := fetchTelemostCredentials(context.Background(), "tm:12345678", 200)
	if err != nil || creds.Username != "httpuser" || creds.ServerAddrs[0] != "4.4.4.4:3478" {
		t.Fatalf("%+v %v", creds, err)
	}
}

func TestTelemostPermanentAndRateLimit(t *testing.T) {
	f := newFakeTelemost(t)
	setupTelemostTest(t, f)
	f.status = 404
	_, err := fetchTelemostCredentials(context.Background(), "tm:12345678", 300)
	if !isCallLinkError(err) || f.httpHits.Load() != 1 {
		t.Fatalf("404 must not be retried: %v hits=%d", err, f.httpHits.Load())
	}
	f.status = 429
	_, err = fetchTelemostCredentials(context.Background(), "tm:12345678", 301)
	if err == nil || !strings.Contains(err.Error(), "rate limit") {
		t.Fatal(err)
	}
	if telemostLockLeft() <= 0 {
		t.Fatal("rate limit must lock further requests")
	}
	telemostLockMu.Lock()
	telemostLockedUntil = time.Time{}
	telemostLockMu.Unlock()
}

func TestTelemostRetriesServerErrors(t *testing.T) {
	f := newFakeTelemost(t)
	setupTelemostTest(t, f)
	f.status = 502
	_, err := fetchTelemostCredentials(context.Background(), "tm:12345678", 400)
	if err == nil || f.httpHits.Load() != telemostAttempts {
		t.Fatalf("want %d attempts, hits=%d err=%v", telemostAttempts, f.httpHits.Load(), err)
	}
}

func TestValidateTelemostWSURL(t *testing.T) {
	for _, ok := range []string{"wss://strm.yandex.net/join", "ws://127.0.0.1:8080/ws"} {
		if _, err := validateTelemostWSURL(ok); err != nil {
			t.Errorf("%s: %v", ok, err)
		}
	}
	for _, bad := range []string{"ws://example.com/ws", "http://x/", "", "wss://"} {
		if _, err := validateTelemostWSURL(bad); err == nil {
			t.Errorf("%q must be rejected", bad)
		}
	}
}
