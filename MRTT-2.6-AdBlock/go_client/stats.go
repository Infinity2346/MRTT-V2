package main

import (
	"fmt"
	"log"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const workerLimitLogInterval = 20 * time.Second

// statsQueueSnapshot — мгновенное состояние очередей и накопленные счётчики
// потерь. RunLoop читает его раз в три секунды, поэтому блокировки dispatcher
// не влияют на пакеты в горячем пути.
type statsQueueSnapshot struct {
	workerCount   int
	workerQueued  int
	returnQueued  int
	tunRead       uint64
	tunSent       uint64
	tunDropped    uint64
	returnDropped uint64
	downErrors    uint64
}

type Stats struct {
	TotalBytesUp      atomic.Int64
	TotalBytesDown    atomic.Int64
	ActiveConnections atomic.Int32
	turnLimitLog      atomic.Int64
	profileLimitLog   atomic.Int64

	wanted     int // сколько воркеров запрошено; задаётся до запуска
	servicesMu sync.Mutex
	services   map[string]int

	dispatcherMu sync.RWMutex
	dispatcher   *Dispatcher
}

func (s *Stats) logWorkerLimit(turnQuota bool) {
	lastLog, message := &s.profileLimitLog, "Достигнут лимит профиля."
	if turnQuota {
		lastLog, message = &s.turnLimitLog, "Лимит TURN."
	}
	now := time.Now().UnixNano()
	last := lastLog.Load()
	if time.Duration(now-last) >= workerLimitLogInterval && lastLog.CompareAndSwap(last, now) {
		log.Printf("[ПОТОКИ] %s Сейчас активно %d. Повторяем автоматически.", message, s.ActiveConnections.Load())
	}
}

func NewStats() *Stats {
	return &Stats{}
}

// attachDispatcher связывает статистику с текущим dispatcher. Stats живёт
// дольше dispatcher, поэтому ссылка не удерживает активные goroutines после
// shutdown: snapshot лишь читает счётчики и длины каналов.
func (s *Stats) attachDispatcher(d *Dispatcher) {
	s.dispatcherMu.Lock()
	s.dispatcher = d
	s.dispatcherMu.Unlock()
}

func (s *Stats) queueSnapshot() statsQueueSnapshot {
	s.dispatcherMu.RLock()
	d := s.dispatcher
	s.dispatcherMu.RUnlock()
	if d == nil {
		return statsQueueSnapshot{}
	}
	return d.queueSnapshot()
}

func formatThroughputRate(bytesPerSecond int64) string {
	if bytesPerSecond <= 0 {
		return "0 КБ/с"
	}
	if bytesPerSecond >= 1024*1024 {
		return fmt.Sprintf("%.2f МБ/с", float64(bytesPerSecond)/(1024.0*1024.0))
	}
	return fmt.Sprintf("%.1f КБ/с", float64(bytesPerSecond)/1024.0)
}

func (s *Stats) RunLoop(shutdown <-chan struct{}) {
	ticker := time.NewTicker(1 * time.Second)
	defer ticker.Stop()
	lastSample := time.Now()
	var lastUp, lastDown int64

	for {
		select {
		case <-shutdown:
			return
		case now := <-ticker.C:
			active := s.ActiveConnections.Load()
			up := s.TotalBytesUp.Load()
			down := s.TotalBytesDown.Load()
			totalMB := float64(up+down) / (1024.0 * 1024.0)
			upMB := float64(up) / (1024.0 * 1024.0)
			downMB := float64(down) / (1024.0 * 1024.0)

			elapsed := now.Sub(lastSample).Seconds()
			if elapsed <= 0 {
				elapsed = 1
			}
			downRate := int64(float64(down-lastDown) / elapsed)
			upRate := int64(float64(up-lastUp) / elapsed)
			if downRate < 0 {
				downRate = 0
			}
			if upRate < 0 {
				upRate = 0
			}
			lastSample, lastUp, lastDown = now, up, down
			q := s.queueSnapshot()

			// rate остаётся машинным полем для trafficRates в Android.
			// Остальные поля намеренно не обрезаются: скорость и причина
			// низкой пропускной способности видны прямо в журнале.
			log.Printf("[СТАТИСТИКА] Активных: %d | Трафик: %.2f МБ | ↓%.2f МБ / ↑%.2f МБ | скорость: ↓%s / ↑%s | очереди: воркеры=%d возврат=%d | дропы: TUN=%d возврат=%d | TUN: чтение=%d отправлено=%d ошибки=%d | rate=%d,%d | нужно=%d | сервисы=%s | состав:%s",
				active, totalMB, downMB, upMB,
				formatThroughputRate(downRate), formatThroughputRate(upRate),
				q.workerQueued, q.returnQueued, q.tunDropped, q.returnDropped,
				q.tunRead, q.tunSent, q.downErrors, downRate, upRate, s.wanted, s.servicesKey(), s.servicesText())
		}
	}
}

// ownCredsService — чьи креды у клиента без серверной привязки.
func ownCredsService(hash string) string {
	switch {
	case strings.HasPrefix(hash, "personal-max"):
		return "max-own"
	case getVkAuthMode() == vkAuthModeTeams:
		return "teams"
	}
	return "vk-own"
}

func workerServiceName(service string) string {
	switch service {
	case "teams":
		return "VK Teams (без аккаунта)"
	case "vk-own":
		return "VK (свой аккаунт)"
	case "max-own":
		return "MAX (свой аккаунт)"
	case "":
		return "сервис неизвестен"
	}
	return providerDisplayName(service)
}

// noteWorker учитывает воркер по сервису и возвращает текст вида
// «работает 12 из 100 (VK 4, MAX 4, OK (Beta) 4)».
func (s *Stats) noteWorker(service string, delta int, active int32) string {
	s.servicesMu.Lock()
	defer s.servicesMu.Unlock()
	if s.services == nil {
		s.services = map[string]int{}
	}
	s.services[service] += delta
	return fmt.Sprintf("работает %d из %d%s", active, max(s.wanted, int(active)), s.servicesTextLocked())
}

func (s *Stats) servicesTextLocked() string {
	var parts []string
	for _, service := range []string{"vk", "max", "ok", "wb", "teams", "vk-own", "max-own", ""} {
		if n := s.services[service]; n > 0 {
			parts = append(parts, fmt.Sprintf("%s %d", workerServiceName(service), n))
		}
	}
	if len(parts) == 0 {
		return ""
	}
	return " (" + strings.Join(parts, ", ") + ")"
}

// servicesKey — сколько воркеров у каждого сервиса, для экрана: «vk:4,max:3».
func (s *Stats) servicesKey() string {
	s.servicesMu.Lock()
	defer s.servicesMu.Unlock()
	count := map[string]int{
		"vk":  s.services["vk"] + s.services["vk-own"] + s.services["teams"],
		"max": s.services["max"] + s.services["max-own"],
		"ok":  s.services["ok"],
		"wb":  s.services["wb"],
	}
	var parts []string
	for _, service := range []string{"vk", "max", "ok", "wb"} {
		if n := count[service]; n > 0 {
			parts = append(parts, fmt.Sprintf("%s:%d", service, n))
		}
	}
	return strings.Join(parts, ",")
}

func (s *Stats) servicesText() string {
	s.servicesMu.Lock()
	defer s.servicesMu.Unlock()
	return s.servicesTextLocked()
}
