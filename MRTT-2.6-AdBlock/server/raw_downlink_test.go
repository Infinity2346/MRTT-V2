package main

import (
	"encoding/binary"
	"testing"
	"time"
)

func testDownlinkWorkers(ages ...time.Duration) (*rawRouter, []*downlinkWorker) {
	now := time.Now()
	workers := make([]*downlinkWorker, len(ages))
	for i, age := range ages {
		workers[i] = &downlinkWorker{
			sendCh:    make(chan []byte, 16),
			prioCh:    make(chan []byte, 16),
			orderedCh: make(chan []byte, 16),
		}
		workers[i].noteRx(now.Add(-age))
	}
	r := &rawRouter{sessions: map[string]*rawClientSessions{"10.0.0.2": {workers: append([]*downlinkWorker(nil), workers...)}}}
	return r, workers
}

// После сна клиент поднимает новые потоки, а старые, умершие без
// DISCONNECT_RAW, ещё висят до idleTimeout: downlink на них идти не должен.
func TestRawDownlinkSkipsSilentWorkers(t *testing.T) {
	r, workers := testDownlinkWorkers(2*time.Minute, time.Second, 45*time.Second, 2*time.Second)
	for i := 0; i < 1000; i++ {
		w := r.pickDownlinkConn("10.0.0.2", 1400)
		if w == workers[0] || w == workers[2] {
			t.Fatalf("packet %d went to a silent worker", i)
		}
	}
}

// Молчат все (телефон спит): пакеты идут по кругу, как раньше.
func TestRawDownlinkAllSilentKeepsRoundRobin(t *testing.T) {
	r, workers := testDownlinkWorkers(time.Minute, time.Minute)
	seen := map[*downlinkWorker]bool{}
	for i := 0; i < 200; i++ {
		seen[r.pickDownlinkConn("10.0.0.2", 60)] = true
	}
	if !seen[workers[0]] || !seen[workers[1]] {
		t.Fatal("all-silent client must still get downlink on every worker")
	}
}

func TestRawDownlinkSpreadsOverLiveWorkers(t *testing.T) {
	r, workers := testDownlinkWorkers(time.Second, 3*time.Second, 5*time.Second)
	seen := map[*downlinkWorker]int{}
	for i := 0; i < 300; i++ {
		seen[r.pickDownlinkConn("10.0.0.2", 60)]++
	}
	for i, w := range workers {
		if seen[w] == 0 {
			t.Fatalf("live worker %d got no downlink", i)
		}
	}
}

func testQueuedDownlinkWorkers(n, sendCap, prioCap int) (*rawRouter, []*downlinkWorker) {
	now := time.Now()
	workers := make([]*downlinkWorker, n)
	for i := range workers {
		workers[i] = &downlinkWorker{
			sendCh:    make(chan []byte, sendCap),
			prioCh:    make(chan []byte, prioCap),
			orderedCh: make(chan []byte, sendCap),
		}
		workers[i].noteRx(now)
	}
	r := &rawRouter{sessions: map[string]*rawClientSessions{"10.0.0.2": {workers: append([]*downlinkWorker(nil), workers...)}}}
	return r, workers
}

func testDownlinkIPv4(proto byte, sport, dport uint16, size int) []byte {
	pkt := make([]byte, size)
	pkt[0] = 0x45
	binary.BigEndian.PutUint16(pkt[2:4], uint16(size))
	pkt[8] = 64
	pkt[9] = proto
	copy(pkt[12:16], []byte{1, 1, 1, 1})
	copy(pkt[16:20], []byte{10, 0, 0, 2})
	binary.BigEndian.PutUint16(pkt[20:22], sport)
	binary.BigEndian.PutUint16(pkt[22:24], dport)
	return pkt
}

