package main

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func newTestAccountStore(t *testing.T) (*maxAccountStore, string) {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "accounts")
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	key := make([]byte, 32)
	if _, err := rand.Read(key); err != nil {
		t.Fatal(err)
	}
	keyFile := filepath.Join(t.TempDir(), "max.key")
	if err := os.WriteFile(keyFile, []byte(base64.StdEncoding.EncodeToString(key)), 0600); err != nil {
		t.Fatal(err)
	}
	store, err := openMAXAccountStore(dir, keyFile)
	if err != nil {
		t.Fatal(err)
	}
	return store, filepath.Join(t.TempDir(), "turn-bindings.json")
}

func importTestAccount(t *testing.T, store *maxAccountStore, id, provider string) {
	t.Helper()
	var body string
	if provider == "vk" {
		body = `{"transport":"vk","token":"vk-tok-` + id + `","device_id":"dev-` + id + `"}`
	} else {
		body = `{"transport":"web","token":"max-tok-` + id + `","device_id":"dev-` + id + `","user_agent":{"deviceType":"WEB"},"conversation_id":"11111111-2222-3333-4444-555555555555"}`
	}
	if err := store.importAccount(id, strings.NewReader(body)); err != nil {
		t.Fatalf("import %s: %v", id, err)
	}
}

func TestSimulationMultiAccountBindingsAndRemoval(t *testing.T) {
	store, regPath := newTestAccountStore(t)
	if err := writeBindingRegistry(regPath, bindingRegistry{Grants: map[string]bindingGrant{}}); err != nil {
		t.Fatal(err)
	}
	importTestAccount(t, store, "vk1", "vk")
	importTestAccount(t, store, "vk2", "vk")
	importTestAccount(t, store, "vk3", "vk")
	importTestAccount(t, store, "max1", "max")
	importTestAccount(t, store, "max2", "max")

	// Bind 3 VK + 2 MAX accounts to one config at once.
	secrets, err := store.issueBindings(regPath, strings.NewReader(
		`{"accounts":["vk1","vk2","vk3","max1","max2"],"peer":"1.2.3.4:56000","days":30,"password":"cfg-multi"}`,
	))
	if err != nil {
		t.Fatalf("issueBindings multi-account failed: %v", err)
	}
	if secrets["vk"] == "" || secrets["max"] == "" {
		t.Fatalf("expected both vk and max secrets, got: %v", secrets)
	}

	listed, err := listConfigBindings(regPath, strings.NewReader(`{"passwords":["cfg-multi"]}`))
	if err != nil {
		t.Fatal(err)
	}
	if len(listed) != 1 || len(listed[0]["vk"]) != 3 || len(listed[0]["max"]) != 2 {
		t.Fatalf("expected 3 vk and 2 max accounts, got: %+v", listed)
	}

	// Verify admin_api attachPasswordBindings populates both Bindings and BindingsMulti.
	view := adminPasswordView{Password: "cfg-multi"}
	attachPasswordBindings(regPath, &view)
	if !view.BindingsKnown || view.Bindings["vk"] != "vk1" || len(view.BindingsMulti["vk"]) != 3 || len(view.BindingsMulti["max"]) != 2 {
		t.Fatalf("unexpected adminPasswordView bindings: %+v", view)
	}

	// Removing vk1 must keep vk2 and vk3 intact!
	if err := store.removeAccount(regPath, "vk1"); err != nil {
		t.Fatal(err)
	}
	listedAfter, err := listConfigBindings(regPath, strings.NewReader(`{"passwords":["cfg-multi"]}`))
	if err != nil {
		t.Fatal(err)
	}
	if len(listedAfter[0]["vk"]) != 2 || listedAfter[0]["vk"][0] != "vk2" || listedAfter[0]["vk"][1] != "vk3" {
		t.Fatalf("expected vk2,vk3 to remain after removing vk1, got: %+v", listedAfter[0]["vk"])
	}
	if len(listedAfter[0]["max"]) != 2 {
		t.Fatalf("expected max accounts untouched, got: %+v", listedAfter[0]["max"])
	}
}

