package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"net"
	"reflect"
	"sync/atomic"
	"testing"
	"time"
)

// fakeDNS — UDP DNS-сервер для тестов. mode: "answer" (A-запись ip),
// "silent" (молчит), "refused" (REFUSED).
type fakeDNS struct {
	pc    net.PacketConn
	ip    net.IP
	mode  string
	count atomic.Int32
}

func startFakeDNS(t *testing.T, mode string, ip string) *fakeDNS {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { pc.Close() })
	f := &fakeDNS{pc: pc, ip: net.ParseIP(ip).To4(), mode: mode}
	go func() {
		buf := make([]byte, 1500)
		for {
			n, from, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			f.count.Add(1)
			if f.mode == "silent" || n < 12 {
				continue
			}
			_, _ = pc.WriteTo(f.reply(buf[:n]), from)
		}
	}()
	return f
}

func (f *fakeDNS) addr() string { return f.pc.LocalAddr().String() }

func (f *fakeDNS) reply(q []byte) []byte {
	// Конец вопроса: заголовок 12 байт + QNAME + QTYPE/QCLASS.
	i := 12
	for i < len(q) && q[i] != 0 {
		i += int(q[i]) + 1
	}
	qEnd := i + 5
	if qEnd > len(q) {
		qEnd = len(q)
	}
	r := append([]byte(nil), q[:qEnd]...)
	r[2] = 0x81 // QR + RD
	if f.mode == "refused" {
		r[3] = 0x05
		binary.BigEndian.PutUint16(r[6:8], 0)
		return r
	}
	r[3] = 0x80 // RA, rcode 0
	qtype := binary.BigEndian.Uint16(q[qEnd-4 : qEnd-2])
	if qtype != 1 { // только A
		binary.BigEndian.PutUint16(r[6:8], 0)
		return r
	}
	binary.BigEndian.PutUint16(r[6:8], 1) // ANCOUNT
	r = append(r, 0xC0, 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4)
	return append(r, f.ip...)
}

func dnsQueryA(id uint16, name string) []byte {
	q := make([]byte, 12)
	binary.BigEndian.PutUint16(q[0:2], id)
	q[2] = 0x01
	q[5] = 1
	for _, label := range splitLabels(name) {
		q = append(q, byte(len(label)))
		q = append(q, label...)
	}
	return append(q, 0, 0, 1, 0, 1)
}

func splitLabels(name string) []string {
	var out []string
	start := 0
	for i := 0; i <= len(name); i++ {
		if i == len(name) || name[i] == '.' {
			if i > start {
				out = append(out, name[start:i])
			}
			start = i + 1
		}
	}
	return out
}

func udpChain(primary, fallback []string) *dnsChain {
	var ups []dnsUpstream
	for _, a := range primary {
		ups = append(ups, dnsUpstream{kind: "udp", addr: a})
	}
	for _, a := range fallback {
		ups = append(ups, dnsUpstream{kind: "udp", addr: a, network: true, backup: true})
	}
	return newDNSChain("test", ups)
}

func answerIP(t *testing.T, resp []byte) net.IP {
	t.Helper()
	if len(resp) < 4 {
		t.Fatalf("short response")
	}
	return net.IP(resp[len(resp)-4:])
}

func TestDNSChainPrimaryWorks(t *testing.T) {
	primary := startFakeDNS(t, "answer", "1.1.1.1")
	network := startFakeDNS(t, "answer", "2.2.2.2")
	c := udpChain([]string{primary.addr()}, []string{network.addr()})
	resp, err := c.resolve(context.Background(), dnsQueryA(1, "login.vk.ru"))
	if err != nil {
		t.Fatal(err)
	}
	if got := answerIP(t, resp); !got.Equal(net.ParseIP("1.1.1.1")) {
		t.Fatalf("answer from %v, want primary", got)
	}
	if network.count.Load() != 0 {
		t.Fatal("network DNS must not be asked while the primary works")
	}
}

