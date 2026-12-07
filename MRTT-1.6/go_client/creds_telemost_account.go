package main

// Режим «аккаунт Яндекса» для Телемоста: клиент сам создаёт публичную встречу
// через официальный API и дальше входит в неё гостем, как по обычной ссылке.
//
//	POST https://cloud-api.yandex.net/v1/telemost-api/conferences
//	Authorization: OAuth <токен>   (право telemost-api:conferences.create)
//
// Создатель в звонок не заходит, поэтому «выходить» и «завершать» ему нечего:
// встреча живёт, пока в неё ходят гости, и переиспользуется между
// переподключениями (id хранится в файле кэша). Если встреча пропала (404),
// создаётся новая.
//
// Токен приходит в переменной окружения MRTT_TELEMOST_TOKEN (не в аргументах:
// их видно в списке процессов) и после чтения стирается из окружения.

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"
)

const (
	// telemostAutoID стоит вместо id встречи: «создай или возьми свою».
	telemostAutoID = "auto"

	telemostTokenEnv = "MRTT_TELEMOST_TOKEN"
	telemostCacheEnv = "MRTT_TELEMOST_CACHE"

	// Дольше этого сохранённую встречу не переиспользуем, чтобы нерабочая
	// не залипла навсегда.
	telemostMeetingMaxAge = 24 * time.Hour
)

var (
	telemostCreateBase = "https://cloud-api.yandex.net"

	telemostAcctMu    sync.Mutex
	telemostToken     string
	telemostCachePath string
	telemostMeeting   string // id встречи, созданной этим процессом или взятой из кэша
	telemostMeetingAt time.Time
)

// loadTelemostAccount читает токен и путь кэша из окружения и стирает их.
func loadTelemostAccount() {
	telemostAcctMu.Lock()
	defer telemostAcctMu.Unlock()
	telemostToken = strings.TrimSpace(os.Getenv(telemostTokenEnv))
	telemostCachePath = strings.TrimSpace(os.Getenv(telemostCacheEnv))
	os.Unsetenv(telemostTokenEnv)
	if telemostToken != "" {
		log.Printf("[Телемост] Режим аккаунта: встречи создаются через API")
	}
}

type telemostMeetingCache struct {
	ID      string `json:"id"`
	Created int64  `json:"created"`
}

func readTelemostMeetingCache(path string, now time.Time) (string, time.Time, bool) {
	if path == "" {
		return "", time.Time{}, false
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return "", time.Time{}, false
	}
	var c telemostMeetingCache
	if json.Unmarshal(raw, &c) != nil || !callIDPattern.MatchString(c.ID) || c.ID == telemostAutoID {
		return "", time.Time{}, false
	}
	at := time.Unix(c.Created, 0)
	if now.Sub(at) > telemostMeetingMaxAge || at.After(now.Add(time.Hour)) {
		return "", time.Time{}, false
	}
	return c.ID, at, true
}

func writeTelemostMeetingCache(path, id string, at time.Time) {
	if path == "" {
		return
	}
	raw, _ := json.Marshal(telemostMeetingCache{ID: id, Created: at.Unix()})
	tmp := path + ".tmp"
	if os.WriteFile(tmp, raw, 0o600) == nil {
		_ = os.Rename(tmp, path)
	}
}

