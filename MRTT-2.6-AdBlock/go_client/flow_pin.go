package main

import (
	"math/rand/v2"
	"time"
)

// Закрепление TCP/QUIC и мелких UDP-потоков за одним worker (только -mode
// rawtun: только там диспетчер видит сырые IP-пакеты; в VPN-режиме весь
// трафик — один зашифрованный UDP-поток локального WireGuard).
//
// TCP и QUIC не должны размазываться между независимыми TURN-relay: разные
// relay имеют разную задержку, поэтому пакеты одного потока приходят не по
// порядку. TCP интерпретирует reorder как потери и снижает congestion
// window; QUIC также теряет пропускную способность при постоянных
// перепосылках. Поэтому эти потоки закрепляются за worker по 5-tuple и все
// их пакеты проходят через один OrderedCh — в том числе маленькие ACK и
// крупные данные. Разные потоки по-прежнему распределяются по worker для
// агрегатной скорости.
//
// Мелкие не-QUIC UDP-потоки (игры, голос, DNS) тоже держатся на одном worker,
// но используют PrioCh, как и раньше. Крупный обычный UDP остаётся на
// chunk-раздаче: для него нет единого ordered-потока, а TCP/QUIC уже
// обработаны отдельно выше.

const (
	// pinnedUDPMax — UDP-пакеты до этого размера (байт, с IP-заголовком)
	// закрепляются за worker.
	pinnedUDPMax = 600
	// pinnedFlowIdleMS — через сколько тишины поток забывается.
	pinnedFlowIdleMS = 30_000
	// pinnedFlowMax — ограничение таблицы обычного UDP. Таблица ordered-потоков
	// не очищается принудительно: сброс перенёс бы TCP/QUIC на другой relay.
	pinnedFlowMax = 4096
	// pinnedSweepEveryMS — как часто чистить устаревшие потоки.
	pinnedSweepEveryMS = 5_000
	pinnedBurstBytes         = 32 * 1024
	pinnedRefillPerMS        = 128
	orderedRotateTCPBytes    = 256 * 1024
	orderedRotateQUICBytes   = 128 * 1024
	orderedCongestQueue      = 16
)

type flowKey struct {
	src, dst     [16]byte
	sport, dport uint16
	proto        byte
}

type pinnedFlow struct {
	worker   *WorkerSlot
	lastSeen int64
	backlog  int64
	bulk     bool
	stripe   stripeFlow // только TCP/QUIC
}

type udpDispatch int

const (
	udpUndecided udpDispatch = iota
	udpPinned
	udpBulk
	// udpOrdered означает, что worker выбран, но packet ещё не отправлен.
	// Dispatcher кладёт его в OrderedCh выбранного worker.
	udpOrdered
)

type flowPinner struct {
	flows        map[flowKey]*pinnedFlow
	orderedFlows map[flowKey]*pinnedFlow
	lastSweep    int64
	rr           int
	stripeRR     int
	stripeID     uint32
	stripeLast   *WorkerSlot
	stripeRun    int
}

// flowKeyFromL4 заполняет protocol + 4-tuple для TCP или UDP. offset указывает
// на начало L4-заголовка; для TCP проверяется полный минимальный заголовок,
// для UDP — его минимальный размер.
func flowKeyFromL4(k *flowKey, src, dst []byte, proto byte, pkt []byte, offset int) bool {
	if proto != 6 && proto != 17 {
		return false
	}
	headerLen := 8
	if proto == 6 {
		headerLen = 20
	}
	if offset < 0 || len(pkt) < offset+headerLen {
		return false
	}
	copy(k.src[:], src)
	copy(k.dst[:], dst)
	k.proto = proto
	k.sport = uint16(pkt[offset])<<8 | uint16(pkt[offset+1])
	k.dport = uint16(pkt[offset+2])<<8 | uint16(pkt[offset+3])
	return true
}

