package main

// DNS для каждого сайта (rawtun).
//
// Android получает один служебный адрес DNS (siteDNSAddr) внутри туннеля, и
// каждый запрос приходит сюда. Раньше системе отдавались адреса вроде 1.1.1.1,
// и Android сам включал с ними шифрованный DNS в обход выбранного, а DoH-пресеты
// вообще подменялись на DNS сервера.
//
// Выбран конкретный DNS: им разрешаются все сайты и приложения, без замен.
// Выбран «Авто»: на первом обращении к сайту запрос уходит сразу в несколько
// DNS. Побеждает тот, с чьим адресом сайт открылся первым: сюда входят ответ
// DNS, соединение и проверка сертификата. Выбор запоминается для сайта. Если
// он перестаёт работать, для этого сайта подбирается другой.

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"errors"
	"fmt"
	"log"
	"net"
	"net/netip"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	siteDNSAddr        = "198.18.0.53"
	siteChoiceTTL      = 30 * time.Minute
	siteUnverifiedTTL  = 2 * time.Minute
	siteBadTTL         = 10 * time.Minute
	siteRaceTimeout    = 5 * time.Second
	siteOpenTimeout    = 2500 * time.Millisecond
	siteAnswerTTL      = 60 // секунд: столько приложения помнят адрес, больше мешало бы замене DNS
	siteMaxRemembered  = 4096
	siteMaxAnsweredIPs = 8192
	// Потеря трёх подряд SYN к выданному адресу: сайт по нему не открывается.
	siteDeadSYNs = 3
)

var (
	// Сколько ждать первого открывшегося адреса после первого годного ответа.
	siteOpenWait = 900 * time.Millisecond
	// Сколько запомненный DNS может молчать, прежде чем спросят остальных.
	siteChosenWait = 600 * time.Millisecond
)

type siteChoice struct {
	provider string
	verified bool
	until    time.Time
	checking bool
}

type answeredIP struct {
	host     string
	provider string
	shared   bool // адрес выдан и для другого сайта (общий CDN)
	at       time.Time
}

type siteRace struct {
	done     chan struct{}
	resp     []byte
	provider string
	err      error
}

type synTrace struct {
	count int
	at    time.Time
	down  int64
}

type siteResolver struct {
	enabled atomic.Bool

	mu        sync.Mutex
	arg       string // пусто — авто
	label     string
	byServer  bool // DNS назначает сервер
	choices   map[string]*siteChoice
	bad       map[string]time.Time // "сайт|dns"
	races     map[string]*siteRace
	ips       map[[4]byte]*answeredIP
	regions   map[string]bool // решение ИИ или сертификата: true — российский
	syns      map[[12]byte]*synTrace
	inspected map[string]time.Time

	sem        chan struct{}
	inspectSem chan struct{}
	// open подменяется в тестах: сайт открывается по этому адресу?
	open func(ctx context.Context, d *Dispatcher, host string, ip [4]byte) (russian bool, err error)
}

var siteDNS = newSiteResolver()

func newSiteResolver() *siteResolver {
	return &siteResolver{
		choices: map[string]*siteChoice{}, bad: map[string]time.Time{}, races: map[string]*siteRace{},
		ips: map[[4]byte]*answeredIP{}, regions: map[string]bool{}, syns: map[[12]byte]*synTrace{},
		inspected: map[string]time.Time{}, sem: make(chan struct{}, 256), inspectSem: make(chan struct{}, 2),
		open: openSiteAt,
	}
}

// configure включает разбор DNS по сайтам.
func (r *siteResolver) configure(arg string) {
	arg = strings.TrimSpace(arg)
	r.mu.Lock()
	switch {
	case arg == "" || strings.EqualFold(arg, "operator"):
		r.arg, r.label, r.byServer = "custom:1.1.1.1,1.0.0.1", "DNS сервера", true
	case strings.EqualFold(arg, "auto"):
		r.arg, r.label = "", "Авто"
	default:
		r.arg, r.label = arg, goDNSLabel(arg)
	}
	auto, label := r.arg == "", r.label
	r.mu.Unlock()
	r.enabled.Store(true)
	if auto {
		log.Printf("[DNS] Авто: для каждого сайта выбирается DNS, с которым он открывается быстрее")
	} else {
		log.Printf("[DNS] Для всех сайтов и приложений: %s. Без автоматической замены", label)
	}
}

// setServerDNS принимает адреса из конфига сервера для режима «operator».
func (r *siteResolver) setServerDNS(csv string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if csv = strings.TrimSpace(csv); csv != "" && r.byServer {
		r.arg = "custom:" + csv
	}
}

