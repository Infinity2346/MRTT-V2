package main

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/logging"
	"github.com/pion/turn/v5"
)

// fakeWB повторяет звонки WB Chat так, как их описали пользователи.
type fakeWB struct {
	*httptest.Server
	mu        sync.Mutex
	calls     []string
	token     string // какой токен сейчас действует
	key       string // пусто — подходит любой ключ
	turnURLs  []string
	turnUser  string
	forbidden atomic.Bool
	// tokenNeedsFields: WB просит в запросе токена не пустое тело, а поля.
	tokenNeedsFields atomic.Bool
	initiated atomic.Int32
	cancelled atomic.Int32
	contacts  atomic.Int32
}

func newFakeWB(t *testing.T) *fakeWB {
	t.Helper()
	wb := &fakeWB{token: "tok-1", turnURLs: []string{"turn:127.0.0.1:3478?transport=udp"},
		turnUser: fmt.Sprintf("%d:100", time.Now().Add(3*time.Hour).Unix())}
	wb.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		wb.mu.Lock()
		defer wb.mu.Unlock()
		wb.calls = append(wb.calls, r.URL.Path)
		reply := func(code int, body any) {
			w.WriteHeader(code)
			_ = json.NewEncoder(w).Encode(body)
		}
		if r.URL.Path == "/oauth-bff/api/v1/token" {
			if r.Method != http.MethodPost { // так отвечает живой WB
				reply(405, map[string]string{})
				return
			}
			if wb.tokenNeedsFields.Load() {
				var fields map[string]any
				_ = json.NewDecoder(r.Body).Decode(&fields)
				if fields["device_id"] == nil && fields["deviceId"] == nil {
					reply(400, map[string]string{"message": "device_id required"})
					return
				}
			}
			if !strings.Contains(r.Header.Get("Cookie"), "sid=good") {
				reply(401, map[string]string{"message": "no session"})
				return
			}
			wb.token = "tok-2"
			reply(200, map[string]string{"accessToken": "tok-2", "validationKey": "key-2"})
			return
		}
		if r.Header.Get("Authorization") != "Bearer "+wb.token || r.Header.Get("x-wbid-sdk-validation-key") == "" ||
			wb.key != "" && r.Header.Get("x-wbid-sdk-validation-key") != wb.key {
			reply(401, map[string]string{"message": "Token validation failed"})
			return
		}
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		switch {
		case strings.HasSuffix(r.URL.Path, "calls:initiateCall"):
			if body["calleeId"] == "100" {
				reply(400, map[string]string{"message": "caller and callee must differ"})
				return
			}
			if wb.forbidden.Load() && wb.contacts.Load() == 0 {
				reply(403, map[string]string{"message": "permission denied"})
				return
			}
			wb.initiated.Add(1)
			reply(200, map[string]any{"callId": "call-1", "version": "7", "rtcConfig": map[string]any{"iceServers": []any{
				map[string]any{"urls": []string{"stun:127.0.0.1:3478"}},
				map[string]any{"urls": wb.turnURLs, "username": wb.turnUser, "credential": "secret"},
			}}})
		case strings.HasSuffix(r.URL.Path, "calls:cancelCall"):
			if body["callId"] != "call-1" || body["expectedVersion"] != "7" {
				reply(409, map[string]string{"message": "version"})
				return
			}
			wb.cancelled.Add(1)
			reply(200, map[string]any{})
		case strings.Contains(r.URL.Path, "/contacts"):
			wb.contacts.Add(1)
			reply(200, map[string]any{})
		default:
			reply(404, map[string]any{})
		}
	}))
	t.Cleanup(wb.Close)
	return wb
}

func wbAccountJSON(user, callee, extra string) string {
	body := `{"transport":"wb","token":"tok-1","validation_key":"key-1","user_id":"` + user + `"`
	if callee != "" {
		body += `,"callee_id":"` + callee + `"`
	}
	return body + extra + `}`
}

func newWBProvider(t *testing.T, wb *fakeWB) (*accountBindingProvider, *maxAccountStore, bindingGrant) {
	t.Helper()
	store, _ := newTestAccountStore(t)
	p := newAccountBindingProvider(store)
	p.wbAPI = wb.URL
	p.wbProbe = func(_ context.Context, c wbTURN, _ net.IP) (wbRoute, error) {
		return wbRoute{urls: c.urls, note: "тест"}, nil
	}
	return p, store, bindingGrant{Provider: "wb", Account: "wb1", Peer: "203.0.113.7:56000",
		ExpiresAt: time.Now().Add(24 * time.Hour).Unix()}
}

