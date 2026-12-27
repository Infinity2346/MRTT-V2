package main

// WB Chat на телефоне: звонок серверному аккаунту и полосы как транспорт.
//
// Сервер (см. server/wbchat_peer.go) принимает звонок и поднимает WebRTC-полосу
// на каждый SDP. В полосе идёт DataChannel, а в нём — датаграммы воркеров:
//
//	[2 байта номер воркера][полезная нагрузка]
//
// Чтобы воркеры не пришлось переписывать, на телефоне поднимается обычный TURN
// на 127.0.0.1: сервер TURN (pion/turn) выделяет «реле» на каждого воркера, а
// реле — это полоса WB Chat. Дальше RunSession работает как всегда: TURN-клиент,
// Allocate, WRAP поверх реле.

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/pion/turn/v5"
	"github.com/pion/webrtc/v4"
)

var wbUserID = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)

const (
	// Сколько полос терпим в одном звонке (у сервера тот же предел).
	wbChatMaxLanes = 24
)

// wbChatSDP — SDP одной полосы.
type wbChatSDP struct {
	Type string `json:"type"`
	SDP  string `json:"sdp"`
}

const wbUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

// transportCause — короткая причина сетевой ошибки.
func transportCause(err error) string {
	var timeout net.Error
	if errors.Is(err, context.DeadlineExceeded) || errors.As(err, &timeout) && timeout.Timeout() {
		return "таймаут"
	}
	var wrapped *url.Error
	if errors.As(err, &wrapped) {
		err = wrapped.Err
	}
	return err.Error()
}

// newCallID — uuid4 для idempotencyKey и id публикаций.
func newCallID() string {
	var id [16]byte
	rand.Read(id[:])
	id[6] = id[6]&0x0f | 0x40
	id[8] = id[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", id[:4], id[4:6], id[6:8], id[8:10], id[10:])
}

// wbPlainDetail — текст отказа WB одной строкой.
func wbPlainDetail(body []byte) string {
	text := strings.Map(func(r rune) rune {
		if r < ' ' || r > '~' {
			return ' '
		}
		return r
	}, string(body))
	text = strings.Join(strings.Fields(text), " ")
	if text == "" || strings.HasPrefix(text, "<") {
		return ""
	}
	if runes := []rune(text); len(runes) > 120 {
		text = string(runes[:120])
	}
	return text
}

const (
	wbChatOrigin     = "https://chat.wb.ru"
	wbChatRealtime   = "wss://chat.wb.ru/realtime-svc/connection/websocket"
	wbChatConnectTag = "ru.wb.workspace"
	// Сколько ждём ответ на команду realtime и сколько — на весь звонок.
	wbChatCommandWait = 10 * time.Second
	wbChatRedial      = 5 * time.Second
)

var errWBChatNoSession = errors.New("WB Chat: нет данных входа")

// wbChatSession — то, что снимает страница входа: номер, токен и ключ проверки.
type wbChatSession struct {
	UserID string
	Token  string
	Key    string
}

func (s wbChatSession) valid() bool {
	return wbUserID.MatchString(s.UserID) && s.Token != "" && len(s.Token) <= 8192 &&
		(s.Key == "" || len(s.Key) <= 1024)
}

// wbChatChannel — канал аккаунта, на который WB шлёт вызовы и события звонка.
func wbChatChannel(userID string) string {
	return "#wbp2pcall:" + strings.TrimPrefix(userID, "#wbp2pcall:")
}

// wbChatCall — ответ WB на создание или приём звонка.
type wbChatCall struct {
	CallID          string `json:"callId"`
	Channel         string `json:"channel"`
	ConnectionToken string `json:"connectionToken,omitempty"`
	WSURL           string `json:"wsUrl,omitempty"`
	Version         string `json:"version,omitempty"`
	RTC             struct {
		ICEServers []wbChatICE `json:"iceServers"`
	} `json:"rtcConfig"`
}

type wbChatICE struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

// wbChatEvent — то, что WB присылает в realtime-канал.
type wbChatEvent struct {
	Channel    string          `json:"-"`
	ActionType string          `json:"actionType"`
	Payload    json.RawMessage `json:"payload"`
}

// wbChatAction — имя действия без служебных приставок WB.
func (e wbChatEvent) action() string {
	action := e.ActionType
	action = strings.TrimPrefix(action, "vcs_p2p_call_")
	return strings.TrimPrefix(action, "call.")
}

type wbChatCallState struct {
	CallID  string `json:"callId"`
	Version string `json:"version"`
}

// version может прийти числом — приводим к строке.
func (s *wbChatCallState) UnmarshalJSON(data []byte) error {
	var raw struct {
		CallID  string          `json:"callId"`
		Version json.RawMessage `json:"version"`
	}
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	s.CallID = raw.CallID
	version := strings.Trim(strings.TrimSpace(string(raw.Version)), `"`)
	if version == "null" || version == "" {
		version = "1"
	}
	s.Version = version
	return nil
}

func (e wbChatEvent) callState() (wbChatCallState, bool) {
	var state wbChatCallState
	if len(e.Payload) == 0 || json.Unmarshal(e.Payload, &state) != nil || state.CallID == "" {
		return wbChatCallState{}, false
	}
	return state, true
}

func (e wbChatEvent) callerID() string {
	var payload struct {
		Caller struct {
			UserID string `json:"userId"`
		} `json:"caller"`
	}
	if json.Unmarshal(e.Payload, &payload) != nil {
		return ""
	}
	return payload.Caller.UserID
}

// ==================== HTTP API звонков ====================

type wbChatAPI struct {
	http    *http.Client
	session wbChatSession
}

func newWBChatAPI(session wbChatSession) *wbChatAPI {
	return &wbChatAPI{
		http: &http.Client{
			Timeout: 20 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		session: session,
	}
}

func (c *wbChatAPI) post(ctx context.Context, path string, body, out any) error {
	payload, err := json.Marshal(body)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, wbChatOrigin+path, strings.NewReader(string(payload)))
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", wbChatOrigin)
	req.Header.Set("Referer", wbChatOrigin+"/web/")
	req.Header.Set("User-Agent", wbUserAgent)
	req.Header.Set("Authorization", "Bearer "+c.session.Token)
	if c.session.Key != "" {
		req.Header.Set("x-wbid-sdk-validation-key", c.session.Key)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return fmt.Errorf("WB Chat: нет связи с chat.wb.ru (%s)", transportCause(err))
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 256<<10))
	if err != nil {
		return fmt.Errorf("WB Chat: ответ не дочитан (%s)", transportCause(err))
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		detail := strings.TrimSpace(wbPlainDetail(data))
		if detail == "" {
			detail = http.StatusText(resp.StatusCode)
		}
		return fmt.Errorf("WB Chat: %s ответил %d: %s", path, resp.StatusCode, detail)
	}
	if out != nil {
		if err := json.Unmarshal(data, out); err != nil {
			return fmt.Errorf("WB Chat: непонятный ответ на %s", path)
		}
	}
	return nil
}

