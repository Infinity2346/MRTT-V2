package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

var pktPool = sync.Pool{
	New: func() interface{} {
		return make([]byte, 2048)
	},
}

// pktPoolCap — потолок пула: sync.Pool не ограничивает размер, и под пиком он
// раздувается до пика трафика и не отдаёт память между сборками. Лишние буферы
// отдаём сборщику — ровно как сделано на сервере (server/buffers.go).
const pktPoolCap = 8192

var pktPooled atomic.Int64

func getPktBuf(size int) []byte {
	if pktPooled.Load() > 0 {
		pktPooled.Add(-1)
	}
	b := pktPool.Get().([]byte)
	if cap(b) < size {
		b = make([]byte, size)
	}
	return b[:size]
}

func putPktBuf(b []byte) {
	if cap(b) < 2048 {
		return
	}
	if pktPooled.Load() >= pktPoolCap {
		return
	}
	pktPooled.Add(1)
	pktPool.Put(b[:cap(b)])
}

const (
	// returnChBuf — глубина канала пакетов, готовых к записи в TUN. С запасом
	// под всплески downlink (Chrome/Telegram) через несколько TURN-воркеров,
	// чтобы Reader не дропал пакеты при кратких паузах записи в TUN.
	returnChBuf     = 8192
	prioBuf         = 256
	orderedQueueBuf = workerSendBuf * 2

	// maxDwellMS — сколько максимум миллисекунд подряд пакеты идут через один
	// и тот же worker, даже если chunk по счётчику ещё не закончился. Не режем
	// chunk чаще одного RTT (~60-100 мс), иначе смена relay внутри одного RTT
	// вызывает массовый reorder и обвал cwnd; перегруженный relay отсекается
	// сразу по переполнению SendCh.
	maxDwellMS = 100

	// prioThreshold — маленькие пакеты без flow affinity (и служебные пакеты)
	// идут через отдельный приоритетный канал (PrioCh) каждого worker'а,
	// минуя обычную chunk-очередь. TCP/QUIC с определённым 5-tuple вместо
	// этого используют OrderedCh, чтобы не разрывать порядок своего потока.
	prioThreshold = 128
)

var adOwnerSem = make(chan struct{}, 64)

// chunkSizeFor — сколько подряд пакетов такого размера отправлять в один
// worker, прежде чем переключиться на следующий.
//
// Зачем вообще chunk, а не round-robin по одному пакету: при round-robin
// каждый пакет летит через разный TURN relay с разным latency, что даёт
// reorder на другой стороне. TCP внутри туннеля интерпретирует reorder как
// потери → cwnd collapse → скорость single-flow падает до считанных KB/s.
//
// Почему размер зависит от размера пакета: крупные пакеты (объёмные данные)
// разумно группировать покрупнее — меньше переключений relay на мегабайт
// трафика. Мелкие пакеты (ACK, keepalive) — быстро переключать или вовсе
// уводить в приоритетный канал (см. prioThreshold), чтобы не накапливать
// задержку на управляющем трафике.
func chunkSizeFor(pktSize int) int {
	switch {
	case pktSize > 1100:
		return 128
	case pktSize >= 701:
		return 48
	case pktSize >= 301:
		return 16
	case pktSize >= 101:
		return 6
	default:
		return 1
	}
}

type WorkerSlot struct {
	ID        int
	SendCh    chan []byte
	PrioCh    chan []byte
	OrderedCh chan []byte // инициализируется до старта writer и не меняется

	// suspect — поток не отвечает на keepalive, хотя соседние отвечают (см.
	// liveness.go). Пока он не ответит или не переподключится, пакеты идут
	// через остальных: иначе его доля трафика и закреплённые за ним
	// TCP-соединения пропадали до самого снятия потока.
	suspect atomic.Bool
	stripe  stripePeer // сервер на этом воркере умеет собирать раздачу (stripe.go)
}

const suspectLoad = 1 << 20