func TestSimulationDualModeFailoverAndDistribution(t *testing.T) {
	store, regPath := newTestAccountStore(t)
	if err := writeBindingRegistry(regPath, bindingRegistry{Grants: map[string]bindingGrant{}}); err != nil {
		t.Fatal(err)
	}
	importTestAccount(t, store, "vk1", "vk")
	importTestAccount(t, store, "vk2", "vk")
	importTestAccount(t, store, "max1", "max")
	importTestAccount(t, store, "max2", "max")

	secrets, err := store.issueBindings(regPath, strings.NewReader(
		`{"accounts":["vk1","vk2","max1","max2"],"peer":"1.2.3.4:56000","days":30,"password":"cfg-dual"}`,
	))
	if err != nil {
		t.Fatal(err)
	}

	// Configure default_provider = "both" in worker-limits.json next to regPath.
	wlPath := filepath.Join(filepath.Dir(regPath), "worker-limits.json")
	if _, err := manageWorkerLimits(wlPath, strings.NewReader(`{"op":"default","password":"cfg-dual","provider":"both"}`)); err != nil {
		t.Fatalf("manageWorkerLimits both failed: %v", err)
	}
	if got := readDefaultProvider(wlPath, wrapKeyID("cfg-dual")); got != "both" {
		t.Fatalf("expected default provider 'both', got %q", got)
	}

	previousDB := db
	t.Cleanup(func() { db = previousDB })
	db = &Database{Passwords: map[string]*PasswordEntry{"cfg-dual": {}}}

	// Mock VK & OK/MAX HTTP backend so accountBindingProvider.lease runs end-to-end!
	var mu sync.Mutex
	failTokens := map[string]bool{}
	seenCalls := map[string]int{}

	mockCalls := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		text := string(body) + " " + r.URL.RawQuery
		mu.Lock()
		for tok, shouldFail := range failTokens {
			if shouldFail && strings.Contains(text, tok) {
				mu.Unlock()
				w.WriteHeader(http.StatusInternalServerError)
				return
			}
		}
		mu.Unlock()

		// VK messages.getCallToken
		if strings.Contains(r.URL.Path, "messages.getCallToken") {
			tok := r.FormValue("access_token")
			if tok == "" {
				for _, part := range strings.Split(string(body), "&") {
					if v, ok := strings.CutPrefix(part, "access_token="); ok {
						tok = v
					}
				}
			}
			mu.Lock()
			seenCalls["vk:"+tok]++
			mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"response":{"token":"calltok-` + tok + `"}}`))
			return
		}
		// calls.okcdn.ru/fb.do (both VK and MAX callLease)
		method := r.FormValue("method")
		if method == "" {
			for _, part := range strings.Split(string(body), "&") {
				if v, ok := strings.CutPrefix(part, "method="); ok {
					method = v
				}
			}
		}
		w.Header().Set("Content-Type", "application/json")
		switch method {
		case "auth.anonymLogin":
			_, _ = w.Write([]byte(`{"session_key":"sk-1","session_secret_key":"ss-1"}`))
		case "vchat.startConversation":
			_, _ = w.Write([]byte(`{"id":"11111111-2222-3333-4444-555555555555"}`))
		case "vchat.joinConversationByLink", "vchat.getConversationParams":
			_, _ = w.Write([]byte(`{"turn_server":{"urls":["turn:95.163.34.170:19302"],"username":"u-test","credential":"p-test"}}`))
		default:
			_, _ = w.Write([]byte(`{"turn_server":{"urls":["turn:95.163.34.170:19302"],"username":"u-test","credential":"p-test"}}`))
		}
	}))
	defer mockCalls.Close()

	provider := newAccountBindingProvider(store)
	provider.vkAPI = mockCalls.URL + "/method/messages.getCallToken?v=5.285"
	provider.calls = mockCalls.URL + "/fb.do"
	provider.putCachedMaxToken("max1", "max-calltok-1")
	provider.putCachedMaxToken("max2", "max-calltok-2")

	handler := turnBindingHandler(regPath, provider)

	doLease := func(reqProv, grant, altProv, altGrant string, slot int) (int, bindingLease) {
		payload := map[string]any{
			"provider":     reqProv,
			"peer":         "1.2.3.4:56000",
			"alt_provider": altProv,
			"alt_grant":    altGrant,
			"call_slot":    slot,
		}
		b, _ := json.Marshal(payload)
		req := httptest.NewRequest(http.MethodPost, "/api/turn-binding", bytes.NewReader(b))
		req.Header.Set("Authorization", "Bearer "+grant)
		rec := httptest.NewRecorder()
		handler(rec, req)
		var lease bindingLease
		_ = json.Unmarshal(rec.Body.Bytes(), &lease)
		return rec.Code, lease
	}

	// Scenario A: Both VK and MAX work simultaneously in "both" mode.
	codeVK0, leaseVK0 := doLease("vk", secrets["vk"], "max", secrets["max"], 0)
	codeVK1, leaseVK1 := doLease("vk", secrets["vk"], "max", secrets["max"], 1)
	codeMAX0, leaseMAX0 := doLease("max", secrets["max"], "vk", secrets["vk"], 0)
	if codeVK0 != 200 || leaseVK0.Provider != "vk" || leaseVK0.DefaultProvider != "both" {
		t.Fatalf("slot 0 VK failed: code=%d lease=%+v", codeVK0, leaseVK0)
	}
	if codeVK1 != 200 || leaseVK1.Provider != "vk" {
		t.Fatalf("slot 1 VK failed: code=%d lease=%+v", codeVK1, leaseVK1)
	}
	if codeMAX0 != 200 || leaseMAX0.Provider != "max" || leaseMAX0.DefaultProvider != "both" {
		t.Fatalf("slot 0 MAX failed: code=%d lease=%+v", codeMAX0, leaseMAX0)
	}
	mu.Lock()
	vk1Count := seenCalls["vk:vk-tok-vk1"]
	vk2Count := seenCalls["vk:vk-tok-vk2"]
	mu.Unlock()
	if vk1Count == 0 || vk2Count == 0 {
		t.Fatalf("expected load distribution across vk1 and vk2, got vk1=%d vk2=%d", vk1Count, vk2Count)
	}

	// Scenario B: vk1 fails -> slot 0 (which starts on vk1) automatically fails over to vk2!
	mu.Lock()
	failTokens["vk-tok-vk1"] = true
	mu.Unlock()
	codeFailover, leaseFailover := doLease("vk", secrets["vk"], "max", secrets["max"], 0)
	if codeFailover != 200 || leaseFailover.Provider != "vk" {
		t.Fatalf("single-account failover to vk2 failed: code=%d lease=%+v", codeFailover, leaseFailover)
	}

	// Scenario C: ALL VK accounts fail -> in "both" mode, server automatically fails over to MAX!
	mu.Lock()
	failTokens["vk-tok-vk2"] = true
	mu.Unlock()
	codeCross, leaseCross := doLease("vk", secrets["vk"], "max", secrets["max"], 0)
	if codeCross != 200 || leaseCross.Provider != "max" {
		t.Fatalf("cross-provider failover VK->MAX failed: code=%d lease=%+v", codeCross, leaseCross)
	}
}

func TestSimulationMonitoringAndServerLogs(t *testing.T) {
	adminTokenMu.Lock()
	prevReady, prevHash := adminTokenReady, adminTokenHash
	testToken := "test-admin-secret"
	adminTokenReady = true
	adminTokenHash = sha256.Sum256([]byte(testToken))
	adminTokenMu.Unlock()
	t.Cleanup(func() {
		adminTokenMu.Lock()
		adminTokenReady, adminTokenHash = prevReady, prevHash
		adminTokenMu.Unlock()
		serverDebugLogEnabled.Store(false)
		serverLogCapture.clear()
	})
	serverStartTime = time.Now().Add(-5 * time.Minute)
	initServerLogCapture()
	serverLogCapture.clear()
	serverDebugLogEnabled.Store(false)

	reqAuth := func(method, target string, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, target, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+testToken)
		rec := httptest.NewRecorder()
		switch {
		case strings.HasPrefix(target, "/admin/monitoring"):
			handleAdminMonitoring(rec, req)
		case strings.HasPrefix(target, "/admin/logs/toggle"):
			handleAdminLogsToggle(rec, req)
		case strings.HasPrefix(target, "/admin/logs/clear"):
			handleAdminLogsClear(rec, req)
		case strings.HasPrefix(target, "/admin/logs"):
			handleAdminLogs(rec, req)
		}
		return rec
	}

	// 1. Monitoring endpoint returns live system telemetry.
	rec := reqAuth(http.MethodGet, "/admin/monitoring", "")
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /admin/monitoring status=%d body=%s", rec.Code, rec.Body.String())
	}
	var mon map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &mon); err != nil {
		t.Fatal(err)
	}
	if mon["cpu_cores"].(float64) < 1 || mon["ram_total_bytes"].(float64) <= 0 || mon["disk_total_bytes"].(float64) <= 0 {
		t.Fatalf("unexpected telemetry values: %+v", mon)
	}
	if mon["logging_enabled"].(bool) {
		t.Fatal("logging should start disabled")
	}

	// 2. While disabled, debugLogf and log.Printf are NOT stored in ring buffer.
	debugLogf("should-not-be-captured")
	log.Printf("also-not-captured")
	if n, _ := serverLogCapture.stats(); n != 0 {
		t.Fatalf("expected 0 captured lines when disabled, got %d", n)
	}

	// 3. Toggle ON -> events are captured!
	recToggleOn := reqAuth(http.MethodPost, "/admin/logs/toggle", `{"enabled":true}`)
	if recToggleOn.Code != http.StatusOK {
		t.Fatalf("toggle ON failed: %d", recToggleOn.Code)
	}
	debugLogf("[RAW] test-event-123")
	log.Printf("[TURN] test-lease-456")

	recLogs := reqAuth(http.MethodGet, "/admin/logs?limit=100", "")
	if recLogs.Code != http.StatusOK {
		t.Fatalf("GET /admin/logs failed: %d", recLogs.Code)
	}
	var logsResp struct {
		Enabled    bool     `json:"enabled"`
		TotalLines int      `json:"total_lines"`
		Lines      []string `json:"lines"`
	}
	if err := json.Unmarshal(recLogs.Body.Bytes(), &logsResp); err != nil {
		t.Fatal(err)
	}
	joined := strings.Join(logsResp.Lines, "\n")
	if !logsResp.Enabled || !strings.Contains(joined, "test-event-123") || !strings.Contains(joined, "test-lease-456") {
		t.Fatalf("expected captured debug+std logs, got: %+v", logsResp)
	}

	// 4. Toggle OFF -> new events stop being captured.
	reqAuth(http.MethodPost, "/admin/logs/toggle", `{"enabled":false}`)
	countAfterOff, _ := serverLogCapture.stats()
	debugLogf("after-off-ignored")
	if n, _ := serverLogCapture.stats(); n != countAfterOff {
		t.Fatalf("logs still captured after toggle OFF: %d vs %d", n, countAfterOff)
	}

	// 5. Clear logs -> buffer is empty.
	recClear := reqAuth(http.MethodPost, "/admin/logs/clear", `{}`)
	if recClear.Code != http.StatusOK {
		t.Fatalf("clear failed: %d", recClear.Code)
	}
	if n, _ := serverLogCapture.stats(); n != 0 {
		t.Fatalf("expected 0 lines after clear, got %d", n)
	}
}
