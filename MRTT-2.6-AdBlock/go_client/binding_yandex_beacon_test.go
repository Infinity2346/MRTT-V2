package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func encryptTestBeacon(t *testing.T, keyB64 string, payload yandexBeaconPayload) []byte {
	t.Helper()
	key, err := base64.RawURLEncoding.DecodeString(keyB64)
	if err != nil {
		t.Fatal(err)
	}
	plain, err := json.Marshal(payload)
	if err != nil {
		t.Fatal(err)
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		t.Fatal(err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		t.Fatal(err)
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		t.Fatal(err)
	}
	return append(nonce, gcm.Seal(nil, nonce, plain, []byte(yandexBeaconAAD))...)
}

func randomTestBeaconKey(t *testing.T) string {
	t.Helper()
	b := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, b); err != nil {
		t.Fatal(err)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

func TestYandexBeaconDownloadRetryAndFallback(t *testing.T) {
	key := randomTestBeaconKey(t)
	// Build a large >20 KiB payload (would have failed the old 16 KiB limit).
	longToken := strings.Repeat("A", 3500)
	payload := yandexBeaconPayload{
		Version: 2,
		Pool: []yandexBeaconEntry{
			{User: "u1-" + longToken, Pass: "p1", URLs: []string{"turn:1.2.3.4:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
			{User: "u2-" + longToken, Pass: "p2", URLs: []string{"turn:1.2.3.5:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
			{User: "u3-" + longToken, Pass: "p3", URLs: []string{"turn:1.2.3.6:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
			{User: "u4-" + longToken, Pass: "p4", URLs: []string{"turn:1.2.3.7:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
			{User: "u5-" + longToken, Pass: "p5", URLs: []string{"turn:1.2.3.8:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
			{User: "u6-" + longToken, Pass: "p6", URLs: []string{"turn:1.2.3.9:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
		},
	}
	blob := encryptTestBeacon(t, key, payload)
	if len(blob) <= 16<<10 {
		t.Fatalf("expected blob > 16 KiB for truncation regression test, got %d", len(blob))
	}

	var blobHits atomic.Int32
	var fallbackHits atomic.Int32
	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("User-Agent") != yandexBeaconUserAgent {
			t.Errorf("unexpected User-Agent: %q", r.Header.Get("User-Agent"))
		}
		switch r.URL.Path {
		case "/public/resources/download":
			// Simulate primary endpoint failing with 503 so fallback is exercised.
			w.WriteHeader(http.StatusServiceUnavailable)
		case "/public/resources":
			fallbackHits.Add(1)
			_ = json.NewEncoder(w).Encode(map[string]any{"file": srv.URL + "/blob"})
		case "/blob":
			n := blobHits.Add(1)
			if n == 1 {
				// Simulate transient overwrite race / HTML error page with HTTP 200.
				_, _ = io.WriteString(w, "<html>temporary error</html>")
				return
			}
			_, _ = w.Write(blob)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	entries, err := downloadYandexBeaconEntries(ctx, srv.Client(), srv.URL, "https://disk.yandex.ru/d/test", key)
	if err != nil {
		t.Fatalf("expected retry+fallback to succeed, got: %v", err)
	}
	if len(entries) != 6 {
		t.Fatalf("expected 6 active entries, got %d", len(entries))
	}
	if fallbackHits.Load() < 2 || blobHits.Load() != 2 {
		t.Fatalf("unexpected hit counts: fallback=%d blob=%d", fallbackHits.Load(), blobHits.Load())
	}
}

func TestYandexBeaconCacheAndSingleflight(t *testing.T) {
	key := randomTestBeaconKey(t)
	payload := yandexBeaconPayload{
		Version: 2,
		Pool: []yandexBeaconEntry{
			{User: "u1", Pass: "p1", URLs: []string{"turn:1.2.3.4:19302"}, Exp: time.Now().Add(5 * time.Minute).Unix()},
		},
	}
	blob := encryptTestBeacon(t, key, payload)

	var downloads atomic.Int32
	var srv *httptest.Server
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/public/resources/download":
			time.Sleep(40 * time.Millisecond)
			_ = json.NewEncoder(w).Encode(map[string]any{"href": srv.URL + "/blob"})
		case "/blob":
			downloads.Add(1)
			_, _ = w.Write(blob)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	oldBase := yandexBeaconAPIBase
	oldClient := yandexBeaconHTTPClient
	yandexBeaconAPIBase = srv.URL
	yandexBeaconHTTPClient = srv.Client()
	defer func() {
		yandexBeaconAPIBase = oldBase
		yandexBeaconHTTPClient = oldClient
	}()

	beaconURL := "https://disk.yandex.ru/d/cache-test"
	invalidateYandexBeaconCache(beaconURL, key)

	// 4 concurrent callers should coalesce into 1 HTTP download.
	var wg sync.WaitGroup
	errs := make(chan error, 4)
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			entries, err := fetchYandexBeaconEntriesCached(context.Background(), beaconURL, key, false)
			if err != nil {
				errs <- err
				return
			}
			if len(entries) != 1 || entries[0].User != "u1" {
				errs <- io.ErrUnexpectedEOF
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatalf("concurrent fetch failed: %v", err)
	}
	if downloads.Load() != 1 {
		t.Fatalf("expected 1 coalesced download, got %d", downloads.Load())
	}

	// Subsequent call hits cache without another download.
	entries, err := fetchYandexBeaconEntriesCached(context.Background(), beaconURL, key, false)
	if err != nil || len(entries) != 1 {
		t.Fatalf("cached fetch failed: %v", err)
	}
	if downloads.Load() != 1 {
		t.Fatalf("expected cache hit (still 1 download), got %d", downloads.Load())
	}

	// Force refresh performs a new download.
	entries, err = fetchYandexBeaconEntriesCached(context.Background(), beaconURL, key, true)
	if err != nil || len(entries) != 1 {
		t.Fatalf("force refresh failed: %v", err)
	}
	if downloads.Load() != 2 {
		t.Fatalf("expected 2 downloads after forceRefresh, got %d", downloads.Load())
	}
}