// acceptCall принимает входящий звонок и возвращает канал сигнализации.
func (c *wbChatAPI) acceptCall(ctx context.Context, state wbChatCallState) (wbChatCall, error) {
	var call wbChatCall
	body := map[string]any{"callId": state.CallID, "expectedVersion": state.Version}
	err := c.post(ctx, "/api/vcs/v1/p2p/calls:acceptCall", body, &call)
	return call, err
}

func (c *wbChatAPI) cancelCall(ctx context.Context, state wbChatCallState) error {
	body := map[string]any{"callId": state.CallID, "expectedVersion": state.Version}
	return c.post(ctx, "/api/vcs/v1/p2p/calls:cancelCall", body, nil)
}

func (c *wbChatAPI) endCall(ctx context.Context, state wbChatCallState) error {
	body := map[string]any{"callId": state.CallID, "expectedVersion": state.Version, "endReason": "END_REASON_HANGUP"}
	return c.post(ctx, "/api/vcs/v1/p2p/calls:endCall", body, nil)
}

// ==================== protobuf (centrifuge) ====================

func pbVarint(dst []byte, value uint64) []byte {
	for value >= 0x80 {
		dst = append(dst, byte(value)|0x80)
		value >>= 7
	}
	return append(dst, byte(value))
}

func pbKey(dst []byte, field, wire int) []byte {
	return pbVarint(dst, uint64(field<<3|wire))
}

func pbString(dst []byte, field int, value string) []byte {
	if value == "" {
		return dst
	}
	dst = pbKey(dst, field, 2)
	dst = pbVarint(dst, uint64(len(value)))
	return append(dst, value...)
}

func pbBytes(dst []byte, field int, value []byte) []byte {
	dst = pbKey(dst, field, 2)
	dst = pbVarint(dst, uint64(len(value)))
	return append(dst, value...)
}

