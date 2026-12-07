package main

// TURN-креды через ссылку на звонок Одноклассников (ok.ru/call/<id>).
//
// Звонки VK, MAX и Одноклассников работают на одной платформе OK Calls
// (calls.okcdn.ru/fb.do), поэтому цепочка такая же, как у VK, только без VK-шных
// шагов с капчей:
//
//  1. auth.anonymLogin — гостевая сессия, в ответе session_key;
//  2. vchat.joinConversationByLink — вход в звонок по ссылке, в ответе
//     turn_server с логином, паролем и адресами.
//
// Токены и пароли в логи и тексты ошибок не попадают.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math/rand"
	neturl "net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
)

const (
	okCallsAppKey = "CGMMEJLGDIHBABABA"

	okAttempts       = 3
	okMinInterval    = 700 * time.Millisecond
	okRateLimitPause = time.Minute
)

// Переопределяются в тестах.
var (
	okCallsURL     = "https://calls.okcdn.ru/fb.do"
	okNewPost      = newOKPost
	okRetryDelay   = time.Second
	okThrottle     = newCallThrottle(okMinInterval)
	okLockMu       sync.Mutex
	okLockedUntil  time.Time
	okOriginHeader = map[string]string{
		"Origin":  "https://ok.ru",
		"Referer": "https://ok.ru/",
	}
)

// newOKPost — тот же HTTP-слой, что у VK Teams (отпечаток Chrome, куки), но с
// заголовками ok.ru.
func newOKPost() (teamsPost, error) {
	post, err := newTeamsPost()
	if err != nil {
		return nil, fmt.Errorf("OK: %w", err)
	}
	return func(ctx context.Context, url, contentType, body string, headers map[string]string) (map[string]interface{}, string, error) {
		merged := make(map[string]string, len(okOriginHeader)+len(headers))
		for k, v := range okOriginHeader {
			merged[k] = v
		}
		for k, v := range headers {
			merged[k] = v
		}
		return post(ctx, url, contentType, body, merged)
	}, nil
}

