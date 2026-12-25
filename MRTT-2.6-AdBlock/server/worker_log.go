package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Подробный журнал воркеров: кто подключился, через какой сервис и звонок,
// сколько прожил, сколько передал и почему отключился. Паролей, грантов и
// TURN-логинов в журнале нет.

const (
	workerInfoPrefix      = "WORKERINFO:"
	workerAnnounceDelay   = 2 * time.Second
	workerSummaryInterval = 30 * time.Second

	// runEndPrefix — кадр «клиент закрывается целиком»: "RAWRUN_END:<запуск>".
	runEndPrefix = "RAWRUN_END:"

	// workerLiveWindow — сколько воркер без единого пакета ещё считается живым.
	// При выключенном экране клиент шлёт keepalive раз в 20 с, так что это два
	// пропуска подряд. Соединение может ждать и дольше, но в счётчиках и на
	// панели выключенный телефон не должен значиться подключённым.
	workerLiveWindow = 45 * time.Second
)

type workerSession struct {
	key     string // полный ключ устройства
	conn    net.Conn
	lastRx  *atomic.Int64 // unix ms последнего пакета от телефона
	heard   atomic.Bool   // после конфига от воркера хоть что-то пришло
	device  string
	ip      string
	relay   string
	started time.Time
	up      atomic.Int64
	down    *atomic.Int64

	mu       sync.Mutex
	run      int64 // запуск клиента из WORKERINFO; 0 — старый клиент или проба
	number   int
	provider string // из WORKERINFO, иначе по адресу relay
	slot     int
	slotSet  bool
	reason   string
	shown    bool
	timer    *time.Timer
}

var workerSessions = struct {
	sync.Mutex
	items map[*workerSession]struct{}
}{items: map[*workerSession]struct{}{}}

// shortDevice — различимая часть ключа устройства.
func shortDevice(id string) string {
	id = strings.TrimPrefix(id, "raw:")
	if len(id) > 8 {
		return id[:8]
	}
	return id
}

func startWorkerSession(device, ip string, conn net.Conn, worker *downlinkWorker) *workerSession {
	s := &workerSession{key: device, conn: conn, lastRx: &worker.lastRx,
		device: shortDevice(device), ip: ip, started: time.Now(), down: &worker.sentBytes}
	if remote := conn.RemoteAddr(); remote != nil {
		s.relay = remote.String()
		if host, _, err := net.SplitHostPort(s.relay); err == nil {
			s.provider = providerByRelay(host)
		}
		if name := bridgedRelayName(s.relay); name != "" {
			s.relay, s.provider = name, "wb"
		}
	}
	workerSessions.Lock()
	workerSessions.items[s] = struct{}{}
	workerSessions.Unlock()
	// Клиент называет номер воркера и сервис отдельным кадром. Старые клиенты
	// его не шлют: тогда пишем то, что видно по адресу relay.
	s.mu.Lock()
	s.timer = time.AfterFunc(workerAnnounceDelay, s.announce)
	s.mu.Unlock()
	return s
}

// applyInfo разбирает кадр "WORKERINFO:<номер>|<сервис>|<звонок>[|<запуск>]".
func (s *workerSession) applyInfo(text string) {
	parts := strings.Split(strings.TrimPrefix(text, workerInfoPrefix), "|")
	if len(parts) < 3 {
		return
	}
	number, err := strconv.Atoi(parts[0])
	if err != nil || number < 1 || number > 1000 {
		return
	}
	provider := parts[1]
	switch provider {
	case "vk", "max", "ok", "wb", "teams", "vk-own", "max-own":
	default:
		provider = ""
	}
	slot, err := strconv.Atoi(parts[2])
	var run int64
	if len(parts) > 3 {
		if value, runErr := strconv.ParseInt(parts[3], 10, 64); runErr == nil && value > 0 {
			run = value
		}
	}
	s.mu.Lock()
	s.number, s.run = number, run
	if provider != "" {
		s.provider = provider
	}
	if err == nil && slot >= 0 && slot < 1000 {
		s.slot, s.slotSet = slot, true
	}
	s.mu.Unlock()
	if run > 0 {
		if runEnded(s.key, run) {
			// Воркер успел подключиться, когда клиент уже закрывался.
			s.shut("клиент выключен", false)
			return
		}
		s.replaceOlder(run, number)
	}
	s.announce()
}

func (s *workerSession) live(now time.Time) bool {
	return now.UnixMilli()-s.lastRx.Load() <= workerLiveWindow.Milliseconds()
}

