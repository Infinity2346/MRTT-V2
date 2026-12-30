package main

import (
	"context"
	"encoding/binary"
	"testing"
	"time"
)

func ipv4Packet(proto byte, src, dst [4]byte, sport, dport uint16, size int) []byte {
	pkt := make([]byte, size)
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], uint16(size))
	pkt[8] = 64
	pkt[9] = proto
	copy(pkt[12:16], src[:])
	copy(pkt[16:20], dst[:])
	binary.BigEndian.PutUint16(pkt[20:22], sport)
	binary.BigEndian.PutUint16(pkt[22:24], dport)
	return pkt
}

func ipv6UDPPacket(sport, dport uint16, size int) []byte {
	pkt := make([]byte, size)
	pkt[0] = 0x60
	pkt[6] = 17
	pkt[8], pkt[24] = 0xfd, 0xfd
	pkt[23], pkt[39] = 1, 2
	binary.BigEndian.PutUint16(pkt[40:42], sport)
	binary.BigEndian.PutUint16(pkt[42:44], dport)
	return pkt
}

// routeSend executes the same non-blocking enqueue used by dispatcher.go.
func routeSend(p *flowPinner, ws []*WorkerSlot, pkt []byte, now int64) udpDispatch {
	kind, worker := p.route(ws, pkt, now)
	if kind == udpOrdered && worker != nil {
		if worker.enqueueOrdered(pkt) {
			return udpPinned
		}
		return udpUndecided
	}
	return kind
}

func newTestWorkers(n int) []*WorkerSlot {
	ws := make([]*WorkerSlot, n)
	for i := range ws {
		ws[i] = &WorkerSlot{ID: i, SendCh: make(chan []byte, 8), PrioCh: make(chan []byte, 4), OrderedCh: make(chan []byte, 8)}
	}
	return ws
}

func drain(ws []*WorkerSlot) {
	for _, w := range ws {
		for len(w.PrioCh) > 0 {
			<-w.PrioCh
		}
		for len(w.SendCh) > 0 {
			<-w.SendCh
		}
		for len(w.OrderedCh) > 0 {
			<-w.OrderedCh
		}
	}
}

func workerHolding(ws []*WorkerSlot) *WorkerSlot {
	for _, w := range ws {
		if len(w.PrioCh)+len(w.SendCh)+len(w.OrderedCh) > 0 {
			return w
		}
	}
	return nil
}

var (
	ipA = [4]byte{10, 70, 0, 2}
	ipB = [4]byte{8, 8, 8, 8}
)

func TestParseFlowKey(t *testing.T) {
	k, ok := parseFlowKey(ipv4Packet(17, ipA, ipB, 5000, 53, 60))
	if !ok || k.sport != 5000 || k.dport != 53 || k.src[0] != 10 || k.dst[0] != 8 || k.proto != 17 {
		t.Fatalf("ipv4 udp: ok=%v key=%+v", ok, k)
	}
	tcp, ok := parseFlowKey(ipv4Packet(6, ipA, ipB, 5000, 443, 60))
	if !ok || tcp.proto != 6 || tcp.sport != 5000 || tcp.dport != 443 {
		t.Fatalf("ipv4 tcp must have a flow key: ok=%v key=%+v", ok, tcp)
	}
	frag := ipv4Packet(17, ipA, ipB, 5000, 53, 60)
	frag[7] = 10 // fragment offset != 0: no UDP header here
	if _, ok := parseFlowKey(frag); ok {
		t.Fatal("non-first fragment must not be pinned")
	}
	firstFragment := ipv4Packet(17, ipA, ipB, 5000, 53, 60)
	firstFragment[6] = 0x20 // MF: later fragments do not have a UDP header.
	if _, ok := parseFlowKey(firstFragment); ok {
		t.Fatal("fragmented packet must not be pinned")
	}
	if _, ok := parseFlowKey(ipv4Packet(17, ipA, ipB, 1, 2, 24)[:22]); ok {
		t.Fatal("truncated packet must not be pinned")
	}
	k6, ok := parseFlowKey(ipv6UDPPacket(4000, 3478, 80))
	if !ok || k6.sport != 4000 || k6.dport != 3478 || k6.src[0] != 0xfd {
		t.Fatalf("ipv6 udp: ok=%v key=%+v", ok, k6)
	}
	if _, ok := parseFlowKey(nil); ok {
		t.Fatal("empty packet")
	}
}

