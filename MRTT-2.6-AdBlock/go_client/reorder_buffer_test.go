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
