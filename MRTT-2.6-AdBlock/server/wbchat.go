package main

// WB Chat (chat.wb.ru): звонок как транспорт.
//
// Раньше WB у нас работал как обычный TURN: сервер брал у звонка адреса relay и
// отдавал их телефону. WB такие адреса больше не выдаёт, а сам звонок остался —
// и в нём можно гонять данные (так делает, например, ToTS). Здесь первая часть:
// вход серверным аккаунтом WB Chat, realtime-канал и приём звонка от телефона.
// Полосы (WebRTC) подключаются поверх — см. wbChatLane в wbchat_peer.go.
//
// Соглашения WB, которые важно не перепутать:
//   - обычный HTTP: Authorization: Bearer <токен> + x-wbid-sdk-validation-key;
//   - realtime-WebSocket: заголовок token = "<ключ>:<токен>", подпротокол
//     centrifuge-protobuf, сообщения — protobuf с длиной впереди;
//   - канал аккаунта: "#wbp2pcall:<номер>";
//   - события звонка: actionType "call.incoming" / "call.accepted" / "call.sdp".

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
)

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

// wbChatSessionFromAccount берёт вход из записи аккаунта WB (её заполняет
// приложение при входе в WB Chat).
func wbChatSessionFromAccount(account maxAccount) wbChatSession {
	return wbChatSession{UserID: account.UserID, Token: account.Token, Key: account.ValidationKey}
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

// ==================== сервер звонка ====================

// wbChatServer принимает звонок от телефона и держит его, пока тот жив.
type wbChatServer struct {
	account maxAccount
	session wbChatSession
	caller  string
	lanes   *wbChatLanes

	cert   tls.Certificate
	router *rawRouter
}

func newWBChatServer(account maxAccount, cert tls.Certificate, router *rawRouter) *wbChatServer {
	caller := account.CalleeID
	return &wbChatServer{account: account, session: wbChatSessionFromAccount(account), caller: caller,
		cert: cert, router: router}
}

// run держит realtime-канал и принимает по одному звонку за раз.
func (s *wbChatServer) run(ctx context.Context) {
	for ctx.Err() == nil {
		if err := s.session_once(ctx); err != nil && ctx.Err() == nil {
			log.Printf("[WB ЧАТ] Сервер %s: %v — повтор через %s", s.session.UserID, err, wbChatRedial)
			select {
			case <-ctx.Done():
				return
			case <-time.After(wbChatRedial):
			}
		}
	}
}

func (s *wbChatServer) session_once(ctx context.Context) error {
	if !s.session.valid() {
		return errWBChatNoSession
	}
	rt, err := dialWBChatRT(ctx, s.session)
	if err != nil {
		return err
	}
	defer rt.close()
	channel := wbChatChannel(s.session.UserID)
	if err := rt.subscribe(ctx, channel); err != nil {
		return err
	}
	log.Printf("[WB ЧАТ] Сервер %s (%s) на связи, жду звонок от %s", s.accountID(), s.session.UserID, s.caller)
	api := newWBChatAPI(s.session)
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-rt.closed:
			return errors.New("realtime закрылся")
		case event := <-rt.events:
			if event.action() != "incoming" {
				continue
			}
			if s.caller != "" && event.callerID() != "" && event.callerID() != s.caller {
				continue
			}
			if err := s.serveCall(ctx, rt, api, event); err != nil {
				log.Printf("[WB ЧАТ] Сервер %s: звонок не удался: %v", s.accountID(), err)
			}
		}
	}
}

func (s *wbChatServer) accountID() string {
	if s.account.UserID != "" {
		return s.account.UserID
	}
	return "wb"
}

// serveCall принимает звонок и держит полосы, пока звонок жив.
func (s *wbChatServer) serveCall(ctx context.Context, rt *wbChatRT, api *wbChatAPI, event wbChatEvent) error {
	state, ok := event.callState()
	if !ok {
		return errors.New("во входящем звонке нет номера или версии")
	}
	started := time.Now()
	call, err := api.acceptCall(ctx, state)
	if err != nil {
		return err
	}
	log.Printf("[WB ЧАТ] Сервер %s: звонок принят за %d мс, канал %s", s.accountID(),
		time.Since(started).Milliseconds(), call.Channel)
	if call.Channel == "" {
		return errors.New("WB не прислал канал сигнализации")
	}
	if err := rt.subscribe(ctx, call.Channel); err != nil {
		return err
	}
	log.Printf("[WB ЧАТ] Сервер %s: ICE-серверов от WB %d (%s)", s.accountID(),
		len(call.RTC.ICEServers), wbChatICEHosts(call))
	accepted := wbChatCallState{CallID: call.CallID, Version: call.Version}
	if accepted.Version == "" {
		accepted.Version = state.Version
	}
	lanes := newWBChatLanes(rt, call, s.session.UserID, s.caller, s.cert, s.router)
	s.lanes = lanes
	defer func() {
		lanes.close()
		endCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := api.endCall(endCtx, accepted); err != nil {
			log.Printf("[WB ЧАТ] Сервер %s: закрыть звонок не вышло: %v", s.accountID(), err)
		}
	}()
	log.Printf("[WB ЧАТ] Сервер %s: звонок %s ждёт полосы", s.accountID(), call.CallID)
	return lanes.serve(ctx)
}

// wbChatICEHosts перечисляет адреса ICE-серверов без логинов: по ним видно,
// дал ли WB relay (turn:) или только обнаружение (stun:).
func wbChatICEHosts(call wbChatCall) string {
	var hosts []string
	for _, server := range call.RTC.ICEServers {
		for _, raw := range server.URLs {
			scheme, rest, ok := strings.Cut(raw, ":")
			if !ok {
				continue
			}
			host := rest
			if slash := strings.IndexAny(host, "/?"); slash >= 0 {
				host = host[:slash]
			}
			hosts = append(hosts, scheme+"://"+host)
		}
	}
	if len(hosts) == 0 {
		return "нет"
	}
	if len(hosts) > 6 {
		hosts = append(hosts[:6], "…")
	}
	return strings.Join(hosts, " ")
}

// ==================== запуск ====================

// startWBChatCalls поднимает приём звонков для каждого аккаунта WB.
func startWBChatCalls(ctx context.Context, provider *accountBindingProvider, cert tls.Certificate, router *rawRouter) {
	if provider == nil || provider.store == nil {
		return
	}
	ids, err := provider.store.listAccounts()
	if err != nil {
		return
	}
	for id, kind := range ids {
		if kind != "wb" {
			continue
		}
		account, err := provider.store.load(id)
		if err != nil || !account.validWB() {
			continue
		}
		server := newWBChatServer(account, cert, router)
		go server.run(ctx)
	}
}
