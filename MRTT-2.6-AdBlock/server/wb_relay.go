package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/url"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/turn/v5"
)

// WB Chat выдаёт TURN для звонков между людьми. Пустит ли этот TURN трафик на
// чужой адрес, решает сам WB: с 30.10.2026 он отвечает на это отказом 403.
// Поэтому сервер каждый раз проверяет сам:
//
//	прямой путь  — TURN соглашается слать на адрес этого VPS, телефон ходит как через VK;
//	встречный    — VPS сам открывает каналы на том же TURN, и телефон шлёт на них.
//
// Встречный путь — это обычный звонок двух людей за закрытыми сетями: обе
// стороны на одном TURN, наружу трафик не выходит.
const (
	wbDialTimeout      = 4 * time.Second
	wbProbeTimeout     = 6 * time.Second // на один адрес TURN
	wbRelayChannels    = 16              // каналов на одни креды: у каждого своя скорость, воркеры делятся между ними
	wbRelayKeepalive   = 55 * time.Second
	wbRelayPeerIdle    = 200 * time.Second // дольше, чем сервер ждёт молчащий воркер
	wbRelayMaxPeers    = 512               // телефонов и воркеров на один канал
	wbRelayPacketLimit = 2048
)

// relayBridgeTarget — куда встречный путь отдаёт пакеты: основной UDP-порт этого сервера.
var relayBridgeTarget atomic.Pointer[net.UDPAddr]

func setRelayBridgeTarget(listen net.Addr) {
	addr, ok := listen.(*net.UDPAddr)
	if !ok {
		return
	}
	target := *addr
	if target.IP == nil || target.IP.IsUnspecified() {
		target.IP = net.IPv4(127, 0, 0, 1)
	}
	relayBridgeTarget.Store(&target)
}

// bridgedRelays: локальный адрес моста → адрес воркера на TURN. Без этого в
// журнале у всех воркеров WB стоял бы один и тот же 127.0.0.1.
var bridgedRelays sync.Map

func bridgedRelayName(addr string) string {
	if name, ok := bridgedRelays.Load(addr); ok {
		return name.(string)
	}
	return ""
}

type wbTURN struct {
	urls           []string
	user, password string
}

type wbChannel struct {
	url    string
	socket io.Closer
	client *turn.Client
	relay  net.PacketConn
	addr   *net.UDPAddr
}

func (c *wbChannel) Close() {
	_ = c.relay.Close()
	c.client.Close()
	_ = c.socket.Close()
}

type wbConnectedUDP struct{ *net.UDPConn }

func (c wbConnectedUDP) WriteTo(p []byte, _ net.Addr) (int, error) { return c.Write(p) }

// openWBChannel занимает один канал на TURN по адресу из ответа WB.
func openWBChannel(ctx context.Context, raw, user, password string) (*wbChannel, error) {
	address, query, _ := strings.Cut(raw, "?")
	scheme, endpoint, _ := strings.Cut(address, ":")
	secure := strings.EqualFold(scheme, "turns")
	if !secure && !strings.EqualFold(scheme, "turn") {
		return nil, fmt.Errorf("непонятный адрес TURN")
	}
	port := "3478"
	if secure {
		port = "5349"
	}
	host := endpoint
	if h, p, err := net.SplitHostPort(endpoint); err == nil {
		host, port = h, p
	}
	params, _ := url.ParseQuery(query)
	target := net.JoinHostPort(host, port)
	dialer := &net.Dialer{Timeout: wbDialTimeout}
	var packets net.PacketConn
	var socket net.Conn
	var err error
	if secure || strings.EqualFold(params.Get("transport"), "tcp") {
		if secure {
			socket, err = (&tls.Dialer{NetDialer: dialer, Config: &tls.Config{MinVersion: tls.VersionTLS12}}).DialContext(ctx, "tcp4", target)
		} else {
			socket, err = dialer.DialContext(ctx, "tcp4", target)
		}
		if err != nil {
			return nil, fmt.Errorf("нет связи с TURN: %s", transportCause(err))
		}
		packets = turn.NewSTUNConn(socket)
	} else {
		socket, err = dialer.DialContext(ctx, "udp4", target)
		if err != nil {
			return nil, fmt.Errorf("нет связи с TURN: %s", transportCause(err))
		}
		udp := socket.(*net.UDPConn)
		_ = udp.SetReadBuffer(1 << 20)
		_ = udp.SetWriteBuffer(1 << 20)
		packets = wbConnectedUDP{udp}
	}
	client, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr: target, TURNServerAddr: target, Conn: packets,
		Username: user, Password: password,
		RequestedAddressFamily: turn.RequestedAddressFamilyIPv4,
	})
	if err != nil {
		socket.Close()
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { socket.Close(); client.Close() })
	if err = client.Listen(); err != nil {
		stop()
		socket.Close()
		return nil, err
	}
	relay, err := client.Allocate()
	if !stop() && err == nil {
		_ = relay.Close()
		err = ctx.Err()
	}
	if err != nil {
		client.Close()
		socket.Close()
		return nil, fmt.Errorf("TURN не дал канал: %w", err)
	}
	addr, ok := relay.LocalAddr().(*net.UDPAddr)
	if !ok || addr.IP.To4() == nil {
		_ = relay.Close()
		client.Close()
		socket.Close()
		return nil, errors.New("TURN дал канал без адреса IPv4")
	}
	return &wbChannel{url: raw, socket: socket, client: client, relay: relay, addr: addr}, nil
}

