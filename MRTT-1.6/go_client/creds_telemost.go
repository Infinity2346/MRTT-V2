package main

// TURN-креды через гостевую ссылку Яндекс Телемоста (telemost.yandex.ru/j/<id>).
//
// Как это устроено у веб-клиента Телемоста:
//
//  1. GET cloud-api.yandex.ru/telemost_front/v2/telemost/conferences/<ссылка>/connection
//     отдаёт peer_id, room_id, credentials, адрес медиасервера и, как правило,
//     уже готовый список ice_servers с TURN;
//  2. WebSocket на media_server_url: клиент шлёт hello, сервер отвечает
//     serverHello с rtcConfiguration.iceServers (те же TURN-креды).
//
// Креды берём из serverHello, а если сокет не поднялся — из ответа /connection.
// Пока креды в ходу, участник остаётся в комнате: отвечаем на сообщения
// сервера, шлём ping и при замене кредов или остановке клиента вежливо
// уходим (leave). Без leave Телемост держит «призрака» около 8-9 минут, а
// переполненная комната начинает отказывать по IP.
//
// Логины, пароли и токены в логи и тексты ошибок не попадают.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	"net/http"
	neturl "net/url"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"golang.org/x/net/websocket"
)

const (
	telemostOrigin        = "https://telemost.yandex.ru"
	telemostUserAgent     = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36"
	telemostSecChUa       = `"Google Chrome";v="147", "Not.A/Brand";v="8", "Chromium";v="147"`
	telemostClientVersion = "191.0.0"

	telemostAttempts        = 3
	telemostMinInterval     = 1500 * time.Millisecond
	telemostRateLimitPause  = time.Minute
	telemostHandshakeWait   = 10 * time.Second
	telemostDefaultPing     = 5 * time.Second
	telemostDefaultAck      = 9 * time.Second
	telemostSessionGrace    = 2 * time.Minute
	telemostLeaveWait       = time.Second
	telemostMaxResponseSize = 1 << 20
)

// Переопределяются в тестах.
var (
	telemostAPIBase       = "https://cloud-api.yandex.ru"
	telemostHTTPClient    = &http.Client{Timeout: 20 * time.Second}
	telemostRetryDelay    = time.Second
	telemostThrottle      = newCallThrottle(telemostMinInterval)
	telemostClientInstID  = uuid.NewString()
	telemostSessionsMu    sync.Mutex
	telemostSessions      = map[int]*telemostSession{}
	telemostLockedUntil   time.Time
	telemostLockMu        sync.Mutex
	telemostWSHandshakeTO = telemostHandshakeWait
)

// ─── Ответ /connection ───

type telemostConnection struct {
	RoomID         string `json:"room_id"`
	PeerID         string `json:"peer_id"`
	Credentials    string `json:"credentials"`
	MediaPlatform  string `json:"media_platform"`
	ExpirationTime int64  `json:"expiration_time"`

	ClientConfiguration struct {
		MediaServerURL string           `json:"media_server_url"`
		ICEServers     []iceServerEntry `json:"ice_servers"`
	} `json:"client_configuration"`
}

func telemostMeetingURL(id string) string {
	return telemostOrigin + "/j/" + id
}

// telemostConnectionURL собирает адрес /connection. Ссылка на встречу
// кодируется целиком, как в веб-клиенте: https%3A%2F%2Ftelemost.yandex.ru%2Fj%2F<id>.
func telemostConnectionURL(id, displayName string) string {
	q := neturl.Values{}
	q.Set("next_gen_media_platform_allowed", "false")
	q.Set("display_name", displayName)
	return telemostAPIBase + "/telemost_front/v2/telemost/conferences/" +
		neturl.QueryEscape(telemostMeetingURL(id)) + "/connection?" + q.Encode()
}

