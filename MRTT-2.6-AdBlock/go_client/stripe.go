package main

// Раздача одного большого потока (файл, видео) по всем живым воркерам сразу.
//
// Кадр: 0xF2 | номер потока (4) | номер пакета (4) | IP-пакет. Получатель
// расставляет пакеты по номерам и отдаёт их дальше в исходном порядке, поэтому
// TCP и QUIC не видят перестановок между relay. Обе стороны сначала
// договариваются кадром stripeHello; прежние сборки его пропускают, и с ними
// всё работает по-старому.
//
// Мелкие и медленные потоки (звонки, игры, страницы, подтверждения) сюда не
// попадают: они закреплены за своим воркером и файла не ждут.
//
// server/stripe.go содержит тот же код: у сервера отдельный Go-модуль.

import (
	"encoding/binary"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

const (
	stripeMagic  = 0xF2
	stripeHdrLen = 9
	stripeWindow = 1024
	// stripeWait — сколько ждать отставший пакет, прежде чем идти дальше без него.
	stripeWait = 40 * time.Millisecond
	// stripeFirstWait — сколько ждать самый первый кадр: он идёт прежним
	// воркером вслед за ещё не доехавшими обычными пакетами.
	stripeFirstWait  = 200 * time.Millisecond
	stripeMaxStreams = 64
	stripeIdle       = 30 * time.Second

	// Поток считается большим, когда идёт быстрее 1 Мбит/с и накопил 48 КБ.
	stripeLeakPerMS  = 125
	stripeStartBytes = 48 * 1024
	stripeLargePkt   = 600
	stripeQuietMS    = 1000

	// Воркер, чьи пакеты постоянно опаздывают, на время выходит из раздачи.
	// Пробуем его снова через минуту, а если опять опаздывает, то всё реже.
	stripeMeterPkts = 16
	stripeSlowMS    = 60_000

	// Столько кадров подряд идёт одним воркером, если его очередь не растёт:
	// меньше переключений между горутинами, а окно сборки это не замечает.
	stripeBurst = 4

	stripeHello = "\x01MRTT-STRIPE1"
	stripeSlow  = "\x01MRTT-STRIPE-SLOW"
)

// stripeFlow — состояние отправителя для одного TCP/QUIC-потока.
type stripeFlow struct {
	id, seq uint32
	bytes   int64
	last    int64
	on      bool
}

// wants сообщает, пора ли раздавать поток, и ведёт учёт его скорости.
func (f *stripeFlow) wants(size int, now int64) bool {
	idle := now - f.last
	f.last = now
	if idle > stripeQuietMS {
		*f = stripeFlow{last: now}
	} else if idle > 0 {
		f.bytes = max(0, f.bytes-idle*stripeLeakPerMS)
	}
	if size > stripeLargePkt {
		f.bytes += int64(size)
	}
	return f.on || f.bytes >= stripeStartBytes
}

func (f *stripeFlow) header(dst []byte) {
	dst[0] = stripeMagic
	binary.BigEndian.PutUint32(dst[1:5], f.id)
	binary.BigEndian.PutUint32(dst[5:9], f.seq)
}

// stripePeer — может ли воркер участвовать в раздаче.
type stripePeer struct {
	ready     atomic.Bool
	slowUntil atomic.Int64 // unix ms
	slowTimes atomic.Int32
}

func (p *stripePeer) usable(nowUnixMS int64) bool {
	return p.ready.Load() && p.slowUntil.Load() <= nowUnixMS
}

func (p *stripePeer) noteSlow() {
	now := time.Now().UnixMilli()
	if p.slowUntil.Load() > now {
		return // ответ на пакеты, отправленные до паузы
	}
	times := p.slowTimes.Add(1)
	p.slowUntil.Store(now + stripeSlowMS<<min(times-1, 3))
}

// stripeRTT следит за задержкой воркеров по ответам на keepalive. Воркер,
// который заметно медленнее быстрых, в раздаче только мешал бы: остальные
// пакеты ждали бы его. Выключается сразу, не дожидаясь опозданий.
type stripeRTT struct {
	mu   sync.Mutex
	seen map[*stripePeer][]time.Duration
}

// stripeRTTGap — допустимая разница туда-обратно; в одну сторону это половина,
// то есть меньше stripeWait.
const stripeRTTGap = 70 * time.Millisecond

// note запоминает замер и сообщает, что воркер слишком медленный. Берётся
// меньший из последних трёх: разовая задержка сети ничего не решает.
func (r *stripeRTT) note(p *stripePeer, rtt time.Duration) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.seen == nil {
		r.seen = make(map[*stripePeer][]time.Duration)
	}
	last := append(r.seen[p], rtt)
	last = last[max(0, len(last)-3):]
	r.seen[p] = last
	// Сравниваем не с самым быстрым, а с быстрой четвертью: один ошибочно
	// маленький замер не должен выключить всех остальных.
	all := make([]time.Duration, 0, len(r.seen))
	for _, v := range r.seen {
		all = append(all, slices.Min(v))
	}
	slices.Sort(all)
	return slices.Min(last) > all[(len(all)-1)/4]+stripeRTTGap
}

func (r *stripeRTT) forget(p *stripePeer) {
	r.mu.Lock()
	delete(r.seen, p)
	r.mu.Unlock()
}

// stripeMeter — доля опоздавших пакетов одного воркера у получателя.
type stripeMeter struct{ got, late int }

