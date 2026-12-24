package main

// Прямой выход трафика приложений в режиме «Только AdBlock».
//
// Пока работает VPN-туннель, Android разрешает только один активный VPN, поэтому
// приложение с AdBlock не может поймать отдельный локальный фильтр. Раньше такие
// приложения просто исключались из VPN: пока туннель был включён, их DNS-запросы
// вообще не перехватывались и реклама не блокировалась. Теперь они входят в
// VPN-интерфейс (их DNS-запросы перехватываются и фильтруются как у всех),
// а их обычный трафик НЕ идёт через удалённый узел: пакеты потоков этих
// приложений разбираются здесь и уходят наружу напрямую — через gvisor-стек,
// который завершает TCP/UDP приложения и открывает собственные сокеты процесса
// MRTT. Процесс MRTT исключён из собственного VPN (RawTunVpnService.
// applyAppFilters), поэтому такие сокеты физически идут мимо туннеля.
//
// Кто поток — «прямой»: Kotlin отвечает на запрос FLOW_OWNER по UID сокета
// (тот же механизм, что DNS_OWNER) и называет пакет, только если ВСЕ пакеты
// UID-а имеют режим ADBLOCK. До ответа пакеты потока держатся; по таймауту,
// при переполнении буфера или при ошибке поток уходит в туннель. Это
// безопасное направление ошибки: «утечки прямого выхода» не бывает — бывает
// только временный проход через туннель.