// load — длина очередей; у подозрительного потока она заведомо больше любой
// настоящей, поэтому он выбирается только когда подозрительны все.
func (w *WorkerSlot) load() int {
	n := len(w.SendCh) + len(w.PrioCh) + len(w.OrderedCh)
	if w.suspect.Load() {
		n += suspectLoad
	}
	return n
}

// enqueueOrdered кладёт пакет в FIFO ordered-потока без блокирования
// dispatcher. Если очередь полна, пакет отбрасывается: перенос на другой
// worker создал бы reorder, а ожидание заблокировало бы все остальные потоки.
func (w *WorkerSlot) enqueueOrdered(pkt []byte) bool {
	if w == nil || w.OrderedCh == nil {
		return false
	}
	select {
	case w.OrderedCh <- pkt:
		return true
	default:
		return false
	}
}

type packetDevice interface {
	Read([]byte) (int, error)
	Write([]byte) (int, error)
	Close() error
}

type Dispatcher struct {
	localConn        net.PacketConn
	httpProxy        atomic.Pointer[tunnelFetchProxy]
	started          time.Time
	tunFile          packetDevice // не nil в -mode rawtun: сырые IP-пакеты вместо локального WG-loopback
	dlReorder        *dlReorderBuffer // сборка страйп-кадров даунлинка (счётчики для журнала)
	ready            chan struct{}
	firstWorkerReady chan struct{}
	firstWorkerAt    time.Time
	clientAddr       atomic.Pointer[net.Addr]
	pinner           flowPinner // TCP/QUIC и мелкие UDP-потоки → постоянный worker (только rawtun)
	mu               sync.Mutex
	workers          []*WorkerSlot
	rrIndex          int
	rrCount          int   // сколько пакетов отправлено в текущий worker в рамках текущего chunk'а
	chunkTarget      int   // целевой размер текущего chunk'а (мелкий пакет не обрывает крупный)
	lastPktTime      int64 // монотонное время последнего пакета, мс
	chunkStartTs     int64 // монотонное время начала текущего chunk'а, мс
	ReturnCh         chan []byte
	ctx              context.Context
	cancel           context.CancelFunc
	wg               sync.WaitGroup
	stats            *Stats
	firstPktUp       uint32
	firstPktDown     uint32
	firstReadErr     uint32
	firstWriteErr    uint32
	tunMTU           atomic.Int32
	appDNSMu         sync.Mutex
	appDNSChains     map[string]*dnsChain
	appDNSDial       func(ctx context.Context, network, addr string, direct bool) (net.Conn, error)

	// Диагностика TUN-пути (rawtun): сколько пакетов реально прочитано из TUN,
	// сколько ушло в воркеры (SendCh/PrioCh/OrderedCh) и сколько молча дропнуто из-за
	// перегрузки всех воркеров (строка ~358, putPktBuf без лога). Нужны, чтобы
	// отличить "трафик из TUN не читается вообще" от "читается, но дропается
	// из-за перегруженных воркеров" — оба выглядят одинаково снаружи (сервер
	// не видит пакетов от клиента), но чинятся по-разному.
	tunReadCount       atomic.Uint64
	tunSentCount       atomic.Uint64
	tunDroppedCount    atomic.Uint64
	returnDroppedCount atomic.Uint64
	downWriteErrors    atomic.Uint64
	stripeIn           *stripeAssembler // раздача от сервера
	stripeRTT          stripeRTT
}

// receiveStriped собирает раздачу сервера и отдаёт пакеты по порядку.
func (d *Dispatcher) receiveStriped(frame []byte) (late bool) {
	return d.stripeIn.push(frame)
}

func (d *Dispatcher) newStripeIn() *stripeAssembler {
	clone := func(b []byte) []byte {
		p := getPktBuf(len(b))
		copy(p, b)
		return p
	}
	return newStripeAssembler(func(b []byte) {
		p := clone(b)
		select {
		case d.ReturnCh <- p:
		default:
			d.returnDroppedCount.Add(1)
			putPktBuf(p)
		}
	}, clone, putPktBuf)
}