// note возвращает true, когда пора попросить отправителя обойти этот воркер.
func (m *stripeMeter) note(late bool) bool {
	m.got++
	if late {
		m.late++
	}
	if m.got < stripeMeterPkts {
		return false
	}
	slow := m.late*2 >= m.got
	*m = stripeMeter{}
	return slow
}

type stripeStream struct {
	next    uint32
	pending int
	started bool // первый кадр уже был
	last    time.Time
	slots   [stripeWindow]stripeSlot
}

type stripeSlot struct {
	data []byte
	at   time.Time
}

// stripeAssembler собирает потоки одного собеседника.
type stripeAssembler struct {
	mu      sync.Mutex
	streams map[uint32]*stripeStream
	emit    func([]byte) // вызывается под mu, буфер после возврата не хранит
	clone   func([]byte) []byte
	free    func([]byte)
	timer   *time.Timer
	armed   bool
	closed  bool
}

func newStripeAssembler(emit func([]byte), clone func([]byte) []byte, free func([]byte)) *stripeAssembler {
	return &stripeAssembler{streams: make(map[uint32]*stripeStream), emit: emit, clone: clone, free: free}
}

// push принимает кадр целиком. late — пакет пришёл после того, как его
// перестали ждать; он всё равно отдаётся, чтобы TCP не слал его заново.
func (a *stripeAssembler) push(frame []byte) (late bool) {
	id := binary.BigEndian.Uint32(frame[1:5])
	seq := binary.BigEndian.Uint32(frame[5:9])
	data := frame[stripeHdrLen:]
	now := time.Now()
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.closed {
		return false
	}
	s := a.streams[id]
	if s == nil {
		a.dropIdle(now)
		s = &stripeStream{}
		a.streams[id] = s
	}
	s.last = now
	diff := int32(seq - s.next)
	if diff < -64*stripeWindow {
		// Тот же номер у нового потока: телефон перезапустили.
		a.discard(s)
		s.next, s.started, diff = 0, false, int32(seq)
	}
	if diff == 0 {
		s.started = true
		a.emit(data)
		s.next++
		a.drain(s)
		return false
	}
	if diff < 0 {
		a.emit(data)
		return true
	}
	if diff >= stripeWindow {
		a.advance(s, seq-stripeWindow+1)
	}
	slot := &s.slots[seq%stripeWindow]
	if seq == s.next {
		a.emit(data)
		s.next++
		a.drain(s)
		return false
	}
	if slot.data != nil {
		return false // повтор
	}
	slot.data, slot.at = a.clone(data), now
	s.pending++
	a.arm(stripeWait)
	return false
}

func (a *stripeAssembler) drain(s *stripeStream) {
	for s.pending > 0 {
		slot := &s.slots[s.next%stripeWindow]
		if slot.data == nil {
			return
		}
		a.emit(slot.data)
		a.free(slot.data)
		slot.data = nil
		s.pending--
		s.next++
	}
}

// advance двигает окно к target, отдавая всё, что уже пришло.
func (a *stripeAssembler) advance(s *stripeStream, target uint32) {
	for s.pending > 0 && int32(target-s.next) > 0 {
		if s.slots[s.next%stripeWindow].data == nil {
			s.next++
			continue
		}
		a.drain(s)
	}
	if int32(target-s.next) > 0 {
		s.next = target
	}
	a.drain(s)
}

func (a *stripeAssembler) discard(s *stripeStream) {
	for i := range s.slots {
		if s.slots[i].data != nil {
			a.free(s.slots[i].data)
			s.slots[i].data = nil
		}
	}
	s.pending = 0
}

func (a *stripeAssembler) dropIdle(now time.Time) {
	var oldest uint32
	var oldestAt time.Time
	for id, s := range a.streams {
		if s.pending == 0 && now.Sub(s.last) > stripeIdle {
			delete(a.streams, id)
			continue
		}
		if oldestAt.IsZero() || s.last.Before(oldestAt) {
			oldest, oldestAt = id, s.last
		}
	}
	if len(a.streams) >= stripeMaxStreams {
		s := a.streams[oldest]
		a.advance(s, s.next+stripeWindow)
		delete(a.streams, oldest)
	}
}

func (a *stripeAssembler) arm(after time.Duration) {
	if a.armed || a.closed {
		return
	}
	a.armed = true
	if a.timer == nil {
		a.timer = time.AfterFunc(after, a.expire)
	} else {
		a.timer.Reset(after)
	}
}

// expire пропускает дыры, которых ждали дольше stripeWait.
func (a *stripeAssembler) expire() {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.armed = false
	if a.closed {
		return
	}
	now := time.Now()
	next := time.Duration(-1)
	for _, s := range a.streams {
		for s.pending > 0 {
			first := s.next
			for s.slots[first%stripeWindow].data == nil {
				first++
			}
			wait := stripeWait
			if !s.started {
				wait = stripeFirstWait
			}
			left := wait - now.Sub(s.slots[first%stripeWindow].at)
			if left > 0 {
				if next < 0 || left < next {
					next = left
				}
				break
			}
			s.next, s.started = first, true
			a.drain(s)
		}
	}
	if next >= 0 {
		a.arm(max(next, time.Millisecond))
	}
}

func (a *stripeAssembler) close() {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.closed = true
	if a.timer != nil {
		a.timer.Stop()
	}
	for _, s := range a.streams {
		a.discard(s)
	}
	clear(a.streams)
}
