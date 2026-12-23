package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"context"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sys/unix"
)

// ==================== Мониторинг и серверные логи ====================

const (
	maxServerLogLines = 12000
	logChunkLines     = 250
)

var serverDebugLogEnabled atomic.Bool

type logChunk struct {
	gz    []byte
	count int
}

type serverLogRing struct {
	mu      sync.Mutex
	chunks  []logChunk // сжатые gzip-блоки старых строк (~48x экономия RAM)
	lines   []string   // последние горячие строки (< logChunkLines)
	total   int
	dropped int64
	partial string
}

var serverLogCapture = &serverLogRing{}

// initServerLogCapture tees standard log output into the bounded in-memory ring buffer
// whenever verbose server logging is enabled via /admin/logs/toggle.
func initServerLogCapture() {
	log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)
	log.SetOutput(io.MultiWriter(os.Stderr, serverLogCapture))
}

// tuneServerMemory keeps Go heap compact on small VPS nodes (e.g. 512MB-1GB RAM)
// without overriding explicit GOGC / GOMEMLIMIT environment settings.
func tuneServerMemory() {
	if os.Getenv("GOGC") == "" {
		debug.SetGCPercent(50)
	}
	if os.Getenv("GOMEMLIMIT") == "" {
		memTotal, _, _, _, _, _ := readMemInfo()
		if memTotal > 0 {
			limit := int64(float64(memTotal) * 0.55)
			const minLimit = 128 << 20
			const maxLimit = 2 << 30
			if limit < minLimit {
				limit = minLimit
			}
			if limit > maxLimit {
				limit = maxLimit
			}
			debug.SetMemoryLimit(limit)
		}
	}
	// Периодически возвращаем освободившуюся память ОС, если Go держит >16 МБ idle-heap.
	go func() {
		ticker := time.NewTicker(2 * time.Minute)
		defer ticker.Stop()
		var ms runtime.MemStats
		for range ticker.C {
			runtime.ReadMemStats(&ms)
			if ms.HeapIdle > ms.HeapReleased+16<<20 {
				debug.FreeOSMemory()
			}
		}
	}()
}

func compressLogLines(lines []string) []byte {
	var buf bytes.Buffer
	gz, _ := gzip.NewWriterLevel(&buf, gzip.BestSpeed)
	for i, line := range lines {
		if i > 0 {
			_, _ = gz.Write([]byte{'\n'})
		}
		_, _ = io.WriteString(gz, line)
	}
	_ = gz.Close()
	return buf.Bytes()
}

func decompressLogChunk(data []byte) []string {
	gzr, err := gzip.NewReader(bytes.NewReader(data))
	if err != nil {
		return nil
	}
	defer gzr.Close()
	raw, err := io.ReadAll(gzr)
	if err != nil || len(raw) == 0 {
		return nil
	}
	return strings.Split(string(raw), "\n")
}

func (r *serverLogRing) Write(p []byte) (int, error) {
	if !serverDebugLogEnabled.Load() {
		return len(p), nil
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	text := r.partial + string(p)
	parts := strings.Split(text, "\n")
	r.partial = parts[len(parts)-1]
	for _, line := range parts[:len(parts)-1] {
		line = strings.TrimRight(line, "\r")
		if line == "" {
			continue
		}
		r.lines = append(r.lines, line)
		r.total++
		if len(r.lines) >= logChunkLines {
			r.chunks = append(r.chunks, logChunk{
				gz:    compressLogLines(r.lines),
				count: len(r.lines),
			})
			r.lines = r.lines[:0]
		}
		for r.total > maxServerLogLines {
			if len(r.chunks) > 0 {
				r.total -= r.chunks[0].count
				r.dropped += int64(r.chunks[0].count)
				r.chunks = r.chunks[1:]
			} else if len(r.lines) > 0 {
				r.lines = r.lines[1:]
				r.total--
				r.dropped++
			} else {
				break
			}
		}
	}
	return len(p), nil
}

func (r *serverLogRing) snapshot(limit int) ([]string, int, int64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	total := r.total
	if limit <= 0 || limit > total {
		limit = total
	}
	if limit == 0 {
		return []string{}, 0, r.dropped
	}
	// Сначала берём только те сжатые блоки, которые реально попадают в хвост limit.
	needFromChunks := limit - len(r.lines)
	out := make([]string, 0, limit)
	if needFromChunks > 0 && len(r.chunks) > 0 {
		startChunk := len(r.chunks)
		acc := 0
		for startChunk > 0 && acc < needFromChunks {
			startChunk--
			acc += r.chunks[startChunk].count
		}
		var chunkLines []string
		for _, ch := range r.chunks[startChunk:] {
			chunkLines = append(chunkLines, decompressLogChunk(ch.gz)...)
		}
		if len(chunkLines) > needFromChunks {
			chunkLines = chunkLines[len(chunkLines)-needFromChunks:]
		}
		out = append(out, chunkLines...)
	}
	tail := r.lines
	if len(tail) > limit {
		tail = tail[len(tail)-limit:]
	}
	out = append(out, tail...)
	return out, total, r.dropped
}

func (r *serverLogRing) stats() (int, int64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.total, r.dropped
}

func (r *serverLogRing) clear() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.chunks = nil
	r.lines = nil
	r.total = 0
	r.partial = ""
	r.dropped = 0
}

