package main

import (
	"log"
	"os"
	"runtime/debug"
	"strconv"
	"strings"
)

// tuneRuntime задаёт пределы памяти самому серверу.
//
// Go по умолчанию держит heap заметно выше живого (GOGC=100 и никакого предела), и на
// VPS это выглядит как «RAM улетает, когда клиентов много»: сборщик редкий, память
// возвращается ОС неохотно. Предел памяти заставляет Go собирать мусор заранее, а
// GOGC=200 снижает стоимость сборок на потоке пакетов.
//
// Значения из окружения (GOGC / GOMEMLIMIT) всегда главнее: если их выставили руками,
// ничего не трогаем.
func tuneRuntime() {
	if os.Getenv("GOGC") == "" {
		debug.SetGCPercent(200)
	}
	if os.Getenv("GOMEMLIMIT") != "" {
		return
	}
	if limit := memoryBudget(); limit > 0 {
		debug.SetMemoryLimit(limit)
		log.Printf("[ПАМЯТЬ] предел для Go: %d МБ (65%% от доступной памяти)", limit/(1<<20))
	}
}

// memoryBudget — 65% от памяти, доступной процессу.
func memoryBudget() int64 {
	total := hostMemory()
	if total <= 0 {
		return 0
	}
	return int64(float64(total) * .65)
}

// hostMemory берёт меньший из пределов cgroup и объёма машины: на VPS сервер почти
// всегда живёт в контейнере, и /proc/meminfo показывает память хоста, а не лимит.
func hostMemory() int64 {
	var best int64
	if limit := readByteCount("/sys/fs/cgroup/memory.max"); limit > 0 {
		best = limit
	} else if limit := readByteCount("/sys/fs/cgroup/memory/memory.limit_in_bytes"); limit > 0 {
		best = limit
	}
	if mem := meminfoTotal(); mem > 0 && (best == 0 || mem < best) {
		best = mem
	}
	return best
}

func readByteCount(path string) int64 {
	data, err := os.ReadFile(path)
	if err != nil {
		return 0
	}
	text := strings.TrimSpace(string(data))
	if text == "" || text == "max" {
		return 0
	}
	value, err := strconv.ParseInt(text, 10, 64)
	// В cgroup v1 «без лимита» записан огромным числом — такие значения пропускаем.
	if err != nil || value <= 0 || value > 1<<50 {
		return 0
	}
	return value
}

func meminfoTotal() int64 {
	data, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0
	}
	for _, line := range strings.Split(string(data), "\n") {
		if !strings.HasPrefix(line, "MemTotal:") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 2 {
			return 0
		}
		kbytes, err := strconv.ParseInt(fields[1], 10, 64)
		if err != nil || kbytes <= 0 {
			return 0
		}
		return kbytes * 1024
	}
	return 0
}