// queueSnapshot читает длины каналов и атомарные счётчики без блокировки
// горячего пути на время форматирования статистики.
func (d *Dispatcher) queueSnapshot() statsQueueSnapshot {
	d.mu.Lock()
	defer d.mu.Unlock()

	s := statsQueueSnapshot{
		workerCount:   len(d.workers),
		returnQueued:  len(d.ReturnCh),
		tunRead:       d.tunReadCount.Load(),
		tunSent:       d.tunSentCount.Load(),
		tunDropped:    d.tunDroppedCount.Load(),
		returnDropped: d.returnDroppedCount.Load(),
		downErrors:    d.downWriteErrors.Load(),
	}
	for _, w := range d.workers {
		if w == nil {
			continue
		}
		s.workerQueued += len(w.SendCh) + len(w.PrioCh) + len(w.OrderedCh)
	}
	return s
}

func NewDispatcher(ctx context.Context, localConn net.PacketConn, stats *Stats) *Dispatcher {
	dctx, dcancel := context.WithCancel(ctx)
	ready := make(chan struct{})
	close(ready) // localConn уже доступен — читаем/пишем сразу, как и раньше
	d := &Dispatcher{
		localConn:        localConn,
		ready:            ready,
		firstWorkerReady: make(chan struct{}),
		ReturnCh:         make(chan []byte, returnChBuf),
		ctx:              dctx,
		cancel:           dcancel,
		stats:            stats,
		started:          time.Now(),
	}

	d.stripeIn = d.newStripeIn()
	d.dlReorder = newDLReorderBuffer()
	stats.attachDispatcher(d)
	d.wg.Add(4)
	go d.readLoop()
	go d.writeLoop()
	go d.reorderLogLoop()
	go d.lossReportLoop()
	return d
}

// NewDispatcherPendingTUN — вариант для -mode rawtun: TUN-fd ещё не получен
// от Android на момент старта воркеров (Android поднимает TUN только ПОСЛЕ
// того, как сервер назначит IP/DNS/MTU через RAWCONF — см. protocol.go
// RequestRawConfig). Горутины readLoop/writeLoop стартуют сразу, но ждут
// AttachTUN() прежде чем начать реальный ввод-вывод.
func NewDispatcherPendingTUN(ctx context.Context, stats *Stats) *Dispatcher {
	dctx, dcancel := context.WithCancel(ctx)
	d := &Dispatcher{
		ready:            make(chan struct{}),
		firstWorkerReady: make(chan struct{}),
		ReturnCh:         make(chan []byte, returnChBuf),
		ctx:              dctx,
		cancel:           dcancel,
		stats:            stats,
		started:          time.Now(),
	}

	d.stripeIn = d.newStripeIn()
	d.dlReorder = newDLReorderBuffer()
	stats.attachDispatcher(d)
	d.wg.Add(4)
	go d.readLoop()
	go d.writeLoop()
	go d.reorderLogLoop()
	go d.lossReportLoop()
	return d
}

// AttachTUN подключает полученный от Android TUN-fd к уже запущенному
// диспетчеру и снимает блокировку с readLoop/writeLoop.
func (d *Dispatcher) AttachTUN(f packetDevice) {
	d.mu.Lock()
	if d.ctx.Err() != nil {
		d.mu.Unlock()
		if f != nil {
			_ = f.Close()
		}
		return
	}
	d.tunFile = f
	d.mu.Unlock()
	close(d.ready)
}

func (d *Dispatcher) Shutdown() {
	d.cancel()
	if d.stripeIn != nil {
		d.stripeIn.close()
	}
	d.mu.Lock()
	tunFile := d.tunFile
	d.mu.Unlock()
	if tunFile != nil {
		if file, ok := tunFile.(*os.File); ok {
			_ = file.SetReadDeadline(time.Now())
		}
		_ = tunFile.Close()
	}
	if d.localConn != nil {
		_ = d.localConn.SetReadDeadline(time.Now())
	}
	d.wg.Wait()
}