func importWB(t *testing.T, store *maxAccountStore, id, body string) {
	t.Helper()
	if err := store.importAccount(id, strings.NewReader(body)); err != nil {
		t.Fatal(err)
	}
}

// Один звонок на всех: второй аккаунт не должен звонить на каждый запрос телефона.
func TestWBLeaseRingsOnceAndHangsUp(t *testing.T) {
	wb := newFakeWB(t)
	p, store, grant := newWBProvider(t, wb)
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	var wg sync.WaitGroup
	for range 12 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			lease, err := p.lease(t.Context(), grant)
			if err != nil {
				t.Error(err)
				return
			}
			if !validBindingLease(lease, grant) || lease.Password != "secret" || len(lease.RelayPeers) != 0 {
				t.Errorf("lease = %+v", lease)
			}
		}()
	}
	wg.Wait()
	if wb.initiated.Load() != 1 || wb.cancelled.Load() != 1 {
		t.Fatalf("звонков %d, отмен %d", wb.initiated.Load(), wb.cancelled.Load())
	}
}

func TestWBCalleeComesFromSecondAccount(t *testing.T) {
	wb := newFakeWB(t)
	p, store, grant := newWBProvider(t, wb)
	importWB(t, store, "wb1", wbAccountJSON("100", "", ""))
	_, err := p.lease(t.Context(), grant)
	var wbErr *wbBindingError
	if !errors.As(err, &wbErr) || wbErr.stage != "callee" || wb.initiated.Load() != 0 {
		t.Fatalf("без второго аккаунта: %v", err)
	}
	importWB(t, store, "wb2", wbAccountJSON("200", "", ""))
	if _, err := p.lease(t.Context(), grant); err != nil {
		t.Fatal(err)
	}
}

func TestWBRefreshesSessionAfter401(t *testing.T) {
	wb := newFakeWB(t)
	wb.token = "expired-elsewhere"
	p, store, grant := newWBProvider(t, wb)
	importWB(t, store, "wb1", wbAccountJSON("100", "200", `,"cookies":"sid=good"`))
	if _, err := p.lease(t.Context(), grant); err != nil {
		t.Fatal(err)
	}
	saved, err := store.load("wb1")
	if err != nil || saved.Token != "tok-2" || saved.ValidationKey != "key-2" {
		t.Fatalf("вход не сохранён: %v", err)
	}
}

// WB просит поля в запросе токена: пустое тело получает 400, и сервер пробует
// следующий вид запроса, а не сдаётся.
func TestWBRefreshSendsFields(t *testing.T) {
	wb := newFakeWB(t)
	wb.tokenNeedsFields.Store(true)
	wb.token = "expired-elsewhere"
	p, store, grant := newWBProvider(t, wb)
	importWB(t, store, "wb1", wbAccountJSON("100", "200", `,"cookies":"sid=good","device_id":"dev-1"`))
	if _, err := p.lease(t.Context(), grant); err != nil {
		t.Fatal(err)
	}
	saved, err := store.load("wb1")
	if err != nil || saved.Token != "tok-2" {
		t.Fatalf("вход не обновлён: %v", err)
	}
}

// Отказ не повторяется на каждый запрос, но новый вход снимает паузу сразу.
func TestWBFailureIsRemembered(t *testing.T) {
	wb := newFakeWB(t)
	wb.token = "tok-9"
	p, store, grant := newWBProvider(t, wb)
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	for range 5 {
		_, err := p.lease(t.Context(), grant)
		var wbErr *wbBindingError
		if !errors.As(err, &wbErr) || wbErr.stage != "token" {
			t.Fatalf("err = %v", err)
		}
		if strings.Contains(err.Error(), "tok-1") || strings.Contains(err.Error(), "key-1") {
			t.Fatal("в ошибке секрет")
		}
	}
	if len(wb.calls) != 1 {
		t.Fatalf("запросов к WB: %v", wb.calls)
	}
	importWB(t, store, "wb1", strings.Replace(wbAccountJSON("100", "200", ""), "tok-1", "tok-9", 1))
	if _, err := p.lease(t.Context(), grant); err != nil {
		t.Fatal(err)
	}
}

