package main

import (
	"encoding/binary"
	"sync/atomic"
	"time"
)

const (
	dlReorderMagic    = 0xF1
	dlReorderHdrLen   = 5
	dlReorderSize     = 2048
	dlReorderMask     = dlReorderSize - 1
	// dlReorderMaxAhead — сколько пакетов вперёд буфер терпит, прежде чем
	// подвинуть голову. При MTU 1300 это ~1.3 МБ, то есть ~130 мс на 100 Мбит/с:
	// столько разброса между relay буфер должен выдерживать без потерь.
	dlReorderMaxAhead = 1024
	// dlReorderMaxWait — сколько ждать пропавший пакет для QUIC и прочего UDP.
	// Пропуск для QUIC — обычная потеря: он её быстро закрывает, а видео ещё и
	// держит буфер плеера.
	dlReorderMaxWait = 25 * time.Millisecond
	// Для TCP пропуск стоит дорого: ядро ждёт SACK/повтор 200–300 мс и делит
	// окно пополам. Поэтому пауза подбирается сама по счётчику опоздавших:
	// если пакеты стабильно приходят уже после пропуска — это наш страйп по
	// релеям с разной задержкой, ждём глубже; если не приходят вовсе — это
	// настоящая потеря, и ждать зря незачем (см. Plan.md, «YouTube летает,
	// а файлы ползут»).
	dlReorderMaxWaitTCP     = 55 * time.Millisecond
	dlReorderMaxWaitTCPDeep = 90 * time.Millisecond
	dlReorderMaxWaitTCPFast = 40 * time.Millisecond
)

type dlReorderSlot struct {
	pkt      []byte // full buffer from pktPool (payload starts at dlReorderHdrLen)
	seq      uint32
	present  bool
	tcp      bool // внутри кадра TCP — его пропуск стоит дороже
	queuedAt time.Time
}

// dlReorderBuffer reassembles out-of-order TCP/QUIC downlink packets striped
// across multiple TURN workers by mrtt-server (0xF1 || uint32 seq || IP packet).
// In-order packets are emitted with zero added latency; lost packets are skipped
// after the protocol's wait (TCP waits longer) or dlReorderMaxAhead packets.
type dlReorderBuffer struct {
	inited     bool
	nextSeq    uint32
	pending    int
	pendingTCP int
	waitFrom   time.Time
	slots      [dlReorderSize]dlReorderSlot

	// Счётчики для журнала: без них не видно, сколько пакетов выбрасывается
	// из-за опоздания, и любые правки скорости делаются на глаз.
	pushed    atomic.Uint64
	skipped   atomic.Uint64
	late      atomic.Uint64
	duplicate atomic.Uint64

	// Окно отчёта о потерях для сервера: он по нему подбирает темп отправки в
	// каждый relay (server/raw.go, paceLoop). Без этого relay режет пачки, и
	// скорость упирается в единицы Мбит/с при любом числе воркеров.
	lossLo, lossHi    uint32
	lossArrived       uint64
	lossAt            time.Time
	lossPermille      atomic.Int64
	lossPkts          atomic.Int64
}

// noteLoss копит статистику окна 250 мс: сколько номеров раздачи дошло и
// сколько по номерам должно было дойти. Разница — то, что relay выбросил.
func (rb *dlReorderBuffer) noteLoss(seq uint32, now time.Time) {
	if rb.lossAt.IsZero() || now.Sub(rb.lossAt) >= 250*time.Millisecond {
		// Окно закрылось: сравниваем, сколько номеров покрыл диапазон, с тем,
		// сколько пакетов реально пришло (опоздавшие считаются пришедшими,
		// поэтому перестановки не выглядят потерями).
		if span := uint64(rb.lossHi-rb.lossLo) + 1; !rb.lossAt.IsZero() && span > rb.lossArrived {
			rb.lossPermille.Store(int64((span - rb.lossArrived) * 1000 / span))
			rb.lossPkts.Store(int64(rb.lossArrived))
		}
		rb.lossAt, rb.lossLo, rb.lossHi = now, seq, seq
		rb.lossArrived = 1
		return
	}
	rb.lossArrived++
	if seq > rb.lossHi && seq-rb.lossHi < 1<<20 {
		rb.lossHi = seq
	} else if seq < rb.lossLo {
		rb.lossLo = seq
	}
}

func newDLReorderBuffer() *dlReorderBuffer {
	return &dlReorderBuffer{}
}

func seqDiff(a, b uint32) int32 {
	return int32(a - b)
}

// innerIsTCP сообщает, что внутри страйп-кадра лежит TCP-сегмент. Нужно только
// для выбора паузы ожидания, поэтому читается пара полей заголовка.
func innerIsTCP(payload []byte) bool {
	if len(payload) < 20 {
		return false
	}
	switch payload[0] >> 4 {
	case 4:
		ihl := int(payload[0]&0x0f) * 4
		if ihl < 20 || len(payload) < ihl {
			return false
		}
		return payload[9] == 6
	case 6:
		return payload[6] == 6
	}
	return false
}

// wait — пауза ожидания для текущей головы сборки: если ждёт хотя бы один
// TCP-пакет, ждём по-максимуму, чтобы не рождать повторную передачу.
func (rb *dlReorderBuffer) wait() time.Duration {
	if rb.pendingTCP > 0 {
		return rb.tcpWait()
	}
	return dlReorderMaxWait
}

// tcpWait подбирает паузу для TCP по доле пакетов, которые пришли уже после
// пропуска: высокая доля — это перестановки между релеями, низкая — потери.
func (rb *dlReorderBuffer) tcpWait() time.Duration {
	pushed := rb.pushed.Load()
	if pushed < 1000 {
		return dlReorderMaxWaitTCP
	}
	late := rb.late.Load()
	switch {
	case late*200 > pushed: // больше 0.5 % опаздывают
		return dlReorderMaxWaitTCPDeep
	case late*1000 < pushed: // почти не опаздывают: ждать нечего
		return dlReorderMaxWaitTCPFast
	default:
		return dlReorderMaxWaitTCP
	}
}

