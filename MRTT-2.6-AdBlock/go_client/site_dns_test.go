package main

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// siteTestDNS поднимает поддельные DNS: адрес сервера → адрес сайта.
func siteTestDNS(t *testing.T, d *Dispatcher, answers map[string]string) map[string]*fakeDNS {
	t.Helper()
	servers := map[string]*fakeDNS{}
	for provider, ip := range answers {
		mode := "answer"
		if ip == "" {
			mode, ip = "refused", "0.0.0.0"
		}
		srv := startFakeDNS(t, mode, ip)
		servers[provider] = srv
	}
	byAddr := map[string]string{}
	for provider, srv := range servers {
		for _, addr := range goDNSServersForPreset(provider) {
			byAddr[addr] = srv.addr()
		}
	}
	d.appDNSDial = func(ctx context.Context, proto, addr string, _ bool) (net.Conn, error) {
		target := byAddr[addr]
		if target == "" {
			return nil, errors.New("нет такого DNS в тесте: " + addr)
		}
		var dialer net.Dialer
		return dialer.DialContext(ctx, proto, target)
	}
	return servers
}

func siteTestResolver(t *testing.T, opens map[string]bool) (*siteResolver, *Dispatcher) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	d := NewDispatcherPendingTUN(ctx, NewStats())
	t.Cleanup(func() { cancel(); d.Shutdown() })
	d.tunMTU.Store(1350)
	r := newSiteResolver()
	r.configure("auto")
	var mu sync.Mutex
	r.open = func(_ context.Context, _ *Dispatcher, _ string, ip [4]byte) (bool, error) {
		mu.Lock()
		defer mu.Unlock()
		if opens[net.IP(ip[:]).String()] {
			return false, nil
		}
		return false, errors.New("не открылся")
	}
	return r, d
}

func resolveTest(t *testing.T, r *siteResolver, d *Dispatcher, host string) (string, string) {
	t.Helper()
	resp, provider, err := r.resolve(d, host, 1, buildDNSQuery(host, 1))
	if err != nil {
		t.Fatalf("%s: %v", host, err)
	}
	ips := dnsIPv4Answers(resp)
	if len(ips) == 0 {
		t.Fatalf("%s: нет адреса", host)
	}
	return net.IP(ips[0][:]).String(), provider
}

func TestFixedDNSServesEverySite(t *testing.T) {
	r, d := siteTestResolver(t, nil)
	servers := siteTestDNS(t, d, map[string]string{
		"xbox": "203.0.113.1", "yandex": "203.0.113.2", "cloudflare": "203.0.113.3", "google": "203.0.113.4",
	})
	r.configure("xbox")
	for _, host := range []string{"ya.ru", "example.com", "gemini.google.com"} {
		if ip, provider := resolveTest(t, r, d, host); ip != "203.0.113.1" || provider != "xbox" {
			t.Errorf("%s: %s через %s, ждали Xbox DNS", host, ip, provider)
		}
	}
	for name, srv := range servers {
		if name != "xbox" && srv.count.Load() != 0 {
			t.Errorf("%s спросили, хотя выбран Xbox DNS", name)
		}
	}
	// Замены нет, даже если выбранный DNS отказал.
	r2, d2 := siteTestResolver(t, nil)
	other := siteTestDNS(t, d2, map[string]string{"xbox": "", "cloudflare": "203.0.113.3"})
	r2.configure("xbox")
	if _, _, err := r2.resolve(d2, "example.com", 1, buildDNSQuery("example.com", 1)); err == nil {
		t.Error("отказ выбранного DNS должен быть виден приложению")
	}
	if other["cloudflare"].count.Load() != 0 {
		t.Error("выбранный DNS подменён")
	}
}

func TestAutoDNSPicksWorkingAddress(t *testing.T) {
	r, d := siteTestResolver(t, map[string]bool{"203.0.113.9": true})
	siteTestDNS(t, d, map[string]string{
		"cloudflare": "203.0.113.3", "google": "203.0.113.3", "yandex": "203.0.113.3", "xbox": "203.0.113.9", "comss": "",
	})
	// Обычные DNS дают адрес, по которому сайт закрыт; Xbox DNS — рабочий вход.
	ip, provider := resolveTest(t, r, d, "closed.example.com")
	if ip != "203.0.113.9" || provider != "xbox" {
		t.Fatalf("выбран %s (%s), ждали Xbox DNS", provider, ip)
	}
	if p, _ := r.choice("closed.example.com"); p != "xbox" {
		t.Fatalf("выбор не запомнен: %q", p)
	}
}

