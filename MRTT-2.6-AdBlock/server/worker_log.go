package main

import (
	"context"
	"fmt"
	"log"
	"net"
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
)

type workerSession struct {
	device  string
	ip      string
	relay   string
	started time.Time
	up      atomic.Int64
	down    *atomic.Int64

	mu       sync.Mutex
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

func startWorkerSession(device, ip string, remote net.Addr, down *atomic.Int64) *workerSession {
	s := &workerSession{device: shortDevice(device), ip: ip, started: time.Now(), down: down}
	if remote != nil {
		s.relay = remote.String()
		if host, _, err := net.SplitHostPort(s.relay); err == nil {
			s.provider = providerByRelay(host)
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

// applyInfo разбирает кадр "WORKERINFO:<номер>|<сервис>|<звонок>".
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
	case "vk", "max", "ok", "teams", "vk-own", "max-own":
	default:
		provider = ""
	}
	slot, err := strconv.Atoi(parts[2])
	s.mu.Lock()
	s.number = number
	if provider != "" {
		s.provider = provider
	}
	if err == nil && slot >= 0 && slot < 1000 {
		s.slot, s.slotSet = slot, true
	}
	s.mu.Unlock()
	s.announce()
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
	total      int
	byProvider map[string]int
	up, down   int64
	ip         string
}

func (d deviceWorkers) text() string {
	if d.total == 0 {
		return "воркеров 0"
	}
	order := []string{"vk", "max", "ok", "teams", "vk-own", "max-own", ""}
	var parts []string
	for _, p := range order {
		if n := d.byProvider[p]; n > 0 {
			parts = append(parts, fmt.Sprintf("%s %d", workerProviderTitle(p), n))
		}
	}
	return fmt.Sprintf("воркеров %d (%s)", d.total, strings.Join(parts, ", "))
}

func collectDeviceWorkers() map[string]deviceWorkers {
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
		d.total++
		d.byProvider[provider]++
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
		log.Printf("[МОНИТОРИНГ] CPU %.0f%%, нагрузка %.2f, память %s из %s (%.0f%%), соединений %d, всего с запуска %d, туннель ↑%s ↓%s",
			sampleCPUPercent(), l1, trafficText(int64(used)), trafficText(int64(mem)), memPct,
			atomic.LoadInt32(&activeConns), atomic.LoadInt64(&totalConns),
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