func (r *siteResolver) russian(host string) bool {
	if isRussianDomain(host) {
		return true
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.regions[siteKey(host)]
}

// setRegion принимает решение ИИ приложения: «домен|ru» или «домен|foreign».
func (r *siteResolver) setRegion(line string) {
	host, region, ok := strings.Cut(line, "|")
	if host = normHost(host); !ok || host == "" || isRussianDomain(host) {
		return
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.regions) > siteMaxRemembered {
		clear(r.regions)
	}
	r.regions[siteKey(host)] = region == "ru"
}

// Обычные DNS отвечают настоящим адресом сайта, «открывающие» подставляют
// свой вход для закрытых по стране сервисов.
func isUnlockDNS(p string) bool { return p == "xbox" || p == "comss" }

func siteProviders(russian bool) []string {
	if russian {
		return []string{"yandex", "nsdi", "cloudflare", "google", "xbox", "comss"}
	}
	return []string{"cloudflare", "google", "yandex", "xbox", "comss"}
}

func (r *siteResolver) candidates(host string) []string {
	all := siteProviders(r.russian(host))
	site, now := siteKey(host), time.Now()
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []string
	for _, p := range all {
		if now.After(r.bad[site+"|"+p]) {
			out = append(out, p)
		}
	}
	if len(out) == 0 { // отказали все: начинаем сначала
		for _, p := range all {
			delete(r.bad, site+"|"+p)
		}
		return all
	}
	return out
}

func (r *siteResolver) markBad(host, provider string) {
	site := siteKey(host)
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.bad) > siteMaxRemembered {
		clear(r.bad)
	}
	r.bad[site+"|"+provider] = time.Now().Add(siteBadTTL)
	for _, key := range []string{host, site} {
		if c := r.choices[key]; c != nil && c.provider == provider {
			delete(r.choices, key)
		}
	}
}

// forget убирает из памяти DNS адрес, с которым сайт не открылся.
func (r *siteResolver) forget(d *Dispatcher, host, provider string) {
	if chain := d.getAppDNSChain(provider); chain != nil {
		chain.forget(host)
	}
}

// choice — запомненный DNS: сначала для самого домена, потом для сайта.
func (r *siteResolver) choice(host string) (provider string, recheck bool) {
	now := time.Now()
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, key := range []string{host, siteKey(host)} {
		c := r.choices[key]
		if c == nil {
			continue
		}
		if now.Before(c.until) {
			return c.provider, false
		}
		if !c.verified {
			delete(r.choices, key)
			continue
		}
		// Срок вышел: отвечаем прежним DNS, а проверку делаем в стороне.
		recheck = !c.checking
		c.checking = true
		return c.provider, recheck
	}
	return "", false
}

func (r *siteResolver) remember(host, provider string, verified bool) {
	ttl := siteUnverifiedTTL
	if verified {
		ttl = siteChoiceTTL
	}
	site, now := siteKey(host), time.Now()
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.choices) > siteMaxRemembered {
		for k, c := range r.choices {
			if now.After(c.until) {
				delete(r.choices, k)
			}
		}
		if len(r.choices) > siteMaxRemembered {
			clear(r.choices)
		}
	}
	key := host
	if c := r.choices[site]; c == nil || (verified && !c.verified) || c.provider == provider || host == site {
		key = site
	}
	r.choices[key] = &siteChoice{provider: provider, verified: verified, until: now.Add(ttl)}
}

// ask спрашивает один DNS. Повторный вопрос отвечает кэш цепочки.
func (r *siteResolver) ask(ctx context.Context, d *Dispatcher, provider string, query []byte) ([]byte, error) {
	chain := d.getAppDNSChain(provider)
	if chain == nil {
		return nil, errors.New("dns не настроен")
	}
	return chain.resolve(ctx, query)
}

// resolve возвращает ответ и DNS, который его дал.
func (r *siteResolver) resolve(d *Dispatcher, host string, qtype uint16, query []byte) ([]byte, string, error) {
	r.mu.Lock()
	fixed := r.arg
	r.mu.Unlock()
	if fixed != "" {
		ctx, cancel := context.WithTimeout(d.ctx, appDNSResolveTimeout)
		defer cancel()
		resp, err := r.ask(ctx, d, fixed, query)
		return resp, fixed, err
	}
	provider, recheck := r.choice(host)
	if provider != "" && recheck {
		go r.recheck(d, host, provider, query, qtype)
	}
	if qtype != 1 {
		return r.resolveOther(d, host, provider, query)
	}
	type result struct {
		resp []byte
		err  error
	}
	var chosen chan result
	var slow <-chan time.Time
	if provider != "" {
		chosen = make(chan result, 1)
		go func() {
			ctx, cancel := context.WithTimeout(d.ctx, siteOpenTimeout)
			defer cancel()
			resp, err := r.ask(ctx, d, provider, query)
			chosen <- result{resp, err}
		}()
		timer := time.NewTimer(siteChosenWait)
		defer timer.Stop()
		slow = timer.C
	}
	// Запомненный DNS отвечает первым. Замолчал или отказал: гонка всех,
	// и приложение получает тот ответ, который придёт раньше.
	var call *siteRace
	var raced <-chan struct{}
	startRace := func() {
		if call == nil {
			call = r.race(d, host, query)
			raced = call.done
		}
	}
	if provider == "" {
		startRace()
	}
	for {
		select {
		case res := <-chosen:
			chosen = nil
			if res.err == nil && isUsableDNSResponse(res.resp) {
				return res.resp, provider, nil
			}
			if res.err != nil && d.ctx.Err() == nil {
				r.markBad(host, provider)
				log.Printf("[DNS] %s: %s не ответил (%s), подбираю другой", siteKey(host), goDNSLabel(provider), shortDNSErr(res.err))
			}
			startRace()
		case <-slow:
			slow = nil
			startRace()
		case <-raced:
			return call.answer(query)
		case <-d.ctx.Done():
			return nil, "", d.ctx.Err()
		}
	}
}