func TestFlowPinnerKeepsFlowOnOneWorker(t *testing.T) {
	ws := newTestWorkers(4)
	var p flowPinner
	game := ipv4Packet(17, ipA, ipB, 40000, 27015, 120)

	if routeSend(&p, ws, game, 1) != udpPinned {
		t.Fatal("small UDP must be pinned")
	}
	first := workerHolding(ws)
	if first == nil || len(first.PrioCh) != 1 {
		t.Fatal("pinned packet must go to the priority channel")
	}
	for i := 0; i < 20; i++ {
		drain(ws)
		if routeSend(&p, ws, game, int64(2+i)) != udpPinned {
			t.Fatal("send failed")
		}
		if got := workerHolding(ws); got != first {
			t.Fatalf("packet %d went to worker %d, flow pinned to %d", i, got.ID, first.ID)
		}
	}
}

func TestFlowPinnerSpreadsNewFlows(t *testing.T) {
	ws := newTestWorkers(4)
	var p flowPinner
	used := map[int]bool{}
	for port := uint16(1); port <= 4; port++ {
		drain(ws)
		if routeSend(&p, ws, ipv4Packet(17, ipA, ipB, port, 9999, 100), 1) != udpPinned {
			t.Fatal("send failed")
		}
		used[workerHolding(ws).ID] = true
	}
	if len(used) != 4 {
		t.Fatalf("4 idle workers, 4 new flows: used workers %v", used)
	}
}

func TestFlowPinnerSkipsLargeUDPAndPinsTCP(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	if routeSend(&p, ws, ipv4Packet(17, ipA, ipB, 1, 8443, pinnedUDPMax+1), 1) != udpBulk {
		t.Fatal("large non-QUIC UDP must use chunk dispatch")
	}
	if routeSend(&p, ws, ipv4Packet(6, ipA, ipB, 1, 443, 100), 1) != udpPinned {
		t.Fatal("TCP must use ordered flow dispatch")
	}
	if routeSend(&p, nil, ipv4Packet(17, ipA, ipB, 1, 53, 60), 1) != udpUndecided {
		t.Fatal("no workers")
	}
}

func TestFlowPinnerKeepsTCPPacketsInOneOrderedQueue(t *testing.T) {
	ws := newTestWorkers(3)
	var p flowPinner
	var chosen *WorkerSlot
	for i, size := range []int{52, 1300, 52, 1300, 52} {
		pkt := ipv4Packet(6, ipA, ipB, 50000, 443, size)
		if got := routeSend(&p, ws, pkt, int64(i+1)); got != udpPinned {
			t.Fatalf("TCP packet %d was not pinned: %v", i, got)
		}
		worker := workerHolding(ws)
		if chosen == nil {
			chosen = worker
		} else if worker != chosen {
			t.Fatalf("TCP flow moved from worker %d to %d", chosen.ID, worker.ID)
		}
		if len(chosen.PrioCh) != 0 || len(chosen.SendCh) != 0 {
			t.Fatal("TCP packet must use only the ordered OrderedCh")
		}
		got := <-chosen.OrderedCh
		if len(got) != size {
			t.Fatalf("packet %d changed size: got=%d want=%d", i, len(got), size)
		}
	}
}

func TestFlowPinnerKeepsLargeQUICFlowOnOneWorker(t *testing.T) {
	ws := newTestWorkers(3)
	var p flowPinner
	pkt := ipv4Packet(17, ipA, ipB, 50000, 443, pinnedUDPMax+500)
	var chosen *WorkerSlot
	for i := 0; i < 100; i++ {
		if got := routeSend(&p, ws, pkt, int64(i+1)); got != udpPinned {
			t.Fatalf("QUIC packet %d was striped instead of pinned: %v", i, got)
		}
		worker := workerHolding(ws)
		if chosen == nil {
			chosen = worker
		} else if worker != chosen {
			t.Fatal("one QUIC flow was sent through different workers")
		}
		drain(ws)
	}
}