// take очищает слот и снимает его из счётчика TCP.
func (rb *dlReorderBuffer) take(s *dlReorderSlot) []byte {
	buf := s.pkt
	if s.tcp {
		rb.pendingTCP--
	}
	s.pkt = nil
	s.present = false
	s.tcp = false
	rb.pending--
	return buf
}

func (rb *dlReorderBuffer) push(pkt []byte, now time.Time, emit func(payload []byte, rawBuf []byte)) {
	if len(pkt) < dlReorderHdrLen+20 || pkt[0] != dlReorderMagic {
		emit(pkt, pkt)
		return
	}
	seq := binary.BigEndian.Uint32(pkt[1:5])
	rb.noteLoss(seq, now)
	tcp := innerIsTCP(pkt[dlReorderHdrLen:])
	if !rb.inited {
		rb.inited = true
		rb.nextSeq = seq + 1
		rb.pushed.Add(1)
		emit(pkt[dlReorderHdrLen:], pkt)
		return
	}
	diff := seqDiff(seq, rb.nextSeq)
	if diff == 0 {
		rb.nextSeq++
		rb.pushed.Add(1)
		emit(pkt[dlReorderHdrLen:], pkt)
		rb.drainReady(emit)
		return
	}
	if diff < 0 {
		// Late or duplicate packet: if slightly late (after a timeout skip), still
		// deliver so TCP can accept it cleanly instead of wasting a retransmit.
		if diff > -128 {
			rb.late.Add(1)
			emit(pkt[dlReorderHdrLen:], pkt)
		} else {
			rb.duplicate.Add(1)
			putPktBuf(pkt)
		}
		return
	}
	// Far jump (e.g. server restarted or huge gap): flush existing and resync.
	if diff >= dlReorderSize {
		rb.flushAll(emit)
		rb.nextSeq = seq + 1
		rb.pushed.Add(1)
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
			rb.duplicate.Add(1)
			putPktBuf(pkt)
			return
		}
		// Evict stale occupant before writing.
		putPktBuf(rb.take(&rb.slots[idx]))
	}
	rb.slots[idx] = dlReorderSlot{
		pkt:      pkt,
		seq:      seq,
		present:  true,
		tcp:      tcp,
		queuedAt: now,
	}
	rb.pending++
	if tcp {
		rb.pendingTCP++
	}
	rb.pushed.Add(1)
	if rb.waitFrom.IsZero() {
		rb.waitFrom = now
	}
	rb.drainReady(emit)
}

func (rb *dlReorderBuffer) drainReady(emit func(payload []byte, rawBuf []byte)) {
	drained := false
	for rb.pending > 0 {
		idx := rb.nextSeq & dlReorderMask
		s := &rb.slots[idx]
		if !s.present || s.seq != rb.nextSeq {
			break
		}
		buf := rb.take(s)
		rb.nextSeq++
		drained = true
		emit(buf[dlReorderHdrLen:], buf)
	}
	if rb.pending == 0 {
		rb.waitFrom = time.Time{}
	} else if drained {
		// O(1) timer refresh instead of scanning all 512 slots on every packet.
		rb.waitFrom = time.Now()
	}
}

func (rb *dlReorderBuffer) advanceTo(target uint32, emit func(payload []byte, rawBuf []byte)) {
	for seqDiff(rb.nextSeq, target) < 0 && rb.pending > 0 {
		idx := rb.nextSeq & dlReorderMask
		s := &rb.slots[idx]
		if s.present && s.seq == rb.nextSeq {
			buf := rb.take(s)
			rb.nextSeq++
			emit(buf[dlReorderHdrLen:], buf)
		} else {
			rb.skipped.Add(1)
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
	// Что осталось за дырками — возвращаем в пул, иначе счётчики и память врут.
	for i := 0; i < dlReorderSize; i++ {
		if rb.slots[i].present {
			if buf := rb.take(&rb.slots[i]); buf != nil {
				putPktBuf(buf)
			}
		}
	}
	rb.pending, rb.pendingTCP = 0, 0
	rb.waitFrom = time.Time{}
}

func (rb *dlReorderBuffer) flushExpired(now time.Time, emit func(payload []byte, rawBuf []byte)) {
	if rb.pending == 0 || rb.waitFrom.IsZero() || now.Sub(rb.waitFrom) < rb.wait() {
		return
	}
	// Паузу выждали один раз — дальше дыры пропускаем, пока не разгрузим весь
	// буфер. Иначе сборка двигалась бы по одному пакету за паузу (десяток
	// пакетов в секунду) и поток фактически вставал.
	for rb.pending > 0 {
		idx := rb.nextSeq & dlReorderMask
		s := &rb.slots[idx]
		if !s.present || s.seq != rb.nextSeq {
			rb.skipped.Add(1)
			rb.nextSeq++
			continue
		}
		buf := rb.take(s)
		rb.nextSeq++
		emit(buf[dlReorderHdrLen:], buf)
	}
	// Всё, что осталось (опоздавшие копии), отдаём в пул, чтобы счётчики и
	// память не врали.
	for i := 0; i < dlReorderSize; i++ {
		if !rb.slots[i].present {
			continue
		}
		if buf := rb.slots[i].pkt; buf != nil {
			putPktBuf(buf)
		}
		rb.slots[i] = dlReorderSlot{}
	}
	rb.pending, rb.pendingTCP = 0, 0
	rb.waitFrom = time.Time{}
}