func (c *siteRace) answer(query []byte) ([]byte, string, error) {
	if c.err != nil {
		return nil, "", c.err
	}
	out := append([]byte(nil), c.resp...)
	copy(out[:2], query[:2])
	return out, c.provider, nil
}

// resolveOther — запросы не на IPv4-адрес (AAAA, HTTPS, MX). Они идут в тот же
// DNS, что и адрес сайта: иначе подсказка из другого DNS увела бы мимо него.
func (r *siteResolver) resolveOther(d *Dispatcher, host, provider string, query []byte) ([]byte, string, error) {
	r.mu.Lock()
	call := r.races[host]
	r.mu.Unlock()
	if call != nil {
		select {
		case <-call.done:
		case <-time.After(siteOpenWait + 300*time.Millisecond):
		case <-d.ctx.Done():
			return nil, "", d.ctx.Err()
		}
	}
	order := r.candidates(host)
	if provider == "" {
		provider, _ = r.choice(host)
	}
	if provider != "" {
		order = append([]string{provider}, order...)
	} else if domainIn(geoLimitedDomains, host) {
		sort.SliceStable(order, func(i, j int) bool { return isUnlockDNS(order[i]) && !isUnlockDNS(order[j]) })
	}
	ctx, cancel := context.WithTimeout(d.ctx, siteRaceTimeout)
	defer cancel()
	var lastErr error
	for _, p := range order {
		step, stop := context.WithTimeout(ctx, 1500*time.Millisecond)
		resp, err := r.ask(step, d, p, query)
		stop()
		if err == nil {
			return resp, p, nil
		}
		lastErr = err
	}
	return nil, "", lastErr
}

type siteAnswer struct {
	provider string
	resp     []byte
	ip       [4]byte
	hasIP    bool
	ms       int64
	err      error
	opened   bool
	openEvt  bool
	russian  bool
}

// race — гонка всех DNS для сайта. Одновременные запросы одного домена ждут
// общий результат.
func (r *siteResolver) race(d *Dispatcher, host string, query []byte) *siteRace {
	r.mu.Lock()
	if call := r.races[host]; call != nil {
		r.mu.Unlock()
		return call
	}
	call := &siteRace{done: make(chan struct{})}
	r.races[host] = call
	r.mu.Unlock()
	go func() {
		finish := func(resp []byte, provider string, err error) {
			call.resp, call.provider, call.err = resp, provider, err
			r.mu.Lock()
			delete(r.races, host)
			r.mu.Unlock()
			close(call.done)
		}
		r.runRace(d, host, append([]byte(nil), query...), finish)
	}()
	return call
}

