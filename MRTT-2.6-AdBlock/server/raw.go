package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"math/rand/v2"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sys/unix"
)

// ==================== Raw-IP роутер (без WireGuard) ====================
//
// Полностью параллельный WG-пути транспорт: клиент шлёт/получает сырые IP-
// пакеты прямо через RTP-obfs/TURN (см. -listen-raw), без WireGuard-протокола
// и без loopback-UDP-хопа в userspace WG. Аплинк — просто Write в TUN, ядро
// само маршрутизирует/NAT'ит дальше; даунлинк — один общий ридер TUN,
// раздающий пакеты по dst IP в нужную клиентскую сессию.

// downlinkChunkSizeFor — сколько подряд downlink-пакетов такого размера
// уходят через один и тот же воркер/TURN-relay, прежде чем переключиться на
// следующий. Это fallback для трафика без flow affinity: TCP и QUIC с
// определённым 5-tuple вместо chunk-раздачи используют orderedCh. Как и в
// клиентском dispatcher.go (chunkSizeFor), крупные пакеты группируем
// покрупнее, а мелкие служебные пакеты можно размазывать быстрее.
// Аплинк размазывается по воркерам естественно (каждый воркер пишет в общий
// TUN сам по себе), а вот даунлинк — один читатель (downlinkLoop), поэтому
// распределение по воркерам нужно делать явно.
const (
	downlinkMaxDwellMS     = 100
	downlinkPrioThreshold  = 128
	// Темп отправки в один relay. VK/OK ограничивают каждую аллокацию TURN
	// примерно 1.5-2 Мбит/с и режут всё, что приходит сверх нормы пачкой:
	// без темпа relay выбрасывает большую часть пакетов, TCP считает это
	// потерями и сваливается на единицы Мбит/с при любом числе воркеров.
	// Поэтому каждый воркер отправляет с ровным шагом, а телефон раз в 250 мс
	// сообщает, сколько пакетов не дошло — по этому отчёту темп снижается на
	// 15 % при потерях и поднимается на 2 %, пока потерь нет.
	lossReportPrefix   = "\x02LOSS:"
	paceStartPerWorker = 320_000 // байт/с на воркер (~2.6 Мбит/с)
	paceMinPerWorker   = 48_000
	paceMaxPerWorker   = 2_400_000
	paceTick           = 200 * time.Millisecond

	downlinkPrioBuf        = 96
	downlinkWorkerBuf      = 192
	downlinkOrderedBuf     = 256
	downlinkPinUDPMax      = 600
	downlinkPinIdleMS      = 30_000
	downlinkPinMax         = 16384
	downlinkPinSweepMS     = 5_000
	downlinkPinBurstBytes  = 32 * 1024
	downlinkPinRefillPerMS = 128
	// Macro-chunk rotation thresholds for sustained single-flow video/downloads
	// (especially YouTube HTTP/3 QUIC on UDP/443 and Chrome TCP downloads) so
	// traffic aggressively aggregates bandwidth across all live TURN workers.
	downlinkOrderedRotateTCPBytes  = 128 * 1024
	downlinkOrderedRotateQUICBytes = 48 * 1024
	downlinkOrderedCongestQueue    = 16
)