// parseFlowKey достаёт protocol + 4-tuple из IPv4/IPv6 TCP/UDP-пакета.
// Фрагментированные пакеты не закрепляются: у последующих фрагментов нет
// L4-заголовка, а смешивание их с обычным chunk-путём вызвало бы reorder.
// Для IPv6 также пропускаются extension headers.
func parseFlowKey(pkt []byte) (flowKey, bool) {
	var k flowKey
	if len(pkt) < 1 {
		return k, false
	}
	switch pkt[0] >> 4 {
	case 4:
		if len(pkt) < 20 {
			return k, false
		}
		ihl := int(pkt[0]&0x0f) * 4
		if ihl < 20 || len(pkt) < ihl {
			return k, false
		}
		// DF разрешён, а MF или nonzero offset означают фрагмент.
		if pkt[6]&0x20 != 0 || (uint16(pkt[6])&0x1f)<<8|uint16(pkt[7]) != 0 {
			return k, false
		}
		if !flowKeyFromL4(&k, pkt[12:16], pkt[16:20], pkt[9], pkt, ihl) {
			return flowKey{}, false
		}
		return k, true
	case 6:
		if len(pkt) < 40 {
			return k, false
		}
		next := pkt[6]
		offset := 40
		for {
			if next == 6 || next == 17 {
				if !flowKeyFromL4(&k, pkt[8:24], pkt[24:40], next, pkt, offset) {
					return flowKey{}, false
				}
				return k, true
			}
			var headerLen int
			switch next {
			case 0, 43, 60: // Hop-by-Hop, Routing, Destination Options.
				if len(pkt) < offset+2 {
					return flowKey{}, false
				}
				headerLen = (int(pkt[offset+1]) + 1) * 8
			case 44: // Fragment header.
				if len(pkt) < offset+8 {
					return flowKey{}, false
				}
				fragment := uint16(pkt[offset+2])<<8 | uint16(pkt[offset+3])
				if fragment&0xfff8 != 0 || fragment&1 != 0 {
					return flowKey{}, false
				}
				headerLen = 8
			case 51: // Authentication Header.
				if len(pkt) < offset+2 {
					return flowKey{}, false
				}
				headerLen = (int(pkt[offset+1]) + 2) * 4
			default:
				return flowKey{}, false
			}
			if headerLen < 8 || len(pkt) < offset+headerLen {
				return flowKey{}, false
			}
			next = pkt[offset]
			offset += headerLen
		}
	}
	return k, false
}

// route выбирает судьбу пакета. Для TCP и QUIC возвращает udpOrdered и worker;
// dispatcher отправляет пакет в его OrderedCh. Для остальных UDP-пакетов
// sendUDP выполняет привычную неблокирующую отправку.
func (p *flowPinner) route(workers []*WorkerSlot, pkt []byte, now int64) (udpDispatch, *WorkerSlot) {
	if len(workers) == 0 {
		return udpUndecided, nil
	}
	key, ok := parseFlowKey(pkt)
	if !ok {
		return udpUndecided, nil
	}
	// На клиенте QUIC — это UDP с destination port 443. TCP закрепляем всегда,
	// независимо от размера пакета: SYN/ACK и данные должны использовать один
	// упорядоченный канал одного worker.
	if key.proto == 6 || key.proto == 17 && key.dport == 443 {
		return udpOrdered, p.orderedWorker(workers, key, now, len(pkt))
	}
	return p.sendUDP(workers, pkt, key, now), nil
}