func (r *siteResolver) runRace(d *Dispatcher, host string, query []byte, finish func([]byte, string, error)) {
	ctx, cancel := context.WithTimeout(d.ctx, siteRaceTimeout)
	defer cancel()
	providers := r.candidates(host)
	geo := domainIn(geoLimitedDomains, host)
	started := time.Now()
	events := make(chan siteAnswer, len(providers)*2)

	// Один и тот же адрес от разных DNS проверяется один раз.
	type check struct {
		once    sync.Once
		err     error
		russian bool
	}
	var checksMu sync.Mutex
	checks := map[[4]byte]*check{}
	for _, p := range providers {
		go func() {
			resp, err := r.ask(ctx, d, p, query)
			a := siteAnswer{provider: p, resp: resp, err: err, ms: time.Since(started).Milliseconds()}
			if err == nil && isUsableDNSResponse(resp) {
				if ips := dnsIPv4Answers(resp); len(ips) > 0 {
					a.ip, a.hasIP = ips[0], true
				}
			}
			events <- a
			if !a.hasIP {
				return
			}
			checksMu.Lock()
			c := checks[a.ip]
			if c == nil {
				c = &check{}
				checks[a.ip] = c
			}
			checksMu.Unlock()
			c.once.Do(func() {
				openCtx, stop := context.WithTimeout(ctx, siteOpenTimeout)
				defer stop()
				c.russian, c.err = r.open(openCtx, d, host, a.ip)
			})
			a.openEvt, a.opened, a.err, a.russian = true, c.err == nil, c.err, c.russian
			a.ms = time.Since(started).Milliseconds()
			events <- a
		}()
	}

	left := len(providers)
	unresolved := map[bool]int{} // сколько DNS каждого вида ещё могут открыть сайт
	for _, p := range providers {
		unresolved[isUnlockDNS(p)]++
	}
	var usable, opened []siteAnswer
	var negative *siteAnswer
	var lastErr error
	answered, verified := "", false
	var deadline <-chan time.Time

	// pick — лучший из открывшихся. Для закрытых по стране сервисов вперёд идут
	// Xbox DNS и Comss, для остальных они нужны, только если обычные не открыли.
	pick := func(force bool) *siteAnswer {
		for _, unlock := range []bool{geo, !geo} {
			for i := range opened {
				if isUnlockDNS(opened[i].provider) == unlock {
					return &opened[i]
				}
			}
			if !force && unresolved[unlock] > 0 {
				return nil
			}
		}
		return nil
	}
	for left > 0 {
		force := false
		select {
		case a := <-events:
			unlock := isUnlockDNS(a.provider)
			switch {
			case a.openEvt:
				left--
				unresolved[unlock]--
				if a.opened {
					opened = append(opened, a)
				}
			case a.hasIP:
				usable = append(usable, a)
				if deadline == nil {
					timer := time.NewTimer(siteOpenWait)
					defer timer.Stop()
					deadline = timer.C
				}
			default:
				left--
				unresolved[unlock]--
				if a.err == nil && negative == nil {
					negative = &a
				} else if a.err != nil {
					lastErr = a.err
				}
			}
		case <-deadline:
			deadline, force = nil, true
		case <-ctx.Done():
			left, force = 0, true
		}
		if verified {
			continue
		}
		if best := pick(force || left == 0); best != nil {
			verified = true
			if best.russian && !isRussianDomain(host) {
				r.setRegion(host + "|ru")
			}
			r.remember(host, best.provider, true)
			r.logChoice(host, *best, usable, answered)
			if answered == "" {
				finish(best.resp, best.provider, nil)
			}
			answered = best.provider
			continue
		}
		if answered == "" && force && len(usable) > 0 {
			first := usable[0]
			for _, a := range usable {
				if isUnlockDNS(a.provider) == geo {
					first = a
					break
				}
			}
			r.remember(host, first.provider, false)
			finish(first.resp, first.provider, nil)
			answered = first.provider
		}
	}
	if answered == "" {
		switch {
		case len(usable) > 0:
			r.remember(host, usable[0].provider, false)
			finish(usable[0].resp, usable[0].provider, nil)
			log.Printf("[DNS] %s: адрес есть (%s), но веб-сайта по нему нет", host, goDNSLabel(usable[0].provider))
		case negative != nil:
			finish(negative.resp, negative.provider, nil) // такого домена нет ни в одном DNS
		default:
			if lastErr == nil {
				lastErr = errors.New("ни один DNS не ответил")
			}
			finish(nil, "", lastErr)
			log.Printf("[DNS] %s: ни один DNS не ответил (%s)", host, shortDNSErr(lastErr))
		}
		return
	}
	if verified && !r.isFixed() {
		r.inspect(d, host, answered, opened)
	}
}

func (r *siteResolver) isFixed() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.arg != ""
}

func (r *siteResolver) logChoice(host string, best siteAnswer, usable []siteAnswer, previous string) {
	region := "зарубежный"
	if r.russian(host) {
		region = "российский"
	}
	reason := "сайт открылся быстрее всех"
	if isUnlockDNS(best.provider) {
		reason = "с обычными DNS сайт не открылся"
		if domainIn(geoLimitedDomains, host) {
			reason = "сайт ограничен по стране"
		}
	}
	var others []string
	for _, a := range usable {
		if a.provider != best.provider {
			others = append(others, fmt.Sprintf("%s %d мс", goDNSLabel(a.provider), a.ms))
		}
	}
	text := fmt.Sprintf("[DNS] %s (%s): %s, %s, %d мс", host, region, goDNSLabel(best.provider), reason, best.ms)
	if len(others) > 0 {
		text += ". Ответ других: " + strings.Join(others, ", ")
	}
	if previous != "" && previous != best.provider {
		text += ". Сначала был " + goDNSLabel(previous)
	}
	log.Print(text)
}