import (
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

const (
	// directExitOwnerTimeout — бюджет ответа Kotlin на FLOW_OWNER. Типичный
	// ответ — единицы миллисекунд (binder); по таймауту поток безопасно
	// уходит в туннель.
	directExitOwnerTimeout = 450 * time.Millisecond
	// directExitMaxHeld — сколько пакетов одного потока можно держать, пока
	// идёт запрос владельца; при переполнении поток уходит в туннель.
	directExitMaxHeld = 96
	// directExitFlowIdle — простой потока, после которого запись удаляется.
	directExitFlowIdle = 2 * time.Minute
	// directExitTCPIdle — то же для открытого прямого TCP: чат или уведомления
	// могут молчать часами, а забытое соединение приложению пришлось бы открывать
	// заново.
	directExitTCPIdle = 150 * time.Minute
	// directExitMaxFlows — потолок таблицы потоков (защита памяти).
	directExitMaxFlows = 8192
	// directExitSweepEvery — как часто вычищать простаивающие потоки.
	directExitSweepEvery = 15 * time.Second
)

// directExitEnabled включается командой DIRECT_EXIT_ON из Kotlin, когда в плане
// маршрутизации есть приложения «Только AdBlock». Выключено — роутер не трогает
// ни один пакет (поведение полностью прежнее).
var directExitEnabled atomic.Bool

type directFlowState uint8

const (
	flowPending directFlowState = iota // ждём ответа владельца
	flowTunnel                         // уходит через туннель (по умолчанию)
	flowDirect                         // уходит напрямую, через gvisor-стек
)

// directKey — поток приложения. Порты нулевые — пара адресов для IP-фрагментов.
type directKey struct {
	proto        byte
	src, dst     [4]byte
	sport, dport uint16
}

func (k directKey) pair() directKey {
	k.sport, k.dport = 0, 0
	return k
}

type directFlow struct {
	state    directFlowState
	held     [][]byte // пакеты, держащиеся до решения
	ownerID  string
	timer    *time.Timer
	lastSeen time.Time
	pair     directKey // без портов — для IP-фрагментов, где их нет

	open bool // прямой TCP, который приложение ещё не закрыло
}

// directExitRouter — таблица потоков + лениво создаваемый gvisor-стек.
// Один экземпляр на процесс (их один диспетчер).
type directExitRouter struct {
	mu        sync.Mutex
	flows     map[directKey]*directFlow
	byOwner   map[string]directKey    // ownerID → ключ потока
	fragFlows map[directKey]directKey // tuple → ключ прямого потока (для фрагментов)
	nextID    uint64
	lastSweep time.Time
	d         *Dispatcher

	stackMu  sync.Mutex
	stack    *gvisorDirectStack
	stackErr error

	// Сколько пакетов реально ушло в gvisor-стек (диагностика тестов).
	injectCount atomic.Int64
}

var directExit = &directExitRouter{
	flows:     map[directKey]*directFlow{},
	byOwner:   map[string]directKey{},
	fragFlows: map[directKey]directKey{},
}

// route решает судьбу пакета, прочитанного из TUN. true — пакет обработан
// здесь и не должен уходить в dispatchPacket.
func (r *directExitRouter) route(d *Dispatcher, pkt []byte) bool {
	byApp := directExitEnabled.Load()
	if len(pkt) < 28 || pkt[0]>>4 != 4 || (!byApp && !siteRoutes.active.Load()) {
		return false
	}
	bySite := siteRoutes.isDirect([4]byte(pkt[16:20]))
	proto := pkt[9]
	if proto != 6 && proto != 17 {
		return false
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl+4 {
		return false
	}
	// Непервый IP-фрагмент: портов в нём нет, точный ключ не построить.
	if pkt[6]&0x1f != 0 || pkt[7] != 0 {
		return r.routeFragment(d, pkt)
	}
	key := directKey{proto: proto, src: [4]byte(pkt[12:16]), dst: [4]byte(pkt[16:20]),
		sport: binary.BigEndian.Uint16(pkt[ihl : ihl+2]), dport: binary.BigEndian.Uint16(pkt[ihl+2 : ihl+4])}

	now := time.Now()
	r.mu.Lock()
	if r.d == nil {
		r.d = d
	}
	if now.Sub(r.lastSweep) > directExitSweepEvery {
		r.sweepLocked(now)
		r.lastSweep = now
	}
	f := r.flows[key]
	if f == nil && !byApp && !bySite {
		r.mu.Unlock()
		siteRoutes.noteTLS(pkt)
		return false
	}
	if f == nil {
		// Правило сайта действует на новые соединения. У начатого раньше
		// продолжения нет: сервер не знает адреса прямого выхода.
		if bySite && proto == 6 && (len(pkt) < ihl+20 || pkt[ihl+13]&0x3f != 0x02) {
			r.mu.Unlock()
			return false
		}
		if len(r.flows) >= directExitMaxFlows {
			r.sweepLocked(now)
		}
		if len(r.flows) >= directExitMaxFlows {
			r.mu.Unlock()
			return false // таблица переполнена — безопаснее в туннель
		}
		ownerID := strconv.FormatUint(atomic.AddUint64(&r.nextID, 1), 10)
		f = &directFlow{
			state:    flowPending,
			ownerID:  ownerID,
			lastSeen: now,
			pair:     key.pair(),
		}
		f.held = append(f.held, append([]byte(nil), pkt...))
		f.timer = time.AfterFunc(directExitOwnerTimeout, func() {
			r.decideOwner(ownerID, flowTunnel)
		})
		r.flows[key] = f
		r.byOwner[ownerID] = key
		if bySite {
			r.decideLocked(d, key, f, flowDirect)
			r.mu.Unlock()
			return true
		}
		r.mu.Unlock()
		r.askOwner(pkt, ownerID)
		return true
	}
	f.lastSeen = now
	switch f.state {
	case flowTunnel:
		r.mu.Unlock()
		return false
	case flowDirect:
		if proto == 6 && len(pkt) >= ihl+20 {
			f.open = pkt[ihl+13]&0x05 == 0 // FIN или RST
		}
		r.mu.Unlock()
		if bySite {
			siteRoutes.noteTLS(pkt)
		}
		r.injectDirect(d, pkt)
		return true
	}
	// Поток ещё в ожидании ответа владельца.
	if len(f.held) < directExitMaxHeld {
		f.held = append(f.held, append([]byte(nil), pkt...))
		r.mu.Unlock()
		return true
	}
	// Буфер ожидания переполнился — решаем прямо сейчас, в туннель.
	f.held = append(f.held, append([]byte(nil), pkt...))
	r.decideLocked(d, key, f, flowTunnel)
	r.mu.Unlock()
	return true
}

// routeFragment направляет непервый IP-фрагмент туда же, куда ушёл первый:
// в gvisor-стек (он умеет собирать фрагменты), если поток прямой; иначе —
// обычный путь через туннель.
func (r *directExitRouter) routeFragment(d *Dispatcher, pkt []byte) bool {
	if len(pkt) < 20 {
		return false
	}
	r.mu.Lock()
	key, ok := r.fragFlows[directKey{proto: pkt[9], src: [4]byte(pkt[12:16]), dst: [4]byte(pkt[16:20])}]
	if !ok {
		r.mu.Unlock()
		return false
	}
	f := r.flows[key]
	if f == nil || f.state != flowDirect {
		r.mu.Unlock()
		return false
	}
	f.lastSeen = time.Now()
	r.mu.Unlock()
	r.injectDirect(d, pkt)
	return true
}

// askOwner спрашивает у Kotlin владельца сокета. Печать — это stdout-протокол,
// тот же канал, что DNS_OWNER.
func (r *directExitRouter) askOwner(pkt []byte, ownerID string) {
	ihl := int(pkt[0]&0x0f) * 4
	src := net.IP(pkt[12:16]).String()
	dst := net.IP(pkt[16:20]).String()
	sport := binary.BigEndian.Uint16(pkt[ihl : ihl+2])
	dport := binary.BigEndian.Uint16(pkt[ihl+2 : ihl+4])
	// Формат полей — тот же, что у DNS_OWNER (src, sport, dst, dport), плюс
	// протокол в конце: FLOW_OWNER|id|src|sport|dst|dport|proto.
	fmt.Printf("FLOW_OWNER|%s|%s|%d|%s|%d|%d\n", ownerID, src, sport, dst, dport, pkt[9])
}

// answerOwner разбирает строку FLOW_OWNER_ANSWER|id|direct|пакеты.
func (r *directExitRouter) answerOwner(line string) {
	parts := strings.Split(line, "|")
	if len(parts) < 2 || parts[0] == "" {
		return
	}
	state := flowTunnel
	if parts[1] == "direct" {
		state = flowDirect
	}
	r.decideOwner(parts[0], state)
}

func (r *directExitRouter) decideOwner(ownerID string, state directFlowState) {
	r.mu.Lock()
	defer r.mu.Unlock()
	key, ok := r.byOwner[ownerID]
	if !ok {
		return // уже решено (таймаут или поздний ответ)
	}
	f := r.flows[key]
	if f == nil || f.state != flowPending {
		return
	}
	r.decideLocked(r.d, key, f, state)
}

// decideLocked меняет решение потока и сразу выгружает отложенные пакеты,
// оставаясь под мьютексом: иначе следующий пакет потока мог бы обогнать
// отложенные и нарушить порядок TCP.
func (r *directExitRouter) decideLocked(d *Dispatcher, key directKey, f *directFlow, state directFlowState) {
	if f.state != flowPending {
		return
	}
	f.state = state
	if f.timer != nil {
		f.timer.Stop()
		f.timer = nil
	}
	if f.ownerID != "" {
		delete(r.byOwner, f.ownerID)
		f.ownerID = ""
	}
	held := f.held
	f.held = nil
	if state == flowDirect {
		r.fragFlows[f.pair] = key
		// Рукопожатие gvisor ведёт в своей горутине, поэтому здесь ничего не ждёт.
		for _, h := range held {
			r.injectDirect(d, h)
		}
		return
	}
	for _, h := range held {
		if d != nil {
			d.dispatchPacket(h)
		}
	}
}

func (r *directExitRouter) sweepLocked(now time.Time) {
	for key, f := range r.flows {
		idle := directExitFlowIdle
		if f.open {
			idle = directExitTCPIdle
		}
		if now.Sub(f.lastSeen) < idle {
			continue
		}
		if f.timer != nil {
			f.timer.Stop()
		}
		if f.ownerID != "" {
			delete(r.byOwner, f.ownerID)
		}
		if k, ok := r.fragFlows[f.pair]; ok && k == key {
			delete(r.fragFlows, f.pair)
		}
		delete(r.flows, key)
	}
}

// injectDirect передаёт пакет в gvisor-стек (лениво поднимая его).
func (r *directExitRouter) injectDirect(d *Dispatcher, pkt []byte) {
	r.injectCount.Add(1)
	r.stackMu.Lock()
	st := r.stack
	r.stackMu.Unlock()
	if st == nil {
		var err error
		st, err = r.stackFor(d, pkt)
		if err != nil {
			return
		}
	}
	st.Inject(pkt)
}

// stackFor лениво создаёт gvisor-стек с локальным адресом TUN (адрес берётся
// из первого пакета — он всегда равен адресу интерфейса).
func (r *directExitRouter) stackFor(d *Dispatcher, pkt []byte) (*gvisorDirectStack, error) {
	r.stackMu.Lock()
	defer r.stackMu.Unlock()
	if r.stack != nil {
		return r.stack, nil
	}
	if r.stackErr != nil {
		return nil, r.stackErr
	}
	if len(pkt) < 20 {
		return nil, fmt.Errorf("direct stack: слишком короткий пакет")
	}
	local := netip.AddrFrom4([4]byte{pkt[12], pkt[13], pkt[14], pkt[15]})
	mtu := int(d.tunMTU.Load())
	if mtu <= 0 {
		mtu = appDNSDefaultMTU
	}
	st, err := newGvisorDirectStack(local, mtu, func(out []byte) {
		if d.tunFile != nil {
			_, _ = d.tunFile.Write(out)
		}
	})
	if err != nil {
		r.stackErr = err
		log.Printf("[DIRECT] Не удалось создать стек прямого выхода: %v", err)
		return nil, err
	}
	r.stack = st
	log.Printf("[DIRECT] Стек прямого выхода поднят: локальный адрес %s, MTU %d", local, mtu)
	return st, nil
}

// ---------------------------------------------------------------------------
// gvisor-стек: завершает TCP/UDP приложения и открывает прямые сокеты.
// ---------------------------------------------------------------------------

type gvisorDirectStack struct {
	s            *stack.Stack
	ep           *channel.Endpoint
	notifyHandle *channel.NotificationHandle
	egress       func([]byte)

	// Диагностика: срабатывания TCP-форвардера и последняя ошибка
	// CreateEndpoint (видно в падении теста).
	tcpFwdHits atomic.Int64
	tcpFwdErr  atomic.Value // string
}

func newGvisorDirectStack(local netip.Addr, mtu int, egress func([]byte)) (*gvisorDirectStack, error) {
	return newGvisorStack(local, mtu, egress, pipeDirectTCP, pipeDirectUDP)
}

// newGvisorStack завершает соединения приложений и отдаёт их обработчикам.
// onUDP == nil — UDP не принимается (приложение сразу получает отказ).
func newGvisorStack(local netip.Addr, mtu int, egress func([]byte),
	onTCP func(stack.TransportEndpointID, net.Conn), onUDP func(stack.TransportEndpointID, *gonet.UDPConn)) (*gvisorDirectStack, error) {
	ds := &gvisorDirectStack{egress: egress}
	ep := channel.New(1024, uint32(mtu), "")
	// HandleLocal обязан быть false: при true gvisor трактует входящий пакет
	// с source = своему адресу как марсианский и молча его отбрасывает (а SYN
	// приложения всегда приходит из TUN с src = адресу интерфейса), из-за чего
	// стек никогда не отвечает SYN-ACK и прямой выход молча не работает.
	// Пакеты, назначенные стеку, при этом должны покидать его через NIC —
	// ровно так настроен и tun2socks (HandleLocal не выставляется).
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol4, icmp.NewProtocol6},
	})
	sack := tcpip.TCPSACKEnabled(true)
	if err := s.SetTransportProtocolOption(tcp.ProtocolNumber, &sack); err != nil {
		return nil, fmt.Errorf("direct stack: SACK: %v", err)
	}
	// Приложение и стек — в одном телефоне, задержки между ними нет, и мегабайтные
	// буферы на каждое соединение только занимали бы память.
	receive := tcpip.TCPReceiveBufferSizeRangeOption{Min: 4 << 10, Default: 128 << 10, Max: 256 << 10}
	if err := s.SetTransportProtocolOption(tcp.ProtocolNumber, &receive); err != nil {
		return nil, fmt.Errorf("direct stack: буфер приёма: %v", err)
	}
	send := tcpip.TCPSendBufferSizeRangeOption{Min: 4 << 10, Default: 128 << 10, Max: 256 << 10}
	if err := s.SetTransportProtocolOption(tcp.ProtocolNumber, &send); err != nil {
		return nil, fmt.Errorf("direct stack: буфер отправки: %v", err)
	}
	ds.s, ds.ep = s, ep
	ds.notifyHandle = ep.AddNotify(ds)
	if err := s.CreateNIC(1, ep); err != nil {
		return nil, fmt.Errorf("direct stack: CreateNIC: %v", err)
	}
	// Промискуитет и спуфинг: пакеты приложения назначены НЕ стеку (dst —
	// удалённый сервер), а стек всё равно должен их завершать и отвечать
	// адресом этого сервера. Ровно так делают tun2socks-обвязки на gvisor.
	s.SetPromiscuousMode(1, true)
	s.SetSpoofing(1, true)
	protoAddr := tcpip.ProtocolAddress{
		Protocol:          ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFromSlice(local.AsSlice()).WithPrefix(),
	}
	if err := s.AddProtocolAddress(1, protoAddr, stack.AddressProperties{}); err != nil {
		return nil, fmt.Errorf("direct stack: AddProtocolAddress: %v", err)
	}
	s.AddRoute(tcpip.Route{Destination: header.IPv4EmptySubnet, NIC: 1})

	// TCP приложения → прямой kernel-сокет процесса MRTT (мимо VPN).
	tcpFwd := tcp.NewForwarder(s, 0, 1024, func(r *tcp.ForwarderRequest) {
		ds.tcpFwdHits.Add(1)
		var wq waiter.Queue
		id := r.ID()
		ep, err := r.CreateEndpoint(&wq)
		if err != nil {
			ds.tcpFwdErr.Store(fmt.Sprintf("%v", err))
			r.Complete(true) // RST приложению
			return
		}
		defer r.Complete(false)
		ep.SocketOptions().SetKeepAlive(true)
		conn := gonet.NewTCPConn(&wq, ep)
		go onTCP(id, conn)
	})
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

	// UDP приложения → прямой kernel-сокет процесса MRTT.
	udpFwd := udp.NewForwarder(s, func(r *udp.ForwarderRequest) bool {
		if onUDP == nil {
			return false
		}
		var wq waiter.Queue
		id := r.ID()
		ep, err := r.CreateEndpoint(&wq)
		if err != nil {
			return false
		}
		conn := gonet.NewUDPConn(&wq, ep)
		go onUDP(id, conn)
		return true
	})
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)
	return ds, nil
}

