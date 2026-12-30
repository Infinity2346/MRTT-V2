package main

// Распознавание рекламы сверх списков.
//
// Наверняка рекламой считается домен из списка, корень известной рекламной
// сети и домен, который через CNAME ведёт на такую сеть. Остальные признаки
// по отдельности ничего не доказывают, поэтому домен блокируется, только когда
// сошлись хотя бы два: говорящее имя, файл sellers.json (его публикуют
// рекламные биржи), упоминание в ads.txt открытого сайта, вызов с разных сайтов
// вслед за рекламой.
//
// ads.txt и код главной страницы показывают, что реклама на сайте есть, ещё до
// того, как она загрузилась.

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var adNetworkRoots = []string{
	"doubleclick.net", "googlesyndication.com", "googleadservices.com", "2mdn.net", "adnxs.com",
	"criteo.com", "criteo.net", "taboola.com", "outbrain.com", "pubmatic.com", "rubiconproject.com",
	"openx.net", "casalemedia.com", "smartadserver.com", "yieldmo.com", "sharethrough.com",
	"mgid.com", "revcontent.com", "popads.net", "propellerads.com", "exoclick.com", "juicyads.com",
	"trafficjunky.com", "trafficjunky.net", "adsterra.com", "hilltopads.net", "clickadu.com",
	"onclickads.net", "adriver.ru", "adfox.ru", "adfox.yandex.ru", "begun.ru", "marketgid.com",
	"directadvert.ru", "lentainform.com", "an.yandex.ru",
	"r.mradx.net", "unityads.unity3d.com", "applovin.com", "vungle.com", "ironsrc.com",
	"inmobi.com", "chartboost.com", "startappservice.com", "amazon-adsystem.com", "moatads.com",
	"adsrvr.org", "bidswitch.net", "adform.net", "adcolony.com", "betweendigital.com", "buzzoola.com",
	"relap.io", "otm-r.com", "hybrid.ai", "digitaltarget.ru", "adhigh.net", "videonow.ru", "kadam.net",
	"teads.tv", "spotxchange.com", "springserve.com", "3lift.com", "media.net", "gumgum.com",
}

// Сайты и CDN, которые нельзя закрыть по догадке: на них живёт и содержимое.
var adNeverGuess = []string{
	"google.com", "googleapis.com", "gstatic.com", "googlevideo.com", "ytimg.com", "ggpht.com",
	"googleusercontent.com", "youtube.com", "yandex.ru", "yandex.net", "yastatic.net", "ya.ru",
	"vk.com", "vk.ru", "userapi.com", "mail.ru", "imgsmail.ru", "ok.ru", "okcdn.ru", "mycdn.me",
	"max.ru", "cloudflare.com", "cloudfront.net", "akamaized.net", "akamai.net", "akamaihd.net",
	"fastly.net", "jsdelivr.net", "unpkg.com", "amazonaws.com", "azureedge.net", "windows.net",
	"microsoft.com", "apple.com", "icloud.com", "facebook.com", "fbcdn.net", "instagram.com",
	"whatsapp.net", "telegram.org", "t.me", "twimg.com", "x.com", "github.com", "githubusercontent.com",
	"wbstatic.net", "wbbasket.ru", "ozon.ru", "ozonusercontent.com", "sberbank.ru", "gosuslugi.ru",
	"kodik.info", "kodikplayer.com", "kodik-storage.com", "kodik-cdn.com", "solodcdn.com", "aniqit.com",
	"yahoo.com", "yimg.com", "aol.com", "amazon.com", "media-amazon.com", "dailymotion.com", "dmcdn.net",
	"vimeo.com", "vimeocdn.com", "twitch.tv", "rambler.ru", "sape.ru", "samsung.com", "xiaomi.com",
	"zerocdn.com", "rutube.ru", "dzen.ru", "avito.ru", "avito.st", "reddit.com", "tiktok.com", "tiktokcdn.com",
}

