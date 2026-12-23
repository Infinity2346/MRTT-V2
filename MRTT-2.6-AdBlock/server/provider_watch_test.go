package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"
)

type watchReply struct {
	Provider string   `json:"provider"`
	Bound    []string `json:"bound_providers"`
	State    string   `json:"state"`
	Nonce    string   `json:"nonce"`
}

func setDefaultProvider(t *testing.T, f *multiFixture, provider string) {
	t.Helper()
	raw, _ := json.Marshal(map[string]any{"defaults": map[string]string{wrapKeyID("cfg-all"): provider}})
	if err := os.WriteFile(f.wlPath, raw, 0600); err != nil {
		t.Fatal(err)
	}
}

func useBindingsPath(t *testing.T, path string) {
	t.Helper()
	previous := turnBindingsPath
	turnBindingsPath = path
	t.Cleanup(func() { turnBindingsPath = previous })
}

func TestProfileWatchAnswersAsSoonAsProviderChanges(t *testing.T) {
	f := newMultiFixture(t, "vk-1", "ok-1")
	useBindingsPath(t, f.regPath)
	setDefaultProvider(t, f, "vk")

	mux := http.NewServeMux()
	mux.HandleFunc("/watch", handleAPIProfileWatch)
	for _, http2 := range []bool{false, true} {
		server := httptest.NewUnstartedServer(withGzipCompression(http.MaxBytesHandler(mux, 64<<10)))
		// Ожидание длиннее срока чтения запроса, как на настоящем сервере.
		server.Config.ReadTimeout = 500 * time.Millisecond
		server.EnableHTTP2 = http2
		server.StartTLS()
		t.Cleanup(server.Close)

		nonce, err := issueProfileNonce(time.Now())
		if err != nil {
			t.Fatal(err)
		}
		watch := func(known, password string) (watchReply, int) {
			mac := hmac.New(sha256.New, []byte(password))
			mac.Write([]byte("watch\nsync\n" + nonce))
			resp, err := server.Client().PostForm(server.URL+"/watch", url.Values{
				"key_id": {profileKeyID("cfg-all")}, "nonce": {nonce}, "device_id": {"sync"},
				"proof": {hex.EncodeToString(mac.Sum(nil))}, "known": {known},
			})
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			var reply watchReply
			if resp.StatusCode == http.StatusOK {
				if err := json.NewDecoder(resp.Body).Decode(&reply); err != nil {
					t.Fatal(err)
				}
				nonce = reply.Nonce
			}
			return reply, resp.StatusCode
		}

		reply, code := watch("", "cfg-all")
		if code != http.StatusOK || reply.Provider != "vk" || strings.Join(reply.Bound, ",") != "vk,ok" {
			t.Fatalf("first answer: %d %+v", code, reply)
		}
		change := time.Now().Add(1500 * time.Millisecond)
		time.AfterFunc(time.Until(change), func() { setDefaultProvider(t, f, "ok") })
		reply, code = watch(reply.State, "cfg-all")
		late := time.Since(change)
		if code != http.StatusOK || reply.Provider != "ok" || late < 0 || late > 2*time.Second {
			t.Fatalf("http2=%v: after the switch: %d %+v, %v late", http2, code, reply, late)
		}
		if _, code := watch(reply.State, "wrong"); code != http.StatusUnauthorized {
			t.Fatalf("a foreign password got %d", code)
		}
		setDefaultProvider(t, f, "vk")
	}
}

func TestConnectedPhoneReceivesProviderInTunnel(t *testing.T) {
	f := newMultiFixture(t, "vk-1", "max-1", "ok-1")
	useBindingsPath(t, f.regPath)

	server, phone := net.Pipe()
	defer phone.Close()
	frames := make(chan string, 8)
	go func() {
		buf := make([]byte, 256)
		for {
			n, err := phone.Read(buf)
			if err != nil {
				close(frames)
				return
			}
			frames <- string(buf[:n])
		}
	}()
	expect := func(want string) {
		t.Helper()
		select {
		case got := <-frames:
			if got != want {
				t.Fatalf("got %q, want %q", got, want)
			}
		case <-time.After(3 * time.Second):
			t.Fatalf("no %q in the tunnel", want)
		}
	}
	cancel := providerChanges.subscribe("cfg-all", "phone", server)
	// Сервис на сервере не выбран: телефон узнаёт только привязанные аккаунты.
	expect(providerPushPrefix + "|vk,max,ok")
	setDefaultProvider(t, f, "all")
	expect(providerPushPrefix + "all|vk,max,ok")
	setDefaultProvider(t, f, "ok")
	expect(providerPushPrefix + "ok|vk,max,ok")
	cancel()
	providerChanges.mu.Lock()
	left := len(providerChanges.devices)
	providerChanges.mu.Unlock()
	if left != 0 {
		t.Fatalf("%d phones are still subscribed", left)
	}
}