func telemostHeaders(h http.Header) {
	h.Set("User-Agent", telemostUserAgent)
	h.Set("Accept", "application/json, text/plain, */*")
	h.Set("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
	h.Set("Origin", telemostOrigin)
	h.Set("Referer", telemostOrigin+"/")
	h.Set("sec-ch-ua", telemostSecChUa)
	h.Set("sec-ch-ua-mobile", "?0")
	h.Set("sec-ch-ua-platform", `"Windows"`)
	h.Set("Client-Instance-Id", telemostClientInstID)
	h.Set("Idempotency-Key", uuid.NewString())
	h.Set("X-Telemost-Client-Version", telemostClientVersion)
}

// telemostConnect делает один запрос /connection.
func telemostConnect(ctx context.Context, id, displayName string) (*telemostConnection, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, telemostConnectionURL(id, displayName), nil)
	if err != nil {
		return nil, &callLinkError{"Телемост: неверная ссылка на звонок"}
	}
	telemostHeaders(req.Header)

	resp, err := telemostHTTPClient.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("Телемост: сервер недоступен (%s)", sanitizeNetErr(err))
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, telemostMaxResponseSize))
	if err != nil {
		return nil, fmt.Errorf("Телемост: не удалось прочитать ответ (%s)", sanitizeNetErr(err))
	}

	switch {
	case resp.StatusCode == http.StatusOK:
	case resp.StatusCode == http.StatusNotFound || resp.StatusCode == http.StatusGone:
		return nil, &callLinkError{fmt.Sprintf("Телемост: звонок не найден или завершён (HTTP %d). Создайте новую встречу и вставьте её ссылку", resp.StatusCode)}
	case resp.StatusCode == http.StatusForbidden || resp.StatusCode == http.StatusUnauthorized:
		return nil, &callLinkError{fmt.Sprintf("Телемост: вход по ссылке закрыт (HTTP %d). Встреча должна быть доступна гостям без входа в аккаунт", resp.StatusCode)}
	case resp.StatusCode == http.StatusTooManyRequests:
		return nil, fmt.Errorf("Телемост: rate limit (HTTP 429)")
	default:
		return nil, fmt.Errorf("Телемост: ответ HTTP %d %s", resp.StatusCode, bodySnippet(body))
	}

	var conn telemostConnection
	if err := json.Unmarshal(body, &conn); err != nil {
		return nil, fmt.Errorf("Телемост: непонятный ответ сервера")
	}
	return &conn, nil
}

// bodySnippet — короткий безопасный фрагмент тела для сообщения об ошибке.
// Вызывается только для ответов с ошибкой (в них кредов нет).
func bodySnippet(b []byte) string {
	s := strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == '\t' || r == '|' {
			return ' '
		}
		return r
	}, string(b))
	s = strings.TrimSpace(s)
	if len(s) > 120 {
		s = s[:120]
	}
	if s == "" {
		return ""
	}
	return "«" + s + "»"
}

// sanitizeNetErr убирает из сетевой ошибки адрес запроса.
func sanitizeNetErr(err error) string {
	var urlErr *neturl.Error
	if errors.As(err, &urlErr) {
		err = urlErr.Err
	}
	msg := err.Error()
	if len(msg) > 100 {
		msg = msg[:100]
	}
	return msg
}

// ─── Основной источник кредов ───

// fetchTelemostCredentials — credentialSource для ссылок вида tm:<id>.
func fetchTelemostCredentials(ctx context.Context, link string, streamID int) (TurnCredentials, error) {
	id := callLinkID(link)
	if id == telemostAutoID {
		return fetchTelemostAutoCredentials(ctx, streamID)
	}
	return fetchTelemostCredentialsByID(ctx, id, streamID)
}