var (
	adLabel    = regexp.MustCompile(`^(ads?|adv|adserv(er|ice|ing)?|adsystem|adx|pagead\d*|rtb|ssp|dsp|vast|vpaid|vmap|banners?|advert(s|ising)?|reklama|popunder|preroll|adclick|adstat)\d*$`)
	adStem     = regexp.MustCompile(`adserv|adtrack|adclick|adnetwork|adsystem|adexchange|admedia|adtech|popunder|clickunder|clicktrack|retarget|prebid|monetiz|syndicat|outstream|interstitial|preroll|trafficjunk|(^|[-.])(rtb|ssp|dsp|vast|vpaid|adx)([-.]|\d)`)
	adOddZones = map[string]bool{"xyz": true, "top": true, "click": true, "bid": true, "ads": true, "promo": true, "club": true, "online": true, "site": true, "live": true, "pro": true, "space": true, "fun": true}
	adPageCode = []struct{ sign, name string }{
		{"adsbygoogle", "Google AdSense"}, {"googletag.cmd", "Google Ad Manager"},
		{"yandex.ru/ads/", "Реклама Яндекса"}, {"yandex_context_callbacks", "Реклама Яндекса"},
		{"yacontextcb", "Реклама Яндекса"}, {"adfox", "AdFox"}, {"pbjs.que", "Prebid"},
		{"adriver", "AdRiver"}, {"buzzoola", "Buzzoola"}, {"taboola", "Taboola"}, {"outbrain", "Outbrain"},
		{"mgid.com", "MGID"}, {"propellerads", "PropellerAds"}, {"popads.net", "PopAds"},
		{"betweendigital", "Between Digital"}, {"trafficjunky", "TrafficJunky"},
	}
)

type adSuspect struct {
	pages    map[string]bool // с каких сайтов вызывался
	nearAds  int             // сколько раз сразу после рекламы
	sellers  bool
	probed   bool
	listedBy string // сайт, в чьём ads.txt назван
}

type adWatcher struct {
	mu       sync.Mutex
	learned  map[string]string // домен → причина
	logged   map[string]bool
	suspects map[string]*adSuspect
	adsTxt   map[string]string // рекламная система → сайт, который её назвал
	pagesAds map[string]bool   // сайты, где реклама уже найдена

	page      string
	opened    map[string]bool // сайты, которые открывал пользователь
	lastQuery time.Time
	lastAd    time.Time

	ipsOn atomic.Bool
	ips   map[[4]byte]bool

	probeSem chan struct{}
	onFound  func(host, reason string) // приложению; подменяется в тестах
	fetch    func(ctx context.Context, d *Dispatcher, url string, ip [4]byte, limit int64) (int, []byte, error)
}

var adWatch = newAdWatcher()

func newAdWatcher() *adWatcher {
	return &adWatcher{
		learned: map[string]string{}, opened: map[string]bool{}, logged: map[string]bool{}, suspects: map[string]*adSuspect{},
		adsTxt: map[string]string{}, pagesAds: map[string]bool{}, ips: map[[4]byte]bool{},
		probeSem: make(chan struct{}, 2), fetch: fetchSite,
		onFound: func(host, reason string) {
			fmt.Printf("MRTT_AD_FOUND|%s|%s\n", host, strings.ReplaceAll(reason, "|", "/"))
		},
	}
}

func (f *AdFilter) listed(host string) bool {
	f.mu.RLock()
	defer f.mu.RUnlock()
	return f.rules.matches(host)
}

func (f *AdFilter) allowed(host string) bool {
	f.mu.RLock()
	defer f.mu.RUnlock()
	return len(f.rules.allow) > 0 && adSuffixIn(f.rules.allow, host)
}

