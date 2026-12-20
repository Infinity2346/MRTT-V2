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
	"strings"
	"sync"
	"time"
)

const (
	yandexDiskAPIBase      = "https://cloud-api.yandex.net/v1/disk"
	yandexBeaconAAD        = "mrtt-yandex-beacon-v1"
	yandexBeaconInterval   = 2 * time.Minute
	yandexBeaconRetryDelay = 20 * time.Second
	yandexBeaconPoolSize   = 6
	yandexBeaconUserAgent  = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
)

type yandexBeaconEntry struct {
	User string   `json:"u"`
	Pass string   `json:"p"`
	URLs []string `json:"urls"`
	Exp  int64    `json:"exp"`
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
		log.Printf("[BEACON] Яндекс Маяк загружен и запущен автоматически (%s)", m.state.PublicURL)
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
		for {
			select {
			case <-ctx.Done():
				return
			case <-timer.C:
				rCtx, rCancel := context.WithTimeout(ctx, 25*time.Second)
				err := m.refreshOnce(rCtx)
				rCancel()
				if err != nil {
					log.Printf("[BEACON] Ошибка автообновления Яндекс Маяка (повтор через %v): %v", yandexBeaconRetryDelay, err)
					timer.Reset(yandexBeaconRetryDelay)
				} else {
					timer.Reset(yandexBeaconInterval)
				}
			}
		}
	}()
}

func (m *yandexBeaconManager) fetchBootstrapPool(ctx context.Context) ([]bindingLease, error) {
	if m.accountProvider == nil || m.bindingsPath == "" {
		return nil, errors.New("серверная привязка VK/MAX не настроена")
	}
	registry, err := readBindingRegistry(m.bindingsPath)
	if err != nil {
		return nil, fmt.Errorf("чтение привязок: %w", err)
	}
	var candidates []bindingGrant
	for _, g := range registry.Grants {
		if (g.Provider == "max" || g.Provider == "vk") && g.Account != "" {
			candidates = append(candidates, g)
		}
	}
	if len(candidates) == 0 {
		return nil, errors.New("на сервере не привязан ни один аккаунт MAX или VK")
	}
	// Prefer MAX first, then VK; collect up to yandexBeaconPoolSize unique starter
	// TURN credentials in parallel so 100 simultaneous users never collide on one
	// TURN quota and refresh finishes well within the Yandex upload timeout.
	var ordered []bindingGrant
	for _, pref := range []string{"max", "vk"} {
		for _, g := range candidates {
			if g.Provider == pref {
				ordered = append(ordered, g)
			}
		}
	}
	poolCtx, poolCancel := context.WithTimeout(ctx, 12*time.Second)
	defer poolCancel()

	type slotResult struct {
		lease bindingLease
		err   error
	}
	results := make([]slotResult, yandexBeaconPoolSize)
	var wg sync.WaitGroup
	for slot := 0; slot < yandexBeaconPoolSize; slot++ {
		wg.Add(1)
		g := ordered[slot%len(ordered)]
		g.callSlot = slot
		go func(idx int, grant bindingGrant) {
			defer wg.Done()
			lease, lErr := m.accountProvider.lease(poolCtx, grant)
			results[idx] = slotResult{lease: lease, err: lErr}
		}(slot, g)
	}
	wg.Wait()

	var leases []bindingLease
	seenUsers := make(map[string]struct{}, yandexBeaconPoolSize)
	var lastErr error
	for _, r := range results {
		if r.err != nil {
			lastErr = r.err
			continue
		}
		if len(r.lease.URLs) == 0 || r.lease.Username == "" {
			continue
		}
		if _, dup := seenUsers[r.lease.Username]; dup {
			continue
		}
		seenUsers[r.lease.Username] = struct{}{}
		leases = append(leases, r.lease)
	}
	if len(leases) == 0 {
		if lastErr == nil {
			lastErr = errors.New("не удалось получить стартовые TURN-креды")
		}
		return nil, lastErr
	}
	return leases, nil
}

func buildBeaconPayload(leases []bindingLease) yandexBeaconPayload {
	payload := yandexBeaconPayload{Version: 2, Exp: time.Now().Add(10 * time.Minute).Unix()}
	for _, l := range leases {
		exp := l.ExpiresAt
		if exp <= 0 {
			exp = payload.Exp
		}
		payload.Pool = append(payload.Pool, yandexBeaconEntry{
			User: l.Username,
			Pass: l.Password,
			URLs: l.URLs,
			Exp:  exp,
		})
	}
	if len(payload.Pool) > 0 {
		payload.User = payload.Pool[0].User
		payload.Pass = payload.Pool[0].Pass
		payload.URLs = payload.Pool[0].URLs
		payload.Exp = payload.Pool[0].Exp
	}
	return payload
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

	// 2. Build and upload initial encrypted beacon blob (pool of up to 6 starter TURN creds).
	leases, poolErr := m.fetchBootstrapPool(ctx)
	initialErr := ""
	if poolErr != nil && m.accountProvider != nil {
		initialErr = poolErr.Error()
		log.Printf("[BEACON] Первичный сбор пула TURN не удался (повторим в фоне): %v", poolErr)
	}
	payload := buildBeaconPayload(leases)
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
	log.Printf("[BEACON] Яндекс Маяк подключён и зашифрован (%s)", meta.PublicURL)
	return nil
}

func (m *yandexBeaconManager) refreshOnce(ctx context.Context) error {
	m.mu.Lock()
	st := m.state
	m.mu.Unlock()
	if st.OAuthToken == "" || st.RemotePath == "" || st.BeaconKey == "" {
		return nil
	}
	leases, err := m.fetchBootstrapPool(ctx)
	if err != nil {
		m.mu.Lock()
		m.state.LastError = err.Error()
		_ = m.saveLocked()
		m.mu.Unlock()
		return err
	}
	payload := buildBeaconPayload(leases)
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
	_ = m.saveLocked()
	m.mu.Unlock()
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
	ctx, cancel := context.WithTimeout(r.Context(), 25*time.Second)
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
	ctx, cancel := context.WithTimeout(r.Context(), 25*time.Second)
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
