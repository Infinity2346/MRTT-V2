package main

import (
	"encoding/binary"
	"time"
)

const (
	dlReorderMagic    = 0xF1
	dlReorderHdrLen   = 5
	dlReorderSize     = 512
	dlReorderMask     = dlReorderSize - 1
	dlReorderMaxAhead = 96
	dlReorderMaxWait  = 40 * time.Millisecond
)

type dlReorderSlot struct {
	pkt      []byte // full buffer from pktPool (payload starts at dlReorderHdrLen)
	seq      uint32
	present  bool
	queuedAt time.Time
}

// dlReorderBuffer reassembles out-of-order TCP/QUIC downlink packets striped
// across multiple TURN workers by mrtt-server (0xF1 || uint32 seq || IP packet).
// In-order packets are emitted with zero added latency; lost packets are skipped
// after dlReorderMaxWait (40ms) or dlReorderMaxAhead (96 packets) so TCP never stalls.
type dlReorderBuffer struct {
	inited   bool
	nextSeq  uint32
	pending  int
	waitFrom time.Time
	slots    [dlReorderSize]dlReorderSlot
}

func newDLReorderBuffer() *dlReorderBuffer {
	return &dlReorderBuffer{}
}

func seqDiff(a, b uint32) int32 {
	return int32(a - b)
}

func (rb *dlReorderBuffer) push(pkt []byte, now time.Time, emit func(payload []byte, rawBuf []byte)) {
	if len(pkt) < dlReorderHdrLen+20 || pkt[0] != dlReorderMagic {
		emit(pkt, pkt)
		return
	}
	seq := binary.BigEndian.Uint32(pkt[1:5])
	if !rb.inited {
		rb.inited = true
		rb.nextSeq = seq + 1
		emit(pkt[dlReorderHdrLen:], pkt)
		return
	}
	diff := seqDiff(seq, rb.nextSeq)
	if diff == 0 {
		rb.nextSeq++
		emit(pkt[dlReorderHdrLen:], pkt)
		rb.drainReady(emit)
		return
	}
	if diff < 0 {
		// Late or duplicate packet: if slightly late (after a timeout skip), still
		// deliver so TCP can accept it cleanly instead of wasting a retransmit.
		if diff > -128 {
			emit(pkt[dlReorderHdrLen:], pkt)
		} else {
			putPktBuf(pkt)
		}
		return
	}
	// Far jump (e.g. server restarted or huge gap): flush existing and resync.
	if diff >= dlReorderSize {
		rb.flushAll(emit)
		rb.nextSeq = seq + 1
		emit(pkt[dlReorderHdrLen:], pkt)
		return
	}
	// If ahead beyond max window, advance nextSeq to avoid head-of-line blocking.
	if diff > dlReorderMaxAhead {
		rb.advanceTo(seq-dlReorderMaxAhead/2, emit)
	}
	idx := seq & dlReorderMask
	if rb.slots[idx].present {
		if rb.slots[idx].seq == seq {
			putPktBuf(pkt)
			return
		}
		// Evict stale occupant before writing.
		putPktBuf(rb.slots[idx].pkt)
		rb.pending--
	}
	rb.slots[idx] = dlReorderSlot{
		pkt:      pkt,
		seq:      seq,
		present:  true,
		queuedAt: now,
	}
	rb.pending++
	if rb.waitFrom.IsZero() {
		rb.waitFrom = now
	}
	rb.drainReady(emit)
}

func (rb *dlReorderBuffer) drainReady(emit func(payload []byte, rawBuf []byte)) {
	for rb.pending > 0 {
		idx := rb.nextSeq & dlReorderMask
		s := &rb.slots[idx]
		if !s.present || s.seq != rb.nextSeq {
			break
		}
		buf := s.pkt
		s.pkt = nil
		s.present = false
		rb.pending--
		rb.nextSeq++
		emit(buf[dlReorderHdrLen:], buf)
	}
	if rb.pending == 0 {
		rb.waitFrom = time.Time{}
	} else {
		// Refresh waitFrom to the earliest queued packet so timers stay accurate.
		var earliest time.Time
		for i := 0; i < dlReorderSize; i++ {
			if rb.slots[i].present && (earliest.IsZero() || rb.slots[i].queuedAt.Before(earliest)) {
				earliest = rb.slots[i].queuedAt
			}
		}
		rb.waitFrom = earliest
	}
}

func (rb *dlReorderBuffer) advanceTo(target uint32, emit func(payload []byte, rawBuf []byte)) {
	for seqDiff(rb.nextSeq, target) < 0 && rb.pending > 0 {
		idx := rb.nextSeq & dlReorderMask
		s := &rb.slots[idx]
		if s.present && s.seq == rb.nextSeq {
			buf := s.pkt
			s.pkt = nil
			s.present = false
			rb.pending--
			rb.nextSeq++
			emit(buf[dlReorderHdrLen:], buf)
		} else {
			rb.nextSeq++
		}
	}
	rb.drainReady(emit)
}

func (rb *dlReorderBuffer) flushAll(emit func(payload []byte, rawBuf []byte)) {
	if rb.pending == 0 {
		return
	}
	var maxSeq uint32 = rb.nextSeq
	for i := 0; i < dlReorderSize; i++ {
		if rb.slots[i].present && seqDiff(rb.slots[i].seq, maxSeq) > 0 {
			maxSeq = rb.slots[i].seq
		}
	}
	rb.advanceTo(maxSeq+1, emit)
	rb.pending = 0
	rb.waitFrom = time.Time{}
}

func (rb *dlReorderBuffer) flushExpired(now time.Time, emit func(payload []byte, rawBuf []byte)) {
	if rb.pending == 0 || rb.waitFrom.IsZero() || now.Sub(rb.waitFrom) < dlReorderMaxWait {
		return
	}
	// Skip the missing nextSeq and drain every contiguous packet right after it.
	for rb.pending > 0 {
		idx := rb.nextSeq & dlReorderMask
		s := &rb.slots[idx]
		if s.present && s.seq == rb.nextSeq {
			rb.drainReady(emit)
			if rb.pending == 0 || now.Sub(rb.waitFrom) < dlReorderMaxWait {
				return
			}
		}
		rb.nextSeq++
	}
	rb.waitFrom = time.Time{}
}
