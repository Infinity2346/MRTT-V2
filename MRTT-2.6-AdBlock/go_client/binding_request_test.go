package main

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

func directTestBinding(server *httptest.Server) *turnBinding {
	return &turnBinding{provider: "max", endpoint: server.URL, client: server.Client(),
		tp: &TurnParams{}, peerAddr: &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 9},
		requestSlot: make(chan struct{}, 1)}
}

// Сервер принял соединение, но входит в сервис дольше срока на соединение, а тело
// отдаёт отдельно от заголовков: один запрос, без повторов и запасных путей.
func TestSlowServerAnswerIsNotCutOff(t *testing.T) {
	calls := 0
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		calls++
		time.Sleep(directConnectTimeout + 300*time.Millisecond)
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		time.Sleep(200 * time.Millisecond)
		_ = json.NewEncoder(w).Encode(map[string]any{"username": "u", "password": "p",
			"urls": []string{"turn:relay.example.test:3478"}, "expires_at": time.Now().Add(time.Minute).Unix()})
	}))
	defer server.Close()
	b := directTestBinding(server)
	user, _, _, err := b.credentials(context.Background())
	if err != nil || user != "u" || calls != 1 {
		t.Fatalf("user=%q calls=%d err=%v", user, calls, err)
	}
	if !b.directBlockedUntil.IsZero() {
		t.Fatal("рабочий HTTPS помечен закрытым")
	}
}

func TestPinnedServiceAsksSparesOnlyAfterRefusal(t *testing.T) {
	var mu sync.Mutex
	var bodies []string
	refuse := false
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		alt, _ := body["alt_provider"].(string)
		mu.Lock()
		bodies = append(bodies, body["provider"].(string)+"+"+alt)
		mu.Unlock()
		if refuse && alt == "" {
			w.WriteHeader(http.StatusBadGateway)
		}
	}))
	defer server.Close()
	b := directTestBinding(server)
	b.provider, b.grant, b.altProvider, b.altGrant, b.pinned = "vk", "a", "ok", "b", true
	ask := func() int {
		resp, err := b.request(context.Background(), bindingWorkerRequest{})
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		return resp.StatusCode
	}
	if ask() != http.StatusOK || strings.Join(bodies, " ") != "vk+" {
		t.Fatalf("сервер узнал о запасном сервисе: %v", bodies)
	}
	bodies, refuse = nil, true
	if ask() != http.StatusOK || strings.Join(bodies, " ") != "vk+ vk+ok" {
		t.Fatalf("после отказа: %v", bodies)
	}
	b.applyServerSync("vk", "ok", []string{"vk", "ok"})
	if b.currentProvider() != "vk" || b.lastSyncKey != "ok|vk,ok" {
		t.Fatalf("сервис %s, приложению сообщено %q", b.currentProvider(), b.lastSyncKey)
	}
}

type farewellConn struct {
	net.Conn
	sent []string
	lost int // сколько прощаний теряется
}

type testTimeout struct{}

func (testTimeout) Error() string   { return "timeout" }
func (testTimeout) Timeout() bool   { return true }
func (testTimeout) Temporary() bool { return true }

func (c *farewellConn) SetDeadline(time.Time) error { return nil }

func (c *farewellConn) Write(b []byte) (int, error) {
	c.sent = append(c.sent, string(b))
	return len(b), nil
}

func (c *farewellConn) Read(b []byte) (int, error) {
	if c.lost > 0 {
		c.lost--
		return 0, testTimeout{}
	}
	return copy(b, "RAW_DISCONNECTED"), nil
}

func TestFarewellIsRepeatedAndNamesTheRun(t *testing.T) {
	oldRun := clientRun
	clientRun = 77
	clientStopping.Store(true)
	defer func() { clientRun = oldRun; clientStopping.Store(false) }()
	conn := &farewellConn{lost: 1}
	closeRawWorker(conn, "dev")
	if got := strings.Join(conn.sent, " "); got != "RAWRUN_END:77 DISCONNECT_RAW:dev RAWRUN_END:77 DISCONNECT_RAW:dev" {
		t.Fatal(got)
	}
	clientStopping.Store(false)
	conn = &farewellConn{lost: 9}
	closeRawWorker(conn, "dev")
	if len(conn.sent) != 3 || conn.sent[0] != "DISCONNECT_RAW:dev" {
		t.Fatal(conn.sent)
	}
}