// reason — почему домен закрыт; пусто, если открыт.
func (w *adWatcher) reason(filter *AdFilter, host string) string {
	if host == "" || filter.allowed(host) {
		return ""
	}
	if filter.listed(host) {
		return "есть в списках"
	}
	if domainIn(adNetworkRoots, host) {
		return "известная рекламная сеть"
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.learned[host]
}

// cnameReason ловит рекламу, спрятанную под поддомен самого сайта.
func (w *adWatcher) cnameReason(filter *AdFilter, host string, cnames []string) string {
	if filter.allowed(host) {
		return ""
	}
	for _, name := range cnames {
		if domainIn(adNetworkRoots, name) || (filter.listed(name) && !filter.allowed(name)) {
			return "под этим именем скрыта рекламная сеть " + name
		}
	}
	return ""
}

func (w *adWatcher) learn(host, reason string) {
	w.mu.Lock()
	if w.learned[host] != "" {
		w.mu.Unlock()
		return
	}
	if len(w.learned) >= 4096 {
		clear(w.learned)
	}
	w.learned[host] = reason
	w.mu.Unlock()
	// Реклама могла уже загрузиться: закрываем её открытые соединения. Адреса
	// общих CDN не трогаем, на них живут и другие сайты.
	if ips := siteDNS.ownIPs(host); len(ips) > 0 {
		w.mu.Lock()
		if len(w.ips) > 4096 {
			clear(w.ips)
		}
		for _, ip := range ips {
			w.ips[ip] = true
		}
		w.mu.Unlock()
		w.ipsOn.Store(true)
	}
	w.onFound(host, reason)
}

func (w *adWatcher) blockedIP(ip [4]byte) bool {
	if !w.ipsOn.Load() || adFilter == nil || adFilter.disabled.Load() || adFilter.perApp {
		return false
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.ips[ip]
}

func (w *adWatcher) logBlocked(host, reason string) {
	w.mu.Lock()
	seen := w.logged[host]
	if len(w.logged) > 4096 {
		clear(w.logged)
	}
	w.logged[host] = true
	w.mu.Unlock()
	if !seen {
		log.Printf("[РЕКЛАМА] Закрыто: %s (%s)", host, reason)
	}
}

func (w *adWatcher) noteAdQuery() {
	w.mu.Lock()
	w.lastAd = time.Now()
	w.mu.Unlock()
}

// nameSign — насколько имя похоже на рекламное.
func adNameSign(host string) (score int, sign string) {
	labels := strings.Split(host, ".")
	for _, label := range labels[:max(0, len(labels)-2)] {
		if adLabel.MatchString(label) {
			return 50, "рекламное имя «" + label + "»"
		}
	}
	if m := adStem.FindString(host); m != "" {
		score, sign = 35, "рекламное имя"
	}
	return score, sign
}

// noteQuery копит признаки для домена, которого нет в списках.
func (w *adWatcher) noteQuery(d *Dispatcher, filter *AdFilter, host string) {
	now := time.Now()
	site := siteKey(host)
	w.mu.Lock()
	quiet := now.Sub(w.lastQuery) > 1500*time.Millisecond
	w.lastQuery = now
	nameScore, _ := adNameSign(host)
	// Первый запрос после паузы — это открытый сайт, следующие — его части.
	if quiet && nameScore == 0 {
		w.page = site
		if len(w.opened) > 4096 {
			clear(w.opened)
		}
		w.opened[site] = true
	}
	page := w.page
	if page == "" || page == site || domainIn(adNeverGuess, host) || filter.allowed(host) {
		w.mu.Unlock()
		return
	}
	s := w.suspects[host]
	if s == nil {
		if len(w.suspects) > 4096 {
			clear(w.suspects)
		}
		s = &adSuspect{pages: map[string]bool{}}
		w.suspects[host] = s
	}
	if len(s.pages) < 8 {
		s.pages[page] = true
	}
	if now.Sub(w.lastAd) < 1500*time.Millisecond {
		s.nearAds++
	}
	if s.listedBy == "" {
		s.listedBy = w.adsTxt[site]
	}
	score, signs := w.scoreLocked(host, s)
	sure := w.sureLocked(host, score, signs)
	needProbe := !s.probed && signs >= 1 && !sure
	if needProbe {
		s.probed = true
	}
	reason := w.reasonLocked(host, s)
	w.mu.Unlock()
	if sure {
		w.learn(host, reason)
		return
	}
	if needProbe {
		go w.probeSellers(d, host, site)
	}
}

func (w *adWatcher) scoreLocked(host string, s *adSuspect) (score, signs int) {
	add := func(n int) { score += n; signs++ }
	if n, _ := adNameSign(host); n > 0 {
		add(n)
	}
	if s.sellers {
		add(45)
	}
	if s.listedBy != "" {
		add(45)
	}
	if len(s.pages) >= 3 && s.nearAds >= 3 {
		add(35)
	}
	// Дешёвая зона сама по себе ничего не значит и отдельным признаком не считается.
	if i := strings.LastIndexByte(host, '.'); signs > 0 && adOddZones[host[i+1:]] {
		score += 10
	}
	return score, signs
}

// sureLocked решает, хватает ли признаков. Крупный сайт тоже может продавать
// рекламу и быть назван в ads.txt, поэтому без рекламного имени нужны все три
// остальных признака, а сайты, которые открывал сам пользователь, не трогаем.
func (w *adWatcher) sureLocked(host string, score, signs int) bool {
	if name, _ := adNameSign(host); name > 0 {
		return score >= 80 && signs >= 2
	}
	return signs >= 3 && !w.opened[siteKey(host)]
}

func (w *adWatcher) reasonLocked(host string, s *adSuspect) string {
	var signs []string
	if _, sign := adNameSign(host); sign != "" {
		signs = append(signs, sign)
	}
	if s.sellers {
		signs = append(signs, "публикует sellers.json рекламной биржи")
	}
	if s.listedBy != "" {
		signs = append(signs, "назван рекламной системой в ads.txt "+s.listedBy)
	}
	if len(s.pages) >= 3 && s.nearAds >= 3 {
		signs = append(signs, fmt.Sprintf("вызывается с разных сайтов (%d) вместе с рекламой", len(s.pages)))
	}
	return strings.Join(signs, "; ")
}

// probeSellers проверяет, что домен принадлежит рекламной бирже.
func (w *adWatcher) probeSellers(d *Dispatcher, host, site string) {
	select {
	case w.probeSem <- struct{}{}:
		defer func() { <-w.probeSem }()
	case <-d.ctx.Done():
		return
	}
	ctx, cancel := context.WithTimeout(d.ctx, 8*time.Second)
	defer cancel()
	ip, err := siteDNS.lookup(d, site)
	if err != nil {
		return
	}
	status, body, err := w.fetch(ctx, d, "https://"+site+"/sellers.json", ip, 64<<10)
	if err != nil || status != http.StatusOK {
		return
	}
	compact := strings.Join(strings.Fields(string(body)), "")
	if !strings.HasPrefix(compact, "{") || !strings.Contains(compact, `"sellers":[`) {
		return
	}
	w.mu.Lock()
	s := w.suspects[host]
	if s == nil {
		w.mu.Unlock()
		return
	}
	s.sellers = true
	score, signs := w.scoreLocked(host, s)
	sure := w.sureLocked(host, score, signs)
	reason := w.reasonLocked(host, s)
	w.mu.Unlock()
	if sure {
		w.learn(host, reason)
		w.logBlocked(host, reason)
	}
}

// parseAdsTxt — рекламные системы, которым сайт продаёт места.
func parseAdsTxt(body []byte) []string {
	var out []string
	seen := map[string]bool{}
	scanner := bufio.NewScanner(bytes.NewReader(body))
	for scanner.Scan() {
		line, _, _ := strings.Cut(scanner.Text(), "#")
		fields := strings.Split(line, ",")
		if len(fields) < 3 {
			continue
		}
		kind := strings.ToUpper(strings.TrimSpace(fields[2]))
		system := normHost(fields[0])
		if (kind != "DIRECT" && kind != "RESELLER") || !strings.Contains(system, ".") || strings.ContainsAny(system, " <>/") || seen[system] {
			continue
		}
		seen[system] = true
		out = append(out, system)
	}
	return out
}

// notePage разбирает главную страницу и ads.txt открытого сайта.
func (w *adWatcher) notePage(d *Dispatcher, site string, ip [4]byte, page []byte) {
	w.mu.Lock()
	done := w.pagesAds[site]
	w.pagesAds[site] = true
	w.mu.Unlock()
	if done {
		return
	}
	var found []string
	seen := map[string]bool{}
	lower := bytes.ToLower(page)
	for _, code := range adPageCode {
		if !seen[code.name] && bytes.Contains(lower, []byte(code.sign)) {
			seen[code.name] = true
			found = append(found, code.name)
		}
	}
	ctx, cancel := context.WithTimeout(d.ctx, 8*time.Second)
	defer cancel()
	var systems []string
	if status, body, err := w.fetch(ctx, d, "https://"+site+"/ads.txt", ip, 256<<10); err == nil && status == http.StatusOK {
		systems = parseAdsTxt(body)
	}
	if len(systems) > 0 {
		w.mu.Lock()
		if len(w.adsTxt) > 4096 {
			clear(w.adsTxt)
		}
		for _, system := range systems {
			w.adsTxt[siteKey(system)] = site
		}
		w.mu.Unlock()
		found = append(found, fmt.Sprintf("ads.txt, рекламных систем: %d", len(systems)))
	}
	if len(found) > 0 {
		log.Printf("[РЕКЛАМА] %s: на сайте есть реклама (%s). Закрываю её при первом обращении", site, strings.Join(found, "; "))
	}
}

// inspect открывает главную страницу сайта один раз: проверяет, не отказывает
// ли сайт по стране, и есть ли на нём реклама.
func (r *siteResolver) inspect(d *Dispatcher, host, provider string, opened []siteAnswer) {
	site := siteKey(host)
	if (host != site && host != "www."+site) || domainIn(adNetworkRoots, host) {
		return
	}
	now := time.Now()
	r.mu.Lock()
	if now.Before(r.inspected[site]) {
		r.mu.Unlock()
		return
	}
	if len(r.inspected) > siteMaxRemembered {
		clear(r.inspected)
	}
	r.inspected[site] = now.Add(6 * time.Hour)
	r.mu.Unlock()

	filtering := adFilter != nil && !adFilter.disabled.Load()
	russian := r.russian(host)
	if russian && !filtering {
		return
	}
	select {
	case r.inspectSem <- struct{}{}:
		defer func() { <-r.inspectSem }()
	case <-d.ctx.Done():
		return
	}
	ctx, cancel := context.WithTimeout(d.ctx, 10*time.Second)
	defer cancel()
	var current [4]byte
	for _, a := range opened {
		if a.provider == provider {
			current = a.ip
		}
	}
	status, page, err := adWatch.fetch(ctx, d, "https://"+host+"/", current, 256<<10)
	if err != nil {
		return
	}
	if !russian && (status == http.StatusForbidden || status == http.StatusUnavailableForLegalReasons) {
		tried := map[[4]byte]bool{current: true}
		for _, a := range opened {
			if tried[a.ip] {
				continue
			}
			tried[a.ip] = true
			other, body, err := adWatch.fetch(ctx, d, "https://"+host+"/", a.ip, 256<<10)
			if err != nil || other >= 400 {
				continue
			}
			r.markBad(host, provider)
			r.remember(host, a.provider, true)
			log.Printf("[DNS] %s: с %s сайт отказал (HTTP %d), с %s открылся. Переключаю", host, goDNSLabel(provider), status, goDNSLabel(a.provider))
			page, current = body, a.ip
			break
		}
	}
	if filtering {
		adWatch.notePage(d, site, current, page)
	}
}

// fetchSite загружает страницу через туннель по заданному адресу.
func fetchSite(ctx context.Context, d *Dispatcher, url string, ip [4]byte, limit int64) (int, []byte, error) {
	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			_, port, err := net.SplitHostPort(addr)
			if err != nil {
				return nil, err
			}
			return d.dialTunnel(ctx, network, net.JoinHostPort(netip.AddrFrom4(ip).String(), port))
		},
		TLSClientConfig:   &tls.Config{InsecureSkipVerify: true}, // читаем только открытую страницу, ничего не передаём
		DisableKeepAlives: true,
	}
	client := &http.Client{Transport: transport, CheckRedirect: func(next *http.Request, via []*http.Request) error {
		// Соединение идёт на заданный адрес, поэтому переходы только внутри сайта.
		if len(via) > 3 || siteKey(next.URL.Hostname()) != siteKey(via[0].URL.Hostname()) {
			return http.ErrUseLastResponse
		}
		return nil
	}}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36")
	req.Header.Set("Accept", "text/html,application/json,text/plain,*/*")
	req.Header.Set("Accept-Language", "ru,en;q=0.8")
	resp, err := client.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, limit))
	return resp.StatusCode, body, err
}
