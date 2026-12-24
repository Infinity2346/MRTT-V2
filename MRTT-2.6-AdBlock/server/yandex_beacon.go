package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	yandexDiskAPIBase      = "https://cloud-api.yandex.net/v1/disk"
	yandexBeaconAAD        = "mrtt-yandex-beacon-v1"
	yandexBeaconInterval   = 90 * time.Second
	yandexBeaconRetryDelay = 20 * time.Second
	yandexBeaconPoolSize   = 6 // стартовых кредов на каждый привязанный сервис
	yandexBeaconWatch      = 10 * time.Second
	yandexBeaconUserAgent  = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)

type yandexBeaconEntry struct {
	User string   `json:"u"`
	Pass string   `json:"p"`
	URLs []string `json:"urls"`
	Exp  int64    `json:"exp"`
	// Service — чей это TURN: vk, max, ok или wb. Старые клиенты поле не читают.
	Service string `json:"s,omitempty"`
	// Relay — каналы сервера на TURN WB, когда на его обычный адрес не пускают.
	Relay []string `json:"r,omitempty"`
}

type yandexBeaconPayload struct {
	Version int                 `json:"v"`
	User    string              `json:"u,omitempty"`
	Pass    string              `json:"p,omitempty"`
	URLs    []string            `json:"urls,omitempty"`
	Exp     int64               `json:"exp,omitempty"`
	Pool    []yandexBeaconEntry `json:"pool,omitempty"`
	Pad     string              `json:"pad,omitempty"`
}

type yandexBeaconState struct {
	OAuthToken string `json:"oauth_token"`
	RemoteDir  string `json:"remote_dir"`
	RemotePath string `json:"remote_path"`
	PublicURL  string `json:"public_url"`
	BeaconKey  string `json:"beacon_key"`
	UpdatedAt  int64  `json:"updated_at"`
	LastError  string `json:"last_error,omitempty"`
}

type yandexBeaconManager struct {
	mu              sync.Mutex
	configPath      string
	bindingsPath    string
	accountProvider *accountBindingProvider
	apiBase         string
	httpClient      *http.Client
	state           yandexBeaconState
	cancelLoop      context.CancelFunc
	services        map[string]int // сколько кредов каждого сервиса в последнем файле
}

var activeYandexBeacon *yandexBeaconManager

func initYandexBeacon(bindingsPath string, accountProvider *accountBindingProvider) *yandexBeaconManager {
	dir := filepath.Dir(bindingsPath)
	if dir == "" || dir == "." {
		dir = "/etc/mrtt"
	}
	m := &yandexBeaconManager{
		configPath:      filepath.Join(dir, "yandex-beacon.json"),
		bindingsPath:    bindingsPath,
		accountProvider: accountProvider,
		apiBase:         yandexDiskAPIBase,
		httpClient:      &http.Client{Timeout: 20 * time.Second},
	}
	if err := m.load(); err == nil && m.state.OAuthToken != "" && m.state.RemotePath != "" && m.state.BeaconKey != "" {
		m.startLoop()
		log.Printf("[МАЯК] Яндекс Маяк загружен и запущен автоматически (%s)", m.state.PublicURL)
	}
	activeYandexBeacon = m
	return m
}

func encryptBeaconPayload(keyB64 string, payload yandexBeaconPayload) ([]byte, error) {
	key, err := base64.RawURLEncoding.DecodeString(keyB64)
	if err != nil || len(key) != 32 {
		return nil, errors.New("invalid beacon key")
	}
	// Random 32..192 byte padding so every upload has unpredictable length and
	// zero plaintext header/magic bytes — statistically indistinguishable from random noise.
	var lenBuf [1]byte
	if _, err := io.ReadFull(rand.Reader, lenBuf[:]); err != nil {
		return nil, err
	}
	padBytes := make([]byte, 32+int(lenBuf[0])%161)
	if _, err := io.ReadFull(rand.Reader, padBytes); err != nil {
		return nil, err
	}
	payload.Pad = base64.RawURLEncoding.EncodeToString(padBytes)
	plain, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return nil, err
	}
	sealed := gcm.Seal(nil, nonce, plain, []byte(yandexBeaconAAD))
	out := make([]byte, 0, len(nonce)+len(sealed))
	out = append(out, nonce...)
	out = append(out, sealed...)
	return out, nil
}