// debugLogf emits detailed diagnostic records only while deep server logging is enabled.
func debugLogf(format string, args ...any) {
	if !serverDebugLogEnabled.Load() {
		return
	}
	log.Printf("[DEBUG] "+format, args...)
}

// ==================== Системные метрики ====================

type cpuSample struct {
	total uint64
	idle  uint64
	at    time.Time
}

type netSample struct {
	rxBytes    uint64
	txBytes    uint64
	tunnelUp   int64
	tunnelDown int64
	at         time.Time
}

type gpuStats struct {
	Available  bool    `json:"available"`
	Name       string  `json:"name,omitempty"`
	Percent    float64 `json:"percent"`
	MemUsedMB  int64   `json:"mem_used_mb"`
	MemTotalMB int64   `json:"mem_total_mb"`
	MemPercent float64 `json:"mem_percent"`
	TempC      int     `json:"temp_c"`
}

var (
	monMu         sync.Mutex
	lastCPU       cpuSample
	lastCPUPct    float64
	lastNet       netSample
	lastNetRxBps  float64
	lastNetTxBps  float64
	lastTunUpBps  float64
	lastTunDnBps  float64
	cachedGPU     gpuStats
	cachedGPUAt   time.Time
)

func readProcStatCPU() (total, idle uint64, ok bool) {
	raw, err := os.ReadFile("/proc/stat")
	if err != nil {
		return 0, 0, false
	}
	line, _, _ := strings.Cut(string(raw), "\n")
	fields := strings.Fields(line)
	if len(fields) < 5 || fields[0] != "cpu" {
		return 0, 0, false
	}
	for i, f := range fields[1:] {
		v, err := strconv.ParseUint(f, 10, 64)
		if err != nil {
			continue
		}
		total += v
		if i == 3 || i == 4 { // idle + iowait
			idle += v
		}
	}
	return total, idle, total > 0
}

func sampleCPUPercent() float64 {
	total, idle, ok := readProcStatCPU()
	if !ok {
		return 0
	}
	now := time.Now()
	monMu.Lock()
	defer monMu.Unlock()
	if !lastCPU.at.IsZero() && now.Sub(lastCPU.at) >= 250*time.Millisecond && total > lastCPU.total {
		dTotal := float64(total - lastCPU.total)
		dIdle := float64(idle - lastCPU.idle)
		pct := (1.0 - dIdle/dTotal) * 100.0
		if pct < 0 {
			pct = 0
		}
		if pct > 100 {
			pct = 100
		}
		lastCPUPct = pct
		lastCPU = cpuSample{total: total, idle: idle, at: now}
	} else if lastCPU.at.IsZero() {
		lastCPU = cpuSample{total: total, idle: idle, at: now}
	}
	return lastCPUPct
}

func readLoadAvg() (l1, l5, l15 float64) {
	raw, err := os.ReadFile("/proc/loadavg")
	if err != nil {
		return 0, 0, 0
	}
	fields := strings.Fields(string(raw))
	if len(fields) >= 3 {
		l1, _ = strconv.ParseFloat(fields[0], 64)
		l5, _ = strconv.ParseFloat(fields[1], 64)
		l15, _ = strconv.ParseFloat(fields[2], 64)
	}
	return
}