func TestDNSChainFallsBackToNetworkDNS(t *testing.T) {
	primary := startFakeDNS(t, "silent", "")
	network := startFakeDNS(t, "answer", "2.2.2.2")
	c := udpChain([]string{primary.addr()}, []string{network.addr()})

	start := time.Now()
	resp, err := c.resolve(context.Background(), dnsQueryA(2, "login.vk.ru"))
	if err != nil {
		t.Fatal(err)
	}
	if got := answerIP(t, resp); !got.Equal(net.ParseIP("2.2.2.2")) {
		t.Fatalf("answer from %v, want network DNS", got)
	}
	if took := time.Since(start); took > dnsUDPTimeout+time.Second {
		t.Fatalf("fallback took %v", took)
	}

	// Пока основной «остывает», следующий запрос идёт сразу на DNS сети.
	start = time.Now()
	if _, err := c.resolve(context.Background(), dnsQueryA(3, "api.vk.me")); err != nil {
		t.Fatal(err)
	}
	if took := time.Since(start); took > 300*time.Millisecond {
		t.Fatalf("second query waited %v for the dead primary again", took)
	}
	if primary.count.Load() != 1 {
		t.Fatalf("dead primary asked %d times during cooldown, want 1", primary.count.Load())
	}
}

func TestDNSChainRefusedGoesToNext(t *testing.T) {
	primary := startFakeDNS(t, "refused", "")
	network := startFakeDNS(t, "answer", "2.2.2.2")
	c := udpChain([]string{primary.addr()}, []string{network.addr()})
	resp, err := c.resolve(context.Background(), dnsQueryA(4, "login.vk.ru"))
	if err != nil {
		t.Fatal(err)
	}
	if got := answerIP(t, resp); !got.Equal(net.ParseIP("2.2.2.2")) {
		t.Fatalf("answer from %v after REFUSED, want network DNS", got)
	}
}

func TestDNSChainAllDead(t *testing.T) {
	a := startFakeDNS(t, "silent", "")
	b := startFakeDNS(t, "silent", "")
	c := udpChain([]string{a.addr()}, []string{b.addr()})
	if _, err := c.resolve(context.Background(), dnsQueryA(5, "login.vk.ru")); err == nil {
		t.Fatal("expected error when every server is silent")
	}
}

func TestDNSChainThroughGoResolver(t *testing.T) {
	// Полный путь, как в клиенте: net.DefaultResolver → chainConn → цепочка.
	primary := startFakeDNS(t, "silent", "")
	network := startFakeDNS(t, "answer", "3.3.3.3")
	old := net.DefaultResolver
	t.Cleanup(func() { net.DefaultResolver = old })

	setupGlobalResolver("custom:"+primary.addr(), []string{network.addr()})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	ips, err := net.DefaultResolver.LookupIPAddr(ctx, "login.vk.ru")
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, ip := range ips {
		if ip.IP.Equal(net.ParseIP("3.3.3.3")) {
			found = true
		}
	}
	if !found {
		t.Fatalf("resolved %v, want 3.3.3.3 from network DNS", ips)
	}
}

