package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/header/parse"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// fakeTunDevice — подменный TUN: пишет всё, что стек отправляет приложению.
type fakeTunDevice struct {
	mu      sync.Mutex
	written [][]byte
}

func (f *fakeTunDevice) Read([]byte) (int, error) { return 0, context.Canceled }

func (f *fakeTunDevice) Write(b []byte) (int, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.written = append(f.written, append([]byte(nil), b...))
	return len(b), nil
}

func (f *fakeTunDevice) Close() error { return nil }

func (f *fakeTunDevice) packets() [][]byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([][]byte, len(f.written))
	copy(out, f.written)
	return out
}

// pseudoChecksum — TCP/UDP контрольная сумма с псевдозаголовком IPv4.
func pseudoChecksum(ipHdr, segment []byte) uint16 {
	var sum uint32
	// Псевдозаголовок: src (12..16) И dst (16..20) — оба адреса.
	for i := 0; i < 8; i += 2 {
		sum += uint32(binary.BigEndian.Uint16(ipHdr[12+i : 14+i]))
	}
	sum += uint32(ipHdr[9])
	sum += uint32(len(segment))
	for i := 0; i+1 < len(segment); i += 2 {
		sum += uint32(binary.BigEndian.Uint16(segment[i : i+2]))
	}
	if len(segment)%2 == 1 {
		sum += uint32(segment[len(segment)-1]) << 8
	}
	for sum > 0xffff {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}

// buildTestTCPSYN — валидный (с контрольными суммами) IPv4/TCP SYN:
// gvisor-форвардер проверяет контрольную сумму сегмента.
func buildTestTCPSYN(src, dst [4]byte, sport, dport uint16, seq uint32) []byte {
	pkt := make([]byte, 40)
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], 40)
	pkt[8] = 64
	pkt[9] = 6
	copy(pkt[12:16], src[:])
	copy(pkt[16:20], dst[:])
	binary.BigEndian.PutUint16(pkt[10:12], ipChecksum(pkt[:20]))
	binary.BigEndian.PutUint16(pkt[20:22], sport)
	binary.BigEndian.PutUint16(pkt[22:24], dport)
	binary.BigEndian.PutUint32(pkt[24:28], seq)
	pkt[32] = 0x50 // длина заголовка TCP — 5 слов
	pkt[33] = 0x02 // SYN
	binary.BigEndian.PutUint16(pkt[34:36], 65535)
	binary.BigEndian.PutUint16(pkt[36:38], pseudoChecksum(pkt[:20], pkt[20:]))
	return pkt
}

// buildTestIPFragment — непервый IP-фрагмент (offset > 0) без L4-заголовка.
func buildTestIPFragment(src, dst [4]byte, proto byte, offsetWords uint16) []byte {
	pkt := make([]byte, 28)
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], 28)
	pkt[6] = byte(offsetWords >> 8) // MF не ставим — последний фрагмент
	pkt[7] = byte(offsetWords)
	pkt[8] = 64
	pkt[9] = proto
	copy(pkt[12:16], src[:])
	copy(pkt[16:20], dst[:])
	binary.BigEndian.PutUint16(pkt[10:12], ipChecksum(pkt[:20]))
	return pkt
}

func newDirectExitTestEnv(t *testing.T) (*directExitRouter, *Dispatcher, *fakeTunDevice) {
	t.Helper()
	old := directExitEnabled.Load()
	directExitEnabled.Store(true)
	t.Cleanup(func() { directExitEnabled.Store(old) })

	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	d := NewDispatcherPendingTUN(ctx, NewStats())
	t.Cleanup(d.Shutdown)
	tun := &fakeTunDevice{}
	d.AttachTUN(tun)
	return &directExitRouter{
		flows:     map[directKey]*directFlow{},
		byOwner:   map[string]directKey{},
		fragFlows: map[directKey]directKey{},
	}, d, tun
}

func directExitTestSYN() []byte {
	return buildTestTCPSYN([4]byte{10, 7, 0, 2}, [4]byte{93, 184, 216, 34}, 41000, 443, 1000)
}