func TestFlowPinnerRepinsWhenWorkerGone(t *testing.T) {
	ws := newTestWorkers(3)
	var p flowPinner
	pkt := ipv4Packet(17, ipA, ipB, 1234, 53, 80)
	routeSend(&p, ws, pkt, 1)
	gone := workerHolding(ws)
	drain(ws)

	var rest []*WorkerSlot
	for _, w := range ws {
		if w != gone {
			rest = append(rest, w)
		}
	}
	if routeSend(&p, rest, pkt, 2) != udpPinned {
		t.Fatal("send after worker removal failed")
	}
	if got := workerHolding(rest); got == nil {
		t.Fatal("flow was not re-pinned to a live worker")
	}
	if len(gone.PrioCh)+len(gone.SendCh)+len(gone.OrderedCh) != 0 {
		t.Fatal("packet sent to an unregistered worker")
	}
}

func TestFlowPinnerMovesOffOverloadedWorker(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	pkt := ipv4Packet(17, ipA, ipB, 1, 53, 80)
	routeSend(&p, ws, pkt, 1)
	pinned := workerHolding(ws)
	for len(pinned.PrioCh) < cap(pinned.PrioCh) {
		pinned.PrioCh <- pkt
	}
	for len(pinned.SendCh) < cap(pinned.SendCh) {
		pinned.SendCh <- pkt
	}
	if routeSend(&p, ws, pkt, 2) != udpPinned {
		t.Fatal("must move to the free worker instead of dropping")
	}
	other := ws[0]
	if other == pinned {
		other = ws[1]
	}
	if len(other.PrioCh) != 1 {
		t.Fatal("packet did not move to the free worker")
	}
}

func TestFlowPinnerForgetsIdleFlows(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	routeSend(&p, ws, ipv4Packet(17, ipA, ipB, 1, 53, 80), 0)
	routeSend(&p, ws, ipv4Packet(17, ipA, ipB, 2, 53, 80), pinnedFlowIdleMS+pinnedSweepEveryMS+1)
	if len(p.flows) != 1 {
		t.Fatalf("idle flow not swept: %d flows", len(p.flows))
	}
}

func TestFlowPinnerStripesSustainedSmallPacketsAndRepinsAfterQuiet(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	voice := ipv4Packet(17, ipA, ipB, 1, 5000, 100)
	bulk := ipv4Packet(17, ipA, ipB, 2, 5000, 100)
	for i := 0; i < pinnedBurstBytes/len(bulk); i++ {
		if routeSend(&p, ws, bulk, 1) != udpPinned {
			t.Fatal("expected low-latency path within burst allowance")
		}
		drain(ws)
	}
	if got := routeSend(&p, ws, bulk, 1); got != udpBulk {
		t.Fatalf("sustained small UDP: got %v, want chunk dispatch", got)
	}
	if routeSend(&p, ws, voice, 1) != udpPinned {
		t.Fatal("one busy flow must not penalize another flow")
	}
	if routeSend(&p, ws, bulk, 300) != udpPinned {
		t.Fatal("flow should regain affinity once the backlog drains")
	}
}

func TestFlowPinnerKeepsLargeQUICOutOfPrioCh(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	pkt := ipv4Packet(17, ipA, ipB, 50000, 443, pinnedUDPMax+500)
	if got := routeSend(&p, ws, pkt, 1); got != udpPinned {
		t.Fatalf("expected QUIC packet to be pinned, got %v", got)
	}
	w := workerHolding(ws)
	if len(w.PrioCh) != 0 {
		t.Fatalf("large QUIC packet must not enter PrioCh, got %d", len(w.PrioCh))
	}
	if len(w.OrderedCh) != 1 || len(w.SendCh) != 0 {
		t.Fatalf("large QUIC packet expected in OrderedCh, got ordered=%d send=%d", len(w.OrderedCh), len(w.SendCh))
	}
}