func TestParseDNSFallback(t *testing.T) {
	got := parseDNSFallback(" 10.0.0.1, 2a00:1fa0::1,127.0.0.1, fe80::1, 10.0.0.1, [2a00::2]:53, 8.8.8.8:5353, junk")
	want := []string{"10.0.0.1:53", "[2a00:1fa0::1]:53", "[2a00::2]:53", "8.8.8.8:5353"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestBuildDNSUpstreams(t *testing.T) {
	net := []string{"10.0.0.1:53"}

	ups := buildDNSUpstreams("operator", net)
	if len(ups) < 2 || ups[0].addr != "10.0.0.1:53" || !ups[0].network || ups[0].backup || !ups[1].backup {
		t.Fatalf("operator: network DNS main, Yandex backup; got %+v", ups)
	}
	if ups := buildDNSUpstreams("operator", nil); len(ups) == 0 || ups[0].backup {
		t.Fatalf("operator without network DNS: Yandex becomes main: %+v", ups)
	}

	ups = buildDNSUpstreams("cloudflare", net)
	last := ups[len(ups)-1]
	if ups[0].addr != "1.1.1.1:53" || ups[0].backup || !last.backup || !last.network || last.addr != "10.0.0.1:53" {
		t.Fatalf("cloudflare: preset main, network backup; got %+v", ups)
	}

	ups = buildDNSUpstreams("doh-yandex", net)
	if ups[0].kind != "doh" || ups[len(ups)-1].kind != "udp" || !ups[len(ups)-1].backup {
		t.Fatalf("doh: DoH first, network UDP last; got %+v", ups)
	}

	if ups := buildDNSUpstreams("yandex", nil); len(ups) != 2 {
		t.Fatalf("no network DNS: only the preset; got %+v", ups)
	}

	if got := goDNSServersForPreset("nsdi"); len(got) != 2 || got[0] != "195.208.4.1:53" {
		t.Fatalf("nsdi preset mismatch: %v", got)
	}
	if got := goDNSServersForPreset("adguard"); len(got) != 2 || got[0] != "94.140.14.14:53" {
		t.Fatalf("adguard preset mismatch: %v", got)
	}
	if got := goDNSServersForPreset("xbox"); len(got) != 2 || got[0] != "111.88.96.54:53" || got[1] != "111.88.96.55:53" {
		t.Fatalf("xbox preset mismatch: %v", got)
	}
	if got := goDoHEndpointsForPreset("doh-xbox"); len(got) != 1 || got[0] != "https://xbox-dns.ru/dns-query" {
		t.Fatalf("doh-xbox preset mismatch: %v", got)
	}
	if goDNSLabel("xbox") != "Xbox DNS" || goDNSLabel("doh-xbox") != "Xbox DNS DoH" {
		t.Fatalf("xbox label mismatch: %q / %q", goDNSLabel("xbox"), goDNSLabel("doh-xbox"))
	}
	if got := goDoHEndpointsForPreset("doh-controld-p2"); len(got) != 1 || got[0] != "https://freedns.controld.com/p2" {
		t.Fatalf("doh-controld-p2 preset mismatch: %v", got)
	}
	if got := goDoHEndpointsForPreset("doh-mullvad-adblock"); len(got) != 1 || got[0] != "https://adblock.dns.mullvad.net/dns-query" {
		t.Fatalf("doh-mullvad-adblock preset mismatch: %v", got)
	}
	if ep, ok := normalizeDoHEndpoint("https://freedns.controld.com/p0"); !ok || ep != "https://freedns.controld.com/p0" {
		t.Fatalf("normalizeDoHEndpoint dropped /p0 path: %q %v", ep, ok)
	}
}

func TestCustomDNSAcceptsMixedTransports(t *testing.T) {
	upstreams := buildDNSUpstreams("custom:1.1.1.1,udp://[2001:4860:4860::8888]:54,tls://dns.google,https://cloudflare-dns.com/dns-query,tcp://8.8.8.8,ftp://invalid", nil)
	expected := []dnsUpstream{
		{kind: "udp", addr: "1.1.1.1:53"},
		{kind: "udp", addr: "[2001:4860:4860::8888]:54"},
		{kind: "tls", addr: "dns.google:853"},
		{kind: "doh", addr: "https://cloudflare-dns.com/dns-query"},
		{kind: "tcp", addr: "8.8.8.8:53"},
	}
	if len(expected) != len(upstreams) {
		t.Fatalf("wrong upstreams: %+v", upstreams)
	}
	for i := range expected {
		if upstreams[i] != expected[i] {
			t.Errorf("upstream %d = %+v, want %+v", i, upstreams[i], expected[i])
		}
	}
}

func TestValidateDNSReply(t *testing.T) {
	q := dnsQueryA(0xABCD, "vk.ru")
	ok := (&fakeDNS{ip: net.ParseIP("1.2.3.4").To4(), mode: "answer"}).reply(q)
	if err := validateDNSReply(q, ok); err != nil {
		t.Fatal(err)
	}
	wrongID := append([]byte(nil), ok...)
	wrongID[1] ^= 0xFF
	if validateDNSReply(q, wrongID) == nil {
		t.Fatal("reply to another query must be rejected")
	}
	nx := append([]byte(nil), ok...)
	nx[3] = 0x83 // NXDOMAIN — нормальный ответ
	if err := validateDNSReply(q, nx); err != nil {
		t.Fatalf("NXDOMAIN must be accepted: %v", err)
	}
}

func TestDNSChainFallsBackOnMismatchedQuestion(t *testing.T) {
	chain := udpChain([]string{"first", "second"}, nil)
	query := dnsQueryA(17, "login.example")
	chain.exchangeFn = func(_ context.Context, upstream dnsUpstream, _ []byte) ([]byte, error) {
		if upstream.addr == "first" {
			packet := dnsQueryA(17, "wrong.example")
			packet[2] |= 0x80
			return packet, nil
		}
		packet := append([]byte(nil), query...)
		packet[2] |= 0x80
		packet[3] = 3
		return packet, nil
	}
	response, err := chain.resolve(context.Background(), query)
	if err != nil || response[3] != 3 {
		t.Fatalf("expected fallback for mismatched question, response %x, error %v", response, err)
	}
}

func TestDNSChainLeavesTimeForFallback(t *testing.T) {
	chain := udpChain([]string{"first", "second"}, nil)
	query := dnsQueryA(17, "login.example")
	ctx, cancel := context.WithTimeout(context.Background(), 250*time.Millisecond)
	defer cancel()
	chain.exchangeFn = func(ctx context.Context, upstream dnsUpstream, _ []byte) ([]byte, error) {
		if upstream.addr == "first" {
			<-ctx.Done()
			return nil, ctx.Err()
		}
		packet := append([]byte(nil), query...)
		packet[2] |= 0x80
		return packet, nil
	}
	if _, err := chain.resolve(ctx, query); err != nil {
		t.Fatalf("fallback was starved: %v", err)
	}
	if len(chain.failedUntil) != 0 {
		t.Fatal("budget expiration incorrectly changed upstream health")
	}
}

// dnsAnswerA — ответ-«A» с заданным TTL поверх нашего вопроса (без сети).
func dnsAnswerA(query []byte, ttl uint32, ip [4]byte) []byte {
	resp := append([]byte(nil), query...)
	resp[2] |= 0x80 // QR
	resp[3] = 0x80  // RA, rcode 0
	qEnd := 12
	for qEnd < len(resp) && resp[qEnd] != 0 {
		qEnd += int(resp[qEnd]) + 1
	}
	qEnd += 5 // нулевая метка + QTYPE + QCLASS
	binary.BigEndian.PutUint16(resp[6:8], 1)
	resp = append(resp, 0xC0, 0x0C, 0, 1, 0, 1)
	ttlBytes := []byte{byte(ttl >> 24), byte(ttl >> 16), byte(ttl >> 8), byte(ttl)}
	resp = append(resp, ttlBytes...)
	resp = append(resp, 0, 4)
	return append(resp, ip[:]...)
}

// Второй запрос того же имени должен отдаваться из кэша цепочки: без
// повторного обмена, но с новым ID запроса — иначе приложение отвергнет
// ответ как чужой.
func TestDNSChainCachesAnswers(t *testing.T) {
	var calls atomic.Int32
	chain := udpChain([]string{"one"}, nil)
	chain.exchangeFn = func(_ context.Context, _ dnsUpstream, query []byte) ([]byte, error) {
		calls.Add(1)
		return dnsAnswerA(query, 60, [4]byte{9, 9, 9, 9}), nil
	}
	first := dnsQueryA(111, "cache.example")
	got1, err := chain.resolve(context.Background(), first)
	if err != nil {
		t.Fatal(err)
	}
	second := dnsQueryA(222, "cache.example")
	got2, err := chain.resolve(context.Background(), second)
	if err != nil {
		t.Fatal(err)
	}
	if calls.Load() != 1 {
		t.Fatalf("upstream asked %d times, want 1 (second answer from cache)", calls.Load())
	}
	if binary.BigEndian.Uint16(got2[0:2]) != 222 {
		t.Fatal("cached answer must carry the new query ID")
	}
	if !bytes.Equal(got1[12:], got2[12:]) {
		t.Fatal("cached answer payload mismatch")
	}
	if !bytes.Equal(got2[len(got2)-4:], []byte{9, 9, 9, 9}) {
		t.Fatalf("wrong cached answer: %x", got2[len(got2)-4:])
	}
}

// Кэш принадлежит конкретной цепочке (конкретному резолверу): ответ одного
// индивидуального DNS не должен появляться в запросах другого.
func TestDNSChainCacheIsolatedPerChain(t *testing.T) {
	var aCalls, bCalls atomic.Int32
	chainA := udpChain([]string{"a"}, nil)
	chainA.exchangeFn = func(_ context.Context, _ dnsUpstream, query []byte) ([]byte, error) {
		aCalls.Add(1)
		return dnsAnswerA(query, 60, [4]byte{1, 1, 1, 1}), nil
	}
	chainB := udpChain([]string{"b"}, nil)
	chainB.exchangeFn = func(_ context.Context, _ dnsUpstream, query []byte) ([]byte, error) {
		bCalls.Add(1)
		return dnsAnswerA(query, 60, [4]byte{2, 2, 2, 2}), nil
	}
	query := dnsQueryA(7, "same.example")
	if _, err := chainA.resolve(context.Background(), query); err != nil {
		t.Fatal(err)
	}
	if _, err := chainA.resolve(context.Background(), query); err != nil {
		t.Fatal(err)
	}
	gotB, err := chainB.resolve(context.Background(), query)
	if err != nil {
		t.Fatal(err)
	}
	if aCalls.Load() != 1 {
		t.Fatalf("chain A asked %d times, want 1", aCalls.Load())
	}
	if bCalls.Load() != 1 {
		t.Fatalf("chain B asked %d times, want 1 (own cache must be empty)", bCalls.Load())
	}
	if !bytes.Equal(gotB[len(gotB)-4:], []byte{2, 2, 2, 2}) {
		t.Fatalf("chain B must answer from its own upstream, got %x", gotB[len(gotB)-4:])
	}
}

func TestDNSChainCacheTTLAndKey(t *testing.T) {
	query := dnsQueryA(1, "ttl.example")
	ok := dnsAnswerA(query, 30, [4]byte{5, 5, 5, 5})
	if got := dnsChainCacheTTL(ok); got != 30*time.Second {
		t.Fatalf("TTL = %v, want 30s", got)
	}
	// NXDOMAIN без записей кэшируется коротко (30 с), но кэшируется.
	nx := append([]byte(nil), query...)
	nx[2] |= 0x80
	nx[3] = 0x83 // QR + rcode 3
	if got := dnsChainCacheTTL(nx); got != 30*time.Second {
		t.Fatalf("NXDOMAIN TTL = %v, want 30s", got)
	}
	// NODATA без SOA — кэшировать нечего.
	nodata := append([]byte(nil), query...)
	nodata[2] |= 0x80
	nodata[3] = 0x80
	if got := dnsChainCacheTTL(nodata); got != 0 {
		t.Fatalf("NODATA TTL = %v, want 0 (не кэшируем)", got)
	}
	// Ключ зависит от имени/типа/класса, но не от ID и регистра.
	if dnsChainCacheKey(dnsQueryA(1, "A.example")) != dnsChainCacheKey(dnsQueryA(2, "a.EXAMPLE")) {
		t.Fatal("cache key must ignore query ID and letter case")
	}
	if dnsChainCacheKey(dnsQueryA(1, "a.example")) == dnsChainCacheKey(dnsQueryA(1, "b.example")) {
		t.Fatal("cache key must differ for different names")
	}
	if dnsChainCacheKey([]byte{1, 2, 3}) != "" {
		t.Fatal("unparseable query must have no cache key")
	}
}