func (d *Dispatcher) Register(w *WorkerSlot) {
	// Register publishes the slot to dispatchPacket. Initialize the channel
	// before that publication; the writer and all readers then see one stable
	// channel without a lazy-initialization race.
	if w.OrderedCh == nil {
		w.OrderedCh = make(chan []byte, orderedQueueBuf)
	}
	d.mu.Lock()
	d.workers = append(d.workers, w)
	count := len(d.workers)
	if d.firstWorkerReady != nil && d.firstWorkerAt.IsZero() {
		d.firstWorkerAt = time.Now()
		close(d.firstWorkerReady)
	}
	d.mu.Unlock()
	log.Printf("[ДИСП] Воркер #%d зарегистрирован (всего: %d)", w.ID, count)
}

func (d *Dispatcher) Unregister(slot *WorkerSlot) {
	d.stripeRTT.forget(&slot.stripe)
	d.mu.Lock()
	for i, w := range d.workers {
		if w == slot {
			d.workers = append(d.workers[:i], d.workers[i+1:]...)
			break
		}
	}
	remaining := len(d.workers)
	// Подстраховка: если текущий rrIndex вылез за границу после удаления
	if remaining == 0 {
		d.rrIndex = 0
	} else if d.rrIndex >= remaining {
		d.rrIndex = d.rrIndex % remaining
	}
	d.rrCount = 0
	d.chunkTarget = 0
	d.mu.Unlock()
	log.Printf("[ДИСП] Воркер #%d отключён (осталось: %d)", slot.ID, remaining)
}

