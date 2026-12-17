package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"sync"
	"testing"
	"time"
)

func TestAdblockAnswerOwnerParsesOptionalAppDNS(t *testing.T) {
	chLegacy := make(chan dnsOwnerInfo, 1)
	chApp := make(chan dnsOwnerInfo, 1)
	chCustom := make(chan dnsOwnerInfo, 1)

	ownerMu.Lock()
	ownerPending[9001] = chLegacy
	ownerPending[9002] = chApp
	ownerPending[9003] = chCustom
	ownerMu.Unlock()

	t.Cleanup(func() {
		ownerMu.Lock()
		delete(ownerPending, 9001)
		delete(ownerPending, 9002)
		delete(ownerPending, 9003)
		ownerMu.Unlock()
	})

	adblockAnswerOwner("9001|1")
	adblockAnswerOwner("9002|0|xbox")
	adblockAnswerOwner("9003|1|custom:9.9.9.9,https://dns.google/dns-query")

	got1 := <-chLegacy
	if !got1.wantsFilter || got1.dnsArg != "" {
		t.Fatalf("legacy answer mismatch: %+v", got1)
	}
	got2 := <-chApp
	if got2.wantsFilter || got2.dnsArg != "xbox" {
		t.Fatalf("app dns answer mismatch: %+v", got2)
	}
	got3 := <-chCustom
	if !got3.wantsFilter || got3.dnsArg != "custom:9.9.9.9,https://dns.google/dns-query" {
		t.Fatalf("custom dns answer mismatch: %+v", got3)
	}
}

func TestBuildAppDNSUpstreamsSkipsISPBackup(t *testing.T) {
	netDNS := []string{"192.0.2.53:53"}

	xbox := buildAppDNSUpstreams("xbox", netDNS)
	if len(xbox) != 2 || xbox[0].addr != "111.88.96.54:53" || xbox[1].addr != "111.88.96.55:53" {
		t.Fatalf("xbox upstreams mismatch: %+v", xbox)
	}
	for _, u := range xbox {
		if u.network || u.backup {
			t.Fatalf("explicit per-app DNS must not append ISP backup: %+v", xbox)
		}
	}

	doh := buildAppDNSUpstreams("doh-xbox", netDNS)
	if len(doh) != 1 || doh[0].kind != "doh" || doh[0].addr != "https://xbox-dns.ru/dns-query" {
		t.Fatalf("doh-xbox upstreams mismatch: %+v", doh)
	}

	op := buildAppDNSUpstreams("operator", netDNS)
	if len(op) < 1 || !op[0].network || op[0].addr != "192.0.2.53:53" {
		t.Fatalf("operator should keep network DNS first: %+v", op)
	}

	opEmpty := buildAppDNSUpstreams("operator", nil)
	if len(opEmpty) != 2 || opEmpty[0].addr != "77.88.8.8:53" {
		t.Fatalf("operator without network DNS should fall back to Yandex: %+v", opEmpty)
	}
}

func TestIsPrivateOrLocalDNSAddr(t *testing.T) {
	for _, addr := range []string{
		"127.0.0.1:53",
		"[::1]:53",
		"10.0.0.1:53",
		"172.16.0.5:53",
		"192.168.1.1:53",
		"100.64.0.1:53",
		"169.254.1.1:53",
		"[::ffff:192.168.1.1]:53",
	} {
		if !isPrivateOrLocalDNSAddr(addr) {
			t.Errorf("expected %q to be treated as private/local", addr)
		}
	}
	for _, addr := range []string{
		"111.88.96.54:53",
		"83.220.169.155:53",
		"77.88.8.8:53",
		"1.1.1.1:53",
		"xbox-dns.ru:443",
	} {
		if isPrivateOrLocalDNSAddr(addr) {
			t.Errorf("expected %q to be treated as public", addr)
		}
	}
}