// shut закрывает воркер снаружи; его цикл чтения сам снимет сессию с учёта.
func (s *workerSession) shut(reason string, tell bool) {
	s.setReason(reason)
	if tell {
		_ = s.conn.SetWriteDeadline(time.Now().Add(300 * time.Millisecond))
		_, _ = s.conn.Write([]byte("RAW_DISCONNECTED"))
	}
	_ = s.conn.Close()
}

// siblings — остальные воркеры того же устройства, подошедшие под условие.
func (s *workerSession) siblings(match func(*workerSession) bool) []*workerSession {
	workerSessions.Lock()
	defer workerSessions.Unlock()
	var out []*workerSession
	for other := range workerSessions.items {
		if other == s || other.key != s.key {
			continue
		}
		other.mu.Lock()
		ok := match(other)
		other.mu.Unlock()
		if ok {
			out = append(out, other)
		}
	}
	return out
}

// replaceOlder снимает воркеры, которые этот заменил: тот же номер того же
// запуска и всё, что осталось от прошлых запусков клиента. Раньше они ждали
// своего срока до 150 с, и сервер показывал воркеров больше, чем есть у телефона.
func (s *workerSession) replaceOlder(run int64, number int) {
	now := time.Now()
	for _, old := range s.siblings(func(o *workerSession) bool {
		switch {
		case o.run == run:
			return o.number == number && o.started.Before(s.started)
		case o.run > 0:
			return o.run < run
		}
		// Без номера запуска ходят старые клиенты и короткие пробы связи: их
		// не трогаем, пока они отвечают.
		return o.started.Before(s.started) && now.UnixMilli()-o.lastRx.Load() > 15_000
	}) {
		old.shut("телефон заменил этот воркер новым", false)
	}
}

// endRun закрывает все воркеры выключенного клиента: достаточно, чтобы дошёл
// кадр хотя бы одного из них.
func (s *workerSession) endRun(text string) bool {
	run, err := strconv.ParseInt(strings.TrimPrefix(text, runEndPrefix), 10, 64)
	if err != nil || run <= 0 {
		return false
	}
	markRunEnded(s.key, run)
	list := s.siblings(func(o *workerSession) bool {
		return o.run > 0 && o.run <= run || o.run == 0 && !o.heard.Load()
	})
	go func() {
		for _, other := range list {
			other.shut("клиент выключен", true)
		}
	}()
	return true
}

type endedRun struct {
	run int64
	at  time.Time
}

var endedRuns = struct {
	sync.Mutex
	items map[string]endedRun
}{items: map[string]endedRun{}}

func markRunEnded(key string, run int64) {
	now := time.Now()
	endedRuns.Lock()
	defer endedRuns.Unlock()
	for k, e := range endedRuns.items {
		if now.Sub(e.at) > 5*time.Minute {
			delete(endedRuns.items, k)
		}
	}
	endedRuns.items[key] = endedRun{run, now}
}

func runEnded(key string, run int64) bool {
	endedRuns.Lock()
	defer endedRuns.Unlock()
	return endedRuns.items[key].run == run
}

// liveDevices — телефоны, от которых недавно что-то приходило.
func liveDevices() map[string]bool {
	now := time.Now()
	workerSessions.Lock()
	defer workerSessions.Unlock()
	out := make(map[string]bool)
	for s := range workerSessions.items {
		if s.live(now) {
			out[s.key] = true
		}
	}
	return out
}

// liveWorkerCount — воркеры, которые отвечают прямо сейчас.
func liveWorkerCount() int {
	now := time.Now()
	workerSessions.Lock()
	defer workerSessions.Unlock()
	n := 0
	for s := range workerSessions.items {
		if s.live(now) {
			n++
		}
	}
	return n
}

func workerProviderTitle(p string) string {
	switch p {
	case "teams":
		return "VK Teams (без аккаунта)"
	case "vk-own":
		return "VK (свой аккаунт)"
	case "max-own":
		return "MAX (свой аккаунт)"
	}
	return providerTitle(p)
}

func (s *workerSession) titleLocked() string {
	name := "воркер"
	if s.number > 0 {
		name = fmt.Sprintf("воркер #%d", s.number)
	}
	name += " | " + workerProviderTitle(s.provider)
	if s.slotSet {
		name += fmt.Sprintf(", звонок %d", s.slot)
	}
	return name
}

func (s *workerSession) announce() {
	s.mu.Lock()
	if s.shown {
		s.mu.Unlock()
		return
	}
	s.shown = true
	if s.timer != nil {
		s.timer.Stop()
	}
	title := s.titleLocked()
	s.mu.Unlock()
	log.Printf("[ВОРКЕР] + %s | relay %s | устройство %s, IP %s | у устройства: %s",
		title, s.relay, s.device, s.ip, deviceWorkersText(s.device))
}