func TestRawDownlinkOverflowFailsOverToFreeWorker(t *testing.T) {
	r, workers := testQueuedDownlinkWorkers(2, 2, 2)
	big := testDownlinkIPv4(17, 50000, 8443, 1300)
	if !r.enqueueDownlink("10.0.0.2", big) || !r.enqueueDownlink("10.0.0.2", big) {
		t.Fatal("failed to fill first worker")
	}
	if !r.enqueueDownlink("10.0.0.2", big) {
		t.Fatal("packet should fail over to second worker instead of dropping")
	}
	if len(workers[0].sendCh) != 2 || len(workers[1].sendCh) != 1 {
		t.Fatalf("unexpected queue counts: w0=%d w1=%d", len(workers[0].sendCh), len(workers[1].sendCh))
	}
}

func TestRawDownlinkTCPUsesOneOrderedQueue(t *testing.T) {
	r, workers := testQueuedDownlinkWorkers(2, 16, 16)
	big := testDownlinkIPv4(6, 50001, 443, 1300)
	ack := testDownlinkIPv4(6, 50001, 443, 52)
	if !r.enqueueDownlink("10.0.0.2", big) {
		t.Fatal("first data packet dropped")
	}
	if !r.enqueueDownlink("10.0.0.2", ack) {
		t.Fatal("small ACK dropped")
	}
	if !r.enqueueDownlink("10.0.0.2", big) {
		t.Fatal("second data packet dropped")
	}
	if len(workers[0].orderedCh) != 3 || len(workers[1].orderedCh) != 0 {
		t.Fatalf("one TCP flow must stay on one ordered queue: w0=%d w1=%d", len(workers[0].orderedCh), len(workers[1].orderedCh))
	}
	if len(workers[0].sendCh)+len(workers[1].sendCh)+len(workers[0].prioCh)+len(workers[1].prioCh) != 0 {
		t.Fatal("TCP data and ACK must not bypass the flow's OrderedCh")
	}
	for i, size := range []int{1300, 52, 1300} {
		if got := len(<-workers[0].orderedCh); got != size {
			t.Fatalf("packet %d reordered or resized: got size %d, want %d", i, got, size)
		}
	}
}

func TestRawDownlinkOrderedOverflowDoesNotFailOver(t *testing.T) {
	r, workers := testQueuedDownlinkWorkers(2, 1, 1)
	pkt := testDownlinkIPv4(6, 50001, 443, 1300)
	if !r.enqueueDownlink("10.0.0.2", pkt) {
		t.Fatal("first TCP packet was dropped")
	}
	if r.enqueueDownlink("10.0.0.2", pkt) {
		t.Fatal("packet should be dropped when the ordered queue is full")
	}
	if len(workers[0].orderedCh) != 1 || len(workers[1].orderedCh) != 0 {
		t.Fatalf("overflow moved TCP to another worker: %d, %d", len(workers[0].orderedCh), len(workers[1].orderedCh))
	}
	if len(workers[0].sendCh)+len(workers[1].sendCh) != 0 {
		t.Fatal("ordered TCP packet entered the chunk SendCh")
	}
}

func TestRawDownlinkOrderedFlowRetainsQueuedPacketsDuringSweep(t *testing.T) {
	r, _ := testQueuedDownlinkWorkers(2, 8, 8)
	cs := r.sessions["10.0.0.2"]
	pkt := testDownlinkIPv4(6, 50001, 443, 1300)
	key, ok := parseDownlinkFlowKey(pkt)
	if !ok {
		t.Fatal("test packet must have a flow key")
	}
	first := orderedDownlinkWorker(cs, key, 1)
	if first == nil || !first.enqueueOrdered(pkt) {
		t.Fatal("failed to queue the first ordered packet")
	}

	later := int64(downlinkPinIdleMS + downlinkPinSweepMS + 1)
	if second := orderedDownlinkWorker(cs, key, later); second != first {
		t.Fatal("idle sweep moved a flow with packets still queued")
	}
}

func TestParseDownlinkFlowKeyRejectsInvalidPackets(t *testing.T) {
	fragment := testDownlinkIPv4(6, 50001, 443, 60)
	fragment[6] = 0x20
	if _, ok := parseDownlinkFlowKey(fragment); ok {
		t.Fatal("fragmented TCP packet must not be pinned")
	}
	if _, ok := parseDownlinkFlowKey(testDownlinkIPv4(6, 50001, 443, 30)); ok {
		t.Fatal("truncated TCP packet must not be pinned")
	}
	if _, ok := parseDownlinkFlowKey([]byte{0x45}); ok {
		t.Fatal("short packet must not be pinned")
	}
}