func TestBuildDNSReplyPacketAndTruncation(t *testing.T) {
	src := [4]byte{10, 77, 0, 2}
	dst := [4]byte{1, 1, 1, 1}
	q := buildTestDNSQuery("gemini.google.com", 0x4242, src, dst, 54321, 0)
	resp := (&fakeDNS{ip: net.ParseIP("203.0.113.7").To4(), mode: "answer"}).reply(q[28:])

	pkt := buildDNSReplyPacket(q, resp, 1252)
	if pkt == nil {
		t.Fatal("expected non-nil DNS reply packet")
	}
	if !bytes.Equal(pkt[12:16], dst[:]) || !bytes.Equal(pkt[16:20], src[:]) {
		t.Fatalf("expected swapped IPs, got src=%v dst=%v", pkt[12:16], pkt[16:20])
	}
	if binary.BigEndian.Uint16(pkt[20:22]) != 53 || binary.BigEndian.Uint16(pkt[22:24]) != 54321 {
		t.Fatalf("expected swapped ports, got %d -> %d",
			binary.BigEndian.Uint16(pkt[20:22]), binary.BigEndian.Uint16(pkt[22:24]))
	}
	if ipChecksum(pkt[:20]) != 0 {
		t.Fatal("invalid IPv4 header checksum")
	}
	if !bytes.Equal(pkt[28:], resp) {
		t.Fatal("DNS payload mismatch")
	}

	// Слишком длинный ответ должен урезаться до заголовка + вопроса с флагом TC.
	huge := make([]byte, 2000)
	copy(huge, resp)
	trunc := buildDNSReplyPacket(q, huge, 512)
	if trunc == nil || len(trunc) > 28+512 {
		t.Fatalf("truncated reply invalid length: %v", len(trunc))
	}
	if trunc[30]&0x02 == 0 {
		t.Fatal("expected TC flag set on truncated reply")
	}
	if binary.BigEndian.Uint16(trunc[32:34]) != 1 ||
		binary.BigEndian.Uint16(trunc[34:36]) != 0 ||
		binary.BigEndian.Uint16(trunc[36:38]) != 0 ||
		binary.BigEndian.Uint16(trunc[38:40]) != 0 {
		t.Fatal("expected QDCOUNT=1 and AN/NS/AR=0 on truncated reply")
	}

	sf := buildDNSServFailPacket(q)
	if sf == nil || sf[31]&0x0f != 2 || ipChecksum(sf[:20]) != 0 {
		t.Fatalf("expected valid SERVFAIL reply")
	}
}