// WriteNotify вызывается стеком, когда ему есть что отправить приложению
// (сегменты, подтверждения, ответы). Пакеты уходят в TUN — приложению.
func (ds *gvisorDirectStack) WriteNotify() {
	for {
		pkt := ds.ep.Read()
		if pkt == nil {
			return
		}
		view := pkt.ToView()
		pkt.DecRef()
		if out := view.AsSlice(); ds.egress != nil && len(out) > 0 {
			ds.egress(out)
		}
		view.Release()
	}
}

// Inject передаёт пакет приложения в стек (входящее направление).
func (ds *gvisorDirectStack) Inject(pkt []byte) {
	buf := append([]byte(nil), pkt...)
	pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(buf),
	})
	ds.ep.InjectInbound(header.IPv4ProtocolNumber, pkb)
}

// pipeDirectTCP соединяет завершённый стеком поток приложения с реальным
// сервером напрямую: сокет открывается процессом MRTT, который исключён
// из собственного VPN, поэтому пакеты физически идут мимо туннеля.
func pipeDirectTCP(id stack.TransportEndpointID, conn net.Conn) {
	defer conn.Close()
	remote := net.JoinHostPort(id.LocalAddress.String(), strconv.Itoa(int(id.LocalPort)))
	// Приложения сами проверяют связь; частые проверки отсюда только будили бы
	// радио. Редкая нужна, чтобы оборванное соединение не осталось навсегда.
	dialer := net.Dialer{KeepAliveConfig: net.KeepAliveConfig{Enable: true, Idle: 10 * time.Minute, Interval: 75 * time.Second, Count: 5}}
	upstream, err := dialer.Dial("tcp", remote)
	if err != nil {
		return // conn закроется — приложение получит сброс
	}
	defer upstream.Close()
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		pipeHalf(upstream, conn)
	}()
	go func() {
		defer wg.Done()
		pipeHalf(conn, upstream)
	}()
	wg.Wait()
}