// isTURNRefusal: TURN ответил отказом, то есть связь с ним есть, а канал он не дал.
func isTURNRefusal(err error) bool {
	return err != nil && strings.Contains(err.Error(), "error response")
}

// wbRoute — каким путём телефоны дойдут до сервера с этими кредами.
type wbRoute struct {
	urls []string // адреса TURN, которые прошли проверку
	pool *wbRelayPool
	note string // для журнала
}

func (r wbRoute) peers() []string {
	if r.pool == nil {
		return nil
	}
	return r.pool.addresses()
}

// chooseWBRoute проверяет креды на деле. vps — адрес этого сервера, как его видят телефоны.
func chooseWBRoute(ctx context.Context, creds wbTURN, vps net.IP) (wbRoute, error) {
	type hostResult struct {
		host    string
		urls    []string
		channel *wbChannel
		direct  bool
		err     error
	}
	byHost := map[string]*hostResult{}
	var order []*hostResult
	for _, raw := range creds.urls {
		host := turnURLHost(raw)
		if byHost[host] == nil {
			byHost[host] = &hostResult{host: host}
			order = append(order, byHost[host])
		}
		byHost[host].urls = append(byHost[host].urls, raw)
	}
	var wg sync.WaitGroup
	for _, h := range order {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for _, raw := range h.urls {
				tryCtx, cancel := context.WithTimeout(ctx, wbProbeTimeout)
				channel, err := openWBChannel(tryCtx, raw, creds.user, creds.password)
				cancel()
				if err != nil {
					h.err = err
					log.Printf("[WB] Проверка TURN %s: %v", h.host, err)
					if ctx.Err() != nil || isTURNRefusal(err) {
						return
					}
					continue
				}
				h.channel, h.err = channel, nil
				break
			}
			if h.channel == nil {
				return
			}
			err := h.channel.client.CreatePermission(&net.UDPAddr{IP: vps, Port: 9})
			h.direct, h.err = err == nil, err
			if h.direct {
				log.Printf("[WB] Проверка TURN %s: канал %s есть, на адрес сервера %s пускает", h.host, h.channel.addr, vps)
			} else {
				log.Printf("[WB] Проверка TURN %s: канал %s есть, на адрес сервера %s НЕ пускает (%v)", h.host, h.channel.addr, vps, err)
			}
		}()
	}
	wg.Wait()

	var direct []string
	var open []*hostResult
	var lastErr error
	for _, h := range order {
		if h.err != nil {
			lastErr = h.err
		}
		if h.direct {
			direct = append(direct, h.urls...)
		}
		if h.channel != nil {
			open = append(open, h)
		}
	}
	closeAll := func(except *wbChannel) {
		for _, h := range open {
			if h.channel != except {
				h.channel.Close()
			}
		}
	}
	if len(direct) > 0 {
		closeAll(nil)
		return wbRoute{urls: direct, note: "прямой путь: TURN пускает на адрес сервера"}, nil
	}
	if len(open) == 0 {
		if isTURNRefusal(lastErr) {
			return wbRoute{}, fmt.Errorf("TURN WB ответил отказом: %w", lastErr)
		}
		// С VPS до TURN не дойти, но с телефона он может быть доступен.
		return wbRoute{urls: creds.urls, note: "путь не проверен: с сервера до TURN WB не дойти, пробуем прямой"}, nil
	}

	// Наружу не пускает. Проверяем встречный путь: два своих канала на одном TURN.
	known := make([]net.IP, 0, len(open))
	for _, h := range open {
		known = append(known, h.channel.addr.IP)
	}
	for _, h := range open {
		second, err := verifyWBMeeting(ctx, h.channel, creds)
		if err != nil {
			log.Printf("[WB] Проверка встречного пути через %s: %v", h.host, err)
			lastErr = err
			continue
		}
		closeAll(h.channel)
		var urls []string
		for _, raw := range creds.urls {
			if turnURLHost(raw) == h.host {
				urls = append(urls, raw)
			}
		}
		pool := newWBRelayPool(creds, h.channel.url, known)
		pool.add(h.channel)
		pool.add(second)
		pool.grow(ctx)
		return wbRoute{urls: urls, pool: pool,
			note: fmt.Sprintf("встречный путь: наружу TURN не пускает, сервер открыл на нём каналов: %d", len(pool.addresses()))}, nil
	}
	closeAll(nil)
	return wbRoute{}, fmt.Errorf("%w: %w", errWBRelayClosed, lastErr)
}