// recheck проверяет запомненный DNS по истечении срока, не задерживая запрос.
func (r *siteResolver) recheck(d *Dispatcher, host, provider string, query []byte, qtype uint16) {
	if qtype != 1 {
		r.mu.Lock()
		for _, key := range []string{host, siteKey(host)} {
			if c := r.choices[key]; c != nil {
				c.checking = false
			}
		}
		r.mu.Unlock()
		return
	}
	ctx, cancel := context.WithTimeout(d.ctx, siteRaceTimeout)
	defer cancel()
	var err error
	for range 2 {
		var resp []byte
		if resp, err = r.ask(ctx, d, provider, query); err != nil {
			break
		}
		if ips := dnsIPv4Answers(resp); len(ips) > 0 {
			if _, err = r.open(ctx, d, host, ips[0]); err == nil {
				r.remember(host, provider, true)
				return
			}
		} else {
			err = errors.New("нет адреса")
		}
		// Адрес мог быть прошлым: спрашиваем DNS заново, прежде чем его менять.
		r.forget(d, host, provider)
	}
	if d.ctx.Err() != nil {
		return
	}
	r.markBad(host, provider)
	log.Printf("[DNS] %s: с %s сайт больше не открывается (%s), подбираю другой", host, goDNSLabel(provider), shortDNSErr(err))
	<-r.race(d, host, query).done
}

// noteAnswer запоминает, какому сайту и через какой DNS выдан адрес.
func (r *siteResolver) noteAnswer(host, provider string, ips [][4]byte) {
	now := time.Now()
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.ips) > siteMaxAnsweredIPs {
		for ip, a := range r.ips {
			if now.Sub(a.at) > 10*time.Minute {
				delete(r.ips, ip)
			}
		}
		if len(r.ips) > siteMaxAnsweredIPs {
			clear(r.ips)
		}
	}
	for _, ip := range ips {
		if old := r.ips[ip]; old != nil && siteKey(old.host) != siteKey(host) {
			old.shared, old.at = true, now
			old.host, old.provider = host, provider
			continue
		} else if old != nil {
			old.host, old.provider, old.at = host, provider, now
			continue
		}
		r.ips[ip] = &answeredIP{host: host, provider: provider, at: now}
	}
}

func (r *siteResolver) answered(ip [4]byte) (answeredIP, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if a := r.ips[ip]; a != nil {
		return *a, true
	}
	return answeredIP{}, false
}

// ownIPs — адреса, выданные только этому домену (не общий CDN).
func (r *siteResolver) ownIPs(host string) [][4]byte {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out [][4]byte
	for ip, a := range r.ips {
		if a.host == host && !a.shared {
			out = append(out, ip)
		}
	}
	return out
}

// noteSYN замечает, что приложение не может соединиться с выданным адресом.
// Приложение повторяет SYN само; лишнего трафика наблюдение не создаёт.
func (r *siteResolver) noteSYN(d *Dispatcher, pkt []byte, ihl int) {
	if pkt[ihl+13]&0x3f != 0x02 || r.isFixed() {
		return
	}
	var key [12]byte
	copy(key[:8], pkt[12:20])
	copy(key[8:], pkt[ihl:ihl+4])
	now := time.Now()
	down := d.stats.TotalBytesDown.Load()
	r.mu.Lock()
	t := r.syns[key]
	if t == nil || now.Sub(t.at) > 30*time.Second {
		if len(r.syns) > 4096 {
			clear(r.syns)
		}
		r.syns[key] = &synTrace{count: 1, at: now, down: down}
		r.mu.Unlock()
		return
	}
	t.count++
	// Туннель при этом должен работать: иначе виноват не DNS.
	if t.count != siteDeadSYNs || down-t.down < 2048 {
		r.mu.Unlock()
		return
	}
	a := r.ips[[4]byte(pkt[16:20])]
	if a == nil {
		r.mu.Unlock()
		return
	}
	host, provider := a.host, a.provider
	r.mu.Unlock()
	r.markBad(host, provider)
	r.forget(d, host, provider)
	log.Printf("[DNS] %s: адрес от %s не отвечает, подбираю другой DNS", host, goDNSLabel(provider))
	if query := buildDNSQuery(host, 1); query != nil {
		r.race(d, host, query)
	}
}

// lookup — IPv4-адрес сайта для собственных запросов клиента.
func (r *siteResolver) lookup(d *Dispatcher, host string) ([4]byte, error) {
	query := buildDNSQuery(host, 1)
	if query == nil {
		return [4]byte{}, errors.New("неверное имя")
	}
	resp, _, err := r.resolve(d, host, 1, query)
	if err != nil {
		return [4]byte{}, err
	}
	ips := dnsIPv4Answers(resp)
	if len(ips) == 0 {
		return [4]byte{}, errors.New("адреса нет")
	}
	return ips[0], nil
}

