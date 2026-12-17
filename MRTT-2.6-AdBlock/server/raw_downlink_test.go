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
		workers[i] = &downlinkWorker{}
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
	r, workers := testDownlinkWorkers(time.Second, 3*time.Second, 10*time.Second)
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
			sendCh: make(chan []byte, sendCap),
			prioCh: make(chan []byte, prioCap),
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
	big := testDownlinkIPv4(6, 443, 50000, 1300)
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

func TestRawDownlinkSmallPktsUsePrioWithoutBreakingChunk(t *testing.T) {
	r, workers := testQueuedDownlinkWorkers(2, 16, 16)
	big := testDownlinkIPv4(6, 443, 50001, 1300)
	ack := testDownlinkIPv4(6, 443, 50001, 52)
	if !r.enqueueDownlink("10.0.0.2", big) {
		t.Fatal("first bulk packet dropped")
	}
	if !r.enqueueDownlink("10.0.0.2", ack) {
		t.Fatal("ack packet dropped")
	}
	if !r.enqueueDownlink("10.0.0.2", big) {
		t.Fatal("second bulk packet dropped")
	}
	if len(workers[0].sendCh) != 2 || len(workers[1].sendCh) != 0 {
		t.Fatalf("small ACK broke active bulk chunk: w0=%d w1=%d", len(workers[0].sendCh), len(workers[1].sendCh))
	}
	if len(workers[0].prioCh)+len(workers[1].prioCh) != 1 {
		t.Fatalf("small ACK should be queued in prioCh, got %d", len(workers[0].prioCh)+len(workers[1].prioCh))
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
			if len(w.sendCh) > 0 {
				if chosen == nil {
					chosen = w
				} else if chosen != w {
					t.Fatal("QUIC downlink flow was striped across multiple workers")
				}
				<-w.sendCh
			}
		}
	}
	if chosen == nil {
		t.Fatal("QUIC packets were never enqueued")
	}
}