// pipeHalf перекладывает одно направление. Кончились данные — закрывает только
// его: HTTP-клиент ждёт ответ после своего FIN, а о закрытии сервером приложение
// должно узнать сразу. Обрыв закрывает обе стороны.
func pipeHalf(dst, src net.Conn) {
	if err := copyStream(dst, src); err == nil {
		if half, ok := dst.(interface{ CloseWrite() error }); ok && half.CloseWrite() == nil {
			return
		}
	}
	_ = dst.Close()
	_ = src.Close()
}

var directBuffers = sync.Pool{New: func() any { return new([64 << 10]byte) }}

// copyStream перекладывает поток. Большинство соединений телефона почти всё время
// молчит, поэтому ждут они с маленьким буфером, а большой берут из общего запаса,
// только пока данные идут подряд.
func copyStream(dst io.Writer, src io.Reader) error {
	small := make([]byte, 2<<10)
	var big *[64 << 10]byte
	defer func() {
		if big != nil {
			directBuffers.Put(big)
		}
	}()
	for {
		buf := small
		if big != nil {
			buf = big[:]
		}
		n, err := src.Read(buf)
		if n > 0 {
			if _, writeErr := dst.Write(buf[:n]); writeErr != nil {
				return writeErr
			}
		}
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		if big == nil && n == len(buf) {
			big = directBuffers.Get().(*[64 << 10]byte)
		} else if big != nil && n <= len(small) {
			directBuffers.Put(big)
			big = nil
		}
	}
}

