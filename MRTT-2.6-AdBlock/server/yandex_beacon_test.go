package main

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestYandexBeaconEncryptDecrypt(t *testing.T) {
	keyBytes := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, keyBytes); err != nil {
		t.Fatal(err)
	}
	key := base64.RawURLEncoding.EncodeToString(keyBytes)
	orig := yandexBeaconPayload{
		Version: 1,
		User:    "turn-u",
		Pass:    "turn-p",
		URLs:    []string{"turn:155.212.205.71:19302"},
		Exp:     time.Now().Add(10 * time.Minute).Unix(),
	}
	blob, err := encryptBeaconPayload(key, orig)
	if err != nil {
		t.Fatalf("encrypt failed: %v", err)
	}
	if strings.Contains(string(blob), "turn-u") || strings.Contains(string(blob), "155.212.205.71") {
		t.Fatalf("plaintext leaked into encrypted beacon blob")
	}
	got, err := decryptBeaconPayload(key, blob)
	if err != nil {
		t.Fatalf("decrypt failed: %v", err)
	}
	if got.User != orig.User || got.Pass != orig.Pass || len(got.URLs) != 1 || got.URLs[0] != orig.URLs[0] {
		t.Fatalf("mismatch after decrypt: %#v != %#v", got, orig)
	}
	// Tampering with ciphertext must fail GCM authentication.
	blob[len(blob)-1] ^= 0xFF
	if _, err := decryptBeaconPayload(key, blob); err == nil {
		t.Fatalf("expected authentication error for tampered blob")
	}
}

func TestYandexBeaconConnectLifecycle(t *testing.T) {
	var uploaded []byte
	var publishedPath string
	var diskSrv *httptest.Server
	diskSrv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodPut && r.URL.Path == "/resources":
			w.WriteHeader(http.StatusCreated)
		case r.Method == http.MethodGet && r.URL.Path == "/resources/upload":
			writeAdminJSON(w, http.StatusOK, map[string]any{"href": diskSrv.URL + "/upload-target"})
		case r.Method == http.MethodPut && r.URL.Path == "/upload-target":
			uploaded, _ = io.ReadAll(r.Body)
			w.WriteHeader(http.StatusCreated)
		case r.Method == http.MethodPut && r.URL.Path == "/resources/publish":
			publishedPath = r.URL.Query().Get("path")
			w.WriteHeader(http.StatusOK)
		case r.Method == http.MethodGet && r.URL.Path == "/resources":
			writeAdminJSON(w, http.StatusOK, map[string]any{"public_url": "https://disk.yandex.ru/d/test123"})
		case r.Method == http.MethodDelete && r.URL.Path == "/resources":
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer diskSrv.Close()

	dir := t.TempDir()
	m := &yandexBeaconManager{
		configPath: filepath.Join(dir, "yandex-beacon.json"),
		apiBase:    diskSrv.URL,
		httpClient: diskSrv.Client(),
	}
	if err := m.connect(context.Background(), "y0_test_oauth_token_12345"); err != nil {
		t.Fatalf("connect failed: %v", err)
	}
	defer m.disconnect(context.Background())

	view := m.view()
	if view["connected"] != true || view["public_url"] != "https://disk.yandex.ru/d/test123" {
		t.Fatalf("unexpected view: %#v", view)
	}
	if len(uploaded) == 0 || publishedPath == "" {
		t.Fatalf("expected encrypted blob upload and publish")
	}
	if _, err := decryptBeaconPayload(view["beacon_key"].(string), uploaded); err != nil {
		t.Fatalf("uploaded blob failed decrypt: %v", err)
	}
}

func TestYandexBeaconUploadRetriesTransientErrors(t *testing.T) {
	var attempts int
	var diskSrv *httptest.Server
	diskSrv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/resources/upload":
			attempts++
			if attempts == 1 {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
			writeAdminJSON(w, http.StatusOK, map[string]any{"href": diskSrv.URL + "/put-target"})
		case r.Method == http.MethodPut && r.URL.Path == "/put-target":
			w.WriteHeader(http.StatusCreated)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer diskSrv.Close()

	m := &yandexBeaconManager{
		configPath: filepath.Join(t.TempDir(), "yandex-beacon.json"),
		apiBase:    diskSrv.URL,
		httpClient: diskSrv.Client(),
	}
	if err := m.uploadBlob(context.Background(), "y0_tok", "disk:/mrtt_b/b.bin", []byte("encrypted")); err != nil {
		t.Fatalf("expected uploadBlob retry to succeed, got: %v", err)
	}
	if attempts != 2 {
		t.Fatalf("expected 2 attempts, got %d", attempts)
	}
}
