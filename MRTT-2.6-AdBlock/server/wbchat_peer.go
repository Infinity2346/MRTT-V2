package main

// WB Chat: полосы звонка как транспорт.
//
// Телефон открывает звонок WB Chat серверному аккаунту и внутри звонка держит
// несколько WebRTC-полос. В каждой полосе идёт DataChannel, а в нём — те же
// датаграммы, что обычно летят через TURN на порт сервера: первым делом
// приветствие WRAP, дальше обычная сессия воркера.
//
// Формат датаграммы в DataChannel:
//
//	[2 байта номер воркера][полезная нагрузка]
//
// Так сто воркеров укладываются в несколько полос: на каждую пару (полоса,
// номер) сервер заводит отдельное соединение и отдаёт его тому же
// nativeConnection, что и UDP-воркер с TURN. Ниже этого места протокол MRTT
// ничего про WB не знает.

import (
	"context"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"errors"
	"log"
	"net"
	"os"
	"sync"
	"time"

	"github.com/pion/webrtc/v4"
)

const (
	// Сколько живёт звонок без единой полосы: телефон должен прислать SDP
	// вскоре после принятия звонка.
	wbChatLaneIdle = 60 * time.Second
	// Сколько полос терпим в одном звонке (как в ToTS: до 24).
	wbChatMaxLanes = 24
	// Сколько воркеров может быть в одном звонке (номера воркеров — uint16).
	wbChatMaxWorkers = 512
	// Размер входящей датаграммы полосы.
	wbChatDatagram = 2000
)

// wbChatSDP — SDP одной полосы, как его публикует телефон.
type wbChatSDP struct {
	Type string `json:"type"`
	SDP  string `json:"sdp"`
}

// wbChatLanes — полосы одного звонка и воркеры внутри них.
type wbChatLanes struct {
	rt     *wbChatRT
	call   wbChatCall
	local  string
	remote string

	cert   tls.Certificate
	router *rawRouter

	mu     sync.Mutex
	peers  map[int]*wbChatLane
	closed bool
	base   context.Context
}

func newWBChatLanes(rt *wbChatRT, call wbChatCall, local, remote string, cert tls.Certificate, router *rawRouter) *wbChatLanes {
	return &wbChatLanes{
		rt: rt, call: call, local: local, remote: remote,
		cert: cert, router: router, peers: map[int]*wbChatLane{},
	}
}

// close закрывает все полосы звонка.
func (l *wbChatLanes) close() {
	l.mu.Lock()
	peers := make([]*wbChatLane, 0, len(l.peers))
	for _, lane := range l.peers {
		peers = append(peers, lane)
	}
	l.peers = map[int]*wbChatLane{}
	l.closed = true
	l.mu.Unlock()
	for _, lane := range peers {
		lane.close()
	}
}

// serve читает события звонка, пока он жив, и заводит полосы по SDP телефона.
func (l *wbChatLanes) serve(ctx context.Context) error {
	l.base = ctx
	idle := time.NewTimer(wbChatLaneIdle)
	defer idle.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-idle.C:
			if l.laneCount() == 0 {
				return errors.New("телефон не открыл ни одной полосы")
			}
			idle.Reset(wbChatLaneIdle)
		case event := <-l.rt.events:
			if event.Channel != "" && l.call.Channel != "" && event.Channel != l.call.Channel {
				continue
			}
			switch event.action() {
			case "sdp":
				l.onSDP(ctx, event)
			case "ended", "declined", "cancelled", "timeout":
				log.Printf("[WB ЧАТ] Звонок %s закрыт телефоном (%s)", l.call.CallID, event.action())
				return nil
			}
		}
	}
}

func (l *wbChatLanes) laneCount() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.peers)
}

// onSDP принимает предложение полосы и отвечает своим SDP.
func (l *wbChatLanes) onSDP(ctx context.Context, event wbChatEvent) {
	var payload struct {
		From string    `json:"from"`
		To   string    `json:"to"`
		SDP  wbChatSDP `json:"sdp"`
		Lane *int      `json:"totsLane"`
	}
	if json.Unmarshal(event.Payload, &payload) != nil || payload.SDP.Type != "offer" {
		return
	}
	if payload.To != "" && l.local != "" && payload.To != l.local {
		return
	}
	if payload.From != "" && l.remote != "" && payload.From != l.remote {
		return
	}
	lane := 0
	if payload.Lane != nil {
		lane = *payload.Lane
	}
	if lane < 0 || lane >= wbChatMaxLanes {
		return
	}
	l.mu.Lock()
	existing := l.peers[lane]
	if existing != nil || l.closed {
		l.mu.Unlock()
		return
	}
	peer := &wbChatLane{lane: lane, owner: l, workers: map[uint16]*wbChatStream{}}
	l.peers[lane] = peer
	l.mu.Unlock()
	go peer.run(ctx, payload.SDP.SDP)
}