// orderedWorker возвращает постоянный worker для TCP/QUIC-потока. Если worker
// исчез, поток переезжает на самый свободный живой worker; переполнение очереди
// не является причиной переезда, потому что это создало бы reorder. При длительном
// потоке (>512 КБ) на границе пустой очереди поток может перейти на менее загруженный
// worker, чтобы аплинк не упирался в лимит одного TURN-релея.
func (p *flowPinner) orderedWorker(workers []*WorkerSlot, key flowKey, now int64, pktLen int) *WorkerSlot {
	if p.orderedFlows == nil {
		p.orderedFlows = make(map[flowKey]*pinnedFlow)
	}
	if now-p.lastSweep >= pinnedSweepEveryMS {
		p.sweep(now)
	}
	f := p.orderedFlows[key]
	if f == nil {
		if len(p.orderedFlows) >= pinnedFlowMax {
			p.sweep(now)
			// Не очищаем таблицу целиком: это перенесло бы активные TCP/QUIC
			// потоки на другие worker. Таблица останется soft-capped.
		}
		f = &pinnedFlow{}
		p.orderedFlows[key] = f
	}
	needPick := !containsWorker(workers, f.worker) || p.shouldLeave(workers, f.worker)
	if !needPick && len(workers) > 1 {
		rotateBytes := int64(orderedRotateTCPBytes)
		if key.proto == 17 {
			rotateBytes = orderedRotateQUICBytes
		}
		f.backlog += int64(pktLen)
		if f.backlog >= rotateBytes || len(f.worker.OrderedCh) >= orderedCongestQueue {
			f.backlog = 0
			needPick = true
		}
	}
	if needPick {
		f.worker = p.leastLoaded(workers)
		f.backlog = 0
	}
	f.lastSeen = now
	return f.worker
}

// stripe раздаёт большой TCP/QUIC-поток по всем воркерам, которые это умеют
// (stripe.go). false — поток маленький или раздавать некуда, пакет идёт
// прежним путём.
func (p *flowPinner) stripe(workers []*WorkerSlot, pkt []byte, now int64) (sent, handled bool) {
	key, ok := parseFlowKey(pkt)
	if !ok || key.proto != 6 && key.dport != 443 {
		return false, false
	}
	f := p.orderedFlows[key]
	if f == nil || !f.stripe.wants(len(pkt), now) {
		return false, false
	}
	best := p.pickStripe(workers, f.stripe.on)
	if best == nil {
		if f.stripe.on {
			f.stripe = stripeFlow{last: now}
		}
		return false, false
	}
	if !f.stripe.on {
		if p.stripeID == 0 {
			p.stripeID = rand.Uint32()
		}
		p.stripeID++
		f.stripe.on, f.stripe.id, f.stripe.seq = true, p.stripeID, 0
		// Первый кадр идёт вслед за обычными пакетами потока, чтобы остальные
		// их не обогнали: получатель придержит раздачу до него.
		if containsWorker(workers, f.worker) && !f.worker.suspect.Load() {
			best = f.worker
		}
	}
	f.lastSeen = now
	frame := getPktBuf(stripeHdrLen + len(pkt))
	f.stripe.header(frame)
	copy(frame[stripeHdrLen:], pkt)
	queue := best.SendCh
	if f.stripe.seq == 0 {
		queue = best.OrderedCh
	}
	select {
	case queue <- frame:
		f.stripe.seq++
		return true, true
	default:
		putPktBuf(frame)
		return false, true
	}
}

// pickStripe выбирает самый свободный воркер раздачи; nil — их меньше двух.
func (p *flowPinner) pickStripe(workers []*WorkerSlot, running bool) *WorkerSlot {
	now := time.Now().UnixMilli()
	if w := p.stripeLast; running && p.stripeRun < stripeBurst && containsWorker(workers, w) &&
		!w.suspect.Load() && w.stripe.usable(now) && w.load() < stripeBurst {
		p.stripeRun++
		return w
	}
	var best *WorkerSlot
	usable, bestLoad, start := 0, 0, p.stripeRR
	for i := range workers {
		w := workers[(start+i)%len(workers)]
		if w.suspect.Load() || !w.stripe.usable(now) {
			continue
		}
		usable++
		if load := w.load(); best == nil || load < bestLoad {
			best, bestLoad = w, load
			p.stripeRR = (start + i + 1) % len(workers)
		}
		if usable > 1 && bestLoad == 0 {
			break
		}
	}
	if usable < 2 {
		return nil
	}
	p.stripeLast, p.stripeRun = best, 1
	return best
}