// readLoop читает пакеты (из локального WG-loopback или TUN) и распределяет
// по workers адаптивными chunk'ами.
//
// Логика: отправляем chunkSizeFor(размер) подряд пакетов в один worker, потом
// переходим к следующему. Если текущий worker перегружен (канал полный) —
// немедленно ищем свободный worker и начинаем новый chunk на нём. Маленькие
// пакеты (вероятно ACK, см. prioThreshold) уходят через отдельный
// приоритетный канал, минуя очередь данных. maxDwellMS — предохранитель:
// если текущий relay начал тормозить, не ждём весь chunk целиком. Это
// гарантирует:
//   - В рамках chunk пакеты идут через один TURN relay → in-order delivery
//   - Между chunks — разные relay → максимальная агрегатная скорость
//   - ACK не застревают за большими chunk'ами данных на медленном relay
//   - Нет блокировки, нет буферизации сверх необходимого
func (d *Dispatcher) readLoop() {
	defer d.wg.Done()

	select {
	case <-d.ctx.Done():
		return
	case <-d.ready:
	}
	if d.tunFile != nil {
		rawDiagf("readLoop: разблокирован, начинаю читать из TUN")
	}

	buf := make([]byte, readBufSize)
	for {
		if err := d.ctx.Err(); err != nil {
			return
		}

		var n int
		var addr net.Addr
		var err error
		if d.tunFile != nil {
			n, err = d.tunFile.Read(buf)
		} else {
			n, addr, err = d.localConn.ReadFrom(buf)
		}
		if err != nil {
			if d.ctx.Err() != nil {
				return
			}
			if atomic.CompareAndSwapUint32(&d.firstReadErr, 0, 1) {
				src := "localConn"
				if d.tunFile != nil {
					src = "tunFile"
				}
				rawDiagf("readLoop: первая ошибка чтения из %s: %v", src, err)
			}
			time.Sleep(10 * time.Millisecond)
			continue
		}

		// DNS приложений (IPv4/UDP:53 из TUN): выбор DNS для сайта и реклама.
		if d.tunFile != nil && n > 0 && IsDNS(buf[:n]) {
			if d.handleSiteDNS(buf[:n]) {
				continue
			}
			if phishing.enabled.Load() && phishing.check(extractDNSQueryDomain(buf[:n])) {
				if reply := buildDNSStatusReply(buf[28:n], 3); reply != nil {
					for _, p := range d.wrapDNSReplyPackets(buf[:n], reply) {
						_, _ = d.tunFile.Write(p)
					}
					continue
				}
			}
			if filter := adFilter; filter != nil && !filter.perApp {
				if replyLen, ok := filter.Reply(buf[:n]); ok {
					observeSmartAIDNS(buf[:n], true)
					_, _ = d.tunFile.Write(buf[:replyLen])
					continue
				}
			}
			observeSmartAIDNS(buf[:n], false)
		} else if d.tunFile != nil && n >= 20 {
			observeSmartAITLSSNI(buf[:n])
			if d.handleSitePacket(buf[:n]) {
				continue
			}
		}

		// Прямой выход для приложений «Только AdBlock» (см. direct_exit.go):
		// их DNS перехвачен выше, а обычный трафик, пока включён туннель,
		// не должен идти через удалённый узел.
		if d.tunFile != nil && n > 0 && directExit.route(d, buf[:n]) {
			d.stats.TotalBytesUp.Add(int64(n))
			d.tunReadCount.Add(1)
			continue
		}

		if d.tunFile == nil {
			d.clientAddr.Store(&addr)
		}
		d.stats.TotalBytesUp.Add(int64(n))

		if d.tunFile != nil {
			c := d.tunReadCount.Add(1)
			if c == 1 || c == 200 || c%10000 == 0 {
				rawDiagf("readLoop: прочитано из TUN=%d отправлено=%d дропнуто=%d",
					c, d.tunSentCount.Load(), d.tunDroppedCount.Load())
			}
		}

		if atomic.CompareAndSwapUint32(&d.firstPktUp, 0, 1) {
			if d.tunFile != nil {
				log.Printf("[ДИСП] [ДЕБАГ] Получен ПЕРВЫЙ пакет от TUN (%d байт)", n)
			} else {
				log.Printf("[ДИСП] [ДЕБАГ] Получен ПЕРВЫЙ пакет от локального клиента (%d байт) с адреса %s", n, addr.String())
			}
		}

		d.dispatchPacket(buf[:n])
	}
}

func (d *Dispatcher) nextLeastLoaded(start int) int {
	nw := len(d.workers)
	if nw == 0 {
		return 0
	}
	base := start % nw
	bestIdx := base
	bestLoad := d.workers[base].load()
	for i := 1; i < nw && bestLoad > 0; i++ {
		idx := (base + i) % nw
		if load := d.workers[idx].load(); load < bestLoad {
			bestIdx = idx
			bestLoad = load
		}
	}
	return bestIdx
}