// fetchTelemostCredentialsByID входит в встречу с данным id гостем.
func fetchTelemostCredentialsByID(ctx context.Context, id string, streamID int) (TurnCredentials, error) {
	if !callIDPattern.MatchString(id) {
		return TurnCredentials{}, &callLinkError{"Телемост: неверная ссылка на звонок"}
	}

	var result TurnCredentials
	err := telemostThrottle.do(ctx, func() error {
		var lastErr error
		for attempt := 1; attempt <= telemostAttempts; attempt++ {
			if left := telemostLockLeft(); left > 0 {
				return fmt.Errorf("Телемост: пауза после rate limit ещё %v", left.Truncate(time.Second))
			}
			if attempt > 1 {
				wait := time.Duration(attempt-1)*telemostRetryDelay + time.Duration(rand.Intn(400))*time.Millisecond
				select {
				case <-ctx.Done():
					return ctx.Err()
				case <-time.After(wait):
				}
			}
			log.Printf("[STREAM %d] [Телемост] Вхожу в звонок как гость (попытка %d/%d)...", streamID, attempt, telemostAttempts)
			creds, err := mintTelemostCredentials(ctx, id, streamID)
			if err == nil {
				result = creds
				return nil
			}
			lastErr = err
			log.Printf("[STREAM %d] [Телемост] Не вышло: %v", streamID, err)
			if ctx.Err() != nil {
				return ctx.Err()
			}
			var permanent *callLinkError
			if errors.As(err, &permanent) {
				return err
			}
			if strings.Contains(err.Error(), "rate limit") {
				telemostLock(telemostRateLimitPause)
				return err
			}
		}
		return lastErr
	})
	if err != nil {
		return TurnCredentials{}, err
	}
	return result, nil
}

func telemostLockLeft() time.Duration {
	telemostLockMu.Lock()
	defer telemostLockMu.Unlock()
	return time.Until(telemostLockedUntil)
}

func telemostLock(d time.Duration) {
	telemostLockMu.Lock()
	telemostLockedUntil = time.Now().Add(d)
	telemostLockMu.Unlock()
}

// mintTelemostCredentials выполняет один полный заход: /connection, сокет,
// выбор TURN. Участник, открытый на этом заходе, остаётся жить вместе с кредами.
func mintTelemostCredentials(ctx context.Context, id string, streamID int) (TurnCredentials, error) {
	now := time.Now()
	name := generateName()
	conn, err := telemostConnect(ctx, id, name)
	if err != nil {
		return TurnCredentials{}, err
	}

	// Креды из ответа /connection — запасные: сокет может не открыться.
	httpUser, httpPass, httpAddrs, httpErr := pickTurnServer(conn.ClientConfiguration.ICEServers)

	var (
		user, pass string
		addrs      []string
		session    *telemostSession
	)
	if wsURL := conn.ClientConfiguration.MediaServerURL; wsURL != "" && conn.PeerID != "" && conn.RoomID != "" {
		sess, servers, wsErr := openTelemostSession(ctx, wsURL, conn, name)
		if wsErr != nil {
			log.Printf("[STREAM %d] [Телемост] Сокет участника не открылся: %v", streamID, wsErr)
		} else {
			session = sess
			if u, p, a, err := pickTurnServer(servers); err == nil {
				user, pass, addrs = u, p, a
			}
		}
	} else {
		log.Printf("[STREAM %d] [Телемост] В ответе нет адреса медиасервера, беру TURN из /connection", streamID)
	}
	if len(addrs) == 0 && httpErr == nil {
		user, pass, addrs = httpUser, httpPass, httpAddrs
	}
	if len(addrs) == 0 {
		if session != nil {
			session.close(true)
		}
		return TurnCredentials{}, fmt.Errorf("Телемост: сервер не выдал TURN (платформа %q)", conn.MediaPlatform)
	}

	addrs = orderReachableTurn(ctx, addrs, getCallProbeTransport())
	expires := callCredsExpiry(now, user, parseServerExpiry(conn.ExpirationTime, now))

	if session != nil {
		session.setDeadline(expires.Add(telemostSessionGrace))
		registerTelemostSession(getCacheID(streamID), session)
	}
	log.Printf("[STREAM %d] [Телемост] Креды получены: TURN %s, живут ещё %v",
		streamID, strings.Join(addrs, ", "), time.Until(expires).Truncate(time.Second))
	return TurnCredentials{Username: user, Password: pass, ServerAddrs: addrs, ExpiresAt: expires}, nil
}

