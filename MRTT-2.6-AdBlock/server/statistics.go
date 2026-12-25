package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"runtime/debug"
	"sync"
	"sync/atomic"
	"time"
)

// ==================== Статистика ====================

var (
	totalBytesFromClient int64
	totalBytesToClient   int64
	activeConns          int32
	totalConns           int64
	natType              string = "Инициализация..."
	serverStartTime      time.Time
)

// rawDeviceTraffic — per-device счётчики трафика raw-режима, копятся в
// памяти atomic'ами на горячем пути (каждый uplink/downlink пакет) и
// периодически сбрасываются в db.Devices/db.Passwords в statsLoop под
// dbMutex. Прямая
// запись в БД на каждый пакет была бы недопустимо дорогой (db-мьютекс на
// тысячи pps от 380+ клиентов), а глобальные totalBytesFromClient/
// totalBytesToClient раньше не разбивались по устройствам вообще — Raw-
// трафик не попадал ни в бота, ни в /api/profile/status.
type rawTrafficCounter struct {
	up   atomic.Int64
	down atomic.Int64
}

var (
	rawDeviceTrafficMu sync.RWMutex
	rawDeviceTraffic   = make(map[string]*rawTrafficCounter)
)

func addRawTrafficBytes(deviceID string, up, down int64) {
	if deviceID == "" || deviceID == "unknown" {
		return
	}
	rawDeviceTrafficMu.RLock()
	if c := rawDeviceTraffic[deviceID]; c != nil {
		if up != 0 {
			c.up.Add(up)
		}
		if down != 0 {
			c.down.Add(down)
		}
		rawDeviceTrafficMu.RUnlock()
		return
	}
	rawDeviceTrafficMu.RUnlock()

	rawDeviceTrafficMu.Lock()
	c := rawDeviceTraffic[deviceID]
	if c == nil {
		c = &rawTrafficCounter{}
		rawDeviceTraffic[deviceID] = c
	}
	if up != 0 {
		c.up.Add(up)
	}
	if down != 0 {
		c.down.Add(down)
	}
	rawDeviceTrafficMu.Unlock()
}

func addRawUplinkBytes(deviceID string, n int64) {
	addRawTrafficBytes(deviceID, n, 0)
}

func addRawDownlinkBytes(deviceID string, n int64) {
	addRawTrafficBytes(deviceID, 0, n)
}

// flushRawDeviceTraffic переносит накопленные с прошлого вызова байты в
// db.Devices/db.Passwords (вызывающий должен держать dbMutex — см. вызов в
// statsLoop).
func flushRawDeviceTrafficLocked() {
	rawDeviceTrafficMu.Lock()
	if len(rawDeviceTraffic) == 0 {
		rawDeviceTrafficMu.Unlock()
		return
	}
	snapshot := rawDeviceTraffic
	rawDeviceTraffic = make(map[string]*rawTrafficCounter)
	rawDeviceTrafficMu.Unlock()

	for deviceID, c := range snapshot {
		up := c.up.Load()
		down := c.down.Load()
		if up == 0 && down == 0 {
			continue
		}
		if dev, ok := db.Devices[deviceID]; ok {
			dev.UpBytes += up
			dev.DownBytes += down
			dev.LastSeen = time.Now().Unix()
			if entry := generatedOwnerEntryLocked(dev, deviceID); entry != nil {
				entry.UpBytes += up
				entry.DownBytes += down
			}
		}
	}
}

func statsLoop(ctx context.Context, configDir string) {
	serverStartTime = time.Now()
	statsFile := filepath.Join(configDir, "server.log")
	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()

	saveTicks := 0
	// Сколько воркеров было на прошлом тике: резкое падение (телефон свернул
	// туннель, закрылась сотня воркеров) оставляет в куче буферы и карты.
	// Сразу отдаём эту память системе, иначе она висит занятой до следующего GC.
	prevWorkers := 0

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			fromC := atomic.LoadInt64(&totalBytesFromClient)
			toC := atomic.LoadInt64(&totalBytesToClient)
			active := liveWorkerCount()
			total := atomic.LoadInt64(&totalConns)
			uptime := time.Since(serverStartTime)
			if prevWorkers-active >= 40 {
				debug.FreeOSMemory()
			}
			prevWorkers = active

			log.Printf("[СТАТ] Активных: %d | Всего: %d | NAT: %s | ↑%.2f МБ | ↓%.2f МБ",
				active, total, natType,
				float64(fromC)/1024/1024,
				float64(toC)/1024/1024,
			)

			// Пишем server.log и периодически сохраняем БД на диск
			dbMutex.Lock()
			flushRawDeviceTrafficLocked()
			numPasswords := len(db.Passwords)
			numDevices := len(db.Devices)
			saveTicks++
			if saveTicks >= 6 { // 6 * 10 секунд = 60 секунд
				saveTicks = 0
				saveDB()
			}
			dbMutex.Unlock()

			uptimeStr := formatUptime(uptime)
			downGB := float64(toC) / (1024 * 1024 * 1024)
			upGB := float64(fromC) / (1024 * 1024 * 1024)

			statsJSON, _ := json.Marshal(map[string]interface{}{
				"active":    active,
				"total":     total,
				"nat":       natType,
				"uptime":    uptimeStr,
				"down_gb":   fmt.Sprintf("%.2f", downGB),
				"up_gb":     fmt.Sprintf("%.2f", upGB),
				"passwords": numPasswords,
				"devices":   numDevices,
				"timestamp": time.Now().Unix(),
			})
			os.WriteFile(statsFile, statsJSON, 0644)
		}
	}
}

func formatUptime(d time.Duration) string {
	days := int(d.Hours()) / 24
	hours := int(d.Hours()) % 24
	mins := int(d.Minutes()) % 60
	if days > 0 {
		return fmt.Sprintf("%dд %dч %dм", days, hours, mins)
	}
	if hours > 0 {
		return fmt.Sprintf("%dч %dм", hours, mins)
	}
	return fmt.Sprintf("%dм", mins)
}