func (d *Dispatcher) dispatchPacket(buf []byte) {
	n := len(buf)
	pkt := getPktBuf(n)
	copy(pkt, buf[:n])
	pktSize := n

	d.mu.Lock()
	nw := len(d.workers)
	if nw == 0 {
		d.mu.Unlock()
		putPktBuf(pkt)
		if d.tunFile != nil {
			d.tunDroppedCount.Add(1)
		}
		return
	}

	now := time.Since(d.started).Milliseconds() + 1
	lastTime := d.lastPktTime
	d.lastPktTime = now
	if lastTime > 0 && now-lastTime > maxDwellMS ||
		d.workers[d.rrIndex%nw].suspect.Load() && hasResponsive(d.workers) {
		// Была пауза >maxDwellMS или текущий worker перестал отвечать —
		// начинаем новый chunk на самом свободном worker'е.
		d.rrIndex = d.nextLeastLoaded(d.rrIndex + 1)
		d.rrCount = 0
		d.chunkTarget = 0
		d.chunkStartTs = now
	}

	// rawtun: TCP/QUIC закрепляем за одним worker и отправляем все их пакеты
	// в один OrderedCh. Это важнее round-robin: reorder между relay обрывает
	// TCP congestion window и снижает скорость загрузок и видео.
	dispatch := udpUndecided
	if d.tunFile != nil {
		if sent, handled := d.pinner.stripe(d.workers, pkt, now); handled {
			putPktBuf(pkt)
			if sent {
				d.tunSentCount.Add(1)
			} else {
				d.tunDroppedCount.Add(1)
			}
			d.mu.Unlock()
			return
		}
		var orderedWorker *WorkerSlot
		dispatch, orderedWorker = d.pinner.route(d.workers, pkt, now)
		if dispatch == udpOrdered {
			// enqueueOrdered is nonblocking. Keep d.mu until the send completes:
			// Unregister must not remove the worker between route selection and
			// enqueue, otherwise the packet can be accepted by a stopped writer.
			if orderedWorker == nil || !orderedWorker.enqueueOrdered(pkt) {
				putPktBuf(pkt)
				c := d.tunDroppedCount.Add(1)
				if c == 1 || c%50 == 0 {
					rawDiagf("readLoop: ordered packet ДРОПНУТ — очередь worker переполнена (дропнуто всего=%d)", c)
				}
				d.mu.Unlock()
				return
			}
			d.tunSentCount.Add(1)
			d.mu.Unlock()
			return
		}
		if dispatch == udpPinned {
			d.tunSentCount.Add(1)
			d.mu.Unlock()
			return
		}
	}

	// Маленькие пакеты (вероятно ACK) — отдельный приоритетный канал с
	// фолбэком на любой другой worker, чтобы не застревать за большим
	// chunk'ом данных на текущем relay.
	if pktSize <= prioThreshold && dispatch != udpBulk {
		idx := d.rrIndex % nw
		sentPrio := false
		select {
		case d.workers[idx].PrioCh <- pkt:
			sentPrio = true
		default:
			for i := 1; i < nw; i++ {
				alt := (idx + i) % nw
				select {
				case d.workers[alt].PrioCh <- pkt:
					sentPrio = true
				default:
				}
				if sentPrio {
					break
				}
			}
		}
		if sentPrio {
			if d.tunFile != nil {
				d.tunSentCount.Add(1)
			}
			d.mu.Unlock()
			return
		}
		// Все приоритетные каналы заняты — падаем в обычную очередь ниже.
	}

	chunk := chunkSizeFor(pktSize)

	if d.chunkStartTs == 0 {
		d.chunkStartTs = now
	} else if now-d.chunkStartTs >= maxDwellMS {
		// Текущий relay держит chunk дольше maxDwellMS — переключаемся на
		// самый свободный worker (при равной нагрузке — следующий по кругу).
		d.rrIndex = d.nextLeastLoaded(d.rrIndex + 1)
		d.rrCount = 0
		d.chunkTarget = 0
		d.chunkStartTs = now
	}

	sent := false
	idx := d.rrIndex % nw
	if d.rrCount == 0 || chunk > d.chunkTarget {
		d.chunkTarget = chunk
	}

	// Пробуем текущий worker (chunk affinity)
	w := d.workers[idx]
	select {
	case w.SendCh <- pkt:
		sent = true
		d.rrCount++
		if d.rrCount >= d.chunkTarget {
			d.rrIndex = d.nextLeastLoaded(idx + 1)
			d.rrCount = 0
			d.chunkTarget = 0
			d.chunkStartTs = now
		}
	default:
		// Текущий worker перегружен — пробуем самый свободный, затем остальные
		altStart := d.nextLeastLoaded(idx + 1)
		for i := 0; i < nw; i++ {
			altIdx := (altStart + i) % nw
			if altIdx == idx {
				continue
			}
			select {
			case d.workers[altIdx].SendCh <- pkt:
				sent = true
				d.rrIndex = altIdx
				d.rrCount = 1 // первый пакет нового chunk'а уже отправлен
				d.chunkTarget = chunk
				d.chunkStartTs = now
			default:
			}
			if sent {
				break
			}
		}
	}

	if sent {
		if d.tunFile != nil {
			d.tunSentCount.Add(1)
		}
	} else {
		// Все workers перегружены — сдвигаем указатель, пакет дропается
		d.rrIndex = (idx + 1) % nw
		d.rrCount = 0
		d.chunkTarget = 0
		putPktBuf(pkt)
		if d.tunFile != nil {
			c := d.tunDroppedCount.Add(1)
			if c == 1 || c%50 == 0 {
				rawDiagf("readLoop: пакет из TUN ДРОПНУТ — все воркеры перегружены (дропнуто всего=%d)", c)
			}
		}
	}
	d.mu.Unlock()
}

