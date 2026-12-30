package main

import (
	"encoding/binary"
	"math/rand"
	"sync"
	"testing"
	"time"
)

type stripeSink struct {
	mu  sync.Mutex
	got []uint32
}

func (s *stripeSink) assembler() *stripeAssembler {
	return newStripeAssembler(func(b []byte) {
		s.mu.Lock()
		s.got = append(s.got, binary.BigEndian.Uint32(b))
		s.mu.Unlock()
	}, func(b []byte) []byte { return append([]byte(nil), b...) }, func([]byte) {})
}

func (s *stripeSink) wait(t *testing.T, n int) []uint32 {
	t.Helper()
	for end := time.Now().Add(3 * time.Second); time.Now().Before(end); time.Sleep(2 * time.Millisecond) {
		s.mu.Lock()
		got := append([]uint32(nil), s.got...)
		s.mu.Unlock()
		if len(got) >= n {
			return got
		}
	}
	t.Fatalf("получено %d пакетов из %d", len(s.got), n)
	return nil
}

func stripeFrame(id, seq uint32) []byte {
	frame := make([]byte, stripeHdrLen+40)
	(&stripeFlow{id: id, seq: seq}).header(frame)
	binary.BigEndian.PutUint32(frame[stripeHdrLen:], seq)
	return frame
}

func TestStripeRestoresOrder(t *testing.T) {
	var sink stripeSink
	a := sink.assembler()
	defer a.close()
	order := make([]uint32, 3000)
	for i := range order {
		order[i] = uint32(i)
	}
	for i := 0; i+20 <= len(order); i += 20 {
		rand.Shuffle(20, func(x, y int) { order[i+x], order[i+y] = order[i+y], order[i+x] })
	}
	for _, seq := range order {
		a.push(stripeFrame(7, seq))
	}
	for i, seq := range sink.wait(t, len(order)) {
		if seq != uint32(i) {
			t.Fatalf("место %d: пакет %d", i, seq)
		}
	}
}

func TestStripeDoesNotWaitForLostPacketForever(t *testing.T) {
	var sink stripeSink
	a := sink.assembler()
	defer a.close()
	a.push(stripeFrame(1, 0))
	started := time.Now()
	for _, seq := range []uint32{2, 3, 5} {
		a.push(stripeFrame(1, seq))
	}
	got := sink.wait(t, 4)
	if took := time.Since(started); took < stripeWait/2 || took > 10*stripeWait {
		t.Fatalf("ждали %v", took)
	}
	if got[1] != 2 || got[2] != 3 || got[3] != 5 {
		t.Fatalf("порядок %v", got)
	}
	if !a.push(stripeFrame(1, 1)) || len(sink.wait(t, 5)) != 5 {
		t.Fatal("опоздавший пакет не отдан или не отмечен")
	}
}

func TestStripeLossOfOneFlowDoesNotHoldAnother(t *testing.T) {
	var sink stripeSink
	a := sink.assembler()
	defer a.close()
	a.push(stripeFrame(1, 0))
	a.push(stripeFrame(1, 2)) // ждёт пакет 1
	a.push(stripeFrame(2, 0))
	a.push(stripeFrame(2, 1))
	sink.mu.Lock()
	defer sink.mu.Unlock()
	if len(sink.got) != 3 {
		t.Fatalf("второй поток задержан первым: %v", sink.got)
	}
}

func TestStripeStartsOverAfterRestart(t *testing.T) {
	var sink stripeSink
	a := sink.assembler()
	defer a.close()
	for seq := range uint32(70 * stripeWindow) {
		a.push(stripeFrame(9, seq))
	}
	before := len(sink.wait(t, 70*stripeWindow))
	a.push(stripeFrame(9, 0))
	a.push(stripeFrame(9, 1))
	if got := sink.wait(t, before+2); got[before] != 0 || got[before+1] != 1 {
		t.Fatal("новый поток с тем же номером не начался заново")
	}
}

func TestStripeFlowOnlyForFastFlows(t *testing.T) {
	var slow, fast stripeFlow
	for i := range int64(500) {
		if slow.wants(1300, i*50) { // 0,2 Мбит/с
			t.Fatal("медленный поток попал в раздачу")
		}
		if fast.wants(80, i) {
			t.Fatal("поток подтверждений попал в раздачу")
		}
	}
	on := false
	for i := range int64(100) {
		on = fast.wants(1300, 500+i) || on
	}
	if !on {
		t.Fatal("большой поток не попал в раздачу")
	}
}

func stripeTestPacket(n int) []byte {
	pkt := make([]byte, n)
	pkt[0], pkt[9] = 0x45, 6
	copy(pkt[12:], []byte{10, 0, 0, 2, 1, 1, 1, 1, 0x10, 0x01, 0x01, 0xbb})
	return pkt
}

func TestStripeNeedsServerSupport(t *testing.T) {
	workers := []*WorkerSlot{}
	for i := range 4 {
		workers = append(workers, &WorkerSlot{ID: i, SendCh: make(chan []byte, 256), PrioCh: make(chan []byte, 8), OrderedCh: make(chan []byte, 256)})
	}
	send := func(p *flowPinner) (striped int) {
		for i := range int64(200) {
			pkt := stripeTestPacket(1300)
			p.route(workers, pkt, i+1)
			if sent, handled := p.stripe(workers, pkt, i+1); handled && sent {
				striped++
			}
		}
		return striped
	}
	if n := send(&flowPinner{}); n != 0 {
		t.Fatalf("старому серверу ушло %d кадров раздачи", n)
	}
	for _, w := range workers {
		w.stripe.ready.Store(true)
	}
	workers[3].stripe.noteSlow()
	if n := send(&flowPinner{}); n < 100 {
		t.Fatalf("раздача не включилась: %d", n)
	}
	for i, w := range workers {
		if used := len(w.SendCh) > 10; used != (i != 3) {
			t.Fatalf("воркер %d: %d кадров", i, len(w.SendCh))
		}
	}
}

func TestStripeRTTFindsSlowWorker(t *testing.T) {
	var r stripeRTT
	peers := make([]stripePeer, 8)
	for i := range 7 {
		if r.note(&peers[i], time.Duration(50+i)*time.Millisecond) {
			t.Fatal("обычный воркер признан медленным")
		}
	}
	if !r.note(&peers[7], 300*time.Millisecond) {
		t.Fatal("медленный воркер не найден")
	}
	r.note(&peers[0], 0) // ошибочно маленький замер
	if r.note(&peers[2], 55*time.Millisecond) || r.note(&peers[1], 55*time.Millisecond) {
		t.Fatal("один неверный замер выключил остальных")
	}
}