func TestFlowPinnerOrderedOverflowDoesNotMoveFlow(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	pkt := ipv4Packet(6, ipA, ipB, 50000, 443, 1300)
	if got := routeSend(&p, ws, pkt, 1); got != udpPinned {
		t.Fatalf("first TCP packet was not pinned: %v", got)
	}
	chosen := workerHolding(ws)
	if chosen == nil {
		t.Fatal("no worker holding the first TCP packet")
	}
	for len(chosen.OrderedCh) < cap(chosen.OrderedCh) {
		chosen.OrderedCh <- pkt
	}
	if got := routeSend(&p, ws, pkt, 2); got != udpUndecided {
		t.Fatalf("full ordered queue should drop, got %v", got)
	}
	key, ok := parseFlowKey(pkt)
	if !ok || p.orderedFlows[key].worker != chosen {
		t.Fatal("overflow moved the flow to another worker")
	}
	for _, w := range ws {
		if w != chosen && len(w.OrderedCh) != 0 {
			t.Fatal("overflow packet was sent to another worker")
		}
	}
}

func TestFlowPinnerRetainsOrderedFlowWithQueuedPackets(t *testing.T) {
	ws := newTestWorkers(2)
	var p flowPinner
	pkt := ipv4Packet(6, ipA, ipB, 50000, 443, 1300)
	if got := routeSend(&p, ws, pkt, 1); got != udpPinned {
		t.Fatalf("first TCP packet was not pinned: %v", got)
	}
	key, _ := parseFlowKey(pkt)
	chosen := p.orderedFlows[key].worker
	if chosen == nil || len(chosen.OrderedCh) == 0 {
		t.Fatal("test requires a packet waiting in the ordered queue")
	}

	// The application flow is idle long enough for a sweep, but the old queue
	// is not empty. The flow must retain its worker rather than overtaking the
	// queued packet on a different relay.
	later := int64(pinnedFlowIdleMS + pinnedSweepEveryMS + 1)
	if got := routeSend(&p, ws, pkt, later); got != udpPinned {
		t.Fatalf("second TCP packet was not pinned: %v", got)
	}
	if p.orderedFlows[key].worker != chosen {
		t.Fatal("idle sweep moved a flow with packets still queued")
	}
}

func TestNewDispatcherPendingTUNInitializesClock(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	d := NewDispatcherPendingTUN(ctx, &Stats{})
	defer d.Shutdown()
	if d.started.IsZero() {
		t.Fatal("NewDispatcherPendingTUN must initialize started timestamp")
	}
}

func TestSilentWorkerGetsNoTraffic(t *testing.T) {
	workers := make([]*WorkerSlot, 3)
	for i := range workers {
		workers[i] = &WorkerSlot{ID: i, SendCh: make(chan []byte, 64), PrioCh: make(chan []byte, 64), OrderedCh: make(chan []byte, 64)}
	}
	var p flowPinner
	key := flowKey{proto: 6, sport: 1, dport: 2}
	pinned := p.orderedWorker(workers, key, 1, 100)
	pinned.suspect.Store(true)
	moved := p.orderedWorker(workers, key, 2, 100)
	if moved == pinned {
		t.Fatal("a TCP flow stayed on a worker that stopped answering")
	}
	if again := p.orderedWorker(workers, key, 3, 100); again != moved {
		t.Fatal("the flow must settle on its new worker")
	}

	d := &Dispatcher{workers: workers, started: time.Now(), stats: &Stats{}}
	for i := 0; i < 90; i++ {
		d.dispatchPacket(make([]byte, 60+i%2*400))
	}
	if n := len(pinned.SendCh) + len(pinned.PrioCh); n != 0 {
		t.Fatalf("%d packets were queued on the silent worker", n)
	}

	// Молчат все — это обрыв сети: потоки остаются на своих местах.
	for _, w := range workers {
		w.suspect.Store(true)
	}
	if p.orderedWorker(workers, key, 4, 100) != moved {
		t.Fatal("a common outage must not reshuffle flows")
	}
}