func (d *Dispatcher) writeLoop() {
	defer d.wg.Done()

	select {
	case <-d.ctx.Done():
		return
	case <-d.ready:
	}

	reorder := d.dlReorder
	if reorder == nil {
		reorder = newDLReorderBuffer()
	}
	var flushTimer *time.Timer
	var flushCh <-chan time.Time
	armFlush := func() {
		if reorder.pending > 0 {
			if flushTimer == nil {
				flushTimer = time.NewTimer(25 * time.Millisecond)
				flushCh = flushTimer.C
			} else if flushCh == nil {
				flushTimer.Reset(25 * time.Millisecond)
				flushCh = flushTimer.C
			}
		} else if flushTimer != nil && flushCh != nil {
			if !flushTimer.Stop() {
				select {
				case <-flushTimer.C:
				default:
				}
			}
			flushCh = nil
		}
	}
	defer func() {
		if flushTimer != nil {
			flushTimer.Stop()
		}
	}()

	deliver := func(pkt []byte, rawBuf []byte) {
		if proxy := d.httpProxy.Load(); proxy != nil && proxy.receive(pkt) {
			d.stats.TotalBytesDown.Add(int64(len(pkt)))
			putPktBuf(rawBuf)
			return
		}
		if d.tunFile != nil {
			if atomic.CompareAndSwapUint32(&d.firstPktDown, 0, 1) {
				log.Printf("[ДИСП] [ДЕБАГ] Отправляем ПЕРВЫЙ пакет обратно в TUN (%d байт)", len(pkt))
			}
			if _, err := d.tunFile.Write(pkt); err != nil {
				d.downWriteErrors.Add(1)
				if d.ctx.Err() != nil {
					putPktBuf(rawBuf)
					return
				}
				if atomic.CompareAndSwapUint32(&d.firstWriteErr, 0, 1) {
					rawDiagf("writeLoop: первая ошибка записи в tunFile: %v", err)
				}
			}
			d.stats.TotalBytesDown.Add(int64(len(pkt)))
			putPktBuf(rawBuf)
			return
		}

		addrPtr := d.clientAddr.Load()
		if addrPtr == nil {
			putPktBuf(rawBuf)
			return
		}
		addr := *addrPtr
		if atomic.CompareAndSwapUint32(&d.firstPktDown, 0, 1) {
			log.Printf("[ДИСП] [ДЕБАГ] Отправляем ПЕРВЫЙ пакет обратно локальному клиенту (%d байт) на адрес %s", len(pkt), addr.String())
		}
		if _, err := d.localConn.WriteTo(pkt, addr); err != nil {
			d.downWriteErrors.Add(1)
			if d.ctx.Err() != nil {
				putPktBuf(rawBuf)
				return
			}
		}
		d.stats.TotalBytesDown.Add(int64(len(pkt)))
		putPktBuf(rawBuf)
	}

	for {
		select {
		case <-d.ctx.Done():
			return
		case now := <-flushCh:
			flushCh = nil
			if reorder.pending > 0 {
				reorder.flushExpired(now, deliver)
				armFlush()
			}
		case pkt := <-d.ReturnCh:
			if len(pkt) >= dlReorderHdrLen+20 && pkt[0] == dlReorderMagic {
				reorder.push(pkt, time.Now(), deliver)
				armFlush()
			} else {
				deliver(pkt, pkt)
			}
		}
	}
}