var errWBRelayClosed = errors.New("WB не пускает трафик ни на адрес сервера, ни между своими каналами")

// verifyWBMeeting открывает второй канал на том же TURN и передаёт пакет между ними.
func verifyWBMeeting(ctx context.Context, first *wbChannel, creds wbTURN) (*wbChannel, error) {
	tryCtx, cancel := context.WithTimeout(ctx, wbProbeTimeout)
	second, err := openWBChannel(tryCtx, first.url, creds.user, creds.password)
	cancel()
	if err != nil {
		return nil, err
	}
	fail := func(err error) (*wbChannel, error) {
		second.Close()
		return nil, err
	}
	if err := first.client.CreatePermission(second.addr); err != nil {
		return fail(fmt.Errorf("TURN не пускает на свой же адрес: %w", err))
	}
	if err := second.client.CreatePermission(first.addr); err != nil {
		return fail(fmt.Errorf("TURN не пускает на свой же адрес: %w", err))
	}
	probe := []byte("mrtt-wb-probe-" + newCallID())
	buf := make([]byte, wbRelayPacketLimit)
	for range 4 {
		if ctx.Err() != nil {
			return fail(ctx.Err())
		}
		if _, err := second.relay.WriteTo(probe, first.addr); err != nil {
			return fail(fmt.Errorf("пакет между каналами не ушёл: %w", err))
		}
		_ = first.relay.SetReadDeadline(time.Now().Add(time.Second))
		n, _, err := first.relay.ReadFrom(buf)
		if err == nil && string(buf[:n]) == string(probe) {
			_ = first.relay.SetReadDeadline(time.Time{})
			return second, nil
		}
	}
	return fail(errors.New("пакет между двумя каналами на TURN не дошёл"))
}

// wbRelayPool — каналы сервера на TURN WB. Пакет телефона с такого канала
// уходит в основной порт сервера и дальше обрабатывается как от любого TURN.
type wbRelayPool struct {
	creds wbTURN
	url   string
	known []net.IP // адреса каналов WB: с них придут телефоны

	mu       sync.Mutex
	channels []*wbChannel
	closed   bool
	peers    atomic.Int64
	lastUsed atomic.Int64
}

func newWBRelayPool(creds wbTURN, url string, known []net.IP) *wbRelayPool {
	p := &wbRelayPool{creds: creds, url: url, known: known}
	p.touch()
	return p
}

func (p *wbRelayPool) touch() { p.lastUsed.Store(time.Now().Unix()) }

func (p *wbRelayPool) idle(limit time.Duration) bool {
	return p.peers.Load() == 0 && time.Since(time.Unix(p.lastUsed.Load(), 0)) > limit
}

func (p *wbRelayPool) addresses() []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := make([]string, 0, len(p.channels))
	for _, c := range p.channels {
		out = append(out, c.addr.String())
	}
	return out
}

func (p *wbRelayPool) permit(c *wbChannel) error {
	p.mu.Lock()
	ips := slices.Clone(p.known)
	p.mu.Unlock()
	seen := map[string]bool{}
	var last error
	allowed := 0
	for _, ip := range append([]net.IP{c.addr.IP}, ips...) {
		if seen[ip.String()] {
			continue
		}
		seen[ip.String()] = true
		if err := c.client.CreatePermission(&net.UDPAddr{IP: ip, Port: 9}); err != nil {
			last = err
			continue
		}
		allowed++
	}
	if allowed == 0 {
		return last
	}
	return nil
}

func (p *wbRelayPool) add(c *wbChannel) bool {
	if err := p.permit(c); err != nil {
		log.Printf("[WB] Канал %s не принял разрешение: %v", c.addr, err)
		c.Close()
		return false
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		c.Close()
		return false
	}
	p.channels = append(p.channels, c)
	p.mu.Unlock()
	go p.serve(c)
	go p.keep(c)
	return true
}