func TestAutoDNSPrefersPlainForOrdinarySite(t *testing.T) {
	r, d := siteTestResolver(t, map[string]bool{"203.0.113.3": true, "203.0.113.9": true})
	siteTestDNS(t, d, map[string]string{
		"cloudflare": "203.0.113.3", "google": "203.0.113.3", "yandex": "203.0.113.3", "xbox": "203.0.113.9", "comss": "203.0.113.9",
	})
	if _, provider := resolveTest(t, r, d, "example.com"); isUnlockDNS(provider) {
		t.Fatalf("обычный сайт ушёл в %s", provider)
	}
	if _, provider := resolveTest(t, r, d, "gemini.google.com"); !isUnlockDNS(provider) {
		t.Fatalf("закрытый по стране сервис ушёл в %s", provider)
	}
}

func TestAutoDNSSwitchesWhenChosenStops(t *testing.T) {
	r, d := siteTestResolver(t, map[string]bool{"203.0.113.3": true, "203.0.113.4": true})
	servers := siteTestDNS(t, d, map[string]string{"cloudflare": "", "google": "203.0.113.4", "yandex": "", "xbox": "", "comss": ""})
	r.remember("example.com", "cloudflare", true)
	started := time.Now()
	ip, provider := resolveTest(t, r, d, "example.com")
	if ip != "203.0.113.4" || provider != "google" {
		t.Fatalf("после отказа выбран %s (%s)", provider, ip)
	}
	if took := time.Since(started); took > 4*time.Second {
		t.Errorf("замена заняла %v", took)
	}
	before := servers["cloudflare"].count.Load()
	resolveTest(t, r, d, "example.com")
	if servers["cloudflare"].count.Load() != before {
		t.Error("отказавший DNS спросили снова")
	}
	// Замена касается только этого сайта.
	if r.bad["other.com|cloudflare"].After(time.Now()) {
		t.Error("DNS отключён и для других сайтов")
	}
}

func TestAutoDNSUnknownDomainAnswersQuickly(t *testing.T) {
	r, d := siteTestResolver(t, nil)
	siteTestDNS(t, d, map[string]string{"cloudflare": "203.0.113.3", "google": "203.0.113.3", "yandex": "203.0.113.3", "xbox": "203.0.113.3", "comss": "203.0.113.3"})
	// Не веб-сайт (игровой сервер): адрес отдаётся, хотя проверка не прошла.
	if ip, _ := resolveTest(t, r, d, "game.example.net"); ip != "203.0.113.3" {
		t.Fatalf("адрес %s", ip)
	}
}

