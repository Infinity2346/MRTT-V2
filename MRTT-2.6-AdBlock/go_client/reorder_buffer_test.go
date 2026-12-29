package main

import (
	"encoding/binary"
	"math/rand"
	"testing"
	"time"
)

func makeStripedTestPkt(seq uint32) []byte {
	buf := getPktBuf(dlReorderHdrLen + 24)
	buf[0] = dlReorderMagic
	binary.BigEndian.PutUint32(buf[1:5], seq)
	buf[5] = 0x45 // IPv4 header start
	binary.BigEndian.PutUint32(buf[25:29], seq)
	return buf
}

func TestReorderBufferOutOfOrderAndLoss(t *testing.T) {
	rb := newDLReorderBuffer()
	now := time.Now()

	// 1. Heavily shuffled 200 packets (simulating 30 TURN workers with jitter)
	const total = 200
	order := make([]uint32, total)
	for i := 0; i < total; i++ {
		order[i] = uint32(i)
	}
	rng := rand.New(rand.NewSource(42))
	// Shuffle within sliding windows of 24 packets (realistic multi-worker jitter)
	for base := 0; base < total; base += 24 {
		end := min(total, base+24)
		rng.Shuffle(end-base, func(i, j int) {
			order[base+i], order[base+j] = order[base+j], order[base+i]
		})
	}
	// Ensure packet 0 arrives first to initialize nextSeq=1 cleanly.
	for i, v := range order {
		if v == 0 {
			order[0], order[i] = order[i], order[0]
			break
		}
	}

	var got []uint32
	emit := func(payload []byte, rawBuf []byte) {
		got = append(got, binary.BigEndian.Uint32(payload[20:24]))
		putPktBuf(rawBuf)
	}

	for _, seq := range order {
		rb.push(makeStripedTestPkt(seq), now, emit)
	}
	if len(got) != total {
		t.Fatalf("expected %d packets, got %d (pending=%d)", total, len(got), rb.pending)
	}
	for i, seq := range got {
		if seq != uint32(i) {
			t.Fatalf("out-of-order at index %d: got %d", i, seq)
		}
	}

	// 2. Simulate one lost packet (seq 200 missing, 201..205 arrive) -> flushed after 40ms
	got = got[:0]
	for seq := uint32(201); seq <= 205; seq++ {
		rb.push(makeStripedTestPkt(seq), now, emit)
	}
	if len(got) != 0 {
		t.Fatalf("expected 0 immediate emits while seq 200 is pending, got %d", len(got))
	}
	rb.flushExpired(now.Add(dlReorderMaxWait+5*time.Millisecond), emit)
	if len(got) != 5 || got[0] != 201 || got[4] != 205 {
		t.Fatalf("expected 201..205 after expiry flush, got %v", got)
	}
}

func makeStripedTCPTestPkt(seq uint32) []byte {
	buf := getPktBuf(dlReorderHdrLen + 40)
	buf[0] = dlReorderMagic
	binary.BigEndian.PutUint32(buf[1:5], seq)
	buf[5] = 0x45                                   // IPv4, IHL 5
	buf[5+9] = 6                                    // protocol TCP
	binary.BigEndian.PutUint32(buf[5+20:5+24], seq) // «номер» для сверки
	return buf
}

// Для TCP пропуск стоит повторной передачи, поэтому сборщик ждёт дольше, чем
// для QUIC: дырка в 30 мс ещё не повод выбрасывать пакет.
func TestReorderBufferTCPWaitsLonger(t *testing.T) {
	rb := newDLReorderBuffer()
	now := time.Now()
	emitted := 0
	emit := func(payload []byte, rawBuf []byte) {
		emitted++
		putPktBuf(rawBuf)
	}

	rb.push(makeStripedTCPTestPkt(1), now, emit) // инициализация, уходит сразу
	if emitted != 1 {
		t.Fatalf("первый пакет должен уйти сразу, ушло %d", emitted)
	}
	if !innerIsTCP(makeStripedTCPTestPkt(2)[dlReorderHdrLen:]) {
		t.Fatal("innerIsTCP не увидел TCP")
	}
	// Дырка на seq=2, следом 3 и 4.
	rb.push(makeStripedTCPTestPkt(3), now, emit)
	rb.push(makeStripedTCPTestPkt(4), now, emit)

	rb.flushExpired(now.Add(30*time.Millisecond), emit)
	if emitted != 1 {
		t.Fatalf("TCP-пакет выброшен раньше %v: ушло %d", dlReorderMaxWaitTCP, emitted)
	}
	rb.flushExpired(now.Add(dlReorderMaxWaitTCPDeep+10*time.Millisecond), emit)
	if emitted != 3 {
		t.Fatalf("после паузы должны уйти 3 и 4, ушло %d", emitted)
	}
	if rb.skipped.Load() != 1 {
		t.Fatalf("пропусков должно быть 1, got %d", rb.skipped.Load())
	}
}

// По отчёту о потерях сервер подбирает темп отправки в каждый relay, поэтому
// счётчик должен считать именно недошедшее, а не перестановки.
func TestReorderBufferLossWindow(t *testing.T) {
	rb := newDLReorderBuffer()
	t0 := time.Now()

	// Первое окно: номера 0..9 идут подряд — потерь нет.
	for seq := uint32(0); seq < 10; seq++ {
		rb.noteLoss(seq, t0)
	}
	// Второе окно: 10, 11, 14 — 12 и 13 не дошли.
	late := t0.Add(300 * time.Millisecond)
	for _, seq := range []uint32{10, 11, 14} {
		rb.noteLoss(seq, late)
	}
	// Третье окно закрывает предыдущее.
	rb.noteLoss(15, late.Add(300*time.Millisecond))

	if got := rb.lossPkts.Load(); got != 3 {
		t.Fatalf("дошло пакетов: got %d, want 3", got)
	}
	if got := rb.lossPermille.Load(); got != 400 {
		t.Fatalf("потери: got %d‰, want 400‰ (2 из 5)", got)
	}
}
