package main

import (
	"context"
	"net"
	"testing"
	"time"
)

func TestNormalizeCallLink(t *testing.T) {
	cases := map[string]string{
		"https://telemost.yandex.ru/j/12345678901234":  "tm:12345678901234",
		"telemost.yandex.ru/j/12345678901234?x=1":      "tm:12345678901234",
		"https://telemost.360.yandex.ru/j/abcDEF_12-3": "tm:abcDEF_12-3",
		"<https://telemost.yandex.com/j/777777>":       "tm:777777",
		"tm:55555555":                                  "tm:55555555",
		"https://ok.ru/call/AbCd1234":                  "ok:AbCd1234",
		"https://ok.ru/call/join/AbCd1234?utm=1":       "ok:AbCd1234",
		"https://www.ok.ru/calls/XyZ_9999":             "ok:XyZ_9999",
		"ok.ru/call/QWERTY12":                          "ok:QWERTY12",
		"ok:QWERTY12":                                  "ok:QWERTY12",
	}
	for in, want := range cases {
		got, ok := normalizeCallLink(in)
		if !ok || got != want {
			t.Errorf("%q: got %q,%v want %q", in, got, ok, want)
		}
	}
	for _, bad := range []string{
		"", "https://vk.com/call/join/abcdef", "abcdef",
		"https://evil.example/j/12345678", "https://telemost.evil.ru/j/12345678",
		"https://telemost.yandex.ru/j/../../x", "https://telemost.yandex.ru/j/a b c",
		"tm:", "tm:a/b", "https://ok.ru/profile/123456", "ok:../x",
	} {
		if got, ok := normalizeCallLink(bad); ok {
			t.Errorf("%q must be rejected, got %q", bad, got)
		}
	}
}

func TestParseHashesKeepsVKAndAddsProviders(t *testing.T) {
	got := ParseHashes("https://vk.com/call/join/AAAA1111, https://telemost.yandex.ru/j/12345678 ok:ZZZZ9999 AAAA1111")
	want := []string{"AAAA1111", "tm:12345678", "ok:ZZZZ9999"}
	if len(got) != len(want) {
		t.Fatalf("got %v want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("got %v want %v", got, want)
		}
	}
	if callProviderOf("AAAA1111") != providerVK || callProviderOf("tm:1") != providerTelemost || callProviderOf("ok:1") != providerOK {
		t.Fatal("provider detection")
	}
}

func TestProviderMaxWorkers(t *testing.T) {
	if l, p := providerMaxWorkers([]string{"abc"}); l != 0 || p != providerVK {
		t.Fatal(l, p)
	}
	if l, p := providerMaxWorkers([]string{"tm:1234"}); l != telemostMaxWorkers || p != providerTelemost {
		t.Fatal(l, p)
	}
	if l, p := providerMaxWorkers([]string{"ok:1234"}); l != okMaxWorkers || p != providerOK {
		t.Fatal(l, p)
	}
	if l, _ := providerMaxWorkers([]string{"ok:1234", "tm:1234"}); l != telemostMaxWorkers {
		t.Fatal("strictest limit must win", l)
	}
}

func TestPickTurnServerPrefersPlainTurnAndSkipsStun(t *testing.T) {
	u, p, addrs, err := pickTurnServer([]iceServerEntry{
		{URLs: []string{"stun:1.1.1.1:3478"}},
		{URLs: []string{"turns:5.5.5.5:443?transport=tcp", "turn:5.5.5.5:3478?transport=udp", "turn:5.5.5.5:3478?transport=tcp"},
			Username: "u", Credential: "p"},
	})
	if err != nil || u != "u" || p != "p" || len(addrs) != 1 || addrs[0] != "5.5.5.5:3478" {
		t.Fatalf("%v %v %v %v", u, p, addrs, err)
	}
	_, _, addrs, err = pickTurnServer([]iceServerEntry{{URLs: []string{"turns:6.6.6.6:443"}, Username: "u", Credential: "p"}})
	if err != nil || len(addrs) != 1 || addrs[0] != "6.6.6.6:443" {
		t.Fatal("turns fallback", addrs, err)
	}
	if _, _, _, err = pickTurnServer([]iceServerEntry{{URLs: []string{"stun:1.1.1.1"}}}); err == nil {
		t.Fatal("expected error")
	}
}

func TestCallCredsExpiry(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	def := callCredsExpiry(now, "plain", time.Time{})
	if d := def.Sub(now); d != credentialLifetime-cacheSafetyMargin {
		t.Fatal(d)
	}
	user := "1800000300:abc" // истекает через 5 минут
	if d := callCredsExpiry(now, user, time.Time{}).Sub(now); d != 4*time.Minute {
		t.Fatal(d)
	}
	if d := callCredsExpiry(now, "1800000050:x", time.Time{}).Sub(now); d != 45*time.Second {
		t.Fatal("minimum lifetime", d)
	}
	if d := callCredsExpiry(now, "plain", now.Add(3*time.Minute)).Sub(now); d != 2*time.Minute {
		t.Fatal(d)
	}
}

func TestOrderReachableTurnTCP(t *testing.T) {
	old := turnProbeDial
	defer func() { turnProbeDial = old }()
	turnProbeDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		if addr == "1.1.1.1:3478" {
			c1, c2 := net.Pipe()
			_ = c2.Close()
			return c1, nil
		}
		return nil, context.DeadlineExceeded
	}
	got := orderReachableTurn(context.Background(), []string{"2.2.2.2:3478", "1.1.1.1:3478"}, "tcp")
	if len(got) != 1 || got[0] != "1.1.1.1:3478" {
		t.Fatal(got)
	}
	all := []string{"3.3.3.3:3478", "4.4.4.4:3478"}
	if got := orderReachableTurn(context.Background(), all, "tcp"); len(got) != 2 {
		t.Fatal("nothing reachable: keep all", got)
	}
	if got := orderReachableTurn(context.Background(), all, "udp"); len(got) != 2 {
		t.Fatal("udp is not filtered", got)
	}
}