// dialTunnel открывает соединение через туннель, мимо DNS.
func (d *Dispatcher) dialTunnel(ctx context.Context, network, addr string) (net.Conn, error) {
	if d.appDNSDial != nil {
		return d.appDNSDial(ctx, network, addr, false)
	}
	proxy := d.httpProxy.Load()
	if proxy == nil || proxy.transport == nil || proxy.transport.DialContext == nil {
		return nil, errors.New("туннель ещё не готов")
	}
	return proxy.transport.DialContext(ctx, network, addr)
}

// openSiteAt проверяет, что по адресу отвечает именно этот сайт: соединение,
// TLS и имя в сертификате. Страница-заглушка такую проверку не проходит.
func openSiteAt(ctx context.Context, d *Dispatcher, host string, ip [4]byte) (bool, error) {
	addr := netip.AddrFrom4(ip).String()
	conn, err := d.dialTunnel(ctx, "tcp", net.JoinHostPort(addr, "443"))
	if err != nil {
		if ctx.Err() != nil {
			return false, err
		}
		plain, plainErr := d.dialTunnel(ctx, "tcp", net.JoinHostPort(addr, "80"))
		if plainErr != nil {
			return false, err
		}
		plain.Close()
		return false, nil
	}
	defer conn.Close()
	var leaf *x509.Certificate
	client := tls.Client(conn, &tls.Config{
		ServerName: host,
		// Цепочку проверит само приложение. Здесь нужно только имя: оно
		// отличает сайт от заглушки, а хранилище сертификатов может быть чужим.
		InsecureSkipVerify: true,
		VerifyConnection: func(state tls.ConnectionState) error {
			if len(state.PeerCertificates) == 0 {
				return errors.New("нет сертификата")
			}
			leaf = state.PeerCertificates[0]
			return leaf.VerifyHostname(host)
		},
	})
	if err := client.HandshakeContext(ctx); err != nil {
		return false, err
	}
	return certLooksRussian(leaf), nil
}

// certLooksRussian — собственный вывод о стране сайта, которого нет в списках.
func certLooksRussian(cert *x509.Certificate) bool {
	if cert == nil {
		return false
	}
	for _, names := range [][]string{cert.Subject.Country, cert.Issuer.Country} {
		for _, c := range names {
			if strings.EqualFold(c, "RU") {
				return true
			}
		}
	}
	ru := 0
	for _, name := range cert.DNSNames {
		if isRussianDomain(strings.TrimPrefix(name, "*.")) {
			ru++
		}
	}
	return ru > 0 && ru*2 >= len(cert.DNSNames)
}

// ─── Разбор DNS-сообщений ───

func buildDNSQuery(host string, qtype uint16) []byte {
	name, err := dnsmessage.NewName(normHost(host) + ".")
	if err != nil {
		return nil
	}
	msg := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: uint16(time.Now().UnixNano()), RecursionDesired: true},
		Questions: []dnsmessage.Question{{Name: name, Type: dnsmessage.Type(qtype), Class: dnsmessage.ClassINET}},
	}
	packed, err := msg.Pack()
	if err != nil {
		return nil
	}
	return packed
}

func dnsIPv4Answers(resp []byte) [][4]byte {
	ips, _ := dnsAnswers(resp)
	return ips
}

// dnsAnswers — адреса и цепочка CNAME из ответа.
func dnsAnswers(resp []byte) (ips [][4]byte, cnames []string) {
	var p dnsmessage.Parser
	if _, err := p.Start(resp); err != nil || p.SkipAllQuestions() != nil {
		return nil, nil
	}
	for {
		hdr, err := p.AnswerHeader()
		if err != nil {
			return ips, cnames
		}
		switch hdr.Type {
		case dnsmessage.TypeA:
			a, err := p.AResource()
			if err != nil {
				return ips, cnames
			}
			ips = append(ips, a.A)
		case dnsmessage.TypeCNAME:
			c, err := p.CNAMEResource()
			if err != nil {
				return ips, cnames
			}
			cnames = append(cnames, normHost(c.CNAME.String()))
		default:
			if p.SkipAnswer() != nil {
				return ips, cnames
			}
		}
	}
}

// clampDNSTTLs ограничивает срок, на который приложение запомнит адрес.
func clampDNSTTLs(msg []byte, limit uint32) {
	if len(msg) < 12 {
		return
	}
	off := 12
	for range int(binary.BigEndian.Uint16(msg[4:6])) {
		next, ok := skipDNSName(msg, off)
		if !ok || next+4 > len(msg) {
			return
		}
		off = next + 4
	}
	records := int(binary.BigEndian.Uint16(msg[6:8])) + int(binary.BigEndian.Uint16(msg[8:10])) + int(binary.BigEndian.Uint16(msg[10:12]))
	for range records {
		next, ok := skipDNSName(msg, off)
		if !ok || next+10 > len(msg) {
			return
		}
		// В служебной записи OPT на месте срока лежат флаги.
		if binary.BigEndian.Uint16(msg[next:]) != 41 && binary.BigEndian.Uint32(msg[next+4:]) > limit {
			binary.BigEndian.PutUint32(msg[next+4:], limit)
		}
		off = next + 10 + int(binary.BigEndian.Uint16(msg[next+8:]))
	}
}