// pbReadVarint читает varint из начала среза.
func pbReadVarint(src []byte) (uint64, int, bool) {
	var value uint64
	for i := 0; i < len(src) && i < 10; i++ {
		value |= uint64(src[i]&0x7f) << (7 * uint(i))
		if src[i] < 0x80 {
			return value, i + 1, true
		}
	}
	return 0, 0, false
}

// pbFields разбирает сообщение на поля: номер → значения (varint или байты).
type pbFields struct {
	varints map[int]uint64
	bytes   map[int][]byte
}

func parsePB(src []byte) (pbFields, bool) {
	out := pbFields{varints: map[int]uint64{}, bytes: map[int][]byte{}}
	for len(src) > 0 {
		key, used, ok := pbReadVarint(src)
		if !ok {
			return out, false
		}
		src = src[used:]
		field, wire := int(key>>3), int(key&7)
		switch wire {
		case 0:
			value, used, ok := pbReadVarint(src)
			if !ok {
				return out, false
			}
			out.varints[field] = value
			src = src[used:]
		case 2:
			size, used, ok := pbReadVarint(src)
			if !ok || uint64(len(src)-used) < size {
				return out, false
			}
			out.bytes[field] = src[used : used+int(size)]
			src = src[used+int(size):]
		default:
			return out, false
		}
	}
	return out, true
}

// ==================== realtime-канал ====================

type wbChatRT struct {
	conn    *websocket.Conn
	writeMu sync.Mutex
	idMu    sync.Mutex
	nextID  uint32

	waitMu  sync.Mutex
	waiters map[uint32]chan wbChatReply

	events chan wbChatEvent
	closed chan struct{}
	errMu  sync.Mutex
	err    error
}

type wbChatReply struct {
	ID    uint32
	Code  uint32
	Error bool
	Push  bool
}

// dialWBChatRT открывает realtime-канал от имени аккаунта.
func dialWBChatRT(ctx context.Context, session wbChatSession) (*wbChatRT, error) {
	if !session.valid() {
		return nil, errWBChatNoSession
	}
	header := http.Header{}
	header.Set("Origin", wbChatOrigin)
	header.Set("x-wbid-sdk-validation-key", session.Key)
	token := session.Token
	if session.Key != "" {
		token = session.Key + ":" + session.Token
	}
	header.Set("token", token)
	conn, _, err := websocket.Dial(ctx, wbChatRealtime, &websocket.DialOptions{
		HTTPHeader:   header,
		Subprotocols: []string{"centrifuge-protobuf"},
	})
	if err != nil {
		return nil, fmt.Errorf("WB Chat: realtime не открылся (%s)", transportCause(err))
	}
	conn.SetReadLimit(1 << 20)
	rt := &wbChatRT{
		conn:    conn,
		waiters: make(map[uint32]chan wbChatReply),
		events:  make(chan wbChatEvent, 256),
		closed:  make(chan struct{}),
	}
	if err := rt.command(ctx, func(dst []byte) []byte {
		connect := pbString(nil, 1, token)
		connect = pbString(connect, 4, wbChatConnectTag)
		return pbBytes(dst, 4, connect)
	}); err != nil {
		conn.Close(websocket.StatusNormalClosure, "")
		return nil, err
	}
	go rt.readLoop()
	return rt, nil
}

func (rt *wbChatRT) readLoop() {
	defer close(rt.closed)
	for {
		typ, data, err := rt.conn.Read(context.Background())
		if err != nil {
			rt.fail(err)
			return
		}
		if typ != websocket.MessageBinary {
			continue
		}
		for len(data) > 0 {
			size, used, ok := pbReadVarint(data)
			if !ok || uint64(len(data)-used) < size {
				rt.fail(errors.New("WB Chat: разорван пакет realtime"))
				return
			}
			frame := data[used : used+int(size)]
			data = data[used+int(size):]
			rt.dispatch(frame)
		}
	}
}