func decryptBeaconPayload(keyB64 string, blob []byte) (yandexBeaconPayload, error) {
	var out yandexBeaconPayload
	key, err := base64.RawURLEncoding.DecodeString(keyB64)
	if err != nil || len(key) != 32 {
		return out, errors.New("invalid beacon key")
	}
	if len(blob) < 12+16 {
		return out, errors.New("invalid beacon format")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return out, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return out, err
	}
	nonce, ciphertext := blob[:gcm.NonceSize()], blob[gcm.NonceSize():]
	plain, err := gcm.Open(nil, nonce, ciphertext, []byte(yandexBeaconAAD))
	if err != nil {
		return out, errors.New("beacon decryption failed")
	}
	if err := json.Unmarshal(plain, &out); err != nil {
		return out, err
	}
	return out, nil
}

func randomHex(nBytes int) (string, error) {
	b := make([]byte, nBytes)
	if _, err := io.ReadFull(rand.Reader, b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

func (m *yandexBeaconManager) load() error {
	raw, err := os.ReadFile(m.configPath)
	if err != nil {
		return err
	}
	var st yandexBeaconState
	if err := json.Unmarshal(raw, &st); err != nil {
		return err
	}
	m.mu.Lock()
	m.state = st
	m.mu.Unlock()
	return nil
}

func (m *yandexBeaconManager) saveLocked() error {
	raw, err := json.MarshalIndent(m.state, "", "  ")
	if err != nil {
		return err
	}
	tmp := m.configPath + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, m.configPath)
}

func (m *yandexBeaconManager) view() map[string]any {
	m.mu.Lock()
	defer m.mu.Unlock()
	connected := m.state.OAuthToken != "" && m.state.PublicURL != "" && m.state.BeaconKey != ""
	return map[string]any{
		"connected":  connected,
		"public_url": m.state.PublicURL,
		"beacon_key": m.state.BeaconKey,
		"updated_at": m.state.UpdatedAt,
		"last_error": m.state.LastError,
		"services":   m.services,
	}
}

func (m *yandexBeaconManager) startLoop() {
	m.mu.Lock()
	if m.cancelLoop != nil {
		m.cancelLoop()
	}
	ctx, cancel := context.WithCancel(context.Background())
	m.cancelLoop = cancel
	needsImmediate := m.state.UpdatedAt == 0 || time.Since(time.Unix(m.state.UpdatedAt, 0)) > time.Minute || m.state.LastError != ""
	m.mu.Unlock()

	go func() {
		nextDelay := yandexBeaconInterval
		if needsImmediate {
			nextDelay = 2 * time.Second
		}
		timer := time.NewTimer(nextDelay)
		defer timer.Stop()
		watch := time.NewTicker(yandexBeaconWatch)
		defer watch.Stop()
		seen := m.bindingsStamp()
		for {
			select {
			case <-ctx.Done():
				return
			case <-watch.C:
				// Привязали или отвязали аккаунт: файл обновляется сразу, а не через две минуты.
				if stamp := m.bindingsStamp(); stamp != seen {
					seen = stamp
					debugLogf("[МАЯК] Привязки на сервере изменились, пересобираем файл")
					timer.Reset(time.Second)
				}
			case <-timer.C:
				rCtx, rCancel := context.WithTimeout(ctx, 35*time.Second)
				err := m.refreshOnce(rCtx)
				rCancel()
				if err != nil {
					log.Printf("[МАЯК] Ошибка автообновления Яндекс Маяка (повтор через %v): %v", yandexBeaconRetryDelay, err)
					timer.Reset(yandexBeaconRetryDelay)
				} else {
					timer.Reset(yandexBeaconInterval)
				}
			}
		}
	}()
}

// beaconAccounts — действующие аккаунты каждого привязанного сервиса.
func beaconAccounts(registry bindingRegistry, now int64) map[string][]bindingGrant {
	byAccount := map[string]bindingGrant{}
	for _, g := range registry.Grants {
		if !isValidBindingProvider(g.Provider) || g.ExpiresAt <= now || !g.passwordActive() {
			continue
		}
		for _, account := range g.accountList() {
			key := g.Provider + ":" + account
			if have, ok := byAccount[key]; ok && have.ExpiresAt >= g.ExpiresAt {
				continue
			}
			one := g
			one.Account = account
			byAccount[key] = one
		}
	}
	out := map[string][]bindingGrant{}
	for _, g := range byAccount {
		out[g.Provider] = append(out[g.Provider], g)
	}
	for _, list := range out {
		slices.SortFunc(list, func(a, b bindingGrant) int { return strings.Compare(a.Account, b.Account) })
	}
	return out
}

// fetchBootstrapPool собирает стартовые креды для файла Маяка: по шесть с
// каждого привязанного сервиса и только с привязанных. Сервисы опрашиваются
// одновременно, отказ одного не мешает остальным.
func (m *yandexBeaconManager) fetchBootstrapPool(ctx context.Context) ([]yandexBeaconEntry, error) {
	if m.accountProvider == nil || m.bindingsPath == "" {
		return nil, errors.New("серверная привязка не настроена")
	}
	registry, err := readBindingRegistry(m.bindingsPath)
	if err != nil {
		return nil, fmt.Errorf("чтение привязок: %w", err)
	}
	accounts := beaconAccounts(registry, time.Now().Unix())
	if len(accounts) == 0 {
		return nil, errors.New("на сервере не привязан ни один аккаунт VK, MAX, OK или WB")
	}
	// Срок запроса общий с загрузкой на Диск: на неё оставляем запас.
	limit := 20 * time.Second
	if deadline, ok := ctx.Deadline(); ok {
		limit = max(3*time.Second, min(limit, time.Until(deadline)-12*time.Second))
	}
	poolCtx, poolCancel := context.WithTimeout(ctx, limit)
	defer poolCancel()

	pools := make(map[string][]yandexBeaconEntry)
	var problems []string
	var mu sync.Mutex
	var wg sync.WaitGroup
	for _, service := range bindingProviders {
		list := accounts[service]
		if len(list) == 0 {
			continue
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			entries, lErr := m.fetchServicePool(poolCtx, service, list)
			mu.Lock()
			defer mu.Unlock()
			pools[service] = entries
			if len(entries) == 0 {
				if lErr == nil {
					lErr = errors.New("не удалось получить стартовые TURN-креды")
				}
				problems = append(problems, providerTitle(service)+": "+lErr.Error())
			}
		}()
	}
	wg.Wait()

	// По очереди от каждого сервиса: клиент старой версии берёт записи подряд.
	var pool []yandexBeaconEntry
	for i := 0; i < yandexBeaconPoolSize; i++ {
		for _, service := range bindingProviders {
			if i < len(pools[service]) {
				pool = append(pool, pools[service][i])
			}
		}
	}
	for _, problem := range problems {
		log.Printf("[МАЯК] Сервис не попал в файл — %s", problem)
	}
	if len(pool) == 0 {
		return nil, errors.New(strings.Join(problems, "; "))
	}
	return pool, nil
}

// fetchServicePool берёт до шести разных TURN-кредов одного сервиса, раскладывая
// звонки по его аккаунтам. Не выданное одним аккаунтом добирается у другого.
func (m *yandexBeaconManager) fetchServicePool(ctx context.Context, service string, accounts []bindingGrant) ([]yandexBeaconEntry, error) {
	type result struct {
		lease bindingLease
		err   error
	}
	var entries []yandexBeaconEntry
	seen := map[string]bool{}
	var lastErr error
	for round := 0; round < min(2, len(accounts)) && len(entries) < yandexBeaconPoolSize && ctx.Err() == nil; round++ {
		missing := yandexBeaconPoolSize - len(entries)
		results := make([]result, missing)
		var wg sync.WaitGroup
		for i := range missing {
			grant := accounts[(i+round)%len(accounts)]
			grant.callSlot = i
			// Отдельные звонки Маяка: живут в памяти и не ждут блокировку аккаунта.
			grant.callSession = grant.Account + ":beacon"
			wg.Add(1)
			go func() {
				defer wg.Done()
				lease, err := m.accountProvider.lease(ctx, grant)
				results[i] = result{lease, err}
			}()
		}
		wg.Wait()
		for _, r := range results {
			if r.err != nil {
				lastErr = r.err
				continue
			}
			if len(r.lease.URLs) == 0 || r.lease.Username == "" {
				continue
			}
			// Один логин на другом TURN-сервере всё равно полезен как запасной.
			key := r.lease.Username + "|" + r.lease.URLs[0]
			if seen[key] {
				continue
			}
			seen[key] = true
			noteTurnHosts(service, r.lease.URLs)
			entries = append(entries, yandexBeaconEntry{
				User: r.lease.Username, Pass: r.lease.Password, URLs: r.lease.URLs,
				Exp: r.lease.ExpiresAt, Service: service, Relay: r.lease.RelayPeers,
			})
		}
	}
	return entries, lastErr
}

func buildBeaconPayload(pool []yandexBeaconEntry) yandexBeaconPayload {
	payload := yandexBeaconPayload{Version: 2, Exp: time.Now().Add(10 * time.Minute).Unix()}
	for _, e := range pool {
		if e.Exp <= 0 {
			e.Exp = payload.Exp
		}
		payload.Pool = append(payload.Pool, e)
	}
	if len(payload.Pool) > 0 {
		payload.User = payload.Pool[0].User
		payload.Pass = payload.Pool[0].Pass
		payload.URLs = payload.Pool[0].URLs
		payload.Exp = payload.Pool[0].Exp
	}
	return payload
}

func countBeaconServices(pool []yandexBeaconEntry) map[string]int {
	out := map[string]int{}
	for _, e := range pool {
		out[e.Service]++
	}
	return out
}

func beaconServicesText(pool []yandexBeaconEntry) string {
	counts := countBeaconServices(pool)
	var parts []string
	for _, service := range bindingProviders {
		if counts[service] > 0 {
			parts = append(parts, fmt.Sprintf("%s — %d", providerTitle(service), counts[service]))
		}
	}
	if len(parts) == 0 {
		return "кредов нет"
	}
	return strings.Join(parts, ", ")
}

// bindingsStamp меняется вместе с файлом привязок.
func (m *yandexBeaconManager) bindingsStamp() string {
	info, err := os.Stat(m.bindingsPath)
	if err != nil {
		return ""
	}
	return fmt.Sprintf("%d-%d", info.ModTime().UnixNano(), info.Size())
}

func (m *yandexBeaconManager) diskReq(ctx context.Context, method, token, endpoint string, body io.Reader) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, endpoint, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", yandexBeaconUserAgent)
	if token != "" {
		req.Header.Set("Authorization", "OAuth "+token)
	}
	return m.httpClient.Do(req)
}