// createTelemostMeeting создаёт публичную встречу и возвращает её id.
func createTelemostMeeting(ctx context.Context, token string) (string, error) {
	body := bytes.NewReader([]byte(`{"waiting_room_level":"PUBLIC"}`))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, telemostCreateBase+"/v1/telemost-api/conferences", body)
	if err != nil {
		return "", &callLinkError{"Телемост: не удалось создать запрос"}
	}
	req.Header.Set("Authorization", "OAuth "+token)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")

	resp, err := telemostHTTPClient.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return "", ctx.Err()
		}
		return "", fmt.Errorf("Телемост: API недоступен (%s)", sanitizeNetErr(err))
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(resp.Body, telemostMaxResponseSize))

	switch resp.StatusCode {
	case http.StatusOK, http.StatusCreated:
	case http.StatusUnauthorized:
		return "", &callLinkError{"Телемост: OAuth-токен недействителен или просрочен (HTTP 401). Получите токен заново"}
	case http.StatusForbidden:
		return "", &callLinkError{"Телемост: у токена нет права telemost-api:conferences.create (HTTP 403)"}
	case http.StatusTooManyRequests:
		return "", fmt.Errorf("Телемост: rate limit при создании встречи (HTTP 429)")
	default:
		return "", fmt.Errorf("Телемост: создание встречи — HTTP %d %s", resp.StatusCode, bodySnippet(raw))
	}
	var out struct {
		ID      string `json:"id"`
		JoinURL string `json:"join_url"`
	}
	if json.Unmarshal(raw, &out) != nil {
		return "", fmt.Errorf("Телемост: непонятный ответ API")
	}
	if hash, ok := normalizeCallLink(out.JoinURL); ok {
		return callLinkID(hash), nil
	}
	if callIDPattern.MatchString(out.ID) {
		return out.ID, nil
	}
	return "", fmt.Errorf("Телемост: в ответе API нет ссылки на встречу")
}

// resolveTelemostAuto возвращает id встречи аккаунта: из памяти, из кэша или
// новую. Вызывается под телемост-мьютексом запросов, но сам защищён замком.
func resolveTelemostAuto(ctx context.Context) (string, error) {
	telemostAcctMu.Lock()
	defer telemostAcctMu.Unlock()
	if telemostToken == "" {
		return "", &callLinkError{"Телемост: для режима аккаунта нужен OAuth-токен Яндекса"}
	}
	now := time.Now()
	if telemostMeeting != "" && now.Sub(telemostMeetingAt) < telemostMeetingMaxAge {
		return telemostMeeting, nil
	}
	if id, at, ok := readTelemostMeetingCache(telemostCachePath, now); ok {
		telemostMeeting, telemostMeetingAt = id, at
		log.Printf("[Телемост] Использую уже созданную встречу аккаунта")
		return id, nil
	}
	id, err := createTelemostMeeting(ctx, telemostToken)
	if err != nil {
		return "", err
	}
	telemostMeeting, telemostMeetingAt = id, now
	writeTelemostMeetingCache(telemostCachePath, id, now)
	log.Printf("[Телемост] Создана встреча аккаунта, гости заходят по её ссылке")
	return id, nil
}

// forgetTelemostMeeting забывает встречу (она пропала), чтобы создать новую.
func forgetTelemostMeeting(id string) {
	telemostAcctMu.Lock()
	defer telemostAcctMu.Unlock()
	if telemostMeeting == id {
		telemostMeeting = ""
	}
	if telemostCachePath != "" {
		if cached, _, ok := readTelemostMeetingCache(telemostCachePath, time.Now()); ok && cached == id {
			_ = os.Remove(telemostCachePath)
		}
	}
}

// fetchTelemostAutoCredentials — креды по встрече аккаунта; при 404 встреча
// пересоздаётся один раз.
func fetchTelemostAutoCredentials(ctx context.Context, streamID int) (TurnCredentials, error) {
	for attempt := 0; attempt < 2; attempt++ {
		id, err := resolveTelemostAuto(ctx)
		if err != nil {
			return TurnCredentials{}, err
		}
		creds, err := fetchTelemostCredentialsByID(ctx, id, streamID)
		var link *callLinkError
		if err != nil && attempt == 0 && errors.As(err, &link) && strings.Contains(err.Error(), "не найден") {
			log.Printf("[STREAM %d] [Телемост] Встреча аккаунта пропала, создаю новую", streamID)
			forgetTelemostMeeting(id)
			continue
		}
		return creds, err
	}
	return TurnCredentials{}, fmt.Errorf("Телемост: не удалось получить встречу аккаунта")
}