func TestWBAddsContactWhenCallForbidden(t *testing.T) {
	wb := newFakeWB(t)
	wb.forbidden.Store(true)
	p, store, grant := newWBProvider(t, wb)
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	if _, err := p.lease(t.Context(), grant); err != nil {
		t.Fatal(err)
	}
	if wb.contacts.Load() == 0 {
		t.Fatal("контакт не добавлен")
	}
}

func TestWBAccountRecord(t *testing.T) {
	store, _ := newTestAccountStore(t)
	for name, body := range map[string]string{
		"звонок самому себе": wbAccountJSON("100", "100", ""),
		"нет номера":         wbAccountJSON("", "", ""),
		"путь в номере":      wbAccountJSON("../1", "", ""),
		"перенос в куках":    wbAccountJSON("100", "", `,"cookies":"a=b\r\nX: y"`),
	} {
		if err := store.importAccount("bad", strings.NewReader(body)); err == nil {
			t.Errorf("%s: принято", name)
		}
	}
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	accounts, err := store.listAccounts()
	if err != nil || accounts["wb1"] != "wb" {
		t.Fatalf("%v %v", accounts, err)
	}
}

func TestWBStaysOutOfSharedModes(t *testing.T) {
	bound := []string{"vk", "max", "ok", "wb"}
	if multiProviderFor(providerAll, bound) != providerAll || multiProviderIncludes(providerAll, "wb", bound) {
		t.Fatal("WB попал в общий режим")
	}
	if got := multiProviderFor(providerBoth, []string{"vk", "wb"}); got != "vk" {
		t.Fatal(got)
	}
	if got := multiProviderFor(providerBoth, []string{"wb"}); got != "wb" {
		t.Fatal(got)
	}
	if got := multiProviderFor(providerBoth, nil); got != providerBoth {
		t.Fatal(got)
	}
}

// Полный запрос телефона: выдача, каналы в ответе и понятный отказ.
func TestWBBindingHandler(t *testing.T) {
	wb := newFakeWB(t)
	store, path := newTestAccountStore(t)
	p := newAccountBindingProvider(store)
	p.wbAPI = wb.URL
	closed := atomic.Bool{}
	p.wbProbe = func(_ context.Context, c wbTURN, _ net.IP) (wbRoute, error) {
		if closed.Load() {
			return wbRoute{}, errWBRelayClosed
		}
		return wbRoute{urls: c.urls, note: "тест"}, nil
	}
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	importWB(t, store, "wb3", wbAccountJSON("300", "200", ""))
	secret := bindingSecret("wb", "pw")
	registry := bindingRegistry{Grants: map[string]bindingGrant{configBindingDigest("wb", "pw"): {
		Provider: "wb", Account: "wb1", Peer: "203.0.113.7:56000", ExpiresAt: time.Now().Add(time.Hour).Unix()}}}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	if err := writeBindingRegistry(path, registry); err != nil {
		t.Fatal(err)
	}
	ask := func() *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodPost, "/api/turn-binding", strings.NewReader(`{"provider":"wb","peer":"203.0.113.7:56000"}`))
		req.Header.Set("Authorization", "Bearer "+base64.RawURLEncoding.EncodeToString(secret[:]))
		rec := httptest.NewRecorder()
		turnBindingHandler(path, p)(rec, req)
		return rec
	}
	rec := ask()
	var lease bindingLease
	if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &lease) != nil || lease.Provider != "wb" || lease.VKCallSlots != 1 {
		t.Fatalf("%d %s", rec.Code, rec.Body)
	}
	closed.Store(true)
	g := registry.Grants[configBindingDigest("wb", "pw")]
	g.Account = "wb3"
	registry.Grants[configBindingDigest("wb", "pw")] = g
	if err := writeBindingRegistry(path, registry); err != nil {
		t.Fatal(err)
	}
	rec = ask()
	if rec.Code != 502 || rec.Header().Get("MRTT-WB-Stage") != "relay-closed" || rec.Header().Get("MRTT-WB-Detail") == "" {
		t.Fatalf("%d %v", rec.Code, rec.Header())
	}
}