func (rt *wbChatRT) dispatch(frame []byte) {
	fields, ok := parsePB(frame)
	if !ok {
		return
	}
	reply := wbChatReply{ID: uint32(fields.varints[1])}
	if errFields, has := fields.bytes[2]; has {
		parsed, _ := parsePB(errFields)
		reply.Code = uint32(parsed.varints[1])
		reply.Error = true
	}
	if push, has := fields.bytes[4]; has {
		reply.Push = true
		rt.unpackPush(push)
	}
	if reply.ID == 0 && !reply.Push {
		// Пустой кадр Centrifugo — проверка связи. Отвечаем пустой командой.
		_ = rt.write(context.Background(), []byte{0})
		return
	}
	if reply.ID == 0 {
		return
	}
	rt.waitMu.Lock()
	waiter := rt.waiters[reply.ID]
	delete(rt.waiters, reply.ID)
	rt.waitMu.Unlock()
	if waiter != nil {
		waiter <- reply
		close(waiter)
	}
}

func (rt *wbChatRT) unpackPush(push []byte) {
	fields, ok := parsePB(push)
	if !ok {
		return
	}
	if _, gone := fields.bytes[11]; gone {
		rt.fail(errors.New("WB Chat: realtime закрыл канал"))
		return
	}
	publication, has := fields.bytes[4]
	if !has {
		return
	}
	data, has := parsePB(publication)
	body, has := data.bytes[4]
	if !has {
		return
	}
	var event wbChatEvent
	if json.Unmarshal(body, &event) != nil || event.ActionType == "" {
		return
	}
	event.Channel = string(fields.bytes[2])
	select {
	case rt.events <- event:
	default:
	}
}

func (rt *wbChatRT) fail(err error) {
	rt.errMu.Lock()
	if rt.err == nil {
		rt.err = err
	}
	rt.errMu.Unlock()
	select {
	case <-rt.closed:
	default:
		close(rt.closed)
	}
}

func (rt *wbChatRT) write(ctx context.Context, payload []byte) error {
	rt.writeMu.Lock()
	defer rt.writeMu.Unlock()
	writeCtx, cancel := context.WithTimeout(ctx, wbChatCommandWait)
	defer cancel()
	frame := pbVarint(nil, uint64(len(payload)))
	frame = append(frame, payload...)
	return rt.conn.Write(writeCtx, websocket.MessageBinary, frame)
}