func TestDirectExitDisabledPassesThrough(t *testing.T) {
	directExitEnabled.Store(false)
	t.Cleanup(func() { directExitEnabled.Store(true) })
	r := &directExitRouter{
		flows:     map[directKey]*directFlow{},
		byOwner:   map[string]directKey{},
		fragFlows: map[directKey]directKey{},
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	d := NewDispatcherPendingTUN(ctx, NewStats())
	t.Cleanup(d.Shutdown)
	if r.route(d, directExitTestSYN()) {
		t.Fatal("выключенный роутер не должен перехватывать пакеты")
	}
	if len(r.flows) != 0 {
		t.Fatal("выключенный роутер не должен создавать потоки")
	}
}

func TestDirectExitPendingHoldsThenTunnel(t *testing.T) {
	r, d, _ := newDirectExitTestEnv(t)
	syn := directExitTestSYN()
	if !r.route(d, syn) {
		t.Fatal("первый пакет нового потока должен быть взят в обработку")
	}
	r.mu.Lock()
	if len(r.flows) != 1 {
		r.mu.Unlock()
		t.Fatal("ожидался один поток в таблице")
	}
	for _, f := range r.flows {
		if f.state != flowPending || len(f.held) != 1 {
			r.mu.Unlock()
			t.Fatalf("поток должен ждать ответа владельца: state=%v held=%d", f.state, len(f.held))
		}
	}
	r.mu.Unlock()

	// Kotlin ответил «не прямой» — пакеты уходят в туннель, поток больше
	// не перехватывается.
	r.answerOwner("1|tunnel")
	if r.route(d, syn) {
		t.Fatal("решённый в туннель поток должен уходить в dispatchPacket")
	}
	r.mu.Lock()
	for _, f := range r.flows {
		if f.state != flowTunnel {
			r.mu.Unlock()
			t.Fatalf("state = %v, want flowTunnel", f.state)
		}
	}
	r.mu.Unlock()
}

func TestDirectExitOwnerTimeoutFallsBackToTunnel(t *testing.T) {
	r, d, _ := newDirectExitTestEnv(t)
	if !r.route(d, directExitTestSYN()) {
		t.Fatal("первый пакет должен быть взят в обработку")
	}
	// Ответа от Kotlin не будет — по таймауту поток уходит в туннель.
	deadline := time.Now().Add(directExitOwnerTimeout + 500*time.Millisecond)
	for {
		r.mu.Lock()
		state := flowPending
		for _, f := range r.flows {
			state = f.state
		}
		r.mu.Unlock()
		if state == flowTunnel {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("поток не перешёл в туннель по таймауту ответа владельца")
		}
		time.Sleep(25 * time.Millisecond)
	}
	if r.route(d, directExitTestSYN()) {
		t.Fatal("после таймаута пакеты должны идти в dispatchPacket")
	}
}

func TestDirectExitDirectFlowAnswersWithSynAck(t *testing.T) {
	r, d, tun := newDirectExitTestEnv(t)
	syn := directExitTestSYN()
	if !r.route(d, syn) {
		t.Fatal("первый пакет должен быть взят в обработку")
	}
	// Все пакеты UID — «Только AdBlock»: поток уходит напрямую.
	r.answerOwner("1|direct")

	// gvisor-стек должен завершить рукопожатие с приложением: приходит SYN-ACK
	// с адресом сервера назначения — доказательство, что пакеты приложения
	// обрабатываются стеком, а не уходят через туннель.
	wantSrc := []byte{93, 184, 216, 34}
	wantDst := []byte{10, 7, 0, 2}
	deadline := time.Now().Add(3 * time.Second)
	for {
		found := false
		for _, p := range tun.packets() {
			if len(p) < 40 || p[0]>>4 != 4 || p[9] != 6 {
				continue
			}
			ihl := int(p[0]&0x0f) * 4
			if len(p) < ihl+20 {
				continue
			}
			flags := p[ihl+13]
			if flags&0x12 == 0x12 && // SYN+ACK
				string(p[12:16]) == string(wantSrc) &&
				string(p[16:20]) == string(wantDst) &&
				binary.BigEndian.Uint16(p[ihl:ihl+2]) == 443 && // sport — сервер
				binary.BigEndian.Uint16(p[ihl+2:ihl+4]) == 41000 { // dport — приложение
				found = true
				break
			}
		}
		if found {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("tun=%d inj=%d stackErr=%v first=% x %s",
				len(tun.packets()), r.injectCount.Load(), r.stackErr, firstTCPPacketHex(tun.packets()), r.failureReport())
		}
		time.Sleep(25 * time.Millisecond)
	}
}

// flowStatesLocked — состояния потоков для диагностики падения теста.
func (r *directExitRouter) flowStatesLocked() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	parts := make([]string, 0, len(r.flows))
	for k, f := range r.flows {
		parts = append(parts, fmt.Sprintf("%v=%d", k, f.state))
	}
	if len(parts) == 0 {
		return "flows=none"
	}
	return "flows[" + strings.Join(parts, ",") + "]"
}

// firstTCPPacketHex — hex первого TCP-пакета из TUN для диагностики фильтра.
func firstTCPPacketHex(packets [][]byte) string {
	for _, p := range packets {
		if len(p) >= 40 && p[0]>>4 == 4 && p[9] == 6 {
			n := len(p)
			if n > 60 {
				n = 60
			}
			return fmt.Sprintf("% x", p[:n])
		}
	}
	return "none"
}