func TestDeadAddressSwitchesDNS(t *testing.T) {
	r, d := siteTestResolver(t, map[string]bool{"203.0.113.4": true})
	siteTestDNS(t, d, map[string]string{"cloudflare": "203.0.113.3", "google": "203.0.113.4", "yandex": "", "xbox": "", "comss": ""})
	r.remember("example.com", "cloudflare", true)
	r.noteAnswer("example.com", "cloudflare", [][4]byte{{203, 0, 113, 3}})
	syn := testTCPPacket([4]byte{10, 77, 0, 2}, [4]byte{203, 0, 113, 3}, 40000, 443, 0x02, nil)
	for range siteDeadSYNs {
		r.noteSYN(d, syn, 20)
		d.stats.TotalBytesDown.Add(4096) // туннель работает
	}
	if p, _ := r.choice("example.com"); p == "cloudflare" {
		t.Fatal("DNS с мёртвым адресом остался выбранным")
	}
	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		if p, _ := r.choice("example.com"); p == "google" {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("новый DNS не подобран")
}

func testTCPPacket(src, dst [4]byte, sport, dport uint16, flags byte, payload []byte) []byte {
	p := make([]byte, 40+len(payload))
	p[0], p[8], p[9] = 0x45, 64, 6
	binary.BigEndian.PutUint16(p[2:], uint16(len(p)))
	copy(p[12:], src[:])
	copy(p[16:], dst[:])
	binary.BigEndian.PutUint16(p[20:], sport)
	binary.BigEndian.PutUint16(p[22:], dport)
	binary.BigEndian.PutUint32(p[24:], 1000)
	p[32], p[33] = 0x50, flags
	copy(p[40:], payload)
	return p
}

func TestTCPResetAnswersSYN(t *testing.T) {
	src, dst := [4]byte{10, 77, 0, 2}, [4]byte{203, 0, 113, 3}
	reset := buildTCPReset(testTCPPacket(src, dst, 40000, 443, 0x02, nil))
	if reset == nil || [4]byte(reset[12:16]) != dst || [4]byte(reset[16:20]) != src {
		t.Fatalf("неверный адрес сброса: %x", reset)
	}
	if binary.BigEndian.Uint32(reset[28:]) != 1001 || reset[33] != 0x14 {
		t.Fatalf("неверный номер или флаги: %x", reset[20:])
	}
	if buildTCPReset(reset) != nil {
		t.Fatal("на сброс нельзя отвечать сбросом")
	}
}

func TestSiteRegionAndRussianZones(t *testing.T) {
	for host, want := range map[string]bool{"ya.ru": true, "m.vk.com": true, "xn--e1afmkfd.xn--p1ai": true, "example.com": false} {
		if isRussianDomain(host) != want {
			t.Errorf("%s: российский=%v", host, !want)
		}
	}
	r := newSiteResolver()
	r.setRegion("shop.example.com|ru")
	if !r.russian("example.com") || r.candidates("example.com")[0] != "yandex" {
		t.Error("решение ИИ о стране сайта не учтено")
	}
}

func TestSiteRoutesFollowAnswers(t *testing.T) {
	table := &siteRouteTable{direct: map[string]bool{}, ips: map[[4]byte]string{}}
	ip := [4]byte{203, 0, 113, 7}
	table.set("example.ru|direct")
	table.noteAnswer("cdn.example.ru", [][4]byte{ip})
	if !table.isDirect(ip) {
		t.Fatal("поддомен должен идти напрямую")
	}
	table.noteAnswer("other.com", [][4]byte{ip})
	if table.isDirect(ip) {
		t.Fatal("общий адрес должен вернуться в туннель")
	}
	table.noteAnswer("example.ru", [][4]byte{ip})
	table.set("example.ru|tunnel")
	if table.isDirect(ip) {
		t.Fatal("правило не снято")
	}
}

// ─── Реклама ───

func testFilter(t *testing.T, rules string) *AdFilter {
	t.Helper()
	path := filepath.Join(t.TempDir(), "adblock.list")
	if err := os.WriteFile(path, []byte(rules), 0o600); err != nil {
		t.Fatal(err)
	}
	f := NewAdFilter(path, false)
	if !f.refresh() {
		t.Fatal("список не загрузился")
	}
	return f
}

func testWatcher() *adWatcher {
	w := newAdWatcher()
	w.onFound = func(string, string) {}
	w.fetch = func(context.Context, *Dispatcher, string, [4]byte, int64) (int, []byte, error) {
		return 404, nil, nil
	}
	return w
}

func TestAdReasons(t *testing.T) {
	w := testWatcher()
	f := testFilter(t, "+.listed.example\n@@doubleclick.net\n")
	for host, blocked := range map[string]bool{
		"x.listed.example": true, "cdn.taboola.com": true, "ad.doubleclick.net": false, "example.com": false,
	} {
		if got := w.reason(f, host) != ""; got != blocked {
			t.Errorf("%s: закрыт=%v, ждали %v", host, got, blocked)
		}
	}
	if w.cnameReason(f, "metrics.shop.com", []string{"shop.eu.criteo.com"}) == "" {
		t.Error("реклама под CNAME не замечена")
	}
}

func TestAdSignsNeedAgreement(t *testing.T) {
	_, d := siteTestResolver(t, nil)
	f := testFilter(t, "listed.example\n")
	visit := func(w *adWatcher, page, host string) {
		w.mu.Lock()
		w.page, w.lastQuery, w.lastAd = page, time.Now(), time.Now()
		w.mu.Unlock()
		w.noteQuery(d, f, host)
	}
	// Одного имени мало.
	w := testWatcher()
	visit(w, "news.com", "ads.partner.net")
	if w.reason(f, "ads.partner.net") != "" {
		t.Fatal("домен закрыт по одному имени")
	}
	// Имя и вызов с разных сайтов вместе с рекламой.
	visit(w, "blog.com", "ads.partner.net")
	visit(w, "shop.com", "ads.partner.net")
	if w.reason(f, "ads.partner.net") == "" {
		t.Fatal("два признака сошлись, но домен открыт")
	}
	// Домен без рекламного имени: двух признаков мало.
	w = testWatcher()
	w.adsTxt["portal.com"] = "news.com"
	for _, page := range []string{"news.com", "blog.com", "shop.com"} {
		visit(w, page, "static.portal.com")
	}
	if w.reason(f, "static.portal.com") != "" {
		t.Fatal("обычный домен закрыт по двум косвенным признакам")
	}
	// Крупные сайты и CDN не закрываются никогда.
	for _, page := range []string{"news.com", "blog.com", "shop.com"} {
		visit(w, page, "ads.google.com")
	}
	if w.reason(f, "ads.google.com") != "" {
		t.Fatal("закрыт домен из списка неприкосновенных")
	}
}

func TestParseAdsTxt(t *testing.T) {
	got := parseAdsTxt([]byte("# comment\ngoogle.com, pub-1, DIRECT, f08\nrubiconproject.com,1,reseller\n<html>, a, b\ngoogle.com, 2, DIRECT\n"))
	if strings.Join(got, " ") != "google.com rubiconproject.com" {
		t.Fatalf("%v", got)
	}
}