// command отправляет команду через build и ждёт ответа с тем же номером.
func (rt *wbChatRT) command(ctx context.Context, build func([]byte) []byte) error {
	rt.idMu.Lock()
	rt.nextID++
	if rt.nextID == 0 {
		rt.nextID = 1
	}
	id := rt.nextID
	rt.idMu.Unlock()
	waiter := make(chan wbChatReply, 1)
	rt.waitMu.Lock()
	rt.waiters[id] = waiter
	rt.waitMu.Unlock()
	payload := pbVarint(nil, uint64(id))
	payload = build(payload)
	if err := rt.write(ctx, payload); err != nil {
		rt.waitMu.Lock()
		delete(rt.waiters, id)
		rt.waitMu.Unlock()
		return fmt.Errorf("WB Chat: realtime недоступен (%s)", transportCause(err))
	}
	timer := time.NewTimer(wbChatCommandWait)
	defer timer.Stop()
	select {
	case reply, ok := <-waiter:
		if !ok {
			return errors.New("WB Chat: realtime закрылся")
		}
		if reply.Error {
			return fmt.Errorf("WB Chat: realtime отказал кодом %d", reply.Code)
		}
		return nil
	case <-timer.C:
		rt.waitMu.Lock()
		delete(rt.waiters, id)
		rt.waitMu.Unlock()
		return errors.New("WB Chat: realtime не ответил вовремя")
	case <-rt.closed:
		return errors.New("WB Chat: realtime закрылся")
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (rt *wbChatRT) subscribe(ctx context.Context, channel string) error {
	return rt.command(ctx, func(dst []byte) []byte {
		return pbBytes(dst, 5, pbString(nil, 1, channel))
	})
}

// publish отправляет событие звонка (SDP, метки полос) в канал.
func (rt *wbChatRT) publish(ctx context.Context, channel, action string, payload any) error {
	body, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	message, err := json.Marshal(map[string]any{
		"id":          newCallID(),
		"type":        "notify",
		"timestamp":   time.Now().UnixMilli(),
		"serviceType": channel,
		"actionType":  action,
		"payload":     json.RawMessage(body),
	})
	if err != nil {
		return err
	}
	return rt.command(ctx, func(dst []byte) []byte {
		publish := pbString(nil, 1, channel)
		publish = pbBytes(publish, 2, message)
		return pbBytes(dst, 7, publish)
	})
}

func (rt *wbChatRT) close() {
	_ = rt.conn.Close(websocket.StatusNormalClosure, "")
}

// ==================== вход и звонок ====================

// parseWBChatSession разбирает то, что приложение снимает на странице входа WB:
// base64 (или просто JSON) вида {version,user_id,access_token,validation_key}.
func parseWBChatSession(raw string) (wbChatSession, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return wbChatSession{}, errWBChatNoSession
	}
	text := raw
	if decoded, err := base64.StdEncoding.DecodeString(raw); err == nil && len(decoded) > 0 {
		text = string(decoded)
	} else if decoded, err := base64.RawStdEncoding.DecodeString(raw); err == nil && len(decoded) > 0 {
		text = string(decoded)
	}
	var parsed struct {
		UserID  string `json:"user_id"`
		UserID2 string `json:"userId"`
		Token   string `json:"access_token"`
		Token2  string `json:"token"`
		Key     string `json:"validation_key"`
		Key2    string `json:"validationKey"`
	}
	if err := json.Unmarshal([]byte(text), &parsed); err != nil {
		return wbChatSession{}, errors.New("WB Chat: вход не разобран")
	}
	session := wbChatSession{
		UserID: firstNonEmpty(parsed.UserID, parsed.UserID2),
		Token:  firstNonEmpty(parsed.Token, parsed.Token2),
		Key:    firstNonEmpty(parsed.Key, parsed.Key2),
	}
	if !session.valid() {
		return wbChatSession{}, errors.New("WB Chat: во входе нет номера или токена")
	}
	return session, nil
}

func firstNonEmpty(values ...string) string {
	for _, value := range values {
		if value != "" {
			return value
		}
	}
	return ""
}

// initiateCall звонит серверному аккаунту и возвращает канал сигнализации.
func (c *wbChatAPI) initiateCall(ctx context.Context, callee string) (wbChatCall, error) {
	var call wbChatCall
	body := map[string]any{
		"calleeId":       callee,
		"callType":       "CALL_TYPE_AUDIO",
		"idempotencyKey": newCallID(),
	}
	err := c.post(ctx, "/api/vcs/v1/p2p/calls:initiateCall", body, &call)
	if err != nil {
		return call, err
	}
	if call.CallID == "" {
		return call, errors.New("WB Chat: звонок не создан")
	}
	if call.Channel == "" {
		call.Channel = wbChatChannel(call.CallID)
	}
	return call, nil
}

// ==================== полосы ====================

type wbChatClientLane struct {
	index   int
	carrier *wbChatCarrier
	pc      *webrtc.PeerConnection
	dc      *webrtc.DataChannel
	open    atomic.Bool
}

type wbChatAnswer struct {
	lane int
	sdp  string
}

// wbChatCarrier держит звонок и разносит воркеров по полосам.
type wbChatCarrier struct {
	session wbChatSession
	api     *wbChatAPI
	rt      *wbChatRT
	call    wbChatCall
	lanes   []*wbChatClientLane

	mu      sync.Mutex
	streams map[uint16]*wbChatStream
	next    uint16
	closed  bool

	answers chan wbChatAnswer
	ready   chan struct{}
	readyOn sync.Once
}

// startWBChatCarrier звонит серверу, поднимает полосы и локальный TURN.
func startWBChatCarrier(ctx context.Context, rawSession, callee string, laneCount int) (*wbChatTURN, error) {
	session, err := parseWBChatSession(rawSession)
	if err != nil {
		return nil, err
	}
	if callee == "" || !wbUserID.MatchString(callee) {
		return nil, errors.New("WB Chat: не указан номер серверного аккаунта")
	}
	if laneCount < 1 {
		laneCount = 1
	}
	if laneCount > wbChatMaxLanes {
		laneCount = wbChatMaxLanes
	}
	api := newWBChatAPI(session)
	log.Printf("[WB ЧАТ] Звоню серверу %s (%d полос)", callee, laneCount)
	call, err := api.initiateCall(ctx, callee)
	if err != nil {
		return nil, err
	}
	log.Printf("[WB ЧАТ] Звонок %s создан, ждём канал", call.CallID)
	rt, err := dialWBChatRT(ctx, session)
	if err != nil {
		return nil, err
	}
	carrier := &wbChatCarrier{
		session: session, api: api, rt: rt, call: call,
		streams: map[uint16]*wbChatStream{},
		answers: make(chan wbChatAnswer, wbChatMaxLanes),
		ready:   make(chan struct{}),
	}
	subscribeCtx, cancel := context.WithTimeout(ctx, wbChatCommandWait)
	err = rt.subscribe(subscribeCtx, wbChatChannel(call.CallID))
	cancel()
	if err != nil {
		rt.close()
		return nil, err
	}
	go carrier.watch(ctx)
	for index := 0; index < laneCount; index++ {
		lane := &wbChatClientLane{index: index, carrier: carrier}
		carrier.lanes = append(carrier.lanes, lane)
		go lane.run(ctx)
	}
	select {
	case <-carrier.ready:
		log.Printf("[WB ЧАТ] Хотя бы одна полоса открыта")
	case <-time.After(30 * time.Second):
		rt.close()
		return nil, errors.New("WB Chat: полосы не открылись за 30 с")
	case <-ctx.Done():
		rt.close()
		return nil, ctx.Err()
	}
	local, err := carrier.startLocalTURN()
	if err != nil {
		rt.close()
		return nil, err
	}
	context.AfterFunc(ctx, func() {
		local.Server.Close()
		carrier.close()
	})
	return local, nil
}

func (c *wbChatCarrier) close() {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return
	}
	c.closed = true
	streams := make([]*wbChatStream, 0, len(c.streams))
	for _, stream := range c.streams {
		streams = append(streams, stream)
	}
	c.streams = map[uint16]*wbChatStream{}
	c.mu.Unlock()
	for _, stream := range streams {
		stream.shut()
	}
	stamp, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	state := wbChatCallState{CallID: c.call.CallID, Version: c.call.Version}
	if state.Version == "" {
		state.Version = "1"
	}
	_ = c.api.endCall(stamp, state)
	c.rt.close()
}

