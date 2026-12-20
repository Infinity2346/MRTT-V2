package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	"net/http"
	"net/url"
	"sync"
	"time"

	"github.com/cbeuw/connutil"
	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
	"github.com/pion/transport/v4/stdnet"
	"github.com/pion/turn/v5"
)

const (
	yandexBeaconAAD          = "mrtt-yandex-beacon-v1"
	yandexBeaconUserAgent    = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
	yandexBeaconMaxMetaBytes = 64 << 10
	yandexBeaconMaxBlobBytes = 256 << 10
	yandexBeaconCacheTTL     = 45 * time.Second
)

var (
	yandexBeaconAPIBase    = "https://cloud-api.yandex.net/v1/disk"
	yandexBeaconHTTPClient = &http.Client{
		Timeout: 10 * time.Second,
		Transport: &http.Transport{
			DialContext: (&net.Dialer{
				Timeout:   5 * time.Second,
				KeepAlive: 30 * time.Second,
			}).DialContext,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          8,
			IdleConnTimeout:       60 * time.Second,
			TLSHandshakeTimeout:   5 * time.Second,
			ResponseHeaderTimeout: 6 * time.Second,
		},
	}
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

type yandexBeaconCacheEntry struct {
	entries   []yandexBeaconEntry
	fetchedAt time.Time
}

type yandexBeaconInflight struct {
	done    chan struct{}
	entries []yandexBeaconEntry
	err     error
}

var yandexBeaconCache = struct {
	mu       sync.Mutex
	items    map[string]yandexBeaconCacheEntry
	inflight map[string]*yandexBeaconInflight
}{
	items:    make(map[string]yandexBeaconCacheEntry),
	inflight: make(map[string]*yandexBeaconInflight),
}

func decryptYandexBeacon(keyB64 string, blob []byte) (yandexBeaconPayload, error) {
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

func extractActiveBeaconEntries(payload yandexBeaconPayload, now int64) []yandexBeaconEntry {
	entries := payload.Pool
	if len(entries) == 0 && payload.User != "" && payload.Pass != "" && len(payload.URLs) > 0 {
		entries = []yandexBeaconEntry{{
			User: payload.User,
			Pass: payload.Pass,
			URLs: payload.URLs,
			Exp:  payload.Exp,
		}}
	}
	var valid []yandexBeaconEntry
	for _, e := range entries {
		if e.User == "" || e.Pass == "" || len(e.URLs) == 0 {
			continue
		}
		if e.Exp > 0 && now > e.Exp+60 {
			continue
		}
		valid = append(valid, e)
	}
	return valid
}

func resolveYandexBeaconDownloadURL(ctx context.Context, client *http.Client, apiBase, beaconURL string) (string, error) {
	// Primary endpoint: /public/resources/download -> {"href": "..."}
	primaryURL := apiBase + "/public/resources/download?public_key=" + url.QueryEscape(beaconURL)
	if href, err := fetchYandexMetaLink(ctx, client, primaryURL, "href"); err == nil && href != "" {
		return href, nil
	} else {
		// Fallback endpoint: /public/resources?fields=file -> {"file": "..."}
		fallbackURL := apiBase + "/public/resources?public_key=" + url.QueryEscape(beaconURL) + "&fields=file"
		if fileURL, fErr := fetchYandexMetaLink(ctx, client, fallbackURL, "file"); fErr == nil && fileURL != "" {
			return fileURL, nil
		}
		return "", err
	}
}

func fetchYandexMetaLink(ctx context.Context, client *http.Client, endpoint, field string) (string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("User-Agent", yandexBeaconUserAgent)
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Cache-Control", "no-cache")
	resp, err := client.Do(req)
	if err != nil {
		return "", fmt.Errorf("Yandex Beacon meta: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("Yandex Beacon meta HTTP %d", resp.StatusCode)
	}
	var parsed map[string]any
	if err := json.NewDecoder(io.LimitReader(resp.Body, yandexBeaconMaxMetaBytes)).Decode(&parsed); err != nil {
		return "", fmt.Errorf("Yandex Beacon meta JSON: %w", err)
	}
	link, _ := parsed[field].(string)
	if link == "" {
		return "", errors.New("Yandex Beacon download link missing")
	}
	return link, nil
}

func downloadYandexBeaconEntriesOnce(ctx context.Context, client *http.Client, apiBase, beaconURL, beaconKey string) ([]yandexBeaconEntry, error) {
	dlHref, err := resolveYandexBeaconDownloadURL(ctx, client, apiBase, beaconURL)
	if err != nil {
		return nil, err
	}
	blobReq, err := http.NewRequestWithContext(ctx, http.MethodGet, dlHref, nil)
	if err != nil {
		return nil, err
	}
	blobReq.Header.Set("User-Agent", yandexBeaconUserAgent)
	blobReq.Header.Set("Cache-Control", "no-cache")
	blobResp, err := client.Do(blobReq)
	if err != nil {
		return nil, fmt.Errorf("Yandex Beacon download: %w", err)
	}
	defer blobResp.Body.Close()
	if blobResp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("Yandex Beacon download HTTP %d", blobResp.StatusCode)
	}
	blob, err := io.ReadAll(io.LimitReader(blobResp.Body, yandexBeaconMaxBlobBytes+1))
	if err != nil {
		return nil, fmt.Errorf("Yandex Beacon read: %w", err)
	}
	if len(blob) > yandexBeaconMaxBlobBytes {
		return nil, errors.New("Yandex Beacon blob too large")
	}
	payload, err := decryptYandexBeacon(beaconKey, blob)
	if err != nil {
		return nil, fmt.Errorf("Yandex Beacon decrypt: %w", err)
	}
	valid := extractActiveBeaconEntries(payload, time.Now().Unix())
	if len(valid) == 0 {
		return nil, errors.New("Yandex Beacon has no active starter TURN credentials")
	}
	return valid, nil
}

func downloadYandexBeaconEntries(ctx context.Context, client *http.Client, apiBase, beaconURL, beaconKey string) ([]yandexBeaconEntry, error) {
	backoffs := []time.Duration{0, 250 * time.Millisecond, 600 * time.Millisecond}
	var lastErr error
	for attempt, wait := range backoffs {
		if wait > 0 {
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				if lastErr != nil {
					return nil, lastErr
				}
				return nil, ctx.Err()
			case <-timer.C:
			}
		}
		attemptCtx, cancel := context.WithTimeout(ctx, 7*time.Second)
		entries, err := downloadYandexBeaconEntriesOnce(attemptCtx, client, apiBase, beaconURL, beaconKey)
		cancel()
		if err == nil {
			return entries, nil
		}
		lastErr = err
		if ctx.Err() != nil {
			break
		}
		log.Printf("[BEACON] Попытка #%d скачать маяк не удалась: %v", attempt+1, err)
	}
	return nil, lastErr
}

func fetchYandexBeaconEntriesCached(ctx context.Context, beaconURL, beaconKey string, forceRefresh bool) ([]yandexBeaconEntry, error) {
	cacheKey := beaconURL + "|" + beaconKey
	now := time.Now()

	yandexBeaconCache.mu.Lock()
	if !forceRefresh {
		if item, ok := yandexBeaconCache.items[cacheKey]; ok && now.Sub(item.fetchedAt) < yandexBeaconCacheTTL {
			valid := filterNonExpiredEntries(item.entries, now.Unix())
			if len(valid) > 0 {
				yandexBeaconCache.mu.Unlock()
				return valid, nil
			}
		}
	}
	if call, ok := yandexBeaconCache.inflight[cacheKey]; ok {
		yandexBeaconCache.mu.Unlock()
		select {
		case <-call.done:
			if call.err != nil {
				return nil, call.err
			}
			return cloneBeaconEntries(call.entries), nil
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	call := &yandexBeaconInflight{done: make(chan struct{})}
	yandexBeaconCache.inflight[cacheKey] = call
	yandexBeaconCache.mu.Unlock()

	entries, err := downloadYandexBeaconEntries(ctx, yandexBeaconHTTPClient, yandexBeaconAPIBase, beaconURL, beaconKey)

	yandexBeaconCache.mu.Lock()
	delete(yandexBeaconCache.inflight, cacheKey)
	if err == nil && len(entries) > 0 {
		yandexBeaconCache.items[cacheKey] = yandexBeaconCacheEntry{
			entries:   cloneBeaconEntries(entries),
			fetchedAt: time.Now(),
		}
	}
	call.entries = entries
	call.err = err
	close(call.done)
	yandexBeaconCache.mu.Unlock()

	return entries, err
}

func invalidateYandexBeaconCache(beaconURL, beaconKey string) {
	cacheKey := beaconURL + "|" + beaconKey
	yandexBeaconCache.mu.Lock()
	delete(yandexBeaconCache.items, cacheKey)
	yandexBeaconCache.mu.Unlock()
}

func filterNonExpiredEntries(entries []yandexBeaconEntry, now int64) []yandexBeaconEntry {
	var valid []yandexBeaconEntry
	for _, e := range entries {
		if e.Exp > 0 && now > e.Exp+30 {
			continue
		}
		valid = append(valid, e)
	}
	return valid
}

func cloneBeaconEntries(entries []yandexBeaconEntry) []yandexBeaconEntry {
	out := make([]yandexBeaconEntry, len(entries))
	copy(out, entries)
	return out
}

// requestViaYandexBeacon anonymously downloads the AES-256-GCM encrypted
// bootstrap beacon from Yandex Disk (whitelisted in RU), decrypts it with
// MRTT_BEACON_KEY, connects to mrtt-server:56000 over that starter TURN,
// and fetches fresh personal server-bound credentials via BINDING:.
func (b *turnBinding) requestViaYandexBeacon(ctx context.Context, grant string, body []byte) (*http.Response, error) {
	b.mu.Lock()
	tp := b.tp
	peer := b.peerAddr
	beaconURL := b.beaconURL
	beaconKey := b.beaconKey
	b.mu.Unlock()
	if tp == nil || peer == nil || beaconURL == "" || beaconKey == "" {
		return nil, errors.New("yandex beacon not configured")
	}

	bCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()

	var lastErr error
	for pass := 0; pass < 2; pass++ {
		forceRefresh := pass > 0
		valid, err := fetchYandexBeaconEntriesCached(bCtx, beaconURL, beaconKey, forceRefresh)
		if err != nil {
			lastErr = err
			break
		}
		// Shuffle pool entries so simultaneous clients spread evenly across all
		// starter TURN credentials and fail over immediately if one hits quota.
		rand.Shuffle(len(valid), func(i, j int) { valid[i], valid[j] = valid[j], valid[i] })
		maxTries := min(3, len(valid))
		for i := 0; i < maxTries; i++ {
			e := valid[i]
			attemptCtx, attemptCancel := context.WithTimeout(bCtx, 6*time.Second)
			r, dErr := dialTURNAndExchangeBinding(attemptCtx, tp, peer, e.User, e.Pass, e.URLs, grant, body, "Yandex Beacon (AES-256)")
			attemptCancel()
			if dErr == nil {
				return r, nil
			}
			lastErr = dErr
			if bCtx.Err() != nil {
				return nil, lastErr
			}
		}
		// Cached entries all failed TURN dial: invalidate and try one fresh download.
		invalidateYandexBeaconCache(beaconURL, beaconKey)
		if bCtx.Err() != nil {
			break
		}
	}
	if lastErr != nil {
		log.Printf("[BEACON] Яндекс Маяк не сработал: %v", lastErr)
	}
	return nil, lastErr
}

func dialTURNAndExchangeBinding(
	bCtx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	username, password string,
	turnURLs []string,
	grant string,
	body []byte,
	via string,
) (*http.Response, error) {
	target, err := selectTurnTarget(tp, turnURLs, 0)
	if err != nil {
		return nil, fmt.Errorf("%s target: %w", via, err)
	}
	turnAddr := target.Addr

	turnConn, turnConnCloser, err := dialTURNConn(bCtx, target)
	if err != nil {
		return nil, fmt.Errorf("%s socket: %w", via, err)
	}
	defer turnConnCloser.Close()

	addrFamily := turn.RequestedAddressFamilyIPv4
	if peer.IP.To4() == nil {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         turnAddr,
		TURNServerAddr:         turnAddr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               username,
		Password:               password,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return nil, fmt.Errorf("%s TURN client: %w", via, err)
	}
	defer tc.Close()
	stopAlloc := context.AfterFunc(bCtx, func() {
		turnConnCloser.Close()
		tc.Close()
	})
	defer stopAlloc()

	if err := tc.Listen(); err != nil {
		return nil, fmt.Errorf("%s TURN listen: %w", via, err)
	}
	relay, err := tc.Allocate()
	stopAlloc()
	if err != nil {
		return nil, fmt.Errorf("%s TURN allocate: %w", via, err)
	}
	defer relay.Close()

	useWrap := len(tp.WrapKey) == wrapKeyLen
	var activeConn net.Conn
	if useWrap && (tp.NoDTLS || tp.NativeSRTP == "wrap" || tp.NativeSRTP == "auto" || (tp.RawMode && tp.NativeSRTP == "")) {
		obfsCfg, err := NewObfsConfig(tp.ObfsMode)
		if err != nil {
			return nil, err
		}
		obfsWriteState, err := NewObfsState()
		if err != nil {
			return nil, err
		}
		wrapped := &obfsDirectConn{
			relay:      relay,
			peer:       peer,
			wrapKey:    tp.WrapKey,
			cfg:        obfsCfg,
			writeState: obfsWriteState,
		}
		if err := wrapped.handshakeFreshWrap(bCtx); err != nil {
			return nil, fmt.Errorf("%s WRAP handshake: %w", via, err)
		}
		activeConn = wrapped
	} else {
		pipeA, pipeB := connutil.AsyncPacketPipe()
		defer pipeA.Close()
		defer pipeB.Close()
		var dtlsObfsCfg *ObfsConfig
		var obfsWriteState *ObfsState
		if useWrap {
			dtlsObfsCfg, err = NewObfsConfig(tp.ObfsMode)
			if err != nil {
				return nil, err
			}
			obfsWriteState, err = NewObfsState()
			if err != nil {
				return nil, err
			}
		}
		go func() {
			buf := make([]byte, readBufSize+obfsMaxOverhead)
			plain := make([]byte, readBufSize)
			var replay mediaReplay
			for {
				n, _, rErr := relay.ReadFrom(buf)
				if rErr != nil {
					return
				}
				payload := buf[:n]
				if useWrap {
					if !obfsIsRTPPacket(payload) {
						continue
					}
					m, uErr := obfsUnwrapPacket(tp.WrapKey, payload, plain)
					if uErr != nil || !replay.accept(payload, obfsWriteState, dtlsObfsCfg.Unified) {
						continue
					}
					payload = plain[:m]
				}
				if _, wErr := pipeA.WriteTo(payload, peer); wErr != nil {
					return
				}
			}
		}()
		go func() {
			bBuf := make([]byte, readBufSize)
			wire := make([]byte, readBufSize+obfsMaxOverhead)
			for {
				n, _, rErr := pipeA.ReadFrom(bBuf)
				if rErr != nil {
					return
				}
				out := bBuf[:n]
				if useWrap {
					wrapped, wErr := obfsWrapPacketTo(tp.WrapKey, out, dtlsObfsCfg, obfsWriteState, wire)
					if wErr != nil {
						return
					}
					out = wrapped
				}
				if _, wErr := relay.WriteTo(out, peer); wErr != nil {
					return
				}
			}
		}()
		cert, err := selfsign.GenerateSelfSigned()
		if err != nil {
			return nil, err
		}
		dtlsConn, err := dtls.Client(pipeB, peer, &dtls.Config{
			Certificates:           []tls.Certificate{cert},
			InsecureSkipVerify:     true,
			ExtendedMasterSecret:   dtls.RequireExtendedMasterSecret,
			CipherSuites:           []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
			ConnectionIDGenerator:  dtls.OnlySendCIDGenerator(),
			MTU:                    1100,
			FlightInterval:         dtlsFlightInterval,
			ReplayProtectionWindow: 4096,
		})
		if err != nil {
			return nil, err
		}
		if err := dtlsConn.HandshakeContext(bCtx); err != nil {
			dtlsConn.Close()
			return nil, fmt.Errorf("%s DTLS handshake: %w", via, err)
		}
		activeConn = dtlsConn
	}
	defer activeConn.Close()

	return exchangeBindingOverConn(bCtx, activeConn, grant, body, via)
}