// startTestTURN — настоящий TURN-сервер; allow решает, куда он пускает.
func startTestTURN(t *testing.T, allow func(net.IP) bool) string {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server, err := turn.NewServer(turn.ServerConfig{
		Realm: "wb-test", LoggerFactory: logging.NewDefaultLoggerFactory(),
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			return ra.Username, turn.GenerateAuthKey(ra.Username, ra.Realm, "secret"), ra.Username == "user"
		},
		PacketConnConfigs: []turn.PacketConnConfig{{PacketConn: pc,
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{RelayAddress: net.IPv4(127, 0, 0, 1), Address: "127.0.0.1"},
			PermissionHandler:     func(_ net.Addr, ip net.IP) bool { return allow(ip) }}},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = server.Close() })
	return "turn:" + pc.LocalAddr().String() + "?transport=udp"
}

func TestWBRouteDirectWhenTURNAllows(t *testing.T) {
	address := startTestTURN(t, func(net.IP) bool { return true })
	route, err := chooseWBRoute(t.Context(), wbTURN{[]string{address}, "user", "secret"}, net.IPv4(203, 0, 113, 7).To4())
	if err != nil || route.pool != nil || len(route.urls) != 1 {
		t.Fatalf("%+v %v", route, err)
	}
}

func TestWBRouteReportsClosedRelay(t *testing.T) {
	address := startTestTURN(t, func(net.IP) bool { return false })
	_, err := chooseWBRoute(t.Context(), wbTURN{[]string{address}, "user", "secret"}, net.IPv4(203, 0, 113, 7).To4())
	if !errors.Is(err, errWBRelayClosed) {
		t.Fatal(err)
	}
}

func TestWBRouteReportsBadLogin(t *testing.T) {
	address := startTestTURN(t, func(net.IP) bool { return true })
	_, err := chooseWBRoute(t.Context(), wbTURN{[]string{address}, "wrong", "secret"}, net.IPv4(203, 0, 113, 7).To4())
	if err == nil || errors.Is(err, errWBRelayClosed) {
		t.Fatal(err)
	}
}

// WB не пускает наружу: телефон шлёт на канал сервера на том же TURN, и пакет
// доходит до основного порта сервера, а ответ возвращается обратно.
func TestWBMeetingPathCarriesTraffic(t *testing.T) {
	address := startTestTURN(t, func(ip net.IP) bool { return ip.IsLoopback() })
	main, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer main.Close()
	previous := relayBridgeTarget.Load()
	setRelayBridgeTarget(main.LocalAddr())
	defer relayBridgeTarget.Store(previous)
	go func() {
		buf := make([]byte, 2048)
		for {
			n, from, err := main.ReadFromUDP(buf)
			if err != nil {
				return
			}
			name := bridgedRelayName(from.String())
			_, _ = main.WriteToUDP([]byte("эхо "+string(buf[:n])+" "+fmt.Sprint(name != "")), from)
		}
	}()
	creds := wbTURN{[]string{address}, "user", "secret"}
	route, err := chooseWBRoute(t.Context(), creds, net.IPv4(203, 0, 113, 7).To4())
	if err != nil || route.pool == nil {
		t.Fatalf("%+v %v", route, err)
	}
	defer route.pool.Close()
	peers := route.peers()
	if len(peers) != wbRelayChannels {
		t.Fatalf("каналов %d", len(peers))
	}
	phone, err := openWBChannel(t.Context(), address, "user", "secret")
	if err != nil {
		t.Fatal(err)
	}
	defer phone.Close()
	for _, peer := range peers {
		to, _ := net.ResolveUDPAddr("udp4", peer)
		if _, err := phone.relay.WriteTo([]byte("привет"), to); err != nil {
			t.Fatal(err)
		}
		_ = phone.relay.SetReadDeadline(time.Now().Add(3 * time.Second))
		buf := make([]byte, 2048)
		n, from, err := phone.relay.ReadFrom(buf)
		if err != nil || string(buf[:n]) != "эхо привет true" || from.String() != peer {
			t.Fatalf("%q от %v: %v", buf[:n], from, err)
		}
	}
	// Потерянный канал уходит из списка, телефоны идут на оставшиеся.
	route.pool.mu.Lock()
	lost := route.pool.channels[0]
	route.pool.mu.Unlock()
	lost.Close()
	deadline := time.Now().Add(3 * time.Second)
	for len(route.peers()) == wbRelayChannels && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if len(route.peers()) != wbRelayChannels-1 {
		t.Fatalf("каналов после потери %d", len(route.peers()))
	}
}