// downlinkChunkSizeFor зеркалит chunkSizeFor из go_client/dispatcher.go —
// это отдельный Go-модуль (собственный go.mod), общий код не переиспользуется,
// но пороги должны совпадать с клиентскими для симметричного поведения.
func downlinkChunkSizeFor(pktSize int) int {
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

// downlinkWorker — per-conn writer: раньше downlinkLoop писал в conn.Write
// синхронно сам, из единственного потока на весь сервер — если один relay
// подтормаживал, вставал весь downlink всех клиентов сразу. Теперь
// downlinkLoop только раскладывает пакеты по каналам (быстро, неблокирующе),
// а фактическую запись в каждый conn делает своя горутина — так запись в N
// relay идёт параллельно, и медленный конкретный relay не блокирует остальные.
type downlinkWorker struct {
	conn      net.Conn
	deviceID  string
	sendCh    chan []byte
	prioCh    chan []byte
	orderedCh chan []byte // initialized before run; never replaced
	stopCh    chan struct{}
	done      chan struct{}
	mu        sync.Mutex
	closed    bool
	failed    atomic.Bool
	lastRx    atomic.Int64 // unix ms последнего пакета от клиента (данные или keepalive)
	sentBytes atomic.Int64 // байт отправлено клиенту через этот поток
	rate      atomic.Int64 // байт/с для этого потока; 0 — без ограничения
	stripe    stripePeer   // телефон на этом потоке умеет собирать раздачу (stripe.go)
}

// downlinkStaleAfter — сколько поток может молчать, прежде чем downlink
// перестанет на него идти, пока у клиента есть потоки посвежее. Клиент шлёт
// keepalive раз в 5 с (экран выключен — раз в 20 с). Поток, умерший без
// DISCONNECT_RAW (сон телефона, смена сети, пропал relay), раньше получал свою
// долю downlink до idleTimeout (90 с): после пробуждения клиент поднимал
// новые потоки, а половина входящего трафика ещё полторы минуты уходила в
// мёртвые relay.
// 12 с переживает потерю одного keepalive (раз в 5 с) на мобильной сети без
// ложного простоя, но всё равно быстро обходит умершие relay до idleTimeout (90 с).
const downlinkStaleAfter = 12 * time.Second

func (w *downlinkWorker) noteRx(now time.Time) { w.lastRx.Store(now.UnixMilli()) }

func (w *downlinkWorker) stale(nowMS int64) bool {
	return nowMS-w.lastRx.Load() > downlinkStaleAfter.Milliseconds()
}

func newDownlinkWorker(conn net.Conn, deviceID string) *downlinkWorker {
	w := &downlinkWorker{
		conn:      conn,
		deviceID:  deviceID,
		sendCh:    make(chan []byte, downlinkWorkerBuf),
		prioCh:    make(chan []byte, downlinkPrioBuf),
		orderedCh: make(chan []byte, downlinkOrderedBuf),
		stopCh:    make(chan struct{}),
		done:      make(chan struct{}),
	}
	w.noteRx(time.Now())
	go w.run()
	return w
}

func (w *downlinkWorker) run() {
	defer close(w.done)
	defer func() {
		for {
			select {
			case p := <-w.prioCh:
				putBuf2048(p)
			case p := <-w.orderedCh:
				putBuf2048(p)
			default:
				goto drainSend
			}
		}
	drainSend:
		for {
			select {
			case p := <-w.sendCh:
				putBuf2048(p)
			case p := <-w.orderedCh:
				putBuf2048(p)
			default:
				return
			}
		}
	}()
	var lastDeadlineMS int64
	var nextSend time.Time
	for {
		var pkt []byte
		select {
		case pkt = <-w.prioCh:
		default:
			select {
			case <-w.stopCh:
				return
			case pkt = <-w.prioCh:
			case pkt = <-w.orderedCh:
			case pkt = <-w.sendCh:
			}
		}
		if w.failed.Load() {
			putBuf2048(pkt)
			return
		}
		now := time.Now()
		nowMS := now.UnixMilli()
		// Ровный шаг: пакеты уходят не пачкой, а с интервалом len/rate.
		// Так relay не превышает свою норму и не выбрасывает пачку целиком.
		if rate := w.rate.Load(); rate > 0 {
			// Больше 50 мс не ждём: долг за простой не копим, а просто
			// начинаем шаг заново от текущего момента.
			if wait := time.Until(nextSend); wait > 0 && wait <= 50*time.Millisecond {
				time.Sleep(wait)
			}
			nextSend = time.Now().Add(time.Duration(int64(len(pkt)) * int64(time.Second) / rate))
		}
		var err error
		if nowMS-lastDeadlineMS >= 500 {
			err = w.conn.SetWriteDeadline(now.Add(5 * time.Second))
			if err == nil {
				lastDeadlineMS = nowMS
			}
		}
		if err == nil {
			_, err = w.conn.Write(pkt)
		}
		if err == nil {
			atomic.AddInt64(&totalBytesToClient, int64(len(pkt)))
			addRawDownlinkBytes(w.deviceID, int64(len(pkt)))
			w.sentBytes.Add(int64(len(pkt)))
			putBuf2048(pkt)
		} else {
			w.failed.Store(true)
			_ = w.conn.Close()
			putBuf2048(pkt)
			// Дожидаемся завершения активного tryEnqueue перед финальным drain.
			w.mu.Lock()
			w.closed = true
			w.mu.Unlock()
			return
		}
	}
}

// tryEnqueue кладёт пакет в очередь воркера без возврата буфера в пул при
// отказе, чтобы вызывающий мог мгновенно перебросить пакет на другой воркер.
func (w *downlinkWorker) tryEnqueue(pkt []byte, prio bool) bool {
	if w.failed.Load() {
		return false
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed || w.failed.Load() {
		return false
	}
	if prio && w.prioCh != nil {
		select {
		case w.prioCh <- pkt:
			return true
		default:
		}
	}
	if w.sendCh != nil {
		select {
		case w.sendCh <- pkt:
			return true
		default:
		}
	}
	return false
}

// enqueueOrdered кладёт пакет в FIFO ordered-потока без блокирования
// downlinkLoop. При переполнении пакет отбрасывается, а не переносится на
// другой worker: это сохраняет порядок TCP/QUIC и не создаёт head-of-line
// блокировку для остальных клиентов.
func (w *downlinkWorker) enqueueOrdered(pkt []byte) bool {
	if w == nil {
		return false
	}
	// Keep mu locked through the nonblocking send. stop() uses the same mutex
	// to mark the worker closed and to stop its writer; otherwise it could win
	// the race after the closed check and leave this packet without a reader.
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed || w.failed.Load() || w.orderedCh == nil {
		return false
	}
	select {
	case w.orderedCh <- pkt:
		return true
	default:
		return false
	}
}

// control ставит служебный кадр в приоритетную очередь.
func (w *downlinkWorker) control(frame string) {
	pkt := getBufForSize(len(frame))
	copy(pkt, frame)
	if !w.tryEnqueue(pkt, true) {
		putBuf2048(pkt)
	}
}

// enqueue кладёт пакет в очередь на отправку. Неблокирующе: если воркер
// отстаёт и канал переполнен, пакет возвращается в пул и дропается.
func (w *downlinkWorker) enqueue(pkt []byte) bool {
	if w.tryEnqueue(pkt, false) {
		return true
	}
	putBuf2048(pkt)
	return false
}

func (w *downlinkWorker) stop() {
	w.mu.Lock()
	if !w.closed {
		w.closed = true
		close(w.stopCh)
	}
	w.mu.Unlock()
	_ = w.conn.Close()
	<-w.done
}

type downlinkUDPKey struct {
	src, dst     [4]byte
	sport, dport uint16
	proto        byte
}

type downlinkPinnedFlow struct {
	worker   *downlinkWorker
	lastSeen int64
	backlog  int64
	bulk     bool
	stripe   stripeFlow // только TCP/QUIC
}

type rawClientSessions struct {
	workers          []*downlinkWorker
	rrIndex          int
	rrCount          int
	chunkTarget      int
	chunkStartTs     int64 // unix millis начала текущего chunk'а — для downlinkMaxDwellMS
	prioRR           int
	udpFlows         map[downlinkUDPKey]*downlinkPinnedFlow
	udpLastSweep     int64
	udpRR            int
	supportsReorder  bool
	dlStripeRR       int
	dlSeq            uint32
	stripeRR         int
	stripeBurst      int
	orderedFlows     map[downlinkUDPKey]*downlinkPinnedFlow
	orderedLastSweep int64
	stripeID         uint32
	stripeLast       *downlinkWorker
	stripeRun        int
	stripeIn         *stripeAssembler // раздача от телефона

	// Обратная связь по скорости: телефон сообщает долю не дошедших пакетов,
	// сервер подстраивает темп каждого воркера (paceLoop).
	paceRate     atomic.Int64
	lossPermille atomic.Int64
	lossPkts     atomic.Int64
}

// enqueueStriped раздаёт большой TCP/QUIC-поток по всем живым воркерам,
// которые это умеют. handled=false — пакет идёт прежним путём.
func enqueueStriped(cs *rawClientSessions, key downlinkUDPKey, now int64, pkt []byte) (sent, handled bool) {
	f := cs.orderedFlows[key]
	if f == nil || !f.stripe.wants(len(pkt), now) {
		return false, false
	}
	best := pickStriped(cs, now, f.stripe.on)
	if best == nil {
		if f.stripe.on {
			f.stripe = stripeFlow{last: now}
		}
		return false, false
	}
	if !f.stripe.on {
		if cs.stripeID == 0 {
			cs.stripeID = rand.Uint32()
		}
		cs.stripeID++
		f.stripe.on, f.stripe.id, f.stripe.seq = true, cs.stripeID, 0
		// Первый кадр идёт вслед за обычными пакетами потока, чтобы остальные
		// их не обогнали: получатель придержит раздачу до него.
		if downlinkWorkerIndex(cs.workers, f.worker) >= 0 && !f.worker.failed.Load() && !f.worker.stale(now) {
			best = f.worker
		}
	}
	f.lastSeen = now
	frame := getBufForSize(stripeHdrLen + len(pkt))
	f.stripe.header(frame)
	copy(frame[stripeHdrLen:], pkt)
	sentOK := false
	if f.stripe.seq == 0 {
		sentOK = best.enqueueOrdered(frame)
	} else {
		sentOK = best.tryEnqueue(frame, false)
	}
	if !sentOK {
		putBuf2048(frame)
		return false, true
	}
	f.stripe.seq++
	putBuf2048(pkt)
	return true, true
}

// pickStriped выбирает самый свободный воркер раздачи; nil — их меньше двух.
func pickStriped(cs *rawClientSessions, now int64, running bool) *downlinkWorker {
	load := func(w *downlinkWorker) int { return len(w.sendCh) + len(w.prioCh) + len(w.orderedCh) }
	usableNow := func(w *downlinkWorker) bool { return !w.failed.Load() && !w.stale(now) && w.stripe.usable(now) }
	if w := cs.stripeLast; running && cs.stripeRun < stripeBurst && downlinkWorkerIndex(cs.workers, w) >= 0 &&
		usableNow(w) && load(w) < stripeBurst {
		cs.stripeRun++
		return w
	}
	var best *downlinkWorker
	usable, bestLoad, start := 0, 0, cs.stripeRR
	for i := range cs.workers {
		w := cs.workers[(start+i)%len(cs.workers)]
		if !usableNow(w) {
			continue
		}
		usable++
		if l := load(w); best == nil || l < bestLoad {
			best, bestLoad = w, l
			cs.stripeRR = (start + i + 1) % len(cs.workers)
		}
		if usable > 1 && bestLoad == 0 {
			break
		}
	}
	if usable < 2 {
		return nil
	}
	cs.stripeLast, cs.stripeRun = best, 1
	return best
}

// stripeInput — сборщик раздачи этого телефона, общий для всех его воркеров.
func (r *rawRouter) stripeInput(ip string, emit func([]byte)) *stripeAssembler {
	r.mu.Lock()
	defer r.mu.Unlock()
	cs := r.sessions[ip]
	if cs == nil {
		return nil
	}
	if cs.stripeIn == nil {
		cs.stripeIn = newStripeAssembler(emit, func(b []byte) []byte {
			p := getBufForSize(len(b))
			copy(p, b)
			return p
		}, putBuf2048)
	}
	return cs.stripeIn
}

var allowPrivateRaw bool

var rawRestrictedRanges = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"),
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("240.0.0.0/4"),
}

func rawPublicDestination(address netip.Addr) bool {
	if !address.IsGlobalUnicast() || address.IsPrivate() {
		return false
	}
	for _, prefix := range rawRestrictedRanges {
		if prefix.Contains(address) {
			return false
		}
	}
	return true
}

type rawRouter struct {
	file            *os.File
	mu              sync.RWMutex
	sessions        map[string]*rawClientSessions // keyed by assigned raw IP клиента
	uplinkErrLogged uint32                        // чтобы не заспамить лог при устойчивой ошибке записи
	firstUplink     uint32
	firstDownlink   uint32
	noSessionLogged uint32
}

// createRawTUNFile создаёт TUN-интерфейс напрямую через ioctl(TUNSETIFF), в
// обход golang.zx2c4.com/wireguard/tun.CreateTUN. Так надо специально: эта
// библиотека всегда запрашивает IFF_VNET_HDR (для GRO/GSO у настоящего
// WireGuard-устройства), и на современных ядрах он включается — тогда
// Read/Write ожидают virtio_net_hdr перед каждым пакетом. Нам нужны просто
// сырые IP-пакеты без какого-либо заголовка, поэтому TUN создаём сами с
// IFF_TUN|IFF_NO_PI и без IFF_VNET_HDR.
func createBasicTUNFile(name string, nonblock bool) (*os.File, error) {
	nfd, err := unix.Open("/dev/net/tun", unix.O_RDWR|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, fmt.Errorf("open /dev/net/tun: %w", err)
	}

	ifr, err := unix.NewIfreq(name)
	if err != nil {
		unix.Close(nfd)
		return nil, fmt.Errorf("NewIfreq: %w", err)
	}
	ifr.SetUint16(unix.IFF_TUN | unix.IFF_NO_PI)
	if err := unix.IoctlIfreq(nfd, unix.TUNSETIFF, ifr); err != nil {
		unix.Close(nfd)
		return nil, fmt.Errorf("TUNSETIFF: %w", err)
	}

	if err := unix.SetNonblock(nfd, nonblock); err != nil {
		unix.Close(nfd)
		return nil, fmt.Errorf("SetNonblock: %w", err)
	}

	return os.NewFile(uintptr(nfd), "/dev/net/tun"), nil
}

func createRawTUNFile(name string) (*os.File, error) {
	return createBasicTUNFile(name, false)
}

func checkRawSubnet() error {
	out, err := runCmd("ip", "-j", "-4", "route", "show", "table", "main")
	if err != nil {
		return fmt.Errorf("проверка подсети RAW: %w (%s)", err, out)
	}
	var routes []struct {
		Destination string `json:"dst"`
		Interface   string `json:"dev"`
	}
	if err := json.Unmarshal([]byte(out), &routes); err != nil {
		return fmt.Errorf("проверка подсети RAW: %w", err)
	}
	for _, route := range routes {
		prefix, err := netip.ParsePrefix(route.Destination)
		if err != nil {
			if address, parseErr := netip.ParseAddr(route.Destination); parseErr == nil {
				prefix = netip.PrefixFrom(address, 32)
			}
		}
		if prefix.IsValid() && prefix.Bits() != 0 && rawSubnet.Overlaps(prefix) {
			return fmt.Errorf("подсеть RAW %s пересекается с маршрутом %s (%s)", rawSubnet, route.Destination, route.Interface)
		}
	}
	return nil
}

func newRawRouter() (*rawRouter, error) {
	if err := checkRawSubnet(); err != nil {
		return nil, err
	}
	if _, err := net.InterfaceByName(rawIfaceName); err == nil {
		return nil, fmt.Errorf("интерфейс %s уже существует", rawIfaceName)
	}

	tunFile, err := createRawTUNFile(rawIfaceName)
	if err != nil {
		return nil, fmt.Errorf("raw TUN: %w", err)
	}

	for _, cmd := range [][]string{
		{"ip", "addr", "add", rawServerCIDR, "dev", rawIfaceName},
		{"ip", "link", "set", "mtu", fmt.Sprintf("%d", rawMTU), "dev", rawIfaceName},
		{"ip", "link", "set", rawIfaceName, "up"},
	} {
		out, err := runCmd(cmd[0], cmd[1:]...)
		if err != nil && !strings.Contains(out, "File exists") {
			tunFile.Close()
			return nil, fmt.Errorf("%s: %s", strings.Join(cmd, " "), out)
		}
	}
	// Дефолтный txqueuelen=500 на Linux TUN мал для всплесков downlink/uplink.
	_, _ = runCmd("ip", "link", "set", "txqueuelen", "16384", "dev", rawIfaceName)

	if !noNAT {
		// In Docker /proc/sys is read-only: the installer enables forwarding on the host, so write only when it is off.
		if current, _ := os.ReadFile("/proc/sys/net/ipv4/ip_forward"); strings.TrimSpace(string(current)) == "1" {
		} else if err := os.WriteFile("/proc/sys/net/ipv4/ip_forward", []byte("1\n"), 0644); err != nil {
			tunFile.Close()
			return nil, fmt.Errorf("IPv4 forwarding: %w", err)
		}
		if err := setupRawNAT(rawIfaceName); err != nil {
			tunFile.Close()
			return nil, err
		}
	}

	r := &rawRouter{file: tunFile, sessions: make(map[string]*rawClientSessions)}
	go r.downlinkLoop()
	go r.paceLoop()
	log.Printf("[RAW] TUN %s поднят (%s), MTU %d", rawIfaceName, rawServerCIDR, rawMTU)
	return r, nil
}

func (r *rawRouter) hasSession(dst string) bool {
	r.mu.RLock()
	cs := r.sessions[dst]
	ok := cs != nil && len(cs.workers) > 0
	r.mu.RUnlock()
	return ok
}

// noteLoss принимает отчёт телефона о доле не дошедших пакетов раздачи.
func (r *rawRouter) noteLoss(ip string, permille, pkts int) {
	if permille < 0 {
		permille = 0
	}
	if permille > 1000 {
		permille = 1000
	}
	if pkts < 0 {
		pkts = 0
	}
	r.mu.Lock()
	if cs := r.sessions[ip]; cs != nil {
		cs.lossPermille.Store(int64(permille))
		cs.lossPkts.Store(int64(pkts))
	}
	r.mu.Unlock()
}

// paceLoop подстраивает темп отправки под то, что реально пропускает relay:
// при потерях выше 5 % скорость воркера падает на 15 %, пока потерь почти нет —
// растёт на 2 %. Так очередь копится у нас, а не теряется у relay пачками.
func (r *rawRouter) paceLoop() {
	t := time.NewTicker(paceTick)
	defer t.Stop()
	for range t.C {
		r.mu.Lock()
		for ip, cs := range r.sessions {
			per := cs.paceRate.Load()
			if per == 0 {
				per = paceStartPerWorker
			}
			loss := cs.lossPermille.Load()
			pkts := cs.lossPkts.Load()
			cs.lossPermille.Store(0)
			cs.lossPkts.Store(0)
			switch {
			case pkts < 20:
				// Слишком мало данных для вывода — темп не трогаем.
			case loss > 50:
				per = per * 85 / 100
				log.Printf("[ТЕМП] %s: потери %d‰ из %d пакетов — снижаю до %.0f Кбит/с на поток",
					ip, loss, pkts, float64(per*8)/1000)
			case loss < 10:
				per = per * 102 / 100
			}
			per = min(max(per, paceMinPerWorker), paceMaxPerWorker)
			cs.paceRate.Store(per)
			for _, w := range cs.workers {
				w.rate.Store(per)
			}
		}
		r.mu.Unlock()
	}
}

func (r *rawRouter) downlinkLoop() {
	var lastDst [4]byte
	var lastDstStr string
	for {
		// Each read owns a pooled buffer. On successful enqueue ownership moves
		// to the downlink worker; every early exit returns it to the pool. This
		// avoids copying every UDP datagram before the asynchronous write.
		buf := getBuf2048()
		n, err := r.file.Read(buf)
		if err != nil {
			putBuf2048(buf)
			log.Printf("[RAW] downlink остановлен: %v", err)
			return
		}
		pkt := buf[:n]
		if n <= 256 {
			small := getBufForSize(n)
			copy(small, pkt)
			putBuf2048(buf)
			pkt = small
		}
		if len(pkt) < 20 || pkt[0]>>4 != 4 {
			putBuf2048(pkt)
			continue // короткий пакет или не IPv4 — raw-режим IPv6 не поддерживает, как и WG-путь
		}
		var dstIP [4]byte
		copy(dstIP[:], pkt[16:20])
		dst := lastDstStr
		if dst == "" || dstIP != lastDst {
			dst = net.IP(dstIP[:]).String()
			lastDst, lastDstStr = dstIP, dst
		}
		if !r.hasSession(dst) {
			if atomic.CompareAndSwapUint32(&r.noSessionLogged, 0, 1) {
				log.Printf("[RAW] downlink: нет сессии для %s (пакет от интернета, но клиент не зарегистрирован)", dst)
			}
			putBuf2048(pkt)
			continue
		}
		// Ответ DNS для домена из правил, адреса которого не попали в nft
		// (таблица занята дольше срока или nft отказал), не доставляем:
		// иначе первые соединения ушли бы мимо маршрута правила. Резолвер
		// клиента повторит запрос.
		if !nodeRoutes.observeDNS(pkt, true) {
			putBuf2048(pkt)
			continue
		}
		if r.enqueueDownlink(dst, pkt) {
			if atomic.CompareAndSwapUint32(&r.firstDownlink, 0, 1) {
				log.Printf("[RAW] Первый downlink-пакет доставлен клиенту %s (%d байт)", dst, len(pkt))
			}
		} else {
			putBuf2048(pkt)
		}
	}
}

func nextLiveLeastLoaded(workers []*downlinkWorker, start int, now int64) int {
	n := len(workers)
	if n == 0 {
		return -1
	}
	base := start % n
	bestIdx := -1
	bestStale := true
	bestLoad := 0
	for i := 0; i < n; i++ {
		idx := (base + i) % n
		w := workers[idx]
		if w.failed.Load() {
			continue
		}
		stale := w.stale(now)
		load := len(w.sendCh) + len(w.prioCh) + len(w.orderedCh)
		if bestIdx == -1 || (bestStale && !stale) || (stale == bestStale && load < bestLoad) {
			bestIdx = idx
			bestStale = stale
			bestLoad = load
			if !bestStale && bestLoad == 0 {
				break
			}
		}
	}
	if bestIdx == -1 {
		return base
	}
	return bestIdx
}

func tryEnqueueAny(workers []*downlinkWorker, start int, now int64, pkt []byte, prio bool) int {
	n := len(workers)
	if n == 0 {
		return -1
	}
	first := nextLiveLeastLoaded(workers, start, now)
	if first >= 0 && !workers[first].stripe.usable(now) {
		// Релей, чьи пакеты опаздывают (клиент сообщил stripeSlow), в раздачу
		// не берём: из-за него весь поток ждёт отставший пакет.
		if alt := nextLiveLeastLoaded(workers, start+1, now); alt >= 0 && workers[alt].stripe.usable(now) {
			first = alt
		}
	}
	if first >= 0 && workers[first].tryEnqueue(pkt, prio) {
		return first
	}
	for pass := 0; pass < 2; pass++ {
		wantStale := pass == 1
		for i := 0; i < n; i++ {
			idx := (start + i) % n
			if idx == first {
				continue
			}
			w := workers[idx]
			if w.failed.Load() || w.stale(now) != wantStale {
				continue
			}
			if w.tryEnqueue(pkt, prio) {
				return idx
			}
		}
	}
	return -1
}

func downlinkWorkerIndex(workers []*downlinkWorker, target *downlinkWorker) int {
	if target == nil {
		return -1
	}
	for i, w := range workers {
		if w == target {
			return i
		}
	}
	return -1
}

func sweepDownlinkUDPFlows(cs *rawClientSessions, now int64) {
	cs.udpLastSweep = now
	for k, f := range cs.udpFlows {
		if now-f.lastSeen > downlinkPinIdleMS {
			delete(cs.udpFlows, k)
		}
	}
}

// enqueuePinnedUDP зеркалит клиентский flowPinner: держит каждый поток QUIC
// (UDP/443, например загрузки Chrome HTTP/3) и мелкий UDP (игры/голос/DNS)
// на одном воркере, чтобы не вызывать reorder и обвал cwnd.
func enqueuePinnedUDP(cs *rawClientSessions, pkt []byte, now int64) (handled, sent, bulk bool) {
	key, ok := parseDownlinkFlowKey(pkt)
	// TCP и QUIC обрабатываются ordered-путём в enqueueDownlink. Здесь остаётся
	// только обычный маленький UDP, для которого priority-канал безопасен.
	if !ok || key.proto != 17 || key.sport == 443 {
		return false, false, false
	}
	large := len(pkt) > downlinkPinUDPMax
	if large && cs.udpFlows[key] == nil {
		return false, false, true
	}
	if cs.udpFlows == nil {
		cs.udpFlows = make(map[downlinkUDPKey]*downlinkPinnedFlow)
	}
	if now-cs.udpLastSweep >= downlinkPinSweepMS {
		sweepDownlinkUDPFlows(cs, now)
	}
	f := cs.udpFlows[key]
	if large && f == nil {
		return false, false, true
	}
	if f == nil {
		if len(cs.udpFlows) >= downlinkPinMax {
			sweepDownlinkUDPFlows(cs, now)
			if len(cs.udpFlows) >= downlinkPinMax {
				cs.udpFlows = make(map[downlinkUDPKey]*downlinkPinnedFlow)
			}
		}
		f = &downlinkPinnedFlow{lastSeen: now}
		cs.udpFlows[key] = f
	}
	if elapsed := now - f.lastSeen; elapsed > 0 {
		f.backlog = max(int64(0), f.backlog-elapsed*downlinkPinRefillPerMS)
	}
	f.backlog += int64(len(pkt))
	f.lastSeen = now
	if f.backlog >= downlinkPinBurstBytes {
		f.backlog = downlinkPinBurstBytes
		f.bulk = true
	} else if f.backlog <= downlinkPinBurstBytes/2 {
		f.bulk = false
	}
	if f.bulk || large {
		return false, false, true
	}
	prio := len(pkt) <= downlinkPinUDPMax
	if downlinkWorkerIndex(cs.workers, f.worker) >= 0 && !f.worker.failed.Load() && !f.worker.stale(now) {
		if f.worker.tryEnqueue(pkt, prio) {
			return true, true, false
		}
	}
	if alt := tryEnqueueAny(cs.workers, cs.udpRR, now, pkt, prio); alt >= 0 {
		cs.udpRR = (alt + 1) % len(cs.workers)
		f.worker = cs.workers[alt]
		return true, true, false
	}
	return true, false, false
}

// enqueueDownlink ставит downlink-пакет в очередь подходящего воркера клиента.
// TCP и QUIC закрепляются за одним worker и отправляются в его orderedCh:
// все пакеты потока сохраняют порядок, включая маленькие ACK. Обычный маленький
// UDP по-прежнему может использовать prioCh, а крупный не-QUIC UDP остаётся на
// adaptive chunk-раздаче. Ordered-очередь неблокирующая, поэтому один медленный
// relay не останавливает downlinkLoop для остальных клиентов.
func (r *rawRouter) enqueueDownlink(dst string, pkt []byte) bool {
	key, ok := parseDownlinkFlowKey(pkt)
	ordered := ok && (key.proto == 6 || key.proto == 17 && key.sport == 443)

	r.mu.Lock()
	cs := r.sessions[dst]
	if cs == nil || len(cs.workers) == 0 {
		r.mu.Unlock()
		return false
	}
	now := time.Now().UnixMilli()
	if ordered {
		// When client supports 0xF1 sequenced reorder buffer and multiple TURN
		// workers are live, stripe EVERY TCP/QUIC packet across ALL live workers
		// simultaneously (0xF1 || uint32 seq || IP packet). Client reassembles
		// in exact order before TUN write -> zero TCP reorder + full multi-TURN
		// aggregate bandwidth (20+ MB/s for Chrome downloads & YouTube 4K)!
		if cs.supportsReorder && len(cs.workers) > 1 && 5+len(pkt) <= 2048 {
			seq := cs.dlSeq
			framed := getBufForSize(5 + len(pkt))
			framed[0] = 0xF1
			binary.BigEndian.PutUint32(framed[1:5], seq)
			copy(framed[5:], pkt)
			if idx := tryEnqueueAny(cs.workers, cs.dlStripeRR, now, framed, false); idx >= 0 {
				cs.dlSeq = seq + 1
				cs.dlStripeRR = (idx + 1) % len(cs.workers)
				r.mu.Unlock()
				putBuf2048(pkt)
				return true
			}
			putBuf2048(framed)
			r.mu.Unlock()
			return false
		}
		if sent, handled := enqueueStriped(cs, key, now, pkt); handled {
			r.mu.Unlock()
			return sent
		}
		worker := orderedDownlinkWorker(cs, key, now, len(pkt))
		if worker != nil && worker.enqueueOrdered(pkt) {
			r.mu.Unlock()
			return true
		}
		// For QUIC (UDP/443, e.g. YouTube video), never drop packets while
		// another live worker has free capacity.
		if key.proto == 17 && len(cs.workers) > 1 {
			alt := tryEnqueueAny(cs.workers, cs.udpRR, now, pkt, false)
			if alt >= 0 {
				cs.udpRR = (alt + 1) % len(cs.workers)
				if f := cs.orderedFlows[key]; f != nil {
					f.worker = cs.workers[alt]
					f.backlog = 0
				}
				r.mu.Unlock()
				return true
			}
		}
		r.mu.Unlock()
		return false
	}
	defer r.mu.Unlock()
	if handled, sent, bulk := enqueuePinnedUDP(cs, pkt, now); handled {
		return sent
	} else if len(pkt) <= downlinkPrioThreshold && !bulk {
		if idx := tryEnqueueAny(cs.workers, cs.prioRR, now, pkt, true); idx >= 0 {
			cs.prioRR = (idx + 1) % len(cs.workers)
			return true
		}
		return false
	}

	if cs.rrIndex >= len(cs.workers) {
		cs.rrIndex = 0
		cs.rrCount = 0
		cs.chunkTarget = 0
	}
	if cs.chunkStartTs == 0 {
		cs.chunkStartTs = now
	} else if now-cs.chunkStartTs >= downlinkMaxDwellMS {
		cs.rrIndex = nextLiveLeastLoaded(cs.workers, cs.rrIndex+1, now)
		cs.rrCount = 0
		cs.chunkTarget = 0
		cs.chunkStartTs = now
	}
	cur := cs.workers[cs.rrIndex]
	if cur.failed.Load() || cur.stale(now) {
		next := nextLiveLeastLoaded(cs.workers, cs.rrIndex+1, now)
		if next != cs.rrIndex {
			cs.rrIndex = next
			cs.rrCount = 0
			cs.chunkTarget = 0
			cs.chunkStartTs = now
			cur = cs.workers[cs.rrIndex]
		}
	}
	chunk := downlinkChunkSizeFor(len(pkt))
	if cs.rrCount == 0 || chunk > cs.chunkTarget {
		cs.chunkTarget = chunk
	}
	if cur.tryEnqueue(pkt, false) {
		cs.rrCount++
		if cs.rrCount >= cs.chunkTarget {
			cs.rrIndex = nextLiveLeastLoaded(cs.workers, cs.rrIndex+1, now)
			cs.rrCount = 0
			cs.chunkTarget = 0
			cs.chunkStartTs = now
		}
		return true
	}
	if alt := tryEnqueueAny(cs.workers, cs.rrIndex+1, now, pkt, false); alt >= 0 {
		cs.rrIndex = alt
		cs.rrCount = 1
		cs.chunkTarget = chunk
		cs.chunkStartTs = now
		return true
	}
	cs.rrIndex = (cs.rrIndex + 1) % len(cs.workers)
	cs.rrCount = 0
	cs.chunkTarget = 0
	return false
}

// pickDownlinkConn выбирает воркера для очередного downlink-пакета клиента
// dst, размазывая нагрузку по всем его живым воркерам адаптивными чанками
// (см. downlinkChunkSizeFor) и не разрывая крупный chunk мелкими пакетами.
func (r *rawRouter) pickDownlinkConn(dst string, pktSize int) *downlinkWorker {
	r.mu.Lock()
	defer r.mu.Unlock()
	cs := r.sessions[dst]
	if cs == nil || len(cs.workers) == 0 {
		return nil
	}
	now := time.Now().UnixMilli()
	if pktSize <= downlinkPrioThreshold {
		idx := nextLiveLeastLoaded(cs.workers, cs.prioRR, now)
		cs.prioRR = (idx + 1) % len(cs.workers)
		return cs.workers[idx]
	}
	if cs.rrIndex >= len(cs.workers) {
		cs.rrIndex = 0
		cs.rrCount = 0
		cs.chunkTarget = 0
	}
	if cs.chunkStartTs == 0 {
		cs.chunkStartTs = now
	} else if now-cs.chunkStartTs >= downlinkMaxDwellMS {
		cs.rrIndex = nextLiveLeastLoaded(cs.workers, cs.rrIndex+1, now)
		cs.rrCount = 0
		cs.chunkTarget = 0
		cs.chunkStartTs = now
	}
	if cs.workers[cs.rrIndex].stale(now) || cs.workers[cs.rrIndex].failed.Load() {
		next := nextLiveLeastLoaded(cs.workers, cs.rrIndex+1, now)
		if next != cs.rrIndex {
			cs.rrIndex = next
			cs.rrCount = 0
			cs.chunkTarget = 0
			cs.chunkStartTs = now
		}
	}
	w := cs.workers[cs.rrIndex]
	chunk := downlinkChunkSizeFor(pktSize)
	if cs.rrCount == 0 || chunk > cs.chunkTarget {
		cs.chunkTarget = chunk
	}
	cs.rrCount++
	if cs.rrCount >= cs.chunkTarget {
		cs.rrIndex = nextLiveLeastLoaded(cs.workers, cs.rrIndex+1, now)
		cs.rrCount = 0
		cs.chunkTarget = 0
		cs.chunkStartTs = now
	}
	return w
}

func (r *rawRouter) enableReorder(ip string) {
	r.mu.Lock()
	first := false
	if cs := r.sessions[ip]; cs != nil && !cs.supportsReorder {
		cs.supportsReorder = true
		first = true
	}
	r.mu.Unlock()
	if first {
		log.Printf("[RAW] Раздача с номерами (0xF1) включена для %s: поток идёт по всем воркерам, клиент собирает по порядку", ip)
	}
}

func (r *rawRouter) register(ip string, conn net.Conn, deviceID string) *downlinkWorker {
	w := newDownlinkWorker(conn, deviceID)
	r.mu.Lock()
	cs := r.sessions[ip]
	if cs == nil {
		cs = &rawClientSessions{}
		r.sessions[ip] = cs
	}
	if cs.paceRate.Load() == 0 {
		cs.paceRate.Store(paceStartPerWorker)
	}
	w.rate.Store(cs.paceRate.Load())
	cs.workers = append(cs.workers, w)
	r.mu.Unlock()
	return w
}

// hasFreshPeer — есть ли у клиента ip другой поток, от которого недавно что-то
// приходило.
func (r *rawRouter) hasFreshPeer(ip string, self *downlinkWorker, now time.Time) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	cs := r.sessions[ip]
	if cs == nil {
		return false
	}
	for _, w := range cs.workers {
		if w != self && !w.failed.Load() && !w.stale(now.UnixMilli()) {
			return true
		}
	}
	return false
}

