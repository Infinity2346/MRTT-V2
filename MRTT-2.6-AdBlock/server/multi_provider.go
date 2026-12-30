package main

import (
	"fmt"
	"net"
	"slices"
	"strings"
	"sync"
	"time"
)

// Режимы, в которых воркеры берутся сразу у нескольких сервисов.
const (
	providerBoth = "both" // VK + MAX
	providerAll  = "all"  // VK + MAX + OK (Beta)
)

// bindingProviders — все сервисы, к которым можно привязать аккаунт, в порядке показа.
var bindingProviders = []string{"vk", "max", "ok", "wb"}

// bindingCandidate — проверенная привязка из запроса клиента и её ключ в реестре.
type bindingCandidate struct {
	grant bindingGrant
	key   string
}

func isMultiProvider(p string) bool { return p == providerBoth || p == providerAll }

// multiProviderFor — какой режим реально возможен при этих привязках.
func multiProviderFor(def string, bound []string) string {
	// WB Chat работает только отдельно: у него свой путь до сервера.
	if len(bound) == 0 {
		return def
	}
	bound = slices.DeleteFunc(slices.Clone(bound), func(p string) bool { return p == "wb" })
	switch len(bound) {
	case 0:
		return "wb"
	case 1:
		return bound[0]
	case 2:
		return providerBoth
	}
	return def
}

// multiProviderIncludes — участвует ли сервис в режиме. «VK + MAX» при трёх
// привязках не должен молча переходить на OK.
func multiProviderIncludes(mode, provider string, bound []string) bool {
	if provider == "wb" {
		return false
	}
	if mode == providerAll {
		return true
	}
	if mode == providerBoth && slices.Contains(bound, "vk") && slices.Contains(bound, "max") {
		return provider == "vk" || provider == "max"
	}
	return mode == providerBoth
}

// providerTitle — название сервиса для логов.
func providerTitle(p string) string {
	switch p {
	case "vk":
		return "VK"
	case "max":
		return "MAX"
	case "ok":
		return "OK (Beta)"
	case "wb":
		return "WB Chat (Beta)"
	case providerBoth:
		return "VK + MAX"
	case providerAll:
		return "VK + MAX + OK (Beta)"
	case "":
		return "сервис неизвестен"
	}
	return strings.ToUpper(p)
}

func providerTitles(list []string) string {
	names := make([]string, 0, len(list))
	for _, p := range list {
		names = append(names, providerTitle(p))
	}
	return strings.Join(names, ", ")
}

// turnHostProviders помнит, какой сервис выдал TURN-сервер с этим адресом:
// старые клиенты не сообщают сервис воркера, и по адресу relay его видно.
var turnHostProviders = struct {
	sync.Mutex
	items map[string]map[string]time.Time
}{items: map[string]map[string]time.Time{}}

func turnURLHost(raw string) string {
	_, rest, ok := strings.Cut(raw, ":")
	if !ok {
		return ""
	}
	rest, _, _ = strings.Cut(rest, "?")
	if host, _, err := net.SplitHostPort(rest); err == nil {
		return host
	}
	return rest
}

func noteTurnHosts(provider string, urls []string) {
	now := time.Now()
	turnHostProviders.Lock()
	defer turnHostProviders.Unlock()
	if len(turnHostProviders.items) > 2048 {
		clear(turnHostProviders.items)
	}
	for _, raw := range urls {
		host := turnURLHost(raw)
		if host == "" {
			continue
		}
		if turnHostProviders.items[host] == nil {
			turnHostProviders.items[host] = map[string]time.Time{}
		}
		turnHostProviders.items[host][provider] = now
	}
}

// providerByRelay — сервис по адресу relay, если он однозначен.
func providerByRelay(host string) string {
	turnHostProviders.Lock()
	defer turnHostProviders.Unlock()
	found := ""
	for provider, at := range turnHostProviders.items[host] {
		if time.Since(at) > 30*time.Minute {
			continue
		}
		if found != "" {
			return ""
		}
		found = provider
	}
	return found
}

// turnHostsForLog — адреса TURN без логинов и паролей.
func turnHostsForLog(urls []string) string {
	var hosts []string
	for _, raw := range urls {
		if host := turnURLHost(raw); host != "" && !slices.Contains(hosts, host) {
			hosts = append(hosts, host)
		}
	}
	return strings.Join(hosts, ",")
}

func workersForLog(report bindingWorkerReport) string {
	if report.Demand <= 0 {
		return ""
	}
	return fmt.Sprintf(", у клиента %d из %d воркеров", report.Active, report.Demand)
}