// fetchOKCredentials — credentialSource для ссылок вида ok:<id>.
func fetchOKCredentials(ctx context.Context, link string, streamID int) (TurnCredentials, error) {
	id := callLinkID(link)
	if !callIDPattern.MatchString(id) {
		return TurnCredentials{}, &callLinkError{"OK: неверная ссылка на звонок"}
	}

	var result TurnCredentials
	err := okThrottle.do(ctx, func() error {
		if left := okLockLeft(); left > 0 {
			return fmt.Errorf("OK: пауза после rate limit ещё %v", left.Truncate(time.Second))
		}
		// Reuse one browser-profile HTTP client across retries. Rebuilding the
		// TLS stack and cookie jar for each attempt adds latency without helping
		// after a transient timeout; the request itself remains fully retried.
		post, err := okNewPost()
		if err != nil {
			return err
		}
		var lastErr error
		for attempt := 1; attempt <= okAttempts; attempt++ {
			if left := okLockLeft(); left > 0 {
				return fmt.Errorf("OK: пауза после rate limit ещё %v", left.Truncate(time.Second))
			}
			if attempt > 1 {
				wait := time.Duration(attempt-1)*okRetryDelay + time.Duration(rand.Intn(400))*time.Millisecond
				select {
				case <-ctx.Done():
					return ctx.Err()
				case <-time.After(wait):
				}
			}
			log.Printf("[STREAM %d] [OK] Вхожу в звонок как гость (попытка %d/%d)...", streamID, attempt, okAttempts)
			creds, err := mintOKCredentials(ctx, post, id, time.Now)
			if err == nil {
				creds.ServerAddrs = orderReachableTurn(ctx, creds.ServerAddrs, getCallProbeTransport())
				log.Printf("[STREAM %d] [OK] Креды получены: TURN %s, живут ещё %v",
					streamID, strings.Join(creds.ServerAddrs, ", "), time.Until(creds.ExpiresAt).Truncate(time.Second))
				result = creds
				return nil
			}
			lastErr = err
			log.Printf("[STREAM %d] [OK] Не вышло: %v", streamID, err)
			if ctx.Err() != nil {
				return ctx.Err()
			}
			var permanent *callLinkError
			if errors.As(err, &permanent) {
				return err
			}
			if strings.Contains(strings.ToLower(err.Error()), "rate limit") {
				okLockMu.Lock()
				okLockedUntil = time.Now().Add(okRateLimitPause)
				okLockMu.Unlock()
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

func okLockLeft() time.Duration {
	okLockMu.Lock()
	defer okLockMu.Unlock()
	return time.Until(okLockedUntil)
}

// okErrorCode достаёт код ошибки платформы: число или строка.
func okErrorCode(resp map[string]interface{}) (int, bool) {
	switch v := resp["error_code"].(type) {
	case float64:
		return int(v), true
	case string:
		n, err := strconv.Atoi(strings.TrimSpace(v))
		return n, err == nil
	}
	return 0, false
}

// okPermanentCode — коды «звонок не найден / ссылка недействительна / вход
// без авторизации закрыт»: те же, что обрабатывает VK-цепочка на этой же
// платформе (951, 954 и диапазон 9000-9999).
func okPermanentCode(code int) bool {
	return code == 951 || code == 954 || (code >= 9000 && code <= 9999)
}

// okCheck превращает ответ с error_code в ошибку нужного вида.
func okCheck(step string, resp map[string]interface{}) error {
	code, has := okErrorCode(resp)
	if !has {
		return nil
	}
	msg := fmt.Sprintf("OK %s: %s", step, teamsErrorSummary(resp))
	if okPermanentCode(code) {
		return &callLinkError{msg + ". Проверьте ссылку: звонок должен быть действующим и открытым для гостей"}
	}
	return errors.New(msg)
}

// mintOKCredentials проходит цепочку: гостевая сессия → вход в звонок.
func mintOKCredentials(ctx context.Context, post teamsPost, id string, now func() time.Time) (TurnCredentials, error) {
	var serverDate string
	form := func(step string, values neturl.Values) (map[string]interface{}, error) {
		resp, date, err := post(ctx, okCallsURL, "application/x-www-form-urlencoded", values.Encode(), nil)
		if err != nil {
			return nil, fmt.Errorf("OK %s: %w", step, err)
		}
		if date != "" {
			serverDate = date
		}
		if err := okCheck(step, resp); err != nil {
			return nil, err
		}
		return resp, nil
	}

	// 1. Гостевая сессия.
	sessionData, err := json.Marshal(map[string]interface{}{
		"version":        2,
		"device_id":      uuid.NewString(),
		"client_version": 1.1,
		"client_type":    "SDK_JS",
	})
	if err != nil {
		return TurnCredentials{}, fmt.Errorf("OK anonymLogin: %w", err)
	}
	resp, err := form("anonymLogin", neturl.Values{
		"method":          {"auth.anonymLogin"},
		"application_key": {okCallsAppKey},
		"format":          {"JSON"},
		"session_data":    {string(sessionData)},
	})
	if err != nil {
		return TurnCredentials{}, err
	}
	sessionKey, _ := resp["session_key"].(string)
	if sessionKey == "" {
		return TurnCredentials{}, fmt.Errorf("OK anonymLogin: в ответе нет session_key (%s)", teamsErrorSummary(resp))
	}

	// 2. Вход в звонок по ссылке.
	resp, err = form("joinConversationByLink", neturl.Values{
		"method":          {"vchat.joinConversationByLink"},
		"application_key": {okCallsAppKey},
		"format":          {"JSON"},
		"session_key":     {sessionKey},
		"joinLink":        {id},
		"isVideo":         {"false"},
		"protocolVersion": {"5"},
		"capabilities":    {"2F7F"},
	})
	if err != nil {
		return TurnCredentials{}, err
	}

	user, pass, addrs, err := okTurnFromResponse(resp)
	if err != nil {
		return TurnCredentials{}, fmt.Errorf("OK joinConversationByLink: %w (%s)", err, teamsErrorSummary(resp))
	}
	return TurnCredentials{
		Username:    user,
		Password:    pass,
		ServerAddrs: addrs,
		ExpiresAt:   teamsExpiry(user, serverDate, now()),
	}, nil
}

// okTurnFromResponse разбирает TURN из ответа. Платформа отдаёт его как
// turn_server (объект), но у разных клиентов встречаются turn_servers и
// iceServers (массивы), поэтому понимаем все три вида.
func okTurnFromResponse(resp map[string]interface{}) (user, pass string, addrs []string, err error) {
	var servers []iceServerEntry
	add := func(node interface{}) {
		m, ok := node.(map[string]interface{})
		if !ok {
			return
		}
		e := iceServerEntry{}
		e.Username, _ = m["username"].(string)
		if e.Credential, _ = m["credential"].(string); e.Credential == "" {
			e.Credential, _ = m["password"].(string)
		}
		switch urls := m["urls"].(type) {
		case []interface{}:
			for _, u := range urls {
				if s, ok := u.(string); ok {
					e.URLs = append(e.URLs, s)
				}
			}
		case string:
			e.URLs = append(e.URLs, urls)
		default:
			if u, ok := m["url"].(string); ok {
				e.URLs = append(e.URLs, u)
			}
		}
		servers = append(servers, e)
	}
	add(resp["turn_server"])
	for _, key := range []string{"turn_servers", "iceServers"} {
		if list, ok := resp[key].([]interface{}); ok {
			for _, item := range list {
				add(item)
			}
		}
	}
	return pickTurnServer(servers)
}