func TestResolvePerAppDNSRoutingAndFailClosed(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	overrideSrv := startFakeDNS(t, "answer", "203.0.113.42")
	ispSrv := startFakeDNS(t, "answer", "198.51.100.9")
	lanSrv := startFakeDNS(t, "answer", "192.168.1.99")
	refusedSrv := startFakeDNS(t, "refused", "0.0.0.0")

	setAppDNSNetworkServers([]string{"192.0.2.53:53"})
	t.Cleanup(func() { setAppDNSNetworkServers(nil) })

	type dialRecord struct {
		addr   string
		direct bool
	}
	var mu sync.Mutex
	var calls []dialRecord

	d := NewDispatcherPendingTUN(ctx, NewStats())
	defer d.Shutdown()
	d.tunMTU.Store(1350)
	d.appDNSDial = func(ctx context.Context, proto, addr string, direct bool) (net.Conn, error) {
		mu.Lock()
		calls = append(calls, dialRecord{addr: addr, direct: direct})
		mu.Unlock()
		var target string
		switch addr {
		case "111.88.96.54:53":
			target = overrideSrv.addr()
		case "192.0.2.53:53":
			target = ispSrv.addr()
		case "192.168.1.53:53":
			target = lanSrv.addr()
		case "198.18.0.1:53":
			target = refusedSrv.addr()
		default:
			t.Errorf("unexpected dial addr %q (direct=%v)", addr, direct)
			target = refusedSrv.addr()
		}
		var dialer net.Dialer
		return dialer.DialContext(ctx, proto, target)
	}

	q := buildTestDNSQuery("gemini.google.com", 0x1111, [4]byte{10, 77, 0, 2}, [4]byte{1, 1, 1, 1}, 50100, 0)

	// 1. Xbox DNS (публичный) должен идти через туннель (direct=false).
	reply := d.resolvePerAppDNS(q, "xbox")
	if reply == nil || len(reply) < 32 || !bytes.Equal(reply[len(reply)-4:], []byte{203, 0, 113, 42}) {
		t.Fatalf("expected 203.0.113.42 from xbox override, got %x", reply)
	}

	// 2. Операторский DNS (-dns-fallback, даже с публичным IP) идёт напрямую (direct=true).
	opReply := d.resolvePerAppDNS(q, "operator")
	if opReply == nil || !bytes.Equal(opReply[len(opReply)-4:], []byte{198, 51, 100, 9}) {
		t.Fatalf("expected 198.51.100.9 from operator DNS, got %x", opReply)
	}

	// 3. Локальный LAN DNS (192.168.1.53) идёт напрямую (direct=true).
	lanReply := d.resolvePerAppDNS(q, "custom:192.168.1.53")
	if lanReply == nil || !bytes.Equal(lanReply[len(lanReply)-4:], []byte{192, 168, 1, 99}) {
		t.Fatalf("expected 192.168.1.99 from LAN DNS, got %x", lanReply)
	}

	mu.Lock()
	snapshot := append([]dialRecord(nil), calls...)
	mu.Unlock()
	want := []dialRecord{
		{addr: "111.88.96.54:53", direct: false},
		{addr: "192.0.2.53:53", direct: true},
		{addr: "192.168.1.53:53", direct: true},
	}
	if len(snapshot) != len(want) {
		t.Fatalf("dial calls = %+v, want %+v", snapshot, want)
	}
	for i := range want {
		if snapshot[i] != want[i] {
			t.Errorf("call %d = %+v, want %+v", i, snapshot[i], want[i])
		}
	}

	// 4. При отказе выбранного DNS возвращается SERVFAIL, без отката на ISP DNS.
	ispBefore := ispSrv.count.Load()
	failReply := d.resolvePerAppDNS(q, "custom:198.18.0.1")
	if failReply == nil || failReply[31]&0x0f != 2 {
		t.Fatalf("expected SERVFAIL on refused override, got %x", failReply)
	}
	if ispSrv.count.Load() != ispBefore {
		t.Fatal("failed override must not fall back to ISP DNS")
	}

	// 5. Без активного httpProxy публичный override не утекает напрямую.
	dNoProxy := NewDispatcherPendingTUN(ctx, NewStats())
	defer dNoProxy.Shutdown()
	noProxyReply := dNoProxy.resolvePerAppDNS(q, "xbox")
	if noProxyReply == nil || noProxyReply[31]&0x0f != 2 {
		t.Fatalf("expected SERVFAIL when tunnel proxy is absent, got %x", noProxyReply)
	}
}

// Ответ владельца UDP-сокета приходит с задержкой (inet_diag на Android):
// старый таймаут 150 мс обрывал ожидание при загруженном потоке логов, и
// переопределение DNS приложения молча откатывалось в DNS туннеля.
// Новый бюджет 400 мс должен принять ответ, отданный через 250 мс.
func TestQueryDNSOwnerAcceptsDelayedAnswer(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()

	// queryDNSOwner читает только поля IP/UDP заголовка.
	pkt := make([]byte, 40)
	pkt[0] = 0x45
	pkt[9] = 17 // UDP
	copy(pkt[12:16], []byte{10, 0, 0, 2})
	copy(pkt[16:20], []byte{1, 1, 1, 1})
	binary.BigEndian.PutUint16(pkt[20:22], 12345)
	binary.BigEndian.PutUint16(pkt[22:24], 53)

	ownerMu.Lock()
	before := make(map[uint64]bool, len(ownerPending))
	for key := range ownerPending {
		before[key] = true
	}
	ownerMu.Unlock()

	type result struct {
		info dnsOwnerInfo
		ok   bool
	}
	done := make(chan result, 1)
	go func() {
		info, ok := queryDNSOwner(ctx, pkt)
		done <- result{info, ok}
	}()

	var id uint64
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		ownerMu.Lock()
		for key := range ownerPending {
			if !before[key] {
				id = key
			}
		}
		ownerMu.Unlock()
		if id != 0 {
			break
		}
		time.Sleep(2 * time.Millisecond)
	}
	if id == 0 {
		t.Fatal("запрос DNS_OWNER не зарегистрировался в ownerPending")
	}

	time.Sleep(250 * time.Millisecond)
	adblockAnswerOwner(fmt.Sprintf("%d|0|xbox", id))

	res := <-done
	if !res.ok || res.info.dnsArg != "xbox" {
		t.Fatalf("delayed owner answer mismatch: ok=%v info=%+v", res.ok, res.info)
	}
}