// watch разбирает события звонка: ответы SDP и закрытие.
func (c *wbChatCarrier) watch(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-c.rt.closed:
			log.Printf("[WB ЧАТ] Звонок %s: канал сигнализации закрылся", c.call.CallID)
			c.readyOnce()
			return
		case event := <-c.rt.events:
			if event.Channel != "" && c.call.Channel != "" && event.Channel != c.call.Channel {
				continue
			}
			switch event.action() {
			case "sdp":
				var payload struct {
					From string    `json:"from"`
					SDP  wbChatSDP `json:"sdp"`
					Lane *int      `json:"totsLane"`
				}
				if json.Unmarshal(event.Payload, &payload) != nil || payload.SDP.Type != "answer" {
					continue
				}
				lane := 0
				if payload.Lane != nil {
					lane = *payload.Lane
				}
				select {
				case c.answers <- wbChatAnswer{lane: lane, sdp: payload.SDP.SDP}:
				default:
				}
			case "ended", "declined", "cancelled", "timeout", "accepted":
				if event.action() != "accepted" {
					log.Printf("[WB ЧАТ] Звонок %s закрыт сервером (%s)", c.call.CallID, event.action())
					c.close()
					return
				}
			}
		}
	}
}

func (c *wbChatCarrier) readyOnce() { c.readyOn.Do(func() { close(c.ready) }) }

// run поднимает полосу и держит её до конца звонка.
func (l *wbChatClientLane) run(ctx context.Context) {
	media := &webrtc.MediaEngine{}
	if err := media.RegisterDefaultCodecs(); err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: кодеки: %v", l.index, err)
		return
	}
	api := webrtc.NewAPI(webrtc.WithMediaEngine(media))
	config := webrtc.Configuration{}
	for _, server := range l.carrier.call.RTC.ICEServers {
		if len(server.URLs) == 0 {
			continue
		}
		config.ICEServers = append(config.ICEServers, webrtc.ICEServer{
			URLs: server.URLs, Username: server.Username, Credential: server.Credential,
		})
	}
	pc, err := api.NewPeerConnection(config)
	if err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: WebRTC не поднялся: %v", l.index, err)
		return
	}
	l.pc = pc
	defer pc.Close()
	dc, err := pc.CreateDataChannel("mrtt", nil)
	if err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: канал не создан: %v", l.index, err)
		return
	}
	l.dc = dc
	dc.OnOpen(func() {
		l.open.Store(true)
		log.Printf("[WB ЧАТ] Полоса %d: канал открыт", l.index)
		l.carrier.readyOnce()
	})
	dc.OnMessage(func(message webrtc.DataChannelMessage) {
		l.carrier.onMessage(message.Data)
	})
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateClosed {
			log.Printf("[WB ЧАТ] Полоса %d: соединение %s", l.index, state)
		}
	})
	offer, err := pc.CreateOffer(nil)
	if err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: предложение не собралось: %v", l.index, err)
		return
	}
	gathered := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(offer); err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: локальный SDP не принят: %v", l.index, err)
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
		return
	}
	publishCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	err = l.carrier.rt.publish(publishCtx, l.carrier.call.Channel, "call.sdp", map[string]any{
		"type":     "sdp",
		"from":     l.carrier.session.UserID,
		"to":       l.carrier.call.Channel,
		"sdp":      wbChatSDP{Type: "offer", SDP: local.SDP},
		"totsLane": l.index,
	})
	cancel()
	if err != nil {
		log.Printf("[WB ЧАТ] Полоса %d: предложение не отправлено: %v", l.index, err)
		return
	}
	log.Printf("[WB ЧАТ] Полоса %d: предложение отправлено, жду ответ", l.index)
	for {
		select {
		case <-ctx.Done():
			return
		case answer := <-l.carrier.answers:
			if answer.lane != l.index {
				continue
			}
			if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer.sdp}); err != nil {
				log.Printf("[WB ЧАТ] Полоса %d: ответ сервера не принят: %v", l.index, err)
				return
			}
			log.Printf("[WB ЧАТ] Полоса %d: ответ сервера принят", l.index)
			<-ctx.Done()
			return
		}
	}
}