// ─── Сессия участника (WebSocket) ───

// Тело hello повторяет веб-клиент: порядок и регистр значений сервер сверяет
// буквально, поэтому «TRUE»/«FALSE» — строки, а не булевы значения.
var telemostCapabilitiesOffer = map[string][]string{
	"offerAnswerMode":        {"SEPARATE"},
	"initialSubscriberOffer": {"ON_HELLO"},
	"slotsMode":              {"FROM_CONTROLLER"},

	"simulcastMode":      {"DISABLED"},
	"selfVadStatus":      {"FROM_SERVER", "FROM_CLIENT"},
	"dataChannelSharing": {"TO_RTP"},
	"videoEncoderConfig": {"NO_CONFIG", "ONLY_INIT_CONFIG", "RUNTIME_CONFIG"},

	"dataChannelVideoCodec": {"VP9", "UNIQUE_CODEC_FROM_TRACK_DESCRIPTION"},

	"bandwidthLimitationReason":  {"BANDWIDTH_REASON_DISABLED"},
	"sdkDefaultDeviceManagement": {"SDK_DEFAULT_DEVICE_MANAGEMENT_DISABLED", "SDK_DEFAULT_DEVICE_MANAGEMENT_ENABLED"},
	"joinOrderLayout":            {"JOIN_ORDER_LAYOUT_DISABLED", "JOIN_ORDER_LAYOUT_ENABLED"},
	"pinLayout":                  {"PIN_LAYOUT_DISABLED"},
	"sendSelfViewVideoSlot":      {"SEND_SELF_VIEW_VIDEO_SLOT_DISABLED", "SEND_SELF_VIEW_VIDEO_SLOT_ENABLED"},
	"serverLayoutTransition":     {"SERVER_LAYOUT_TRANSITION_DISABLED"},

	"sdkPublisherOptimizeBitrate": {"SDK_PUBLISHER_OPTIMIZE_BITRATE_DISABLED"},
	"sdkNetworkLostDetection":     {"SDK_NETWORK_LOST_DETECTION_DISABLED"},
	"sdkNetworkPathMonitor":       {"SDK_NETWORK_PATH_MONITOR_DISABLED"},

	"publisherVp9":                          {"PUBLISH_VP9_ENABLED"},
	"svcMode":                               {"SVC_MODE_DISABLED"},
	"subscriberOfferAsyncAck":               {"SUBSCRIBER_OFFER_ASYNC_ACK_DISABLED", "SUBSCRIBER_OFFER_ASYNC_ACK_ENABLED"},
	"androidBluetoothRoutingFix":            {"ANDROID_BLUETOOTH_ROUTING_FIX_DISABLED"},
	"fixedIceCandidatesPoolSize":            {"FIXED_ICE_CANDIDATES_POOL_SIZE_DISABLED"},
	"sdkAndroidTelecomIntegration":          {"SDK_ANDROID_TELECOM_INTEGRATION_DISABLED"},
	"setActiveCodecsMode":                   {"SET_ACTIVE_CODECS_MODE_DISABLED", "SET_ACTIVE_CODECS_MODE_VIDEO_ONLY"},
	"subscriberDtlsPassiveMode":             {"SUBSCRIBER_DTLS_PASSIVE_MODE_DISABLED", "SUBSCRIBER_DTLS_PASSIVE_MODE_ENABLED"},
	"publisherOpusDred":                     {"PUBLISHER_OPUS_DRED_DISABLED"},
	"publisherOpusLowBitrate":               {"PUBLISHER_OPUS_LOW_BITRATE_DISABLED"},
	"sdkAndroidDestroySessionOnTaskRemoved": {"SDK_ANDROID_DESTROY_SESSION_ON_TASK_REMOVED_DISABLED"},
	"svcModes":                              {"FALSE"},
	"reportTelemetryModes":                  {"TRUE"},
	"keepDefaultDevicesModes":               {"FALSE"},
}