func readMemInfo() (totalBytes, usedBytes, availBytes, swapTotal, swapUsed uint64, pct float64) {
	f, err := os.Open("/proc/meminfo")
	if err != nil {
		return
	}
	defer f.Close()
	vals := make(map[string]uint64, 16)
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		fields := strings.Fields(sc.Text())
		if len(fields) < 2 {
			continue
		}
		key := strings.TrimSuffix(fields[0], ":")
		v, err := strconv.ParseUint(fields[1], 10, 64)
		if err == nil {
			vals[key] = v * 1024
		}
	}
	totalBytes = vals["MemTotal"]
	availBytes = vals["MemAvailable"]
	if availBytes == 0 {
		availBytes = vals["MemFree"] + vals["Buffers"] + vals["Cached"]
	}
	if totalBytes > availBytes {
		usedBytes = totalBytes - availBytes
	}
	if totalBytes > 0 {
		pct = float64(usedBytes) / float64(totalBytes) * 100.0
	}
	swapTotal = vals["SwapTotal"]
	if swapTotal > vals["SwapFree"] {
		swapUsed = swapTotal - vals["SwapFree"]
	}
	return
}

func readDiskRoot() (totalBytes, usedBytes uint64, pct float64) {
	var st unix.Statfs_t
	if err := unix.Statfs("/", &st); err != nil {
		return
	}
	totalBytes = st.Blocks * uint64(st.Bsize)
	avail := st.Bavail * uint64(st.Bsize)
	if totalBytes > avail {
		usedBytes = totalBytes - avail
	}
	if totalBytes > 0 {
		pct = float64(usedBytes) / float64(totalBytes) * 100.0
	}
	return
}

