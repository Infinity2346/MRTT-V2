package main

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
)

// Сервер назвал свои каналы на TURN WB: поток обязан идти на них, а не на
// адрес из профиля, куда TURN не пускает.
func TestWBSessionUsesServerChannels(t *testing.T) {
	turnAddr, _ := startCountedTestTURN(t, "127.0.0.1")
	cert, err := selfsign.GenerateSelfSigned()
	if err != nil {
		t.Fatal(err)
	}
	listener, err := dtls.ListenWithOptions("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)},
		dtls.WithCertificates(cert), dtls.WithExtendedMasterSecret(dtls.RequireExtendedMasterSecret),
		dtls.WithCipherSuites(dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256))
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(5 * time.Second))
				buffer := make([]byte, 512)
				if n, err := conn.Read(buffer); err != nil {
					return
				} else if string(buffer[:n]) == "PING" {
					_, _ = conn.Write([]byte("PONG"))
				} else {
					_, _ = conn.Write([]byte("RAWCONF:10.77.66.2|1.1.1.1|1280"))
				}
				_, _ = conn.Read(buffer)
			}()
		}
	}()

	profile := &net.UDPAddr{IP: net.IPv4(203, 0, 113, 7), Port: 56000}
	creds := &Credentials{User: "u", Pass: "p", TurnURLs: []string{turnAddr}}
	b := &turnBinding{provider: "wb", grant: testGrant(t)}
	if n := b.setRelayPeers("u", "p", []string{listener.Addr().String(), "не адрес", "[::1]:5", "1.2.3.4:0"}); n != 1 {
		t.Fatalf("каналов %d", n)
	}
	activeTurnBinding = b
	defer func() { activeTurnBinding = nil }()

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if _, err := RunPing(ctx, &TurnParams{NativeSRTP: "dtls"}, profile, creds); err != nil {
		t.Fatalf("пинг: %v", err)
	}
	stats := &Stats{}
	dispatcher := NewDispatcherPendingTUN(ctx, stats)
	defer dispatcher.Shutdown()
	ready, done := make(chan string, 1), make(chan error, 1)
	go func() {
		_, err := RunSession(ctx, &TurnParams{RawMode: true, NativeSRTP: "dtls"}, profile, dispatcher, "", true, ready,
			1, 0, creds, "wb-device", "test-password", stats, nil, nil)
		done <- err
	}()
	select {
	case <-ready:
	case err := <-done:
		t.Fatalf("поток не поднялся: %v", err)
	case <-ctx.Done():
		t.Fatal("поток не дождался сервера")
	}
	cancel()
	<-done

	// WB снова пускает напрямую: сервер каналов не прислал, адрес обычный.
	b.setRelayPeers("u", "p", nil)
	if peer, viaRelay := b.relayPeer(creds, profile); viaRelay || peer != profile {
		t.Fatalf("после прямого пути: %v", peer)
	}
}

func TestWBPeersAreSpread(t *testing.T) {
	b := &turnBinding{}
	b.setRelayPeers("u", "p", []string{"10.0.0.1:1", "10.0.0.1:2", "10.0.0.1:3"})
	seen := map[string]int{}
	for range 9 {
		peer, _ := b.relayPeer(&Credentials{User: "u", Pass: "p"}, nil)
		seen[peer.String()]++
	}
	if len(seen) != 3 || seen["10.0.0.1:1"] != 3 {
		t.Fatal(seen)
	}
	if _, viaRelay := b.relayPeer(&Credentials{User: "u", Pass: "другой"}, nil); viaRelay {
		t.Fatal("каналы достались чужим кредам")
	}
	var none *turnBinding
	if _, viaRelay := none.relayPeer(&Credentials{}, nil); viaRelay {
		t.Fatal("без привязки")
	}
}