type telemostParticipant struct {
	Name        string `json:"name"`
	Role        string `json:"role"`
	Description string `json:"description"`
	SendAudio   *bool  `json:"sendAudio,omitempty"`
	SendVideo   *bool  `json:"sendVideo,omitempty"`
}

type telemostHello struct {
	ParticipantMeta        telemostParticipant `json:"participantMeta"`
	ParticipantAttributes  telemostParticipant `json:"participantAttributes"`
	SendAudio              bool                `json:"sendAudio"`
	SendVideo              bool                `json:"sendVideo"`
	SendSharing            bool                `json:"sendSharing"`
	ParticipantID          string              `json:"participantId"`
	RoomID                 string              `json:"roomId"`
	ServiceName            string              `json:"serviceName"`
	Credentials            string              `json:"credentials"`
	CapabilitiesOffer      map[string][]string `json:"capabilitiesOffer"`
	SDKInfo                map[string]any      `json:"sdkInfo"`
	SDKInitializationID    string              `json:"sdkInitializationId"`
	DisablePublisher       bool                `json:"disablePublisher"`
	DisableSubscriber      bool                `json:"disableSubscriber"`
	DisableSubscriberAudio bool                `json:"disableSubscriberAudio"`
}

type telemostFrame struct {
	UID         string          `json:"uid"`
	Ack         json.RawMessage `json:"ack,omitempty"`
	ServerHello *struct {
		RtcConfiguration struct {
			ICEServers []iceServerEntry `json:"iceServers"`
		} `json:"rtcConfiguration"`
		PingPongConfiguration struct {
			PingInterval int `json:"pingInterval"`
			AckTimeout   int `json:"ackTimeout"`
		} `json:"pingPongConfiguration"`
	} `json:"serverHello,omitempty"`
}

type telemostSession struct {
	ws       *websocket.Conn
	sendMu   sync.Mutex
	stop     chan struct{}
	done     chan struct{}
	stopOnce sync.Once

	mu       sync.Mutex
	deadline time.Time
	leave    bool
}

// validateTelemostWSURL пропускает только wss; ws разрешён лишь на loopback
// (тесты).
func validateTelemostWSURL(raw string) (*neturl.URL, error) {
	u, err := neturl.Parse(raw)
	if err != nil || u.Hostname() == "" {
		return nil, fmt.Errorf("неверный адрес медиасервера")
	}
	switch u.Scheme {
	case "wss":
	case "ws":
		ip := net.ParseIP(u.Hostname())
		if ip == nil || !ip.IsLoopback() {
			return nil, fmt.Errorf("медиасервер без TLS")
		}
	default:
		return nil, fmt.Errorf("неподдерживаемая схема медиасервера")
	}
	return u, nil
}