// isUsableDNSResponse: ответ без ошибки и не заглушка 0.0.0.0 / 127.x.
func isUsableDNSResponse(resp []byte) bool {
	if len(resp) < 12 || resp[3]&0x0f != 0 {
		return false
	}
	return !isSuspiciousUDPDNSReply(resp)
}

// buildDNSStatusReply — ответ без записей: NXDOMAIN (3) или «записей нет» (0).
func buildDNSStatusReply(query []byte, rcode byte) []byte {
	end, ok := skipDNSName(query, 12)
	if !ok || end+4 > len(query) {
		return nil
	}
	resp := append([]byte(nil), query[:end+4]...)
	resp[2] = 0x80 | resp[2]&0x01
	resp[3] = 0x80 | rcode
	copy(resp[6:12], []byte{0, 0, 0, 0, 0, 0})
	return resp
}

// buildDNSAddressReply — ответ с одним адресом.
func buildDNSAddressReply(query []byte, ip [4]byte, ttl uint32) []byte {
	resp := buildDNSStatusReply(query, 0)
	if resp == nil {
		return nil
	}
	resp[7] = 1
	resp = append(resp, 0xc0, 0x0c, 0, 1, 0, 1)
	resp = binary.BigEndian.AppendUint32(resp, ttl)
	resp = append(resp, 0, 4)
	return append(resp, ip[:]...)
}

// ─── Пакеты из TUN ───

// handleSiteDNS обрабатывает DNS-запрос приложения. false — разбор по сайтам
// выключен, пакет идёт прежним путём.
func (d *Dispatcher) handleSiteDNS(raw []byte) bool {
	r := siteDNS
	if !r.enabled.Load() || d.tunFile == nil {
		return false
	}
	pkt := append([]byte(nil), raw...)
	select {
	case r.sem <- struct{}{}:
	default:
		if p := buildDNSServFailPacket(pkt); p != nil {
			_, _ = d.tunFile.Write(p)
		}
		return true
	}
	d.stats.TotalBytesUp.Add(int64(len(pkt)))
	d.tunReadCount.Add(1)
	d.wg.Add(1)
	go func() {
		defer func() {
			<-r.sem
			d.wg.Done()
		}()
		reply := d.answerSiteDNS(pkt)
		if d.ctx.Err() != nil {
			return
		}
		if reply == nil {
			if p := buildDNSServFailPacket(pkt); p != nil {
				_, _ = d.tunFile.Write(p)
			}
			return
		}
		for _, p := range d.wrapDNSReplyPackets(pkt, reply) {
			_, _ = d.tunFile.Write(p)
			d.stats.TotalBytesDown.Add(int64(len(p)))
		}
	}()
	return true
}

func (d *Dispatcher) answerSiteDNS(pkt []byte) []byte {
	query := pkt[28:]
	host := extractDNSQueryDomain(pkt)
	end, ok := skipDNSName(query, 12)
	if !ok || end+4 > len(query) {
		return nil
	}
	qtype := binary.BigEndian.Uint16(query[end:])
	filter := adFilter
	filtering := filter != nil && filter.refresh()
	wants := func() bool { return !filter.perApp || filter.ownerWantsFilter(d.ctx, pkt) }

	if phishing.check(host) {
		return buildDNSStatusReply(query, 3)
	}
	reason := ""
	if filtering {
		reason = adWatch.reason(filter, host)
	}
	observeSmartAIDNS(pkt, reason != "")
	if reason != "" && wants() {
		adWatch.logBlocked(host, reason)
		adWatch.noteAdQuery()
		return buildDNSStatusReply(query, 3)
	}
	if videoAds.wants(host) {
		if qtype != 1 {
			return buildDNSStatusReply(query, 0)
		}
		return buildDNSAddressReply(query, videoAds.addressFor(host), 10)
	}
	resp, provider, err := siteDNS.resolve(d, host, qtype, query)
	if err != nil {
		if d.ctx.Err() == nil {
			noteAppDNSFallback(fmt.Sprintf("%s: %s не ответил (%s)", host, goDNSLabel(provider), shortDNSErr(err)))
		}
		return nil
	}
	ips, cnames := dnsAnswers(resp)
	if filtering {
		if reason := adWatch.cnameReason(filter, host, cnames); reason != "" && wants() {
			adWatch.learn(host, reason)
			adWatch.logBlocked(host, reason)
			return buildDNSStatusReply(query, 3)
		}
		adWatch.noteQuery(d, filter, host)
	}
	siteDNS.noteAnswer(host, provider, ips)
	if filtering && qtype == 1 && len(ips) > 0 && siteDNS.isFixed() {
		go siteDNS.inspect(d, host, provider, []siteAnswer{{provider: provider, ip: ips[0]}})
	}
	siteRoutes.noteAnswer(host, ips)
	out := append([]byte(nil), resp...)
	clampDNSTTLs(out, siteAnswerTTL)
	return out
}