func (m *yandexBeaconManager) uploadBlobOnce(ctx context.Context, token, remotePath string, data []byte) (int, error) {
	upURL := fmt.Sprintf("%s/resources/upload?path=%s&overwrite=true", m.apiBase, url.QueryEscape(remotePath))
	resp, err := m.diskReq(ctx, http.MethodGet, token, upURL, nil)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return resp.StatusCode, fmt.Errorf("yandex upload href HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(raw)))
	}
	var parsed struct {
		Href string `json:"href"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&parsed); err != nil || parsed.Href == "" {
		return http.StatusBadGateway, errors.New("yandex upload href missing")
	}
	putResp, err := m.diskReq(ctx, http.MethodPut, "", parsed.Href, bytes.NewReader(data))
	if err != nil {
		return 0, err
	}
	defer putResp.Body.Close()
	if putResp.StatusCode < 200 || putResp.StatusCode >= 300 {
		return putResp.StatusCode, fmt.Errorf("yandex upload PUT HTTP %d", putResp.StatusCode)
	}
	return putResp.StatusCode, nil
}

func (m *yandexBeaconManager) uploadBlob(ctx context.Context, token, remotePath string, data []byte) error {
	backoffs := []time.Duration{0, 300 * time.Millisecond, 800 * time.Millisecond}
	var lastErr error
	for _, wait := range backoffs {
		if wait > 0 {
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				if lastErr != nil {
					return lastErr
				}
				return ctx.Err()
			case <-timer.C:
			}
		}
		status, err := m.uploadBlobOnce(ctx, token, remotePath, data)
		if err == nil {
			return nil
		}
		lastErr = err
		// Do not retry permanent auth/client errors.
		if status == http.StatusUnauthorized || status == http.StatusForbidden || status == http.StatusBadRequest || ctx.Err() != nil {
			break
		}
	}
	return lastErr
}

func (m *yandexBeaconManager) connect(ctx context.Context, rawToken string) error {
	token := strings.TrimSpace(strings.TrimPrefix(rawToken, "OAuth "))
	if len(token) < 10 || len(token) > 512 {
		return errors.New("некорректный OAuth-токен Яндекса")
	}
	dirHex, err := randomHex(8)
	if err != nil {
		return err
	}
	fileHex, err := randomHex(16)
	if err != nil {
		return err
	}
	keyBytes := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, keyBytes); err != nil {
		return err
	}
	beaconKey := base64.RawURLEncoding.EncodeToString(keyBytes)
	remoteDir := "disk:/mrtt_b_" + dirHex
	remotePath := remoteDir + "/b_" + fileHex + ".bin"

	// 1. Create hidden random directory on Yandex Disk.
	// Try disk:/ first; if token only has cloud_api:disk.app_folder (HTTP 403),
	// automatically fall back to app:/mrtt_b_... which works for app-scoped tokens.
	createDir := func(dir string) (int, string, error) {
		mkURL := fmt.Sprintf("%s/resources?path=%s", m.apiBase, url.QueryEscape(dir))
		mkResp, err := m.diskReq(ctx, http.MethodPut, token, mkURL, nil)
		if err != nil {
			return 0, "", fmt.Errorf("не удалось подключиться к Яндекс Диску: %w", err)
		}
		defer mkResp.Body.Close()
		rawBody, _ := io.ReadAll(io.LimitReader(mkResp.Body, 512))
		return mkResp.StatusCode, strings.TrimSpace(string(rawBody)), nil
	}

	status, bodyTxt, err := createDir(remoteDir)
	if err != nil {
		return err
	}
	if status == http.StatusForbidden {
		// Retry inside app:/ (works when OAuth token only has app_folder scope).
		appDir := "app:/mrtt_b_" + dirHex
		appStatus, appBody, appErr := createDir(appDir)
		if appErr == nil && (appStatus == http.StatusCreated || appStatus == http.StatusConflict) {
			remoteDir = appDir
			remotePath = remoteDir + "/b_" + fileHex + ".bin"
			status, bodyTxt = appStatus, appBody
		} else if appErr == nil {
			status, bodyTxt = appStatus, appBody
		}
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		if bodyTxt != "" {
			return fmt.Errorf("Яндекс отклонил токен (HTTP %d: %s) — войдите в Яндекс заново", status, bodyTxt)
		}
		return fmt.Errorf("Яндекс отклонил токен (HTTP %d) — войдите в Яндекс заново", status)
	}
	if status != http.StatusCreated && status != http.StatusConflict {
		return fmt.Errorf("ошибка создания папки на Яндекс Диске (HTTP %d: %s)", status, bodyTxt)
	}

	// 2. Build and upload initial encrypted beacon blob (up to 6 starter TURN creds per bound service).
	pool, poolErr := m.fetchBootstrapPool(ctx)
	initialErr := ""
	if poolErr != nil && m.accountProvider != nil {
		initialErr = poolErr.Error()
		log.Printf("[МАЯК] Первичный сбор пула TURN не удался (повторим в фоне): %v", poolErr)
	}
	payload := buildBeaconPayload(pool)
	blob, err := encryptBeaconPayload(beaconKey, payload)
	if err != nil {
		return err
	}
	if err := m.uploadBlob(ctx, token, remotePath, blob); err != nil {
		return err
	}

	// 3. Publish the random file so clients can fetch the encrypted blob anonymously.
	pubURL := fmt.Sprintf("%s/resources/publish?path=%s", m.apiBase, url.QueryEscape(remotePath))
	pubResp, err := m.diskReq(ctx, http.MethodPut, token, pubURL, nil)
	if err != nil {
		return err
	}
	pubResp.Body.Close()
	if pubResp.StatusCode < 200 || pubResp.StatusCode >= 300 {
		return fmt.Errorf("не удалось опубликовать файл на Яндекс Диске (HTTP %d)", pubResp.StatusCode)
	}

	// 4. Read back the unguessable public_url.
	metaURL := fmt.Sprintf("%s/resources?path=%s&fields=public_url", m.apiBase, url.QueryEscape(remotePath))
	metaResp, err := m.diskReq(ctx, http.MethodGet, token, metaURL, nil)
	if err != nil {
		return err
	}
	defer metaResp.Body.Close()
	var meta struct {
		PublicURL string `json:"public_url"`
	}
	if err := json.NewDecoder(metaResp.Body).Decode(&meta); err != nil || meta.PublicURL == "" {
		return errors.New("Яндекс Диск не вернул публичную ссылку на файл")
	}

	m.mu.Lock()
	m.services = countBeaconServices(payload.Pool)
	m.state = yandexBeaconState{
		OAuthToken: token,
		RemoteDir:  remoteDir,
		RemotePath: remotePath,
		PublicURL:  meta.PublicURL,
		BeaconKey:  beaconKey,
		UpdatedAt:  time.Now().Unix(),
		LastError:  initialErr,
	}
	saveErr := m.saveLocked()
	m.mu.Unlock()
	if saveErr != nil {
		return saveErr
	}
	m.startLoop()
	log.Printf("[МАЯК] Яндекс Маяк подключён и зашифрован (%s)", meta.PublicURL)
	return nil
}

func (m *yandexBeaconManager) refreshOnce(ctx context.Context) error {
	m.mu.Lock()
	st := m.state
	m.mu.Unlock()
	if st.OAuthToken == "" || st.RemotePath == "" || st.BeaconKey == "" {
		return nil
	}
	pool, err := m.fetchBootstrapPool(ctx)
	if err != nil {
		m.mu.Lock()
		m.state.LastError = err.Error()
		_ = m.saveLocked()
		m.mu.Unlock()
		return err
	}
	payload := buildBeaconPayload(pool)
	blob, err := encryptBeaconPayload(st.BeaconKey, payload)
	if err != nil {
		return err
	}
	if err := m.uploadBlob(ctx, st.OAuthToken, st.RemotePath, blob); err != nil {
		m.mu.Lock()
		m.state.LastError = err.Error()
		_ = m.saveLocked()
		m.mu.Unlock()
		return err
	}
	m.mu.Lock()
	m.state.UpdatedAt = time.Now().Unix()
	m.state.LastError = ""
	m.services = countBeaconServices(payload.Pool)
	_ = m.saveLocked()
	m.mu.Unlock()
	debugLogf("[МАЯК] Файл обновлён: %s, %d Б", beaconServicesText(payload.Pool), len(blob))
	return nil
}

func (m *yandexBeaconManager) disconnect(ctx context.Context) error {
	m.mu.Lock()
	if m.cancelLoop != nil {
		m.cancelLoop()
		m.cancelLoop = nil
	}
	st := m.state
	m.state = yandexBeaconState{}
	m.mu.Unlock()
	if st.OAuthToken != "" && st.RemoteDir != "" {
		delURL := fmt.Sprintf("%s/resources?path=%s&permanently=true", m.apiBase, url.QueryEscape(st.RemoteDir))
		if resp, err := m.diskReq(ctx, http.MethodDelete, st.OAuthToken, delURL, nil); err == nil {
			resp.Body.Close()
		}
	}
	_ = os.Remove(m.configPath)
	return nil
}

func handleAdminYandexBeacon(w http.ResponseWriter, r *http.Request) {
	if !adminJSON(w, r, nil) {
		return
	}
	if activeYandexBeacon == nil {
		writeAdminError(w, http.StatusServiceUnavailable, "Яндекс Маяк недоступен (нет серверной привязки)")
		return
	}
	writeAdminJSON(w, http.StatusOK, activeYandexBeacon.view())
}

func handleAdminYandexBeaconConnect(w http.ResponseWriter, r *http.Request) {
	var in struct {
		OAuthToken string `json:"oauth_token"`
	}
	if !adminJSON(w, r, &in) {
		return
	}
	if activeYandexBeacon == nil {
		writeAdminError(w, http.StatusServiceUnavailable, "Яндекс Маяк недоступен (нет серверной привязки)")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 40*time.Second)
	defer cancel()
	if err := activeYandexBeacon.connect(ctx, in.OAuthToken); err != nil {
		writeAdminError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeAdminJSON(w, http.StatusOK, activeYandexBeacon.view())
}

func (m *yandexBeaconManager) rotate(ctx context.Context) error {
	m.mu.Lock()
	token := m.state.OAuthToken
	oldDir := m.state.RemoteDir
	m.mu.Unlock()
	if token == "" {
		return errors.New("Яндекс Маяк не подключён")
	}
	if err := m.connect(ctx, token); err != nil {
		return err
	}
	if oldDir != "" {
		delURL := fmt.Sprintf("%s/resources?path=%s&permanently=true", m.apiBase, url.QueryEscape(oldDir))
		if resp, err := m.diskReq(ctx, http.MethodDelete, token, delURL, nil); err == nil {
			resp.Body.Close()
		}
	}
	return nil
}

func handleAdminYandexBeaconRotate(w http.ResponseWriter, r *http.Request) {
	if !adminJSON(w, r, nil) {
		return
	}
	if activeYandexBeacon == nil {
		writeAdminError(w, http.StatusServiceUnavailable, "Яндекс Маяк недоступен (нет серверной привязки)")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 40*time.Second)
	defer cancel()
	if err := activeYandexBeacon.rotate(ctx); err != nil {
		writeAdminError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeAdminJSON(w, http.StatusOK, activeYandexBeacon.view())
}

func handleAdminYandexBeaconDisconnect(w http.ResponseWriter, r *http.Request) {
	if !adminJSON(w, r, nil) {
		return
	}
	if activeYandexBeacon == nil {
		writeAdminJSON(w, http.StatusOK, map[string]any{"connected": false})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	_ = activeYandexBeacon.disconnect(ctx)
	writeAdminJSON(w, http.StatusOK, activeYandexBeacon.view())
}