// openTelemostSession открывает сокет, шлёт hello и ждёт serverHello.
// Возвращает сессию (уже работающую в фоне) и ICE-серверы из serverHello.
func openTelemostSession(ctx context.Context, wsURL string, conn *telemostConnection, name string) (*telemostSession, []iceServerEntry, error) {
	u, err := validateTelemostWSURL(wsURL)
	if err != nil {
		return nil, nil, err
	}
	cfg, err := websocket.NewConfig(u.String(), telemostOrigin)
	if err != nil {
		return nil, nil, fmt.Errorf("конфиг сокета: %w", err)
	}
	cfg.Header.Set("User-Agent", telemostUserAgent)
	cfg.Dialer = &net.Dialer{Timeout: 10 * time.Second}

	ws, err := cfg.DialContext(ctx)
	if err != nil {
		if ctx.Err() != nil {
			return nil, nil, ctx.Err()
		}
		return nil, nil, fmt.Errorf("подключение к медиасерверу: %s", sanitizeNetErr(err))
	}

	no := false
	meta := telemostParticipant{Name: name, Role: "SPEAKER", SendAudio: &no, SendVideo: &no}
	attrs := telemostParticipant{Name: name, Role: "SPEAKER"}
	helloUID := uuid.NewString()
	hello := map[string]any{
		"uid": helloUID,
		"hello": telemostHello{
			ParticipantMeta:       meta,
			ParticipantAttributes: attrs,
			ParticipantID:         conn.PeerID,
			RoomID:                conn.RoomID,
			ServiceName:           "telemost",
			Credentials:           conn.Credentials,
			CapabilitiesOffer:     telemostCapabilitiesOffer,
			SDKInfo: map[string]any{
				"implementation": "browser",
				"version":        "5.27.1",
				"userAgent":      telemostUserAgent,
				"hwConcurrency":  8,
			},
			SDKInitializationID: uuid.NewString(),
			// Медиа нам не нужно, только TURN: звук и видео не публикуем и не слушаем.
			DisablePublisher:       true,
			DisableSubscriber:      true,
			DisableSubscriberAudio: true,
		},
	}

	s := &telemostSession{ws: ws, stop: make(chan struct{}), done: make(chan struct{})}
	if err := s.sendJSON(hello); err != nil {
		_ = ws.Close()
		return nil, nil, fmt.Errorf("hello: %s", sanitizeNetErr(err))
	}

	// Ждём serverHello.
	frames := make(chan telemostFrame, 16)
	readErr := make(chan error, 1)
	go s.readLoop(frames, readErr)

	timer := time.NewTimer(telemostWSHandshakeTO)
	defer timer.Stop()
	var servers []iceServerEntry
	pingEvery, ackTimeout := telemostDefaultPing, telemostDefaultAck
waitHello:
	for {
		select {
		case f := <-frames:
			if len(f.Ack) > 0 || f.ServerHello == nil {
				continue
			}
			servers = f.ServerHello.RtcConfiguration.ICEServers
			if v := f.ServerHello.PingPongConfiguration.PingInterval; v > 0 {
				pingEvery = time.Duration(v) * time.Millisecond
			}
			if v := f.ServerHello.PingPongConfiguration.AckTimeout; v > 0 {
				ackTimeout = time.Duration(v) * time.Millisecond
			}
			_ = s.sendAck(f.UID)
			break waitHello
		case err := <-readErr:
			_ = ws.Close()
			return nil, nil, fmt.Errorf("сервер закрыл сокет до serverHello (%s)", sanitizeNetErr(err))
		case <-timer.C:
			_ = ws.Close()
			return nil, nil, fmt.Errorf("serverHello не пришёл за %v", telemostWSHandshakeTO)
		case <-ctx.Done():
			_ = ws.Close()
			return nil, nil, ctx.Err()
		}
	}

	go s.run(frames, readErr, pingEvery, ackTimeout)
	return s, servers, nil
}

func (s *telemostSession) sendJSON(v any) error {
	s.sendMu.Lock()
	defer s.sendMu.Unlock()
	_ = s.ws.SetWriteDeadline(time.Now().Add(5 * time.Second))
	return websocket.JSON.Send(s.ws, v)
}

func (s *telemostSession) sendAck(uid string) error {
	if uid == "" {
		return nil
	}
	return s.sendJSON(map[string]any{
		"uid": uid,
		"ack": map[string]any{"status": map[string]string{"code": "OK"}},
	})
}

func (s *telemostSession) readLoop(frames chan<- telemostFrame, readErr chan<- error) {
	for {
		var data []byte
		if err := websocket.Message.Receive(s.ws, &data); err != nil {
			select {
			case readErr <- err:
			default:
			}
			return
		}
		var f telemostFrame
		if json.Unmarshal(data, &f) != nil {
			continue
		}
		select {
		case frames <- f:
		case <-s.stop:
			return
		}
	}
}