func (s *workerSession) setReason(reason string) {
	s.mu.Lock()
	if s.reason == "" {
		s.reason = reason
	}
	s.mu.Unlock()
}

func (s *workerSession) finish() {
	s.mu.Lock()
	if s.timer != nil {
		s.timer.Stop()
	}
	s.shown = true
	title, reason := s.titleLocked(), s.reason
	s.mu.Unlock()
	workerSessions.Lock()
	delete(workerSessions.items, s)
	workerSessions.Unlock()
	if reason == "" {
		reason = "соединение закрыто"
	}
	log.Printf("[ВОРКЕР] - %s | relay %s | устройство %s | прожил %s, ↑%s ↓%s | причина: %s | осталось: %s",
		title, s.relay, s.device, time.Since(s.started).Round(time.Second),
		trafficText(s.up.Load()), trafficText(s.down.Load()), reason, deviceWorkersText(s.device))
}

func trafficText(n int64) string {
	switch {
	case n >= 1<<30:
		return fmt.Sprintf("%.2f ГБ", float64(n)/(1<<30))
	case n >= 1<<20:
		return fmt.Sprintf("%.1f МБ", float64(n)/(1<<20))
	case n >= 1<<10:
		return fmt.Sprintf("%.0f КБ", float64(n)/(1<<10))
	}
	return fmt.Sprintf("%d Б", n)
}

type deviceWorkers struct {
	total      int // живые
	silent     int // давно молчат и скоро будут сняты
	byProvider map[string]int
	up, down   int64
	ip         string
}

func (d deviceWorkers) text() string {
	silent := ""
	if d.silent > 0 {
		silent = fmt.Sprintf(", ещё %d молчат", d.silent)
	}
	if d.total == 0 {
		return "воркеров 0" + silent
	}
	order := []string{"vk", "max", "ok", "wb", "teams", "vk-own", "max-own", ""}
	var parts []string
	for _, p := range order {
		if n := d.byProvider[p]; n > 0 {
			parts = append(parts, fmt.Sprintf("%s %d", workerProviderTitle(p), n))
		}
	}
	return fmt.Sprintf("воркеров %d (%s)%s", d.total, strings.Join(parts, ", "), silent)
}

func collectDeviceWorkers() map[string]deviceWorkers {
	now := time.Now()
	workerSessions.Lock()
	defer workerSessions.Unlock()
	out := make(map[string]deviceWorkers)
	for s := range workerSessions.items {
		d := out[s.device]
		if d.byProvider == nil {
			d.byProvider = map[string]int{}
		}
		s.mu.Lock()
		provider := s.provider
		s.mu.Unlock()
		if s.live(now) {
			d.total++
			d.byProvider[provider]++
		} else {
			d.silent++
		}
		d.up += s.up.Load()
		d.down += s.down.Load()
		d.ip = s.ip
		out[s.device] = d
	}
	return out
}

func deviceWorkersText(device string) string {
	return collectDeviceWorkers()[device].text()
}

// runWorkerSummary раз в 30 с пишет, сколько у каждого устройства воркеров и из каких сервисов.
func runWorkerSummary(ctx context.Context) {
	ticker := time.NewTicker(workerSummaryInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if !serverDebugLogEnabled.Load() {
			continue
		}
		mem, used, _, _, _, memPct := readMemInfo()
		l1, _, _ := readLoadAvg()
		var heap runtime.MemStats
		runtime.ReadMemStats(&heap)
		log.Printf("[МОНИТОРИНГ] CPU %.0f%%, нагрузка %.2f, память %s из %s (%.0f%%), куча %s, горутин %d, соединений %d, всего с запуска %d, туннель ↑%s ↓%s",
			sampleCPUPercent(), l1, trafficText(int64(used)), trafficText(int64(mem)), memPct,
			trafficText(int64(heap.HeapInuse)), runtime.NumGoroutine(),
			liveWorkerCount(), atomic.LoadInt64(&totalConns),
			trafficText(atomic.LoadInt64(&totalBytesFromClient)), trafficText(atomic.LoadInt64(&totalBytesToClient)))
		devices := collectDeviceWorkers()
		names := make([]string, 0, len(devices))
		for name := range devices {
			names = append(names, name)
		}
		sort.Strings(names)
		for _, name := range names {
			d := devices[name]
			log.Printf("[СВОДКА] Устройство %s (IP %s): %s, передано ↑%s ↓%s", name, d.ip, d.text(), trafficText(d.up), trafficText(d.down))
		}
	}
}