// Четыре сервиса в конфиге: сервер выбрал WB — клиент переходит на него,
// запасные привязки уходят все, а причина отказа попадает в текст ошибки.
func TestWBFourthService(t *testing.T) {
	grants := map[string]string{"vk": testGrant(t), "max": testGrant(t), "ok": testGrant(t), "wb": testGrant(t)}
	mode, stage, peers := "wb", "", []string{"176.101.92.167:50001"}
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req bindingWorkerRequest
		if json.NewDecoder(r.Body).Decode(&req) != nil || r.Header.Get("Authorization") != "Bearer "+grants[req.Provider] ||
			req.AltGrant != grants[req.AltProvider] || req.Alt2Grant != grants[req.Alt2Provider] ||
			req.Alt3Provider == "" || req.Alt3Grant != grants[req.Alt3Provider] {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		if stage != "" {
			w.Header().Set("MRTT-WB-Stage", stage)
			w.Header().Set("MRTT-WB-Detail", url.PathEscape("причина"))
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"username": "wb-user", "password": "p", "urls": []string{"turn:176.101.92.167:3478?transport=udp"},
			"expires_at": time.Now().Add(9 * time.Minute).Unix(), "vk_call_slots": 1, "relay_peers": peers,
			"provider": "wb", "default_provider": mode, "bound_providers": []string{"vk", "max", "ok", "wb"},
		})
	}))
	defer srv.Close()
	newBinding := func(primary string) *turnBinding {
		b := &turnBinding{provider: "vk", grant: grants["vk"], altProvider: "max", altGrant: grants["max"],
			alt2Provider: "ok", alt2Grant: grants["ok"], alt3Provider: "wb", alt3Grant: grants["wb"],
			endpoint: srv.URL + "/api/turn-binding", peer: "1.2.3.4:56000", client: srv.Client(), requestSlot: make(chan struct{}, 4)}
		if primary == "wb" {
			b.provider, b.grant, b.alt3Provider, b.alt3Grant = "wb", grants["wb"], "vk", grants["vk"]
		}
		return b
	}
	b := newBinding("vk")
	user, pass, _, err := b.requestCallCredentials(context.Background(), false, 0)
	if err != nil || user != "wb-user" || b.currentProvider() != "wb" || b.alt3Provider != "vk" {
		t.Fatalf("%q %v, сервис %s", user, err, b.currentProvider())
	}
	if peer, viaRelay := b.relayPeer(&Credentials{User: user, Pass: pass}, nil); !viaRelay || peer.String() != peers[0] {
		t.Fatalf("канал %v", peer)
	}
	if b.callSlots.Load() != 1 {
		t.Fatalf("слотов %d", b.callSlots.Load())
	}
	// Этап «token» больше не советует входить заново: вход живой, дело в том,
	// что WB перестал выдавать адреса. Человеку остаётся выбрать другой сервис.
	for step, want := range map[string]string{"callee": "второй аккаунт", "token": "Выберите VK", "relay-closed": "не пускает", "": "502"} {
		stage = step
		if step == "" {
			stage = "new-stage"
		}
		_, _, _, err := newBinding("wb").requestCallCredentials(context.Background(), false, 0)
		if err == nil || !strings.Contains(err.Error(), "WB Chat") || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: %v", stage, err)
		}
	}
	// VK + MAX + OK не меняется от того, что в конфиге есть и WB.
	b = newBinding("vk")
	b.bothMode, b.allMode = true, true
	if got := b.modeTitle(); got != "VK + MAX + OK (Beta)" {
		t.Fatal(got)
	}
}

func TestWBDiagnosisThroughServerChannel(t *testing.T) {
	pass, diag := testKeys(t, "good")
	server := startFakeDiagServer(t, "127.0.0.1", map[string][]byte{"pass": pass, "diag": diag}, diagStatusOK)
	turnAddr := startTestTURN(t)
	cfg := newDiagBench(t, []string{turnAddr}, 9, "good", diag, map[string]int{"raw": 9})
	b := &turnBinding{provider: "wb"}
	b.setRelayPeers("u", "p", []string{server.pc.LocalAddr().String()})
	activeTurnBinding = b
	defer func() { activeTurnBinding = nil }()
	if v := diagnoseQuiet(t, cfg); v.Code != "path_ok" || v.Facts["server_channel"] == "" {
		t.Fatalf("%+v", v)
	}
}
