package main

import (
	"log"
	"strings"
	"sync"
	"sync/atomic"
)

// siteRoutes — сайты, которые ИИ приложения решил пускать мимо туннеля. Правило
// действует сразу, без переподключения: адреса сайта известны из ответов DNS,
// а соединения уходят через тот же прямой выход, что у приложений «Только
// AdBlock» (direct_exit.go). Уже открытые соединения не переключаются.
type siteRouteTable struct {
	active atomic.Bool
	mu     sync.RWMutex
	direct map[string]bool
	ips    map[[4]byte]string
}

var siteRoutes = &siteRouteTable{direct: map[string]bool{}, ips: map[[4]byte]string{}}

// set принимает «домен|direct» или «домен|tunnel». Приписка «|saved» — сайт из
// списка пользователя: их много, в журнал приложение пишет только количество.
func (t *siteRouteTable) set(line string) {
	host, route, ok := strings.Cut(line, "|")
	if host = normHost(host); !ok || host == "" {
		return
	}
	route, note, _ := strings.Cut(route, "|")
	direct := route == "direct"
	t.mu.Lock()
	changed := t.direct[host] != direct
	if direct {
		if len(t.direct) >= 2048 {
			clear(t.direct)
			clear(t.ips)
		}
		t.direct[host] = true
	} else {
		delete(t.direct, host)
	}
	for ip, owner := range t.ips {
		if owner == host && !direct {
			delete(t.ips, ip)
		}
	}
	t.active.Store(len(t.direct) > 0)
	t.mu.Unlock()
	if direct {
		t.noteAnswer(host, siteDNS.ownIPs(host))
	}
	if changed && note == "" {
		name := "через туннель"
		if direct {
			name = "напрямую, мимо туннеля"
		}
		log.Printf("[МАРШРУТ] %s: %s", host, name)
	}
}

func (t *siteRouteTable) noteAnswer(host string, ips [][4]byte) {
	if !t.active.Load() || len(ips) == 0 {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	owner := ""
	for d := host; ; {
		if t.direct[d] {
			owner = d
			break
		}
		_, rest, ok := strings.Cut(d, ".")
		if !ok {
			break
		}
		d = rest
	}
	for _, ip := range ips {
		if owner == "" {
			delete(t.ips, ip) // адрес общий с сайтом, которому нужен туннель
			continue
		}
		if len(t.ips) >= 8192 {
			clear(t.ips)
		}
		t.ips[ip] = owner
	}
}

func (t *siteRouteTable) isDirect(ip [4]byte) bool {
	if !t.active.Load() {
		return false
	}
	t.mu.RLock()
	defer t.mu.RUnlock()
	return t.ips[ip] != ""
}