// failureReport — компактный отчёт о месте гибели SYN: счётчик L4-отказов,
// срабатывания TCP-форвардера и результат парсинга пакета теми же
// функциями gvisor, что и боевой путь.
func (r *directExitRouter) failureReport() string {
	r.stackMu.Lock()
	st, serr := r.stack, r.stackErr
	r.stackMu.Unlock()
	if st == nil {
		return fmt.Sprintf("gvisor=not-created err=%v", serr)
	}
	s := st.s.Stats()
	msg := fmt.Sprintf("l4mal=%d fwdHits=%d %s",
		s.NICs.MalformedL4RcvdPackets.Value(), st.tcpFwdHits.Load(), synParseReport())
	if e, _ := st.tcpFwdErr.Load().(string); e != "" {
		msg += " fwdErr=" + e
	}
	return msg
}

// synParseReport прогоняет тестовый SYN через те же парсеры gvisor, что и
// боевой путь (parse.IPv4 → parse.TCP → header.TCPValid): если пакет
// неприемлем для стека, причина видна прямо в падении теста.
func synParseReport() string {
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(directExitTestSYN()),
	})
	defer pkt.DecRef()
	if !parse.IPv4(pkt) {
		return "synParse=ipv4-fail"
	}
	ih := header.IPv4(pkt.NetworkHeader().Slice())
	tcpOK := parse.TCP(pkt)
	th := header.TCP(pkt.TransportHeader().Slice())
	dataLen := pkt.Data().Size()
	if !tcpOK || len(th) < header.TCPMinimumSize {
		return fmt.Sprintf("synParse{ihl=%d total=%d proto=%d more=%v fragOff=%d tcpOK=%v hdrLen=%d dataLen=%d}",
			ih.HeaderLength(), ih.TotalLength(), ih.TransportProtocol(), ih.More(), ih.FragmentOffset(),
			tcpOK, len(pkt.TransportHeader().Slice()), dataLen)
	}
	off := int(th.DataOffset())
	csum, csumOK, ok := header.TCPValid(th, func() uint16 { return pkt.Data().Checksum() },
		uint16(dataLen), ih.SourceAddress(), ih.DestinationAddress(), pkt.RXChecksumValidated)
	return fmt.Sprintf("synParse{ihl=%d total=%d proto=%d more=%v fragOff=%d tcpOK=%v hdrLen=%d dataLen=%d off=%d csum=%#x csumOK=%v ok=%v rx=%v}",
		ih.HeaderLength(), ih.TotalLength(), ih.TransportProtocol(), ih.More(), ih.FragmentOffset(),
		tcpOK, len(pkt.TransportHeader().Slice()), dataLen, off, csum, csumOK, ok, pkt.RXChecksumValidated)
}

func TestDirectExitFragmentFollowsDirectFlow(t *testing.T) {
	r, d, _ := newDirectExitTestEnv(t)
	src := [4]byte{10, 7, 0, 2}
	dst := [4]byte{93, 184, 216, 34}
	// Непервый фрагмент без известного потока — в туннель.
	if r.route(d, buildTestIPFragment(src, dst, 6, 186)) {
		t.Fatal("чужой фрагмент не должен перехватываться")
	}
	// Поток стал прямым — его фрагменты идут в стек (там соберутся).
	if !r.route(d, directExitTestSYN()) {
		t.Fatal("первый пакет должен быть взят в обработку")
	}
	r.answerOwner("1|direct")
	if !r.route(d, buildTestIPFragment(src, dst, 6, 186)) {
		t.Fatal("фрагмент прямого потока должен уходить в стек")
	}
}

// Сервер закрыл соединение — приложение узнаёт сразу, а не когда закроет само.
func TestPipeHalfPassesServerClose(t *testing.T) {
	pair := func() (*net.TCPConn, *net.TCPConn) {
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer l.Close()
		a, err := net.Dial("tcp", l.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		b, err := l.Accept()
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { a.Close(); b.Close() })
		return a.(*net.TCPConn), b.(*net.TCPConn)
	}
	app, inner := pair()
	outer, server := pair()
	go pipeHalf(inner, outer)
	want := bytes.Repeat([]byte("ответ"), 40_000)
	go func() {
		_, _ = server.Write(want)
		_ = server.Close()
	}()
	_ = app.SetReadDeadline(time.Now().Add(5 * time.Second))
	got, err := io.ReadAll(app)
	if err != nil || !bytes.Equal(got, want) {
		t.Fatalf("получено %d из %d: %v", len(got), len(want), err)
	}
}