func readNetDevTotals() (rx, tx uint64) {
	f, err := os.Open("/proc/net/dev")
	if err != nil {
		return 0, 0
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	lineNo := 0
	for sc.Scan() {
		lineNo++
		if lineNo <= 2 {
			continue
		}
		iface, rest, ok := strings.Cut(sc.Text(), ":")
		if !ok {
			continue
		}
		iface = strings.TrimSpace(iface)
		if iface == "lo" || strings.HasPrefix(iface, "mrtt") || strings.HasPrefix(iface, "wg") || strings.HasPrefix(iface, "tun") {
			continue
		}
		fields := strings.Fields(rest)
		if len(fields) < 10 {
			continue
		}
		r, _ := strconv.ParseUint(fields[0], 10, 64)
		t, _ := strconv.ParseUint(fields[8], 10, 64)
		rx += r
		tx += t
	}
	return rx, tx
}

func sampleNetworkRates() (rxTotal, txTotal uint64, rxBps, txBps float64, tunUp, tunDown int64, tunUpBps, tunDownBps float64) {
	rxTotal, txTotal = readNetDevTotals()
	tunUp = atomic.LoadInt64(&totalBytesFromClient)
	tunDown = atomic.LoadInt64(&totalBytesToClient)
	now := time.Now()

	monMu.Lock()
	defer monMu.Unlock()
	if !lastNet.at.IsZero() {
		dt := now.Sub(lastNet.at).Seconds()
		if dt >= 0.25 {
			if rxTotal >= lastNet.rxBytes {
				lastNetRxBps = float64(rxTotal-lastNet.rxBytes) / dt
			}
			if txTotal >= lastNet.txBytes {
				lastNetTxBps = float64(txTotal-lastNet.txBytes) / dt
			}
			if tunUp >= lastNet.tunnelUp {
				lastTunUpBps = float64(tunUp-lastNet.tunnelUp) / dt
			}
			if tunDown >= lastNet.tunnelDown {
				lastTunDnBps = float64(tunDown-lastNet.tunnelDown) / dt
			}
			lastNet = netSample{
				rxBytes: rxTotal, txBytes: txTotal,
				tunnelUp: tunUp, tunnelDown: tunDown, at: now,
			}
		}
	} else {
		lastNet = netSample{
			rxBytes: rxTotal, txBytes: txTotal,
			tunnelUp: tunUp, tunnelDown: tunDown, at: now,
		}
	}
	return rxTotal, txTotal, lastNetRxBps, lastNetTxBps, tunUp, tunDown, lastTunUpBps, lastTunDnBps
}

func sampleGPU() gpuStats {
	monMu.Lock()
	if !cachedGPUAt.IsZero() && time.Since(cachedGPUAt) < 4*time.Second {
		g := cachedGPU
		monMu.Unlock()
		return g
	}
	monMu.Unlock()

	g := probeGPU()
	monMu.Lock()
	cachedGPU = g
	cachedGPUAt = time.Now()
	monMu.Unlock()
	return g
}

func probeGPU() gpuStats {
	if path, err := exec.LookPath("nvidia-smi"); err == nil && path != "" {
		ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
		defer cancel()
		out, err := exec.CommandContext(ctx, path,
			"--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu",
			"--format=csv,noheader,nounits",
		).Output()
		if err == nil {
			line := strings.TrimSpace(strings.Split(string(bytes.TrimSpace(out)), "\n")[0])
			parts := strings.Split(line, ",")
			if len(parts) >= 5 {
				name := strings.TrimSpace(parts[0])
				pct, _ := strconv.ParseFloat(strings.TrimSpace(parts[1]), 64)
				memUsed, _ := strconv.ParseInt(strings.TrimSpace(parts[2]), 10, 64)
				memTotal, _ := strconv.ParseInt(strings.TrimSpace(parts[3]), 10, 64)
				tempC, _ := strconv.Atoi(strings.TrimSpace(parts[4]))
				var memPct float64
				if memTotal > 0 {
					memPct = float64(memUsed) / float64(memTotal) * 100.0
				}
				return gpuStats{
					Available:  true,
					Name:       name,
					Percent:    pct,
					MemUsedMB:  memUsed,
					MemTotalMB: memTotal,
					MemPercent: memPct,
					TempC:      tempC,
				}
			}
		}
	}
	// Fallback: Linux DRM sysfs (AMD / Intel GPUs)
	for i := 0; i < 4; i++ {
		busyPath := fmt.Sprintf("/sys/class/drm/card%d/device/gpu_busy_percent", i)
		raw, err := os.ReadFile(busyPath)
		if err != nil {
			continue
		}
		pct, err := strconv.ParseFloat(strings.TrimSpace(string(raw)), 64)
		if err != nil {
			continue
		}
		var memUsed, memTotal int64
		if uRaw, err := os.ReadFile(fmt.Sprintf("/sys/class/drm/card%d/device/mem_info_vram_used", i)); err == nil {
			if v, err := strconv.ParseInt(strings.TrimSpace(string(uRaw)), 10, 64); err == nil {
				memUsed = v / (1024 * 1024)
			}
		}
		if tRaw, err := os.ReadFile(fmt.Sprintf("/sys/class/drm/card%d/device/mem_info_vram_total", i)); err == nil {
			if v, err := strconv.ParseInt(strings.TrimSpace(string(tRaw)), 10, 64); err == nil {
				memTotal = v / (1024 * 1024)
			}
		}
		var memPct float64
		if memTotal > 0 {
			memPct = float64(memUsed) / float64(memTotal) * 100.0
		}
		return gpuStats{
			Available:  true,
			Name:       fmt.Sprintf("DRM GPU card%d", i),
			Percent:    pct,
			MemUsedMB:  memUsed,
			MemTotalMB: memTotal,
			MemPercent: memPct,
		}
	}
	return gpuStats{Available: false}
}

func countOpenFDs() int {
	entries, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		return 0
	}
	return len(entries)
}

// ==================== Admin HTTP handlers ====================

