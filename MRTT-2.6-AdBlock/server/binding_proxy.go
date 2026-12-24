package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var activeTurnBindingHandler atomic.Pointer[http.Handler]

var (
	bindingProxyRateMu sync.Mutex
	bindingProxyRates  = make(map[string][]time.Time)
)

func setActiveTurnBindingHandler(h http.Handler) {
	if h == nil {
		activeTurnBindingHandler.Store(nil)
		return
	}
	activeTurnBindingHandler.Store(&h)
}

type bindingProxyRequest struct {
	Grant string          `json:"grant"`
	Body  json.RawMessage `json:"body"`
}

func allowBindingProxyGrant(grant string, now time.Time) bool {
	bindingProxyRateMu.Lock()
	defer bindingProxyRateMu.Unlock()
	if len(bindingProxyRates) > 4096 {
		for k, times := range bindingProxyRates {
			if len(times) == 0 || now.Sub(times[len(times)-1]) > 10*time.Second {
				delete(bindingProxyRates, k)
			}
		}
	}
	recent := bindingProxyRates[grant][:0]
	for _, ts := range bindingProxyRates[grant] {
		if now.Sub(ts) <= 10*time.Second {
			recent = append(recent, ts)
		}
	}
	if len(recent) >= 25 {
		bindingProxyRates[grant] = recent
		return false
	}
	bindingProxyRates[grant] = append(recent, now)
	return true
}

func validBindingGrantShape(g string) bool {
	if len(g) < 16 || len(g) > 128 {
		return false
	}
	for i := 0; i < len(g); i++ {
		c := g[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

// bindingStageHeaders — на каком шаге отказал VK, MAX, OK или WB; без токенов.
var bindingStageHeaders = []string{"MRTT-VK-Stage", "MRTT-MAX-Stage", "MRTT-OK-Stage", "MRTT-OK-Detail", "MRTT-WB-Stage", "MRTT-WB-Detail"}

// handleBindingProxy executes a /api/turn-binding request over an already
// authenticated WRAP/DTLS tunnel connection on the main UDP port (56000).
// Protected by strict payload size limit (<= 2 KiB), grant validation, and
// per-grant rate limiting (25 req / 10s).
func handleBindingProxy(ctx context.Context, clientConn net.Conn, payload string) {
	hp := activeTurnBindingHandler.Load()
	if hp == nil || *hp == nil {
		_, _ = clientConn.Write([]byte("BINDING_ERR:unavailable"))
		return
	}
	if len(payload) > 2048 {
		_, _ = clientConn.Write([]byte("BINDING_ERR:too_large"))
		return
	}
	var reqMsg bindingProxyRequest
	if err := json.Unmarshal([]byte(strings.TrimSpace(payload)), &reqMsg); err != nil || !validBindingGrantShape(reqMsg.Grant) {
		_, _ = clientConn.Write([]byte("BINDING_ERR:bad_request"))
		return
	}
	if !allowBindingProxyGrant(reqMsg.Grant, time.Now()) {
		_, _ = clientConn.Write([]byte("BINDING_OK:429:{}"))
		return
	}
	body := []byte(reqMsg.Body)
	if len(body) == 0 {
		body = []byte("{}")
	}
	req := httptest.NewRequest(http.MethodPost, "/api/turn-binding", bytes.NewReader(body)).WithContext(ctx)
	req.Header.Set("Authorization", "Bearer "+reqMsg.Grant)
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	(*hp).ServeHTTP(rec, req)
	respBody := bytes.TrimSpace(rec.Body.Bytes())
	if rec.Code != http.StatusOK {
		// У этого пути нет заголовков HTTP, поэтому этап отказа сервиса
		// дописывается к телу. Прежние клиенты тело отказа не читают.
		for _, name := range bindingStageHeaders {
			if value := rec.Header().Get(name); value != "" {
				respBody = append(respBody, "\n"+name+": "+value...)
			}
		}
	}
	_, _ = clientConn.Write([]byte(fmt.Sprintf("BINDING_OK:%d:%s", rec.Code, string(respBody))))
}
