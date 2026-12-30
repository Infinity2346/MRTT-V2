package main

import (
	"compress/gzip"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestHTTPGzipCompressionSavingsAndCompatibility(t *testing.T) {
	// Build a realistic 100-config /admin/passwords payload.
	configs := make([]map[string]any, 100)
	for i := range configs {
		configs[i] = map[string]any{
			"password":       fmt.Sprintf("pass-%04d-abcdef1234567890", i),
			"label":          fmt.Sprintf("Клиент #%d", i+1),
			"max_devices":    3,
			"device_ids":     []string{fmt.Sprintf("dev-%04d-a", i), fmt.Sprintf("dev-%04d-b", i)},
			"down_bytes":     123456789,
			"up_bytes":       23456789,
			"active_devices": 1,
			"bindings_known": true,
			"bindings_multi": map[string][]string{"vk": {"vk-1", "vk-2"}, "max": {"max-1"}},
		}
	}
	logs := make([]string, 2000)
	for i := range logs {
		logs[i] = fmt.Sprintf("2026/12/22 14:28:%02d.123456 [DEBUG] [TURN] Выдан lease provider=vk account=vk-1 slot=%d urls=2", i%60, i%10)
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/admin/passwords", func(w http.ResponseWriter, r *http.Request) {
		writeAdminJSON(w, http.StatusOK, map[string]any{"passwords": configs})
	})
	mux.HandleFunc("/admin/logs", func(w http.ResponseWriter, r *http.Request) {
		writeAdminJSON(w, http.StatusOK, map[string]any{"enabled": true, "total_lines": len(logs), "lines": logs})
	})
	mux.HandleFunc("/tiny", func(w http.ResponseWriter, r *http.Request) {
		writeAdminJSON(w, http.StatusOK, map[string]string{"status": "ok"})
	})
	handler := withGzipCompression(mux)

	checkEndpoint := func(path string, minRatio float64) {
		t.Helper()
		// 1. Plain request (old client without Accept-Encoding: gzip)
		reqPlain := httptest.NewRequest(http.MethodGet, path, nil)
		recPlain := httptest.NewRecorder()
		handler.ServeHTTP(recPlain, reqPlain)
		if recPlain.Header().Get("Content-Encoding") != "" {
			t.Fatalf("%s: unexpected Content-Encoding for plain client", path)
		}
		rawLen := recPlain.Body.Len()

		// 2. Gzip-capable request (Android OkHttp / Go http.Client)
		reqGz := httptest.NewRequest(http.MethodGet, path, nil)
		reqGz.Header.Set("Accept-Encoding", "gzip")
		recGz := httptest.NewRecorder()
		handler.ServeHTTP(recGz, reqGz)
		if recGz.Header().Get("Content-Encoding") != "gzip" {
			t.Fatalf("%s: expected Content-Encoding: gzip", path)
		}
		gzLen := recGz.Body.Len()
		gzr, err := gzip.NewReader(recGz.Body)
		if err != nil {
			t.Fatalf("%s: invalid gzip stream: %v", path, err)
		}
		defer gzr.Close()
		decoded, err := io.ReadAll(gzr)
		if err != nil {
			t.Fatalf("%s: gunzip failed: %v", path, err)
		}
		if string(decoded) != recPlain.Body.String() {
			t.Fatalf("%s: decompressed payload differs from plain payload", path)
		}
		ratio := float64(rawLen) / float64(gzLen)
		t.Logf("%s: raw=%d B -> gzip=%d B (%.1fx smaller)", path, rawLen, gzLen, ratio)
		if ratio < minRatio {
			t.Fatalf("%s: expected at least %.1fx compression, got %.1fx", path, minRatio, ratio)
		}
	}

	checkEndpoint("/admin/passwords", 5.0)
	checkEndpoint("/admin/logs", 10.0)

	// Tiny response (<256 B) should stay uncompressed.
	reqTiny := httptest.NewRequest(http.MethodGet, "/tiny", nil)
	reqTiny.Header.Set("Accept-Encoding", "gzip")
	recTiny := httptest.NewRecorder()
	handler.ServeHTTP(recTiny, reqTiny)
	if recTiny.Header().Get("Content-Encoding") != "" {
		t.Fatal("tiny response should not be gzip-encoded")
	}
	var out map[string]string
	if err := json.Unmarshal(recTiny.Body.Bytes(), &out); err != nil || out["status"] != "ok" {
		t.Fatalf("tiny response corrupted: %v %v", out, err)
	}
}