// ==================== одна полоса ====================

type wbChatLane struct {
	lane  int
	owner *wbChatLanes

	mu      sync.Mutex
	pc      *webrtc.PeerConnection
	dc      *webrtc.DataChannel
	workers map[uint16]*wbChatStream
	gone    bool
}

func (p *wbChatLane) close() {
	p.mu.Lock()
	p.gone = true
	workers := make([]*wbChatStream, 0, len(p.workers))
	for _, stream := range p.workers {
		workers = append(workers, stream)
	}
	p.workers = map[uint16]*wbChatStream{}
	dc, pc := p.dc, p.pc
	p.mu.Unlock()
	for _, stream := range workers {
		stream.shut()
	}
	if dc != nil {
		_ = dc.Close()
	}
	if pc != nil {
		_ = pc.Close()
	}
}

// run поднимает полосу: ICE-серверы WB, ответ на SDP, приём DataChannel.
func (p *wbChatLane) run(ctx context.Context, offer string) {
	defer func() {
		p.owner.mu.Lock()
		delete(p.owner.peers, p.lane)
		p.owner.mu.Unlock()
		p.close()
	}()
	media := &webrtc.MediaEngine{}
	if err := media.RegisterDefaultCodecs(); err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: кодеки: %v", p.lane, err)
		return
	}
	settings := webrtc.SettingEngine{}
	api := webrtc.NewAPI(webrtc.WithMediaEngine(media), webrtc.WithSettingEngine(settings))
	config := webrtc.Configuration{}
	for _, server := range p.owner.call.RTC.ICEServers {
		if len(server.URLs) == 0 {
			continue
		}
		config.ICEServers = append(config.ICEServers, webrtc.ICEServer{
			URLs: server.URLs, Username: server.Username, Credential: server.Credential,
		})
	}
	pc, err := api.NewPeerConnection(config)
	if err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: WebRTC не поднялся: %v", p.lane, err)
		return
	}
	p.mu.Lock()
	p.pc = pc
	p.mu.Unlock()
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		switch state {
		case webrtc.PeerConnectionStateConnected:
			log.Printf("[WB ЧАТ] Полоса %d: соединение с телефоном установлено", p.lane)
		case webrtc.PeerConnectionStateFailed, webrtc.PeerConnectionStateClosed:
			log.Printf("[WB ЧАТ] Полоса %d: соединение %s", p.lane, state)
		}
	})
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		log.Printf("[WB ЧАТ] Полоса %d: телефон открыл канал %q", p.lane, dc.Label())
		dc.OnMessage(p.onMessage)
		dc.OnOpen(func() {
			p.mu.Lock()
			p.dc = dc
			p.mu.Unlock()
			log.Printf("[WB ЧАТ] Полоса %d: канал открыт, ждём воркеров", p.lane)
		})
		dc.OnClose(func() {
			p.mu.Lock()
			p.dc = nil
			p.mu.Unlock()
		})
	})
	if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}); err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: SDP телефона не принят: %v", p.lane, err)
		return
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: ответ не собрался: %v", p.lane, err)
		return
	}
	gathered := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: локальный SDP не принят: %v", p.lane, err)
		return
	}
	select {
	case <-gathered:
	case <-time.After(10 * time.Second):
	case <-ctx.Done():
		return
	}
	local := pc.LocalDescription()
	if local == nil {
		log.Printf("[WB ЧАТ] Полоса %d: свой SDP не получен", p.lane)
		return
	}
	publish, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if err := p.owner.rt.publish(publish, p.owner.call.Channel, "call.sdp", map[string]any{
		"type":     "sdp",
		"from":     p.owner.local,
		"to":       p.owner.remote,
		"sdp":      wbChatSDP{Type: "answer", SDP: local.SDP},
		"totsLane": p.lane,
	}); err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: ответ не отправлен: %v", p.lane, err)
		return
	}
	log.Printf("[WB ЧАТ] Полоса %d: ответ отправлен (%d Б SDP)", p.lane, len(local.SDP))
	<-ctx.Done()
}