// «Обновить вход» присылает новый токен без номера второго аккаунта.
func TestWBReloginKeepsCallee(t *testing.T) {
	store, _ := newTestAccountStore(t)
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	importWB(t, store, "wb1", wbAccountJSON("100", "", ""))
	if account, err := store.load("wb1"); err != nil || account.CalleeID != "200" {
		t.Fatalf("callee = %q, %v", account.CalleeID, err)
	}
	// Вошли под тем, кому раньше звонили: прежний номер стал своим.
	importWB(t, store, "wb1", wbAccountJSON("200", "", ""))
	if account, err := store.load("wb1"); err != nil || account.CalleeID != "" || account.UserID != "200" {
		t.Fatalf("account = %q → %q, %v", account.UserID, account.CalleeID, err)
	}
}

// Маяк отдаёт вместе с кредами WB и каналы сервера: без них телефон пойдёт по закрытому пути.
func TestWBBeaconCarriesServerChannels(t *testing.T) {
	p, store, grant := newWBProvider(t, newFakeWB(t))
	importWB(t, store, "wb1", wbAccountJSON("100", "200", ""))
	pool := &wbRelayPool{}
	var peers []string
	for port := 50001; port < 50003; port++ {
		addr := &net.UDPAddr{IP: net.IPv4(198, 51, 100, 1), Port: port}
		pool.channels = append(pool.channels, &wbChannel{addr: addr})
		peers = append(peers, addr.String())
	}
	p.wbProbe = func(_ context.Context, c wbTURN, _ net.IP) (wbRoute, error) {
		return wbRoute{urls: c.urls, pool: pool}, nil
	}
	m := &yandexBeaconManager{accountProvider: p}
	entries, err := m.fetchServicePool(t.Context(), "wb", []bindingGrant{grant})
	if err != nil || len(entries) != 1 {
		t.Fatalf("%+v %v", entries, err)
	}
	if entries[0].Service != "wb" || strings.Join(entries[0].Relay, " ") != strings.Join(peers, " ") {
		t.Fatalf("запись Маяка: %+v", entries[0])
	}
}

func testJWT(claims map[string]any) string {
	raw, _ := json.Marshal(claims)
	return "eyJhbGciOiJIUzI1NiJ9." + base64.RawURLEncoding.EncodeToString(raw) + ".c2lnbmF0dXJlLXNpZ25hdHVyZQ"
}

// Как у живого входа: в куках три токена, а сохранён не тот. Рабочий узнаётся
// по полю validation_key, перевходить не нужно.
func TestWBFindsWorkingTokenInCookies(t *testing.T) {
	sum := sha256.Sum256([]byte("real-key-value"))
	end := time.Now().Add(90 * 24 * time.Hour).Unix()
	access := testJWT(map[string]any{"sub": "100", "exp": end, "type": "access", "validation_key": hex.EncodeToString(sum[:])})
	refresh := testJWT(map[string]any{"sub": "100", "exp": end, "type": "refresh", "phone": "7"})
	site := testJWT(map[string]any{"sub": "100", "exp": end, "user": "100", "version": 2})
	wb := newFakeWB(t)
	wb.token, wb.key = access, "real-key-value"
	p, store, grant := newWBProvider(t, wb)
	body := strings.Replace(wbAccountJSON("100", "200", `,"cookies":"a=`+refresh+`; b=`+access+`; c=`+site+`; other-key=real-key-value"`), "tok-1", site, 1)
	importWB(t, store, "wb1", body)
	if _, err := p.lease(t.Context(), grant); err != nil {
		t.Fatal(err)
	}
	saved, err := store.load("wb1")
	if err != nil || saved.Token != access || saved.ValidationKey != "real-key-value" || saved.CalleeID != "200" {
		t.Fatalf("рабочий вход не сохранён: %v", err)
	}
	if n := len(wb.calls); n != 2 { // звонок и отмена
		t.Fatalf("запросов к WB %d: %v", n, wb.calls)
	}
}