func (r *rawRouter) unregister(ip string, w *downlinkWorker) {
	r.mu.Lock()
	if cs := r.sessions[ip]; cs != nil {
		for i, existing := range cs.workers {
			if existing == w {
				cs.workers = append(cs.workers[:i], cs.workers[i+1:]...)
				break
			}
		}
		if cs.rrIndex >= len(cs.workers) {
			cs.rrIndex = 0
		}
		cs.rrCount = 0
		cs.chunkTarget = 0
		if len(cs.workers) == 0 {
			if cs.stripeIn != nil {
				defer cs.stripeIn.close()
			}
			delete(r.sessions, ip)
		}
	}
	r.mu.Unlock()
	// stop() вне r.mu — ждёт завершения writer-горутины (после close(sendCh)
	// она дожигает уже поставленные в очередь пакеты), не держим лок роутера
	// на время этого ожидания.
	w.stop()
}

func (r *rawRouter) writeUplink(pkt []byte) error {
	_, err := r.file.Write(pkt)
	return err
}

// rawDeviceKeyLocked keeps existing bindings and scopes new records to their credential.
func rawDeviceKeyLocked(deviceID, password string, isMain bool, entry *PasswordEntry) string {
	mac := hmac.New(sha256.New, []byte(password))
	_, _ = mac.Write([]byte("MRTT-RAW-DEVICE-v1\x00" + deviceID))
	scoped := "raw:" + hex.EncodeToString(mac.Sum(nil))
	if db.Devices[scoped] != nil || passwordEntryHasDevice(entry, scoped) {
		return scoped
	}
	if (db.Devices[deviceID] != nil || passwordEntryHasDevice(entry, deviceID)) &&
		authorizeDeviceOwnerLocked(deviceID, password, isMain, entry) {
		return deviceID
	}
	return scoped
}