// onMessage разбирает датаграмму полосы и отдаёт её воркеру.
func (p *wbChatLane) onMessage(message webrtc.DataChannelMessage) {
	data := message.Data
	if len(data) < 3 {
		return
	}
	id := binary.BigEndian.Uint16(data)
	payload := data[2:]
	if id >= wbChatMaxWorkers {
		return
	}
	p.mu.Lock()
	stream := p.workers[id]
	created := false
	if stream == nil && !p.gone && p.owner.router != nil {
		stream = newWBChatStream(p, id)
		p.workers[id] = stream
		created = true
	}
	p.mu.Unlock()
	if stream == nil {
		return
	}
	stream.push(payload)
	if !created {
		return
	}
	// Новый воркер: он говорит с сервером ровно как UDP-воркер через TURN,
	// поэтому отдаём его тому же обработчику.
	log.Printf("[WB ЧАТ] Полоса %d: воркер %d подключился", p.lane, id)
	go func() {
		peer := &net.UDPAddr{IP: net.IPv4(100, 64, byte(id>>8), byte(id)), Port: 30000 + int(id)}
		packet := &wrapPacketConn{inner: stream, keys: serverWrapKeys, listener: "wbchat"}
		nativeConnection(p.owner.ctx(), packet, peer, p.owner.cert, p.owner.router)
		p.mu.Lock()
		delete(p.workers, id)
		p.mu.Unlock()
		log.Printf("[WB ЧАТ] Полоса %d: воркер %d отключился", p.lane, id)
	}()
}

// sendDatagram отправляет датаграмму воркера телефону.
func (p *wbChatLane) sendDatagram(id uint16, payload []byte) error {
	p.mu.Lock()
	dc := p.dc
	p.mu.Unlock()
	if dc == nil {
		return errors.New("канал полосы ещё не открыт")
	}
	frame := make([]byte, 2+len(payload))
	binary.BigEndian.PutUint16(frame, id)
	copy(frame[2:], payload)
	return dc.Send(frame)
}

func (l *wbChatLanes) ctx() context.Context {
	if l.base != nil {
		return l.base
	}
	return context.Background()
}

// ==================== воркер ====================

// wbChatStream — net.PacketConn одного воркера внутри полосы.
type wbChatStream struct {
	lane   *wbChatLane
	id     uint16
	peer   net.Addr
	inbox  chan []byte
	done   chan struct{}
	once   sync.Once

	mu       sync.Mutex
	deadline time.Time
}

func newWBChatStream(lane *wbChatLane, id uint16) *wbChatStream {
	return &wbChatStream{
		lane: lane, id: id,
		peer:  &net.UDPAddr{IP: net.IPv4(100, 64, byte(id>>8), byte(id)), Port: 30000 + int(id)},
		inbox: make(chan []byte, 256),
		done:  make(chan struct{}),
	}
}

func (s *wbChatStream) push(payload []byte) {
	copied := append([]byte(nil), payload...)
	select {
	case s.inbox <- copied:
	case <-s.done:
	default:
		// Очередь полна: датаграмму теряем, как и потерялся бы UDP-пакет.
	}
}

func (s *wbChatStream) ReadFrom(p []byte) (int, net.Addr, error) {
	s.mu.Lock()
	deadline := s.deadline
	s.mu.Unlock()
	var timer *time.Timer
	var expired <-chan time.Time
	if !deadline.IsZero() {
		wait := time.Until(deadline)
		if wait <= 0 {
			return 0, nil, os.ErrDeadlineExceeded
		}
		timer = time.NewTimer(wait)
		expired = timer.C
		defer timer.Stop()
	}
	select {
	case payload := <-s.inbox:
		return copy(p, payload), s.peer, nil
	case <-expired:
		return 0, nil, os.ErrDeadlineExceeded
	case <-s.done:
		return 0, nil, net.ErrClosed
	}
}

func (s *wbChatStream) WriteTo(p []byte, _ net.Addr) (int, error) {
	if err := s.lane.sendDatagram(s.id, p); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (s *wbChatStream) Close() error {
	s.shut()
	return nil
}

func (s *wbChatStream) shut() {
	s.once.Do(func() { close(s.done) })
}

func (s *wbChatStream) LocalAddr() net.Addr { return s.peer }
func (s *wbChatStream) RemoteAddr() net.Addr { return s.peer }

func (s *wbChatStream) SetDeadline(t time.Time) error      { return s.SetReadDeadline(t) }
func (s *wbChatStream) SetWriteDeadline(time.Time) error  { return nil }

func (s *wbChatStream) SetReadDeadline(t time.Time) error {
	s.mu.Lock()
	s.deadline = t
	s.mu.Unlock()
	return nil
}