// sendUDP обрабатывает только обычный UDP, который не является QUIC. QUIC и
// TCP перехватывает route выше.
func (p *flowPinner) sendUDP(workers []*WorkerSlot, pkt []byte, key flowKey, now int64) udpDispatch {
	large := len(pkt) > pinnedUDPMax
	if large && p.flows[key] == nil {
		return udpBulk
	}
	if p.flows == nil {
		p.flows = make(map[flowKey]*pinnedFlow)
	}
	if now-p.lastSweep >= pinnedSweepEveryMS {
		p.sweep(now)
	}

	f := p.flows[key]
	if large && f == nil {
		return udpBulk
	}
	if f == nil {
		if len(p.flows) >= pinnedFlowMax {
			p.sweep(now)
			if len(p.flows) >= pinnedFlowMax {
				p.flows = make(map[flowKey]*pinnedFlow)
			}
		}
		f = &pinnedFlow{lastSeen: now}
		p.flows[key] = f
	}

	// Token bucket не даёт одному потоку маленьких UDP-пакетов монопольно
	// занимать priority-канал. После паузы бюджет восстанавливается.
	if elapsed := now - f.lastSeen; elapsed > 0 {
		f.backlog = max(int64(0), f.backlog-elapsed*pinnedRefillPerMS)
	}
	f.backlog += int64(len(pkt))
	f.lastSeen = now
	if f.backlog >= pinnedBurstBytes {
		f.backlog = pinnedBurstBytes
		f.bulk = true
	} else if f.backlog <= pinnedBurstBytes/2 {
		f.bulk = false
	}
	if f.bulk || large {
		return udpBulk
	}

	if !containsWorker(workers, f.worker) || p.shouldLeave(workers, f.worker) {
		f.worker = p.leastLoaded(workers)
	}
	if trySendWorker(f.worker, pkt) {
		return udpPinned
	}
	// Для обычного UDP допустим один переезд при переполнении: потеря или
	// reorder пакета менее опасны, чем вечное блокирование readLoop. TCP/QUIC
	// здесь не попадают, поэтому их порядок не страдает.
	if alt := p.leastLoaded(workers); alt != f.worker {
		f.worker = alt
		if trySendWorker(alt, pkt) {
			return udpPinned
		}
	}
	return udpUndecided
}

// shouldLeave — worker перестал отвечать, а отвечающие есть. Если молчат все,
// потоки остаются на местах: переезд только перемешал бы пакеты.
func (p *flowPinner) shouldLeave(workers []*WorkerSlot, w *WorkerSlot) bool {
	return w.suspect.Load() && hasResponsive(workers)
}

func hasResponsive(workers []*WorkerSlot) bool {
	for _, w := range workers {
		if !w.suspect.Load() {
			return true
		}
	}
	return false
}

func trySendWorker(w *WorkerSlot, pkt []byte) bool {
	// Keep large pinned packets out of PrioCh so they cannot starve TCP ACKs,
	// DNS queries, and worker keepalives.
	if len(pkt) <= pinnedUDPMax {
		select {
		case w.PrioCh <- pkt:
			return true
		default:
		}
	}
	select {
	case w.SendCh <- pkt:
		return true
	default:
		return false
	}
}

// leastLoaded — worker с самой короткой очередью; при равенстве новые потоки
// раскладываются по кругу, а не все на первый.
func (p *flowPinner) leastLoaded(workers []*WorkerSlot) *WorkerSlot {
	n := len(workers)
	start := p.rr % n
	p.rr++
	best := workers[start]
	bestLoad := best.load()
	for i := 1; i < n && bestLoad > 0; i++ {
		w := workers[(start+i)%n]
		if load := w.load(); load < bestLoad {
			best, bestLoad = w, load
		}
	}
	return best
}

func (p *flowPinner) sweep(now int64) {
	p.lastSweep = now
	for k, f := range p.flows {
		if now-f.lastSeen > pinnedFlowIdleMS {
			delete(p.flows, k)
		}
	}
	for k, f := range p.orderedFlows {
		// An idle application flow may still have packets waiting in its old
		// worker queue. Forgetting it now could move the next packet to another
		// relay and let it overtake those queued packets.
		if now-f.lastSeen > pinnedFlowIdleMS && (f.worker == nil || len(f.worker.OrderedCh) == 0) {
			delete(p.orderedFlows, k)
		}
	}
}

func containsWorker(workers []*WorkerSlot, w *WorkerSlot) bool {
	for _, x := range workers {
		if x == w {
			return true
		}
	}
	return false
}