// authorizeRawLocked checks the device owner before binding or updating a device.
func authorizeRawLocked(wireDeviceID, password string, getConfig bool) (string, *appRouting, string) {
	var routing *appRouting
	isMain := password != "" && password == db.MainPassword
	entry := db.Passwords[password]
	if !isMain {
		switch {
		case entry == nil:
			return "", routing, "DENIED:wrong_password"
		case accessExpiredLocked(entry):
			return "", routing, "DENIED:expired"
		case accessDisabledLocked(entry):
			return "", routing, "DENIED:deactivated"
		}
	}
	deviceID := rawDeviceKeyLocked(wireDeviceID, password, isMain, entry)
	if !authorizeDeviceOwnerLocked(deviceID, password, isMain, entry) {
		return "", routing, "DENIED:device_mismatch"
	}
	dev := db.Devices[deviceID]
	if !getConfig && dev == nil {
		return "", routing, "NOCONF"
	}
	address := ""
	if dev != nil && isRawClientIP(dev.RawIP) {
		address = dev.RawIP
	} else {
		address = getNextRawIP()
	}
	if address == "" {
		return "", routing, "NOCONF"
	}
	var updatedEntry PasswordEntry
	changedBinding := false
	if !isMain {
		if !accessAllowsDeviceLocked(password, entry, deviceID, wireDeviceID) {
			return "", routing, "DENIED:device_limit"
		}
		if !getConfig && !passwordEntryHasDevice(entry, deviceID) {
			return "", routing, "DENIED:device_mismatch"
		}
		updatedEntry = *entry
		if getConfig && !passwordEntryHasDevice(entry, deviceID) {
			updatedEntry.DeviceIDs = append([]string(nil), entry.DeviceIDs...)
			if entry.SubscriptionID != "" {
				updatedEntry.MaxDevices = -1
			}
			updatedEntry.canConnectAndBind(deviceID)
			changedBinding = true
		}
		routing = effectiveRoutingLocked(entry)
	} else {
		routing = db.OwnerAppRouting
	}
	var updatedDevice ClientDevice
	if dev != nil {
		updatedDevice = *dev
	} else {
		updatedDevice.DeviceID = deviceID
	}
	owner := wrapKeyID(password)
	subscriptionDevice := ""
	if !isMain && entry.SubscriptionID != "" {
		subscriptionDevice = subscriptionDeviceID(entry.SubscriptionID, wireDeviceID)
	}
	if changedBinding || updatedDevice.RawIP != address || updatedDevice.RawOwnerID != owner ||
		updatedDevice.OwnerID != owner || updatedDevice.SubscriptionDeviceID != subscriptionDevice {
		updatedDevice.RawIP, updatedDevice.RawOwnerID, updatedDevice.OwnerID = address, owner, owner
		updatedDevice.SubscriptionDeviceID = subscriptionDevice
		db.Devices[deviceID] = &updatedDevice
		if !isMain {
			db.Passwords[password] = &updatedEntry
		}
		if err := saveDB(); err != nil {
			if dev == nil {
				delete(db.Devices, deviceID)
			} else {
				db.Devices[deviceID] = dev
			}
			if !isMain {
				db.Passwords[password] = entry
			}
			log.Printf("[RAW] Сохранение привязки: %v", err)
			return "", routing, "NOCONF"
		}
	}
	return address, routing, ""
}

