package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"fmt"
	"hash/maphash"
	"log"
	"net/netip"
	"os"
	"slices"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
)

// siteRoutes — что идёт мимо туннеля: списки сайтов и адресов пользователя и
// решения ИИ приложения. Правило действует сразу, без переподключения: адреса
// сайта известны из ответов DNS, а соединения уходят через тот же прямой выход,
// что у приложений «Только AdBlock» (direct_exit.go). Уже открытые соединения не
// переключаются.
//
// Списки лежат здесь, а не в маршрутах Android: там каждая из тысяч подсетей
// становится объектом в системе и в каждом приложении, которое следит за сетью.
// Здесь подсеть и сайт занимают по 8 байт, а поиск — несколько сравнений.
type siteRouteTable struct {
	active atomic.Bool
	saved  atomic.Pointer[savedRoutes]
	mu     sync.RWMutex
	direct map[string]bool // решения ИИ: true — напрямую, false — через туннель
	ips    map[[4]byte]string
}

var siteRoutes = &siteRouteTable{direct: map[string]bool{}, ips: map[[4]byte]string{}}

type ipRange struct{ from, to uint32 }

// savedRoutes — списки пользователя. После загрузки не меняются.
type savedRoutes struct {
	sites  domainSet
	ranges []ipRange // по порядку, без пересечений
}

func (s *savedRoutes) hasIP(ip [4]byte) bool {
	n := binary.BigEndian.Uint32(ip[:])
	i := sort.Search(len(s.ranges), func(i int) bool { return s.ranges[i].to >= n })
	return i < len(s.ranges) && s.ranges[i].from <= n
}

// readSavedRoutes читает файл приложения (settings/RouteRules.kt): «r <подсеть>»
// и «d <домен>». Остальные строки — для самого приложения.
func readSavedRoutes(path string) (*savedRoutes, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	out := &savedRoutes{}
	lines := bufio.NewScanner(file)
	for lines.Scan() {
		line := bytes.TrimSpace(lines.Bytes())
		if len(line) < 3 || line[1] != ' ' {
			continue
		}
		switch value := line[2:]; line[0] {
		case 'd':
			out.sites = append(out.sites, maphash.Bytes(adHashSeed, lowerASCII(value)))
		case 'r':
			p, err := netip.ParsePrefix(string(value))
			if err != nil || !p.Addr().Is4() {
				return nil, fmt.Errorf("непонятная подсеть %q", value)
			}
			first := p.Masked().Addr().As4()
			from := binary.BigEndian.Uint32(first[:])
			out.ranges = append(out.ranges, ipRange{from, from | uint32(uint64(1)<<(32-p.Bits())-1)})
		}
	}
	if err := lines.Err(); err != nil {
		return nil, err
	}
	out.sites = out.sites.sorted()
	slices.SortFunc(out.ranges, func(a, b ipRange) int {
		if a.from < b.from {
			return -1
		} else if a.from > b.from {
			return 1
		}
		return 0
	})
	merged := out.ranges[:0]
	for _, r := range out.ranges {
		if last := len(merged) - 1; last >= 0 && uint64(r.from) <= uint64(merged[last].to)+1 {
			merged[last].to = max(merged[last].to, r.to)
			continue
		}
		merged = append(merged, r)
	}
	out.ranges = slices.Clip(merged)
	return out, nil
}

// load включает списки из файла; пустой путь — списков нет.
func (t *siteRouteTable) load(path string) {
	var saved *savedRoutes
	if path != "" {
		var err error
		if saved, err = readSavedRoutes(path); err != nil {
			log.Printf("[МАРШРУТ] Списки не прочитаны: %v", err)
			return
		}
		log.Printf("[МАРШРУТ] Мимо туннеля по вашим спискам: сайтов %d, диапазонов адресов %d",
			len(saved.sites), len(saved.ranges))
	}
	t.mu.Lock()
	t.saved.Store(saved)
	clear(t.ips)
	t.refreshActive()
	t.mu.Unlock()
}

func (t *siteRouteTable) refreshActive() {
	saved := t.saved.Load()
	active := saved != nil && (len(saved.sites) > 0 || len(saved.ranges) > 0)
	for _, direct := range t.direct {
		active = active || direct
	}
	t.active.Store(active)
}

// set принимает «домен|direct» или «домен|tunnel».
func (t *siteRouteTable) set(line string) {
	host, route, ok := strings.Cut(line, "|")
	if host = normHost(host); !ok || host == "" {
		return
	}
	direct := route == "direct"
	t.mu.Lock()
	old, known := t.direct[host]
	if len(t.direct) >= 20_000 && !known {
		clear(t.direct)
		clear(t.ips)
	}
	t.direct[host] = direct
	if !direct {
		for ip, owner := range t.ips {
			if owner == host || strings.HasSuffix(owner, "."+host) {
				delete(t.ips, ip)
			}
		}
	}
	t.refreshActive()
	t.mu.Unlock()
	if direct {
		t.noteAnswer(host, siteDNS.ownIPs(host))
	}
	if !known || old != direct {
		name := "через туннель"
		if direct {
			name = "напрямую, мимо туннеля"
		}
		log.Printf("[МАРШРУТ] %s: %s", host, name)
	}
}

// ownerOf — правило, по которому сайт идёт напрямую; пусто — через туннель.
// Решает самое точное: поддомен можно вернуть в туннель отдельно.
func (t *siteRouteTable) ownerOf(host string) string {
	saved := t.saved.Load()
	for d := host; ; {
		if direct, ok := t.direct[d]; ok {
			if direct {
				return d
			}
			return ""
		}
		if saved != nil && len(saved.sites) > 0 && saved.sites.has(d) {
			return d
		}
		_, rest, ok := strings.Cut(d, ".")
		if !ok {
			return ""
		}
		d = rest
	}
}

func (t *siteRouteTable) noteAnswer(host string, ips [][4]byte) {
	if !t.active.Load() || len(ips) == 0 {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	owner := t.ownerOf(host)
	for _, ip := range ips {
		if owner == "" {
			delete(t.ips, ip) // адрес общий с сайтом, которому нужен туннель
			continue
		}
		if len(t.ips) >= 32_768 {
			clear(t.ips)
		}
		t.ips[ip] = owner
	}
}

// noteTLS узнаёт сайт по имени в начале TLS. Так находятся сайты приложений со
// своим DNS (например, Chrome): это соединение доходит как есть, следующие
// пойдут по правилу.
func (t *siteRouteTable) noteTLS(pkt []byte) {
	if pkt[9] != 6 {
		return
	}
	saved := t.saved.Load()
	if saved == nil || len(saved.sites) == 0 {
		return
	}
	ihl := int(pkt[0]&0x0f) * 4
	if len(pkt) < ihl+20 {
		return
	}
	off := ihl + int(pkt[ihl+12]>>4)*4
	if off+6 > len(pkt) || pkt[off] != 0x16 || pkt[off+1] != 3 || pkt[off+5] != 1 {
		return
	}
	if host := normHost(extractTLSSNI(pkt)); host != "" {
		t.noteAnswer(host, [][4]byte{[4]byte(pkt[16:20])})
	}
}

func (t *siteRouteTable) isDirect(ip [4]byte) bool {
	if !t.active.Load() {
		return false
	}
	if saved := t.saved.Load(); saved != nil && saved.hasIP(ip) {
		return true
	}
	t.mu.RLock()
	defer t.mu.RUnlock()
	return t.ips[ip] != ""
}