func handleAdminMonitoring(w http.ResponseWriter, r *http.Request) {
	if !adminJSON(w, r, nil) {
		return
	}
	cpuPct := sampleCPUPercent()
	l1, l5, l15 := readLoadAvg()
	memTotal, memUsed, memAvail, swapTotal, swapUsed, memPct := readMemInfo()
	diskTotal, diskUsed, diskPct := readDiskRoot()
	rxTotal, txTotal, rxBps, txBps, tunUp, tunDown, tunUpBps, tunDownBps := sampleNetworkRates()
	gpu := sampleGPU()

	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)

	activeDevicesMu.Lock()
	activeDevCount := len(activeDevices)
	activeDevicesMu.Unlock()

	var totalPasswords, activePasswords, totalDevices int
	dbMutex.Lock()
	if db != nil {
		totalPasswords = len(db.Passwords)
		totalDevices = len(db.Devices)
		for _, entry := range db.Passwords {
			if entry != nil && !accessDisabledLocked(entry) && !accessExpiredLocked(entry) {
				activePasswords++
			}
		}
	}
	dbMutex.Unlock()

	logLinesCount, logDropped := serverLogCapture.stats()
	hostname, _ := os.Hostname()
	uptimeSec := int64(0)
	if !serverStartTime.IsZero() {
		uptimeSec = int64(time.Since(serverStartTime).Seconds())
	}

	writeAdminJSON(w, http.StatusOK, map[string]any{
		"timestamp":        time.Now().Unix(),
		"hostname":         hostname,
		"uptime_seconds":   uptimeSec,
		"go_version":       runtime.Version(),
		"nat_type":         natType,
		"cpu_percent":      cpuPct,
		"cpu_cores":        runtime.NumCPU(),
		"load_1m":          l1,
		"load_5m":          l5,
		"load_15m":         l15,
		"ram_total_bytes":  memTotal,
		"ram_used_bytes":   memUsed,
		"ram_avail_bytes":  memAvail,
		"ram_percent":      memPct,
		"swap_total_bytes": swapTotal,
		"swap_used_bytes":  swapUsed,
		"disk_total_bytes": diskTotal,
		"disk_used_bytes":  diskUsed,
		"disk_percent":     diskPct,
		"gpu":              gpu,
		"go_heap_bytes":    ms.HeapAlloc,
		"go_sys_bytes":     ms.Sys,
		"goroutines":       runtime.NumGoroutine(),
		"open_fds":         countOpenFDs(),
		"active_workers":   atomic.LoadInt32(&activeConns),
		"total_conns":      atomic.LoadInt64(&totalConns),
		"active_devices":   activeDevCount,
		"total_devices":    totalDevices,
		"total_passwords":  totalPasswords,
		"active_passwords": activePasswords,
		"net_rx_total":     rxTotal,
		"net_tx_total":     txTotal,
		"net_rx_bps":       rxBps,
		"net_tx_bps":       txBps,
		"tunnel_up_bytes":  tunUp,
		"tunnel_down_bytes": tunDown,
		"tunnel_up_bps":    tunUpBps,
		"tunnel_down_bps":  tunDownBps,
		"logging_enabled":  serverDebugLogEnabled.Load(),
		"log_lines_count":  logLinesCount,
		"log_dropped":      logDropped,
	})
}

func handleAdminLogs(w http.ResponseWriter, r *http.Request) {
	if !adminJSON(w, r, nil) {
		return
	}
	limit := 500
	if raw := r.URL.Query().Get("limit"); raw != "" {
		if parsed, err := strconv.Atoi(raw); err == nil && parsed > 0 {
			limit = min(parsed, maxServerLogLines)
		}
	}
	lines, total, dropped := serverLogCapture.snapshot(limit)
	writeAdminJSON(w, http.StatusOK, map[string]any{
		"enabled":     serverDebugLogEnabled.Load(),
		"total_lines": total,
		"dropped":     dropped,
		"lines":       nonNil(lines),
	})
}

func handleAdminLogsToggle(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Enabled bool `json:"enabled"`
	}
	if !adminJSON(w, r, &in) {
		return
	}
	prev := serverDebugLogEnabled.Swap(in.Enabled)
	if in.Enabled && !prev {
		log.Printf("[LOGS] Подробный сбор серверных логов ВКЛЮЧЁН через админ-панель")
	} else if !in.Enabled && prev {
		// Record the disable event before silence takes effect.
		serverDebugLogEnabled.Store(true)
		log.Printf("[LOGS] Подробный сбор серверных логов ВЫКЛЮЧЕН через админ-панель")
		serverDebugLogEnabled.Store(false)
	}
	total, dropped := serverLogCapture.stats()
	writeAdminJSON(w, http.StatusOK, map[string]any{
		"enabled":     serverDebugLogEnabled.Load(),
		"total_lines": total,
		"dropped":     dropped,
	})
}

func handleAdminLogsClear(w http.ResponseWriter, r *http.Request) {
	var in struct{}
	if !adminJSON(w, r, &in) {
		return
	}
	serverLogCapture.clear()
	if serverDebugLogEnabled.Load() {
		log.Printf("[LOGS] Буфер серверных логов очищен")
	}
	writeAdminJSON(w, http.StatusOK, map[string]any{
		"enabled":     serverDebugLogEnabled.Load(),
		"total_lines": 0,
		"dropped":     0,
	})
}