// Обычная датаграмма не больше MTU. Буфер на 64 КБ заводим, только если пришла
// крупнее: разговоров по UDP сотни, и полный буфер каждому занимал бы десятки МБ.
const directUDPBuffer = 2 << 10

func growUDP(buf []byte, n int) ([]byte, bool) {
	if n < len(buf) || len(buf) > directUDPBuffer {
		return buf, false
	}
	return make([]byte, 65535), true // эта пришла обрезанной, приложение повторит
}

// pipeDirectUDP прокидывает UDP-поток приложения напрямую. Скользящий
// дедлайн закрывает брошенные потоки: UDP-сокеты сами не закрываются,
// и без таймаута они бы накапливались.
func pipeDirectUDP(id stack.TransportEndpointID, conn *gonet.UDPConn) {
	defer conn.Close()
	remote := net.JoinHostPort(id.LocalAddress.String(), strconv.Itoa(int(id.LocalPort)))
	upstream, err := net.Dial("udp", remote)
	if err != nil {
		return
	}
	defer upstream.Close()
	const idle = 2 * time.Minute
	done := make(chan struct{}, 1)
	go func() {
		b := make([]byte, directUDPBuffer)
		for {
			_ = conn.SetReadDeadline(time.Now().Add(idle))
			n, err := conn.Read(b)
			if err != nil {
				break
			}
			var cut bool
			if b, cut = growUDP(b, n); cut {
				continue
			}
			_ = upstream.SetWriteDeadline(time.Now().Add(idle))
			if _, err := upstream.Write(b[:n]); err != nil {
				break
			}
		}
		done <- struct{}{}
	}()
	buf := make([]byte, directUDPBuffer)
	for {
		_ = upstream.SetReadDeadline(time.Now().Add(idle))
		n, err := upstream.Read(buf)
		if err != nil {
			break
		}
		var cut bool
		if buf, cut = growUDP(buf, n); cut {
			continue
		}
		_ = conn.SetWriteDeadline(time.Now().Add(idle))
		if _, err := conn.Write(buf[:n]); err != nil {
			break
		}
	}
	_ = conn.Close() // разблокирует чтение в паре
	<-done
}