// grow добирает каналы до полного числа; меньше — не ошибка.
func (p *wbRelayPool) grow(ctx context.Context) {
	p.mu.Lock()
	missing := wbRelayChannels - len(p.channels)
	if p.closed {
		missing = 0
	}
	p.mu.Unlock()
	var wg sync.WaitGroup
	for range missing {
		wg.Add(1)
		go func() {
			defer wg.Done()
			tryCtx, cancel := context.WithTimeout(ctx, wbProbeTimeout)
			defer cancel()
			c, err := openWBChannel(tryCtx, p.url, p.creds.user, p.creds.password)
			if err != nil {
				log.Printf("[WB] Лишний канал на TURN не открылся: %v", err)
				return
			}
			p.add(c)
		}()
	}
	wg.Wait()
}

func (p *wbRelayPool) drop(c *wbChannel) bool {
	p.mu.Lock()
	i := slices.Index(p.channels, c)
	if i >= 0 {
		p.channels = slices.Delete(p.channels, i, i+1)
	}
	closed := p.closed
	p.mu.Unlock()
	c.Close()
	return i >= 0 && !closed
}

func (p *wbRelayPool) Close() {
	p.mu.Lock()
	channels := p.channels
	p.channels, p.closed = nil, true
	p.mu.Unlock()
	for _, c := range channels {
		c.Close()
	}
}

// replace открывает канал вместо потерянного.
func (p *wbRelayPool) replace(c *wbChannel, why error) {
	log.Printf("[WB] Канал %s потерян (%v), осталось каналов: %d", c.addr, why, len(p.addresses()))
	time.Sleep(5 * time.Second)
	ctx, cancel := context.WithTimeout(context.Background(), 2*wbProbeTimeout)
	defer cancel()
	p.grow(ctx)
}

// keep продлевает разрешения канала. Два отказа подряд — канал потерян.
func (p *wbRelayPool) keep(c *wbChannel) {
	ticker := time.NewTicker(wbRelayKeepalive)
	defer ticker.Stop()
	failures := 0
	for range ticker.C {
		p.mu.Lock()
		alive := slices.Contains(p.channels, c)
		p.mu.Unlock()
		if !alive {
			return
		}
		if p.idle(2 * wbPoolIdle) {
			p.Close() // никто не пользуется: откроем заново по запросу
			return
		}
		err := p.permit(c)
		if err == nil {
			failures = 0
			continue
		}
		if failures++; failures < 2 {
			continue
		}
		if p.drop(c) {
			p.replace(c, err)
		}
		return
	}
}

// serve раздаёт пакеты канала по мостам: один мост на одного воркера телефона.
func (p *wbRelayPool) serve(c *wbChannel) {
	var mu sync.Mutex
	bridges := map[string]*net.UDPConn{}
	defer func() {
		mu.Lock()
		defer mu.Unlock()
		for _, b := range bridges {
			_ = b.Close()
		}
	}()
	buf := make([]byte, wbRelayPacketLimit)
	for {
		n, from, err := c.relay.ReadFrom(buf)
		if errors.Is(err, io.ErrShortBuffer) {
			continue
		}
		if err != nil {
			if p.drop(c) {
				go p.replace(c, err)
			}
			return
		}
		key := from.String()
		mu.Lock()
		bridge, count := bridges[key], len(bridges)
		mu.Unlock()
		if bridge == nil {
			target := relayBridgeTarget.Load()
			if target == nil || count >= wbRelayMaxPeers {
				continue
			}
			if bridge, err = net.DialUDP("udp", nil, target); err != nil {
				continue
			}
			_ = bridge.SetReadBuffer(1 << 20)
			mu.Lock()
			bridges[key] = bridge
			mu.Unlock()
			local := bridge.LocalAddr().String()
			bridgedRelays.Store(local, key+" (WB, встречный канал "+c.addr.String()+")")
			p.peers.Add(1)
			go func() {
				defer func() {
					_ = bridge.Close()
					bridgedRelays.Delete(local)
					mu.Lock()
					delete(bridges, key)
					mu.Unlock()
					p.touch()
					p.peers.Add(-1)
				}()
				back := make([]byte, wbRelayPacketLimit)
				for {
					// Срок сдвигает сервер: пока он отвечает воркеру, мост нужен.
					_ = bridge.SetReadDeadline(time.Now().Add(wbRelayPeerIdle))
					m, err := bridge.Read(back)
					if err != nil {
						return
					}
					if _, err := c.relay.WriteTo(back[:m], from); err != nil {
						return
					}
				}
			}()
		}
		_, _ = bridge.Write(buf[:n])
	}
}