func (s *telemostSession) setDeadline(t time.Time) {
	s.mu.Lock()
	s.deadline = t
	s.mu.Unlock()
}

func (s *telemostSession) deadlineLeft() time.Duration {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.deadline.IsZero() {
		return time.Hour
	}
	return time.Until(s.deadline)
}

// run держит участника в комнате: отвечает на сообщения сервера и шлёт ping.
// Если ping остаётся без ответа дольше ackTimeout, сессия считается мёртвой.
func (s *telemostSession) run(frames <-chan telemostFrame, readErr <-chan error, pingEvery, ackTimeout time.Duration) {
	defer close(s.done)
	defer func() { _ = s.ws.Close() }()

	ticker := time.NewTicker(pingEvery)
	defer ticker.Stop()
	pending := map[string]time.Time{}

	for {
		select {
		case <-s.stop:
			return
		case err := <-readErr:
			log.Printf("[Телемост] Сокет участника закрыт: %s. Креды действуют до истечения срока", sanitizeNetErr(err))
			return
		case f := <-frames:
			if len(f.Ack) > 0 {
				delete(pending, f.UID)
				continue
			}
			_ = s.sendAck(f.UID)
		case <-ticker.C:
			if s.deadlineLeft() <= 0 {
				// Креды давно сменились или клиент больше их не просит: уходим из комнаты.
				_ = s.sendJSON(map[string]any{"uid": uuid.NewString(), "leave": map[string]any{}})
				return
			}
			for _, at := range pending {
				if time.Since(at) > ackTimeout {
					log.Printf("[Телемост] Сервер не отвечает на ping %v, сессия участника закрыта", ackTimeout)
					return
				}
			}
			uid := uuid.NewString()
			pending[uid] = time.Now()
			if err := s.sendJSON(map[string]any{"uid": uid, "ping": map[string]any{}}); err != nil {
				return
			}
		}
	}
}

// close останавливает сессию. С leave участник сначала сообщает серверу, что
// уходит, и ждёт подтверждения не дольше telemostLeaveWait.
func (s *telemostSession) close(withLeave bool) {
	s.stopOnce.Do(func() {
		if withLeave {
			_ = s.sendJSON(map[string]any{"uid": uuid.NewString(), "leave": map[string]any{}})
			select {
			case <-time.After(telemostLeaveWait):
			case <-s.done:
			}
		}
		close(s.stop)
		_ = s.ws.Close()
	})
}

// ─── Реестр сессий ───

func registerTelemostSession(cacheID int, s *telemostSession) {
	telemostSessionsMu.Lock()
	old := telemostSessions[cacheID]
	telemostSessions[cacheID] = s
	telemostSessionsMu.Unlock()
	if old != nil {
		go old.close(true)
	}
}

// closeTelemostSession уводит участника, чьи креды сбросили.
func closeTelemostSession(streamID int) {
	cacheID := getCacheID(streamID)
	telemostSessionsMu.Lock()
	s := telemostSessions[cacheID]
	delete(telemostSessions, cacheID)
	telemostSessionsMu.Unlock()
	if s != nil {
		go s.close(true)
	}
}

// closeAllTelemostSessions вызывается при остановке клиента: все участники
// уходят из комнаты, чтобы не оставлять «призраков».
func closeAllTelemostSessions() {
	telemostSessionsMu.Lock()
	all := make([]*telemostSession, 0, len(telemostSessions))
	for id, s := range telemostSessions {
		all = append(all, s)
		delete(telemostSessions, id)
	}
	telemostSessionsMu.Unlock()
	var wg sync.WaitGroup
	for _, s := range all {
		wg.Add(1)
		go func(s *telemostSession) {
			defer wg.Done()
			s.close(true)
		}(s)
	}
	wg.Wait()
}