func TestRawDownlinkPinsQUICToOneWorkerOutsidePrio(t *testing.T) {
	r, workers := testQueuedDownlinkWorkers(3, 8, 8)
	quic := testDownlinkIPv4(17, 443, 51234, 1200)
	var chosen *downlinkWorker
	for i := 0; i < 40; i++ {
		if !r.enqueueDownlink("10.0.0.2", quic) {
			t.Fatalf("QUIC packet %d dropped", i)
		}
		for _, w := range workers {
			if len(w.prioCh) != 0 {
				t.Fatalf("large QUIC packet must not enter prioCh")
			}
			if len(w.orderedCh) > 0 {
				if chosen == nil {
					chosen = w
				} else if chosen != w {
					t.Fatal("QUIC downlink flow was striped across multiple workers")
				}
				<-w.orderedCh
			}
			if len(w.sendCh) != 0 {
				t.Fatal("large QUIC packet must not enter SendCh")
			}
		}
	}
	if chosen == nil {
		t.Fatal("QUIC packets were never enqueued")
	}
}

func TestRawDownlinkOrderedEvictsStaleEmptyWorkerAndRotatesBulk(t *testing.T) {
	r, workers := testDownlinkWorkers(2*time.Minute, time.Second)
	cs := r.sessions["10.0.0.2"]
	pkt := testDownlinkIPv4(6, 443, 55000, 1300)
	key, ok := parseDownlinkFlowKey(pkt)
	if !ok {
		t.Fatal("invalid test packet")
	}
	now := time.Now().UnixMilli()
	// Pin flow to stale worker[0] with empty queue.
	cs.orderedFlows = map[downlinkUDPKey]*downlinkPinnedFlow{
		key: {worker: workers[0], lastSeen: now},
	}
	picked := orderedDownlinkWorker(cs, key, now, len(pkt))
	if picked != workers[1] {
		t.Fatal("expected stale empty worker to be evicted in favor of live worker")
	}

	// Both workers live: sustained bulk (>512 KB) rotates when queue is empty.
	workers[0].noteRx(time.Now())
	seen := map[*downlinkWorker]int{}
	for i := 0; i < 600; i++ {
		w := orderedDownlinkWorker(cs, key, now, 1300)
		seen[w]++
	}
	if seen[workers[0]] == 0 || seen[workers[1]] == 0 {
		t.Fatalf("expected sustained bulk flow to rotate across live workers, got %v", seen)
	}
}

func TestRawDownlinkSequencedStriping(t *testing.T) {
	r, workers := testDownlinkWorkers(time.Second, time.Second)
	cs := r.sessions["10.0.0.2"]
	cs.supportsReorder = true

	for i := 0; i < 20; i++ {
		pkt := getBuf2048()[:1300]
		copy(pkt, testDownlinkIPv4(6, 443, 55000, 1300))
		if !r.enqueueDownlink("10.0.0.2", pkt) {
			t.Fatalf("enqueueDownlink failed at packet %d", i)
		}
	}
	if len(workers[0].sendCh) != 10 || len(workers[1].sendCh) != 10 {
		t.Fatalf("expected 10/10 even striping across workers, got %d/%d", len(workers[0].sendCh), len(workers[1].sendCh))
	}
	// Verify 0xF1 magic and monotonic sequence numbers
	first := <-workers[0].sendCh
	second := <-workers[1].sendCh
	if first[0] != 0xF1 || second[0] != 0xF1 {
		t.Fatalf("expected 0xF1 reorder magic, got %#x and %#x", first[0], second[0])
	}
	if binary.BigEndian.Uint32(first[1:5]) != 0 || binary.BigEndian.Uint32(second[1:5]) != 1 {
		t.Fatalf("expected seq 0 and 1, got %d and %d",
			binary.BigEndian.Uint32(first[1:5]), binary.BigEndian.Uint32(second[1:5]))
	}
}