func (d *Dispatcher) wrapDNSReplyPackets(queryPkt, resp []byte) [][]byte {
	mtu := int(d.tunMTU.Load())
	if mtu <= 0 {
		mtu = appDNSDefaultMTU
	}
	return buildDNSReplyPackets(queryPkt, resp, min(1472, max(512, mtu-28)))
}

// handleSitePacket смотрит на обычный пакет приложения. true — пакет обработан
// здесь (реклама или служебный адрес) и в туннель не идёт.
func (d *Dispatcher) handleSitePacket(pkt []byte) bool {
	if !siteDNS.enabled.Load() || len(pkt) < 28 || pkt[0]>>4 != 4 {
		return false
	}
	ihl := int(pkt[0]&0x0f) * 4
	proto := pkt[9]
	if ihl < 20 {
		return false
	}
	if pkt[16] == 198 && pkt[17] == 18 { // служебные адреса клиента
		if videoAds.inject(d, pkt) {
			return true
		}
		d.rejectTCP(pkt)
		return true
	}
	// Непервый фрагмент портов не содержит.
	if pkt[6]&0x1f != 0 || pkt[7] != 0 || proto != 6 || len(pkt) < ihl+20 {
		return proto == 17 && adWatch.blockedIP([4]byte(pkt[16:20]))
	}
	if adWatch.blockedIP([4]byte(pkt[16:20])) {
		d.rejectTCP(pkt)
		return true
	}
	if pkt[ihl+13]&0x02 != 0 {
		siteDNS.noteSYN(d, pkt, ihl)
		return false
	}
	// Приложение со своим DNS мимо фильтра: реклама видна по имени в TLS.
	filter := adFilter
	if filter == nil || filter.perApp {
		return false
	}
	if off := ihl + int(pkt[ihl+12]>>4)*4; off+6 < len(pkt) && pkt[off] == 0x16 && filter.refresh() {
		if host := extractTLSSNI(pkt); host != "" {
			if reason := adWatch.reason(filter, host); reason != "" {
				adWatch.logBlocked(host, reason)
				d.rejectTCP(pkt)
				return true
			}
		}
	}
	return false
}

// rejectTCP сразу закрывает соединение приложения, чтобы оно не ждало таймаута.
func (d *Dispatcher) rejectTCP(pkt []byte) {
	if reset := buildTCPReset(pkt); reset != nil && d.tunFile != nil {
		_, _ = d.tunFile.Write(reset)
	}
}

func buildTCPReset(pkt []byte) []byte {
	if len(pkt) < 40 || pkt[0]>>4 != 4 || pkt[9] != 6 {
		return nil
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl+20 || pkt[ihl+13]&0x04 != 0 {
		return nil
	}
	dataOff := int(pkt[ihl+12]>>4) * 4
	if dataOff < 20 || len(pkt) < ihl+dataOff {
		return nil
	}
	out := make([]byte, 40)
	out[0], out[8], out[9] = 0x45, 64, 6
	binary.BigEndian.PutUint16(out[2:], 40)
	copy(out[12:16], pkt[16:20])
	copy(out[16:20], pkt[12:16])
	binary.BigEndian.PutUint16(out[10:], ipChecksum(out[:20]))
	tcp := out[20:]
	copy(tcp[0:2], pkt[ihl+2:ihl+4])
	copy(tcp[2:4], pkt[ihl:ihl+2])
	flags := pkt[ihl+13]
	if flags&0x10 != 0 {
		copy(tcp[4:8], pkt[ihl+8:ihl+12])
	}
	next := binary.BigEndian.Uint32(pkt[ihl+4:]) + uint32(len(pkt)-ihl-dataOff)
	if flags&0x03 != 0 { // SYN и FIN занимают по одному номеру
		next++
	}
	binary.BigEndian.PutUint32(tcp[8:], next)
	tcp[12], tcp[13] = 0x50, 0x14 // RST+ACK
	pseudo := make([]byte, 0, 32)
	pseudo = append(pseudo, out[12:20]...)
	pseudo = append(pseudo, 0, 6, 0, 20)
	pseudo = append(pseudo, tcp...)
	binary.BigEndian.PutUint16(tcp[16:], ipChecksum(pseudo))
	return out
}
