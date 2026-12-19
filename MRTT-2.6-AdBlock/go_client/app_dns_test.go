package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"os"
	"path/filepath"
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

func TestAdBlockCommandTogglesRunningFilter(t *testing.T) {
	path := filepath.Join(t.TempDir(), "adblock.list")
	if err := os.WriteFile(path, []byte("blocked.example\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	filter := NewAdFilter(path, true)
	previous := adFilter
	adFilter = filter
	t.Cleanup(func() { adFilter = previous })

	query := buildTestDNSQuery("blocked.example", 0x4242, [4]byte{10, 0, 0, 2}, [4]byte{1, 1, 1, 1}, 53000, 0)
	adblockSetEnabled(true)
	if end, blocked := filter.BlockedEnd(query); !blocked || end == 0 {
		t.Fatal("ADBLOCK_ON did not enable the running filter")
	}
	adblockSetEnabled(false)
	if _, blocked := filter.BlockedEnd(query); blocked {
		t.Fatal("ADBLOCK_OFF left the running filter enabled")
	}
	adblockSetEnabled(true)
	if _, blocked := filter.BlockedEnd(query); !blocked {
		t.Fatal("ADBLOCK_ON did not restore the running filter")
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

func TestBuildDNSReplyPacketsAndFragmentation(t *testing.T) {
	src := [4]byte{10, 77, 0, 2}
	dst := [4]byte{1, 1, 1, 1}
	q := buildTestDNSQuery("gemini.google.com", 0x4242, src, dst, 54321, 0)
	resp := (&fakeDNS{ip: net.ParseIP("203.0.113.7").To4(), mode: "answer"}).reply(q[28:])

	pkts := buildDNSReplyPackets(q, resp, 1252)
	if len(pkts) != 1 {
		t.Fatalf("expected single reply packet, got %d", len(pkts))
	}
	pkt := pkts[0]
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

	// Слишком длинный ответ уходит IP-фрагментами, а не обрезается с TC:
	// приложение должно получить ответ целиком, оставаясь на UDP.
	huge := make([]byte, 2000)
	copy(huge, resp)
	frags := buildDNSReplyPackets(q, huge, 512)
	if len(frags) < 2 {
		t.Fatalf("expected multiple fragments, got %d", len(frags))
	}
	var reassembled []byte
	var idSeen uint16
	expectedOff := 0
	for i, f := range frags {
		if len(f) > 20+512 {
			t.Fatalf("fragment %d too big: %d", i, len(f))
		}
		if f[6]&0x40 != 0 {
			t.Fatal("DF must be clear on fragments")
		}
		off := (int(f[6]&0x1f)<<8 | int(f[7])) * 8
		if off != expectedOff {
			t.Fatalf("fragment %d offset %d, want %d", i, off, expectedOff)
		}
		mf := f[6]&0x20 != 0
		if i < len(frags)-1 && !mf {
			t.Fatalf("fragment %d must have MF set", i)
		}
		if i == len(frags)-1 && mf {
			t.Fatal("last fragment must not have MF")
		}
		if i == 0 {
			idSeen = binary.BigEndian.Uint16(f[4:6])
		} else if binary.BigEndian.Uint16(f[4:6]) != idSeen {
			t.Fatal("all fragments must share one IP ID")
		}
		if f[9] != 17 {
			t.Fatal("fragments must carry UDP protocol")
		}
		if ipChecksum(f[:20]) != 0 {
			t.Fatalf("fragment %d has invalid header checksum", i)
		}
		if !bytes.Equal(f[12:16], dst[:]) || !bytes.Equal(f[16:20], src[:]) {
			t.Fatalf("fragment %d has wrong IPs", i)
		}
		reassembled = append(reassembled, f[20:]...)
		expectedOff += len(f) - 20
	}
	if len(reassembled) != 8+len(huge) {
		t.Fatalf("reassembled length %d, want %d", len(reassembled), 8+len(huge))
	}
	if binary.BigEndian.Uint16(reassembled[4:6]) != uint16(8+len(huge)) {
		t.Fatal("UDP length in reassembled datagram is wrong")
	}
	if !bytes.Equal(reassembled[8:], huge) {
		t.Fatal("reassembled DNS payload mismatch")
	}

	sf := buildDNSServFailPacket(q)
	if sf == nil || sf[31]&0x0f != 2 || ipChecksum(sf[:20]) != 0 {
		t.Fatalf("expected valid SERVFAIL reply")
	}
}

// mustSingleDNSReply — для ответов, которые гарантированно помещаются в MTU.
func mustSingleDNSReply(t *testing.T, pkts [][]byte) []byte {
	t.Helper()
	if len(pkts) != 1 {
		t.Fatalf("expected exactly one reply packet, got %d", len(pkts))
	}
	return pkts[0]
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
	reply := mustSingleDNSReply(t, d.resolvePerAppDNS(q, "xbox"))
	if reply == nil || len(reply) < 32 || !bytes.Equal(reply[len(reply)-4:], []byte{203, 0, 113, 42}) {
		t.Fatalf("expected 203.0.113.42 from xbox override, got %x", reply)
	}

	// 2. Операторский DNS (-dns-fallback, даже с публичным IP) идёт напрямую (direct=true).
	opReply := mustSingleDNSReply(t, d.resolvePerAppDNS(q, "operator"))
	if opReply == nil || !bytes.Equal(opReply[len(opReply)-4:], []byte{198, 51, 100, 9}) {
		t.Fatalf("expected 198.51.100.9 from operator DNS, got %x", opReply)
	}

	// 3. Локальный LAN DNS (192.168.1.53) идёт напрямую (direct=true).
	lanReply := mustSingleDNSReply(t, d.resolvePerAppDNS(q, "custom:192.168.1.53"))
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
	failReply := mustSingleDNSReply(t, d.resolvePerAppDNS(q, "custom:198.18.0.1"))
	if failReply == nil || failReply[31]&0x0f != 2 {
		t.Fatalf("expected SERVFAIL on refused override, got %x", failReply)
	}
	if ispSrv.count.Load() != ispBefore {
		t.Fatal("failed override must not fall back to ISP DNS")
	}

	// 5. Без активного httpProxy публичный override не утекает напрямую.
	dNoProxy := NewDispatcherPendingTUN(ctx, NewStats())
	defer dNoProxy.Shutdown()
	noProxyReply := mustSingleDNSReply(t, dNoProxy.resolvePerAppDNS(q, "xbox"))
	if noProxyReply == nil || noProxyReply[31]&0x0f != 2 {
		t.Fatalf("expected SERVFAIL when tunnel proxy is absent, got %x", noProxyReply)
	}
}

// Ответ владельца UDP-сокета приходит с задержкой (inet_diag на Android):
// старый таймаут 400 мс обрывал ожидание при загруженном потоке логов, и
// переопределение DNS приложения молча откатывалось в DNS туннеля.
// Ответ через 600 мс должен попасть в увеличенный бюджет 1,5 с.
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

	time.Sleep(600 * time.Millisecond)
	adblockAnswerOwner(fmt.Sprintf("%d|0|xbox", id))

	res := <-done
	if !res.ok || res.info.dnsArg != "xbox" {
		t.Fatalf("delayed owner answer mismatch: ok=%v info=%+v", res.ok, res.info)
	}
}

func TestZeroDNSResponseTTLs(t *testing.T) {
	// Build a minimal DNS response with 1 A record (TTL=300) and 1 OPT record (TTL=0x00008000).
	msg := []byte{
		0x12, 0x34, 0x81, 0x80, // ID, Flags (QR=1, RD=1, RA=1)
		0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, // QD=1, AN=1, NS=0, AR=1
		// Question: a.b IN A
		1, 'a', 1, 'b', 0, 0x00, 0x01, 0x00, 0x01,
		// Answer: ptr 0xc00c, Type A, Class IN, TTL=300 (0x0000012c), RDLEN=4, 1.2.3.4
		0xc0, 0x0c, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x01, 0x2c, 0x00, 0x04, 1, 2, 3, 4,
		// Additional: root 0x00, Type OPT (41), UDP size 1232, ExtRCODE/Flags=0x00008000, RDLEN=0
		0x00, 0x00, 0x29, 0x04, 0xd0, 0x00, 0x00, 0x80, 0x00, 0x00, 0x00,
	}
	if !zeroDNSResponseTTLs(msg) {
		t.Fatal("expected A record TTL to be zeroed")
	}
	// A record TTL offset: 12 + 9 (question) + 6 = 27..31
	if msg[27] != 0 || msg[28] != 0 || msg[29] != 0 || msg[30] != 0 {
		t.Fatalf("A record TTL was not zeroed: %x", msg[27:31])
	}
	// OPT record flags at offset: 37 + 5 = 42..46 must be preserved
	if msg[44] != 0x80 {
		t.Fatalf("OPT record flags were corrupted: %x", msg[42:46])
	}
}