// onMessage раскладывает датаграмму полосы по воркерам.
func (c *wbChatCarrier) onMessage(data []byte) {
	if len(data) < 3 {
		return
	}
	id := uint16(data[0])<<8 | uint16(data[1])
	c.mu.Lock()
	stream := c.streams[id]
	c.mu.Unlock()
	if stream != nil {
		stream.push(data[2:])
	}
}

// newStream выдаёт воркеру своё «реле» и полосу.
func (c *wbChatCarrier) newStream() *wbChatStream {
	c.mu.Lock()
	defer c.mu.Unlock()
	id := c.next
	c.next++
	lane := c.lanes[int(id)%len(c.lanes)]
	stream := &wbChatStream{
		id: id, carrier: c, lane: lane,
		peer:  &net.UDPAddr{IP: net.IPv4(100, 64, byte(id>>8), byte(id)), Port: 40000 + int(id)},
		inbox: make(chan []byte, 256),
		done:  make(chan struct{}),
	}
	c.streams[id] = stream
	return stream
}

func (c *wbChatCarrier) dropStream(id uint16) {
	c.mu.Lock()
	delete(c.streams, id)
	c.mu.Unlock()
}

// ==================== реле воркера ====================

// wbChatStream — net.PacketConn одного воркера: реле TURN, которое живёт в полосе.
type wbChatStream struct {
	id      uint16
	carrier *wbChatCarrier
	lane    *wbChatClientLane
	peer    net.Addr
	inbox   chan []byte
	done    chan struct{}
	once    sync.Once

	mu       sync.Mutex
	deadline time.Time
}

func (s *wbChatStream) push(payload []byte) {
	copied := append([]byte(nil), payload...)
	select {
	case s.inbox <- copied:
	case <-s.done:
	default:
	}
}