// reorderLogLoop пишет в журнал, сколько даунлинк-пакетов сборщик не дождался.
//
// Это главный прибор для «файл качается медленно, а видео летает»: каждый
// пропуск — это дырка для внутреннего TCP (повторная передача и половина окна),
// а для QUIC — обычная потеря. Если процент пропусков растёт, виноват наш
// страйп по релеям с разной задержкой, а не сайт.
// lossReportLoop сообщает серверу, сколько пакетов раздачи не дошло за
// последнее окно. Сервер по этому отчёту подбирает темп отправки в каждый
// relay (server/raw.go, paceLoop): без обратной связи relay выбрасывает
// пачки сверх своей нормы, и скорость упирается в единицы Мбит/с.
func (d *Dispatcher) lossReportLoop() {
	defer d.wg.Done()
	t := time.NewTicker(250 * time.Millisecond)
	defer t.Stop()
	for {
		select {
		case <-d.ctx.Done():
			return
		case <-t.C:
		}
		if d.dlReorder == nil {
			continue
		}
		pkts := d.dlReorder.lossPkts.Load()
		if pkts <= 0 {
			continue
		}
		// Хвост из пробелов — чтобы кадр не был короче обычного медиапакета.
		frame := []byte(fmt.Sprintf("\x02LOSS:%d:%d", d.dlReorder.lossPermille.Load(), pkts))
		for len(frame) < 28 {
			frame = append(frame, ' ')
		}
		d.mu.Lock()
		var slot *WorkerSlot
		bestLoad := 0
		for _, w := range d.workers {
			if w.suspect.Load() {
				continue
			}
			if l := w.load(); slot == nil || l < bestLoad {
				slot, bestLoad = w, l
			}
		}
		d.mu.Unlock()
		if slot == nil {
			continue
		}
		buf := getPktBuf(len(frame))
		copy(buf, frame)
		select {
		case slot.PrioCh <- buf:
		default:
			putPktBuf(buf)
		}
	}
}

func (d *Dispatcher) reorderLogLoop() {
	defer d.wg.Done()
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	var lastPushed, lastSkipped uint64
	warnedNoStripe := false
	for {
		select {
		case <-d.ctx.Done():
			return
		case <-ticker.C:
			rb := d.dlReorder
			if rb == nil {
				continue
			}
			pushed, skipped := rb.pushed.Load(), rb.skipped.Load()
			late, dup := rb.late.Load(), rb.duplicate.Load()
			dPushed := pushed - lastPushed
			dSkipped := skipped - lastSkipped
			lastPushed, lastSkipped = pushed, skipped
			if dPushed == 0 && dSkipped == 0 {
				// Трафик идёт, а нумерованных кадров нет: сервер шлёт каждый
				// поток одним relay. Именно так скачивание и упирается в один
				// TURN, поэтому об этом стоит сказать в журнале один раз.
				if !warnedNoStripe && d.stats.TotalBytesDown.Load() > 0 {
					warnedNoStripe = true
					log.Printf("[ПОРЯДОК] нумерованной раздачи нет: сервер шлёт пакеты без номеров (каждый поток идёт одним relay)")
				}
				continue
			}
			percent := 0.0
			if dPushed > 0 {
				percent = 100 * float64(dSkipped) / float64(dPushed)
			}
			log.Printf("[ПОРЯДОК] принято %d, пропущено %d (%.2f%%), опоздало %d, повторов %d, потери по номерам %d‰",
				dPushed, dSkipped, percent, late, dup, rb.lossPermille.Load())
		}
	}
}