// handleConnRaw обслуживает клиента в raw-IP режиме: сначала GETCONF_RAW
// (пароль + deviceID), выдаём IP/DNS/MTU, дальше просто перекачиваем сырые
// IP-пакеты между activeConn и общим TUN-роутером. Никакого WireGuard.
func handleConnRaw(ctx context.Context, clientConn net.Conn, router *rawRouter) {
	atomic.AddInt64(&totalConns, 1)
	atomic.AddInt32(&activeConns, 1)
	defer atomic.AddInt32(&activeConns, -1)

	buf := make([]byte, 1600)
	if err := clientConn.SetReadDeadline(time.Now().Add(30 * time.Second)); err != nil {
		return
	}
	n, err := clientConn.Read(buf)
	if err != nil {
		debugLogf("[RAW] Закрытие до handshake (%v): %v", clientConn.RemoteAddr(), err)
		return
	}
	clientConn.SetReadDeadline(time.Time{})

	first := string(buf[:n])
	if first == "PING" {
		debugLogf("[RAW] PING от %v", clientConn.RemoteAddr())
		clientConn.Write([]byte("PONG"))
		return
	}
	if strings.HasPrefix(first, "BINDING:") {
		debugLogf("[ПРИВЯЗКА] Запрос кредов пришёл не по HTTPS, а через порт туннеля (Маяк, VK Teams или прямой UDP) от %v", clientConn.RemoteAddr())
		handleBindingProxy(ctx, clientConn, strings.TrimPrefix(first, "BINDING:"))
		return
	}
	// Как и в классическом handleConn: только ОДИН воркер в группе шлёт
	// GETCONF_RAW (просит IP/DNS/MTU), остальные шлют просто AUTH — их тоже
	// нужно принимать и регистрировать в роутере, иначе из 9 воркеров группы
	// остаётся рабочим максимум один.
	isGetConf := strings.HasPrefix(first, "GETCONF_RAW:")
	isAuth := strings.HasPrefix(first, "AUTH:")
	if !isGetConf && !isAuth {
		return
	}
	var parts []string
	if isGetConf {
		parts = strings.Split(strings.TrimSpace(strings.TrimPrefix(first, "GETCONF_RAW:")), "|")
	} else {
		parts = strings.Split(strings.TrimSpace(strings.TrimPrefix(first, "AUTH:")), "|")
	}
	deviceID := "unknown"
	password := ""
	if len(parts) > 0 {
		deviceID = parts[0]
	}
	if len(parts) > 1 {
		password = parts[1]
	}
	if !connectionCredentialMatches(clientConn, password) {
		log.Printf("[ВОРКЕР] ОТКАЗ: неверный пароль, устройство %s, relay %v", shortDevice(deviceID), clientConn.RemoteAddr())
		clientConn.Write([]byte("DENIED:wrong_password"))
		return
	}

	if isGetConf {
		// Старая запись того же телефона переносится до проверки лимита.
		if info, ok := deviceInfoFromFields(parts[min(2, len(parts)):]); ok {
			rememberDevice(password, deviceID, info, true)
		}
		if denial := remoteSubscriptionAdmission(ctx, password, deviceID); denial != "" {
			log.Printf("[ВОРКЕР] ОТКАЗ подписки %s, устройство %s", denial, shortDevice(deviceID))
			clientConn.Write([]byte(denial))
			return
		}
	}
	dbMutex.Lock()
	wireDeviceID := deviceID
	assignedIP, routing, denial := authorizeRawLocked(wireDeviceID, password, isGetConf)
	if denial != "" {
		dbMutex.Unlock()
		log.Printf("[ВОРКЕР] ОТКАЗ %s, устройство %s", denial, shortDevice(wireDeviceID))
		clientConn.Write([]byte(denial))
		return
	}
	ownerPassword := db.MainPassword
	deviceID = rawDeviceKeyLocked(wireDeviceID, password, password == ownerPassword, db.Passwords[password])
	untrackCredential := trackCredentialConnection(password, deviceID, clientConn)
	dbMutex.Unlock()
	defer untrackCredential()

	address, _ := netip.ParseAddr(assignedIP)
	isolate := !allowPrivateRaw && password != ownerPassword
	owner := wrapKeyID(password)
	if exitsFile != "" {
		exitSyncMu.RLock()
		allowed := exitAllowed[address] == owner
		exitSyncMu.RUnlock()
		if !allowed {
			syncExitRules()
		}
	}

	var rawConfig string
	if isGetConf {
		config := fmt.Sprintf("RAWCONF:%s|%s|%d", assignedIP, dns, rawMTU)
		_ = clientConn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		if len(parts) >= 3 && parts[2] == "app-routing2" {
			if comment := routing.wireComment(); comment != "" {
				config += "|" + strings.TrimPrefix(comment, "\n# MRTT-APP-ROUTING ")
			}
			if err := writeClientConfig(clientConn, config); err != nil {
				return
			}
		} else if _, err := clientConn.Write([]byte(config)); err != nil {
			return
		}
		rawConfig = config
	}

	dlWorker := router.register(assignedIP, clientConn, deviceID)
	defer router.unregister(assignedIP, dlWorker)
	for _, flag := range parts[2:] {
		if flag == "R1" {
			router.enableReorder(assignedIP)
			break
		}
	}
	session := startWorkerSession(deviceID, assignedIP, clientConn, dlWorker)
	defer session.finish()

	activeDevicesMu.Lock()
	activeDevices[deviceID]++
	activeDevicesMu.Unlock()
	defer func() {
		activeDevicesMu.Lock()
		activeDevices[deviceID]--
		if activeDevices[deviceID] <= 0 {
			delete(activeDevices, deviceID)
		}
		activeDevicesMu.Unlock()
	}()

	b := getBuf()
	defer putBuf(b)
	assignedAddr := net.ParseIP(assignedIP).To4()
	// В отличие от классического WG-пути (30 минут простоя — не страшно, это
	// просто неиспользуемая горутина), мёртвая raw-сессия продолжает висеть в
	// r.sessions[ip].workers и отравляет round-robin в pickDownlinkConn для
	// НОВЫХ переподключений того же устройства. Читаем с коротким таймаутом
	// и реально закрываем сессию, если дольше idleTimeout не было ни данных,
	// ни keepalive (клиент шлёт keepalive каждые 15с — см. keepaliveInterval
	// в session.go), вместо того чтобы просто бесконечно перевзводить дедлайн.
	const (
		idleTimeout = 150 * time.Second
		// Клиент снимает молчащий поток не позже чем через 60 с и заводит
		// новый. Если у устройства есть живые потоки, ждать 150 с незачем:
		// брошенная сессия только завышала «Активных» и занимала память.
		replacedTimeout = 50 * time.Second
		// Воркер, от которого не пришло ни байта. Живой клиент шлёт keepalive
		// каждые 5-20 с, значит тишина сорок секунд — это мёртвая аллокация
		// (relay не пускает в сторону телефона, сеть сменилась, телефон бросил
		// поток). Держать такую сессию 150 с незачем: она завышает «Активных»,
		// занимает буферы и не даёт телефону завести рабочий воркер вместо неё.
		neverUsedTimeout    = 40 * time.Second
		readTimeout         = 10 * time.Second
		readDeadlineRefresh = 5 * time.Second
	)
	// acceptable: пакет телефона с его собственным адресом и разрешённой целью.
	acceptable := func(pkt []byte) bool {
		return len(pkt) >= 20 && pkt[0]>>4 == 4 && assignedAddr != nil && bytes.Equal(pkt[12:16], assignedAddr) &&
			(!isolate || rawPublicDestination(netip.AddrFrom4([4]byte(pkt[16:20]))))
	}
	forward := func(pkt []byte) {
		written, wErr := router.writeRoutedUplink(pkt, address, owner)
		if !written {
			return
		}
		atomic.AddInt64(&totalBytesFromClient, int64(len(pkt)))
		addRawUplinkBytes(deviceID, int64(len(pkt)))
		if wErr != nil {
			if atomic.CompareAndSwapUint32(&router.uplinkErrLogged, 0, 1) {
				log.Printf("[RAW] Ошибка записи в TUN (ip=%s): %v", assignedIP, wErr)
			}
		} else if atomic.CompareAndSwapUint32(&router.firstUplink, 0, 1) {
			log.Printf("[RAW] Первый uplink-пакет от %s записан в TUN (%d байт)", assignedIP, len(pkt))
		}
	}
	var stripeIn *stripeAssembler
	var stripeSeen stripeMeter
	lastActivity := time.Now()
	var readDeadlineSetAt time.Time
	// Клиент повторяет запрос до шести раз за пару секунд; с запасом на копии
	// пакета, размноженные сетью.
	configRetries := 12
	// Каждое новое название — запись базы на диск, поэтому за сессию их немного.
	deviceInfos := 2
	var stopProviderWatch func()
	defer func() {
		if stopProviderWatch != nil {
			stopProviderWatch()
		}
	}()
	for {
		select {
		case <-ctx.Done():
			session.setReason("сервер остановлен")
			return
		default:
		}
		if now := time.Now(); readDeadlineSetAt.IsZero() || now.Sub(readDeadlineSetAt) >= readDeadlineRefresh {
			_ = clientConn.SetReadDeadline(now.Add(readTimeout))
			readDeadlineSetAt = now
		}
		nn, err := clientConn.Read(*b)
		if err != nil {
			if isNetTimeout(err) {
				if ctx.Err() != nil {
					session.setReason("сервер остановлен")
					return
				}
				silence := time.Since(lastActivity)
				if !session.heard.Load() && silence > neverUsedTimeout {
					session.setReason("воркер не прислал ни одного пакета (конфиг не дошёл или relay не пускает к телефону)")
					return
				}
				if silence > idleTimeout || silence > replacedTimeout && router.hasFreshPeer(assignedIP, dlWorker, time.Now()) {
					session.setReason(fmt.Sprintf("клиент молчал %d с (relay умер, сон телефона или смена сети)", int(silence.Seconds())))
					return
				}
				continue
			}
			if dlWorker.failed.Load() {
				session.setReason("не удалось отправить клиенту: " + err.Error())
			} else {
				session.setReason("ошибка чтения: " + err.Error())
			}
			return
		}
		lastActivity = time.Now()
		dlWorker.noteRx(lastActivity)
		// Keepalive: первый байт 0xFF, размер переменный (25-44 байта,
		// имитация OPUS-тишины — см. keepaliveMinSize/MaxSize в go_client/
		// session.go). Раньше был жёстко 1 байт; первый байт настоящего
		// IPv4-пакета всегда 0x45 (версия 4, IHL 5) и никогда не 0xFF, так
		// что разбор по первому байту безопасен для любой длины.
		if nn > 0 && (*b)[0] == 0xFF {
			if !session.heard.Load() {
				session.heard.Store(true)
			}
			answerKeepalive(clientConn, nn) // keepalive
			continue
		}
		// Отчёт телефона о потерях: "\x02LOSS:<промилле>:<пакетов>".
		if nn > len(lossReportPrefix) && nn < 32 && bytes.HasPrefix((*b)[:nn], []byte(lossReportPrefix)) {
			var permille, pkts int
			if _, err := fmt.Sscanf(string((*b)[len(lossReportPrefix):nn]), "%d:%d", &permille, &pkts); err == nil {
				router.noteLoss(assignedIP, permille, pkts)
			}
			continue
		}
		if rawConfig != "" && configRetries > 0 &&
			(string((*b)[:nn]) == first || len(rawConfig) > 800 && string((*b)[:nn]) == "GETCONF_RAW_RETRY") {
			configRetries--
			_ = clientConn.SetWriteDeadline(time.Now().Add(2 * time.Second))
			if err := writeClientConfig(clientConn, rawConfig); err != nil {
				return
			}
			// Срок не снимаем: каждая запись на этом соединении (downlink,
			// ответ keepalive) ставит свой, а снятие отменяло бы срок уже
			// идущей записи потока downlink.
			continue
		}
		// Всё, кроме повтора запроса, шлёт только телефон, получивший конфиг.
		if !session.heard.Load() {
			session.heard.Store(true)
		}
		if nn < 64 && bytes.HasPrefix((*b)[:nn], []byte(runEndPrefix)) {
			if session.endRun(string((*b)[:nn])) {
				session.setReason("клиент выключен")
				_ = clientConn.SetWriteDeadline(time.Now().Add(300 * time.Millisecond))
				_, _ = clientConn.Write([]byte("RAW_DISCONNECTED"))
				return
			}
			continue
		}
		if nn < 64 && bytes.HasPrefix((*b)[:nn], []byte(workerInfoPrefix)) {
			session.applyInfo(string((*b)[:nn]))
			continue
		}
		if deviceInfos > 0 && nn <= len(deviceInfoPrefix)+maxDeviceInfoLen && bytes.HasPrefix((*b)[:nn], []byte(deviceInfoPrefix)) {
			deviceInfos--
			noteDeviceInfo(password, wireDeviceID, string((*b)[len(deviceInfoPrefix):nn]))
			continue
		}
		if string((*b)[:nn]) == bindWatchFrame {
			if stopProviderWatch == nil {
				stopProviderWatch = providerChanges.subscribe(password, deviceID, clientConn)
			}
			continue
		}
		if string((*b)[:nn]) == "DISCONNECT_RAW:"+wireDeviceID {
			session.setReason("клиент сам закрыл воркер")
			_ = clientConn.SetWriteDeadline(time.Now().Add(300 * time.Millisecond))
			_, _ = clientConn.Write([]byte("RAW_DISCONNECTED"))
			return
		}
		if nn >= 7 && nn <= 80 && (*b)[0] == 'A' && string((*b)[:5]) == "AUTH:" && strings.HasSuffix(string((*b)[:nn]), "|R1") {
			// Воркер авторизуется уже после конфига и тоже сообщает, что умеет
			// собирать раздачу по номерам.
			router.enableReorder(assignedIP)
			continue
		}
		if string((*b)[:min(nn, 32)]) == stripeHello {
			dlWorker.stripe.ready.Store(true)
			dlWorker.control(stripeHello)
			continue
		}
		if string((*b)[:min(nn, 32)]) == stripeSlow {
			dlWorker.stripe.noteSlow()
			continue
		}
		if nn >= stripeHdrLen+20 && (*b)[0] == stripeMagic {
			if stripeIn == nil {
				stripeIn = router.stripeInput(assignedIP, forward)
			}
			if stripeIn != nil && acceptable((*b)[stripeHdrLen:nn]) {
				session.up.Add(int64(nn - stripeHdrLen))
				if stripeSeen.note(stripeIn.push((*b)[:nn])) {
					dlWorker.control(stripeSlow)
				}
			}
			continue
		}
		if !acceptable((*b)[:nn]) {
			continue
		}
		session.up.Add(int64(nn))
		forward((*b)[:nn])
	}
}

// writeClientConfig sends a long config in chunks; the client protocol keeps
// the historical WGCONF2 chunk marker.
func writeClientConfig(conn net.Conn, config string) error {
	const chunkSize = 800
	if len(config) <= chunkSize {
		_, err := conn.Write([]byte(config))
		return err
	}
	count := (len(config) + chunkSize - 1) / chunkSize
	for index := 0; index < count; index++ {
		start := index * chunkSize
		part := config[start:min(start+chunkSize, len(config))]
		if _, err := fmt.Fprintf(conn, "WGCONF2|%d|%d|%s", index, count, part); err != nil {
			return err
		}
	}
	return nil
}