func (s *wbChatStream) send(payload []byte) {
	frame := make([]byte, 2+len(payload))
	frame[0] = byte(s.id >> 8)
	frame[1] = byte(s.id)
	copy(frame[2:], payload)
	select {
	case <-s.done:
		return
	default:
	}
	dc := s.lane.dc
	if dc == nil || !s.lane.open.Load() {
		return
	}
	if err := dc.Send(frame); err != nil {
		log.Printf("[WB ЧАТ] Воркер %d: полоса не приняла пакет: %v", s.id, err)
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

// WriteTo отправляет пакет воркера в полосу (адрес не нужен: полоса и есть путь).
func (s *wbChatStream) WriteTo(p []byte, _ net.Addr) (int, error) {
	if s.lane.dc == nil || !s.lane.open.Load() {
		return 0, errors.New("WB Chat: полоса ещё не открыта")
	}
	s.send(p)
	return len(p), nil
}

func (s *wbChatStream) Close() error {
	s.shut()
	s.carrier.dropStream(s.id)
	return nil
}

func (s *wbChatStream) shut() {
	s.once.Do(func() { close(s.done) })
}

func (s *wbChatStream) LocalAddr() net.Addr  { return s.peer }
func (s *wbChatStream) RemoteAddr() net.Addr { return s.peer }

func (s *wbChatStream) SetDeadline(t time.Time) error { return s.SetReadDeadline(t) }

func (s *wbChatStream) SetWriteDeadline(time.Time) error { return nil }

func (s *wbChatStream) SetReadDeadline(t time.Time) error {
	s.mu.Lock()
	s.deadline = t
	s.mu.Unlock()
	return nil
}

// wbChatSink раздаёт реле-соединения TURN-серверу: каждое реле — один воркер.
type wbChatSink struct {
	carrier *wbChatCarrier
}

func (g *wbChatSink) Validate() error { return nil }

func (g *wbChatSink) AllocatePacketConn(turn.AllocateListenerConfig) (net.PacketConn, net.Addr, error) {
	stream := g.carrier.newStream()
	return stream, stream.peer, nil
}

func (g *wbChatSink) AllocateListener(turn.AllocateListenerConfig) (net.Listener, net.Addr, error) {
	return nil, nil, errors.New("WB Chat: TCP-реле не поддерживается")
}

func (g *wbChatSink) AllocateConn(turn.AllocateConnConfig) (net.Conn, error) {
	return nil, errors.New("WB Chat: TCP-реле не поддерживается")
}

// ==================== локальный TURN ====================

// wbChatTURN — TURN на 127.0.0.1, который RunSession видит как обычный TURN VK.
type wbChatTURN struct {
	Server *turn.Server
	Packet net.PacketConn
	URL    string
	User   string
	Pass   string
}

// startLocalTURN поднимает TURN, у которого все реле уходят в звонок WB Chat.
func (c *wbChatCarrier) startLocalTURN() (*wbChatTURN, error) {
	packet, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("WB Chat: локальный TURN не открылся: %w", err)
	}
	user := "mrtt-wb"
	var raw [12]byte
	rand.Read(raw[:])
	pass := hex.EncodeToString(raw[:])
	server, err := turn.NewServer(turn.ServerConfig{
		Realm: "mrtt",
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			if ra == nil || ra.Username != user {
				return "", nil, false
			}
			return user, turn.GenerateAuthKey(user, ra.Realm, pass), true
		},
		PacketConnConfigs: []turn.PacketConnConfig{{
			PacketConn:            packet,
			RelayAddressGenerator: &wbChatSink{carrier: c},
		}},
		LoggerFactory: &NullLoggerFactory{},
	})
	if err != nil {
		packet.Close()
		return nil, fmt.Errorf("WB Chat: локальный TURN не поднялся: %w", err)
	}
	port := packet.LocalAddr().(*net.UDPAddr).Port
	local := &wbChatTURN{
		Server: server, Packet: packet,
		URL:  fmt.Sprintf("turn:127.0.0.1:%d?transport=udp", port),
		User: user, Pass: pass,
	}
	log.Printf("[WB ЧАТ] Локальный TURN: %s", local.URL)
	return local, nil
}

// ==================== общий вход клиента ====================

// wbChatTURNGlobal — поднятый звонок; воркеры берут его креды вместо серверных.
var wbChatTURNGlobal atomic.Pointer[wbChatTURN]

// wbChatLocalCreds — креды локального TURN, если звонок уже поднят.
func wbChatLocalCreds() (string, string, []string, bool) {
	local := wbChatTURNGlobal.Load()
	if local == nil {
		return "", "", nil, false
	}
	return local.User, local.Pass, []string{local.URL}, true
}

// runWBChatCarrier поднимает звонок в фоне и ждёт его готовности.
func runWBChatCarrier(ctx context.Context, rawSession, callee string, laneCount int) error {
	local, err := startWBChatCarrier(ctx, rawSession, callee, laneCount)
	if err != nil {
		return err
	}
	wbChatTURNGlobal.Store(local)
	return nil
}

// retryWBChatCarrier повторяет звонок, пока он не поднимется: сеть могла
// подвести, а WB — не принять сразу.
func retryWBChatCarrier(ctx context.Context, rawSession, callee string, laneCount int) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-time.After(15 * time.Second):
		}
		if wbChatTURNGlobal.Load() != nil {
			return
		}
		log.Printf("[WB ЧАТ] Пробую звонок ещё раз")
		if err := runWBChatCarrier(ctx, rawSession, callee, laneCount); err != nil {
			log.Printf("[WB ЧАТ] Звонок снова не поднялся: %v", err)
			continue
		}
		return
	}
}
