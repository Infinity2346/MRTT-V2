package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type turnBinding struct {
	mu            sync.Mutex
	provider      string
	endpoint      string
	relayEndpoint string
	beaconURL     string
	beaconKey     string
	grant         string
	altProvider   string
	altGrant      string
	// alt2 — третий сервис режима VK + MAX + OK (Beta).
	alt2Provider string
	alt2Grant    string
	// alt3 — четвёртый сервис конфига, появился вместе с WB Chat.
	alt3Provider string
	alt3Grant    string
	// relayPeers — для кредов WB: каналы сервера на том же TURN, см. binding_wb.go.
	relayPeers map[string][]*net.UDPAddr
	// pinned — сервис выбран на телефоне и отличается от выбранного на сервере.
	pinned             bool
	bothMode           bool // воркеры берутся сразу у нескольких сервисов
	allMode            bool // у всех трёх, а не только у VK и MAX
	peer               string
	callSession        string
	lastSyncKey        string
	client             *http.Client
	relayClient        *http.Client
	tp                 *TurnParams
	peerAddr           *net.UDPAddr
	directBlockedUntil time.Time
	// dns, when the config has a DNS tunnel, carries every binding request:
	// on whitelisted networks the VPS is never reachable over HTTPS directly.
	dns *dnsTunnel

	requestSlot  chan struct{}
	leases       [maxVKCallSlots]bindingLeaseCache
	served       [maxVKCallSlots]atomic.Pointer[servedSlot] // кто выдал TURN группе
	callSlots    atomic.Int32
	vkCallSlots  atomic.Int32
	maxCallSlots atomic.Int32
	okCallSlots  atomic.Int32
	workers      bindingClientBudget
	allocateOnce sync.Once
	allocateTick <-chan time.Time
}

const maxVKCallSlots = 100 / workersPerGroup

type bindingLeaseCache struct {
	mu           sync.Mutex
	recent       Credentials
	reuseUntil   time.Time
	refreshUntil time.Time
	refreshErr   error
	busyUntil    time.Time
	busyErr      error
	inFlight     chan struct{}
}

var activeTurnBinding *turnBinding

var servedProviderLogMu sync.Mutex
var servedProviderLogged = map[string]bool{}

func providerDisplayName(p string) string {
	switch p {
	case "vk":
		return "VK"
	case "max":
		return "MAX"
	case "ok":
		return "OK (Beta)"
	case "wb":
		return "WB не работает"
	case "both":
		return "VK + MAX"
	case "all":
		return "VK + MAX + OK (Beta)"
	}
	return strings.ToUpper(p)
}

// logServedProvider пишет в лог, какой сервис реально выдал TURN (по одному разу на сервис),
// и предупреждает, если сервер выдал не тот сервис, который запрашивал клиент.
func logServedProvider(served, requested, serverDefault string, bound []string) {
	servedProviderLogMu.Lock()
	first := !servedProviderLogged[served]
	servedProviderLogged[served] = true
	servedProviderLogMu.Unlock()
	if first {
		names := make([]string, 0, len(bound))
		for _, p := range bound {
			names = append(names, providerDisplayName(p))
		}
		log.Printf("[ПРИВЯЗКА] TURN выдан сервисом %s (по умолчанию на сервере: %s, привязано: %s)",
			providerDisplayName(served), providerDisplayName(serverDefault), strings.Join(names, ", "))
		if requested != "" && requested != served {
			log.Printf("[ПРИВЯЗКА] Запрошен %s, но сервер выдал %s — клиент переключился на сервис сервера",
				providerDisplayName(requested), providerDisplayName(served))
		}
	}
}

var errBindingBusy = errors.New("сервер привязки TURN временно занят")

func loadTurnBinding(peer string, networkDNS []string) (*turnBinding, error) {
	provider := os.Getenv("MRTT_BINDING_PROVIDER")
	endpoint := os.Getenv("MRTT_BINDING_URL")
	grant := os.Getenv("MRTT_BINDING_GRANT")
	os.Unsetenv("MRTT_BINDING_GRANT")
	if provider == "" && endpoint == "" && grant == "" {
		return nil, nil
	}
	parsed, err := url.Parse(endpoint)
	secret, decodeErr := base64.RawURLEncoding.Strict().DecodeString(grant)
	if !validServiceName(provider) || err != nil ||
		parsed.Scheme != "https" || parsed.Hostname() == "" || parsed.User != nil ||
		parsed.Path != "/api/turn-binding" || parsed.RawQuery != "" || parsed.Fragment != "" ||
		decodeErr != nil || len(secret) != 32 || peer == "" {
		return nil, errors.New("неверная конфигурация серверной привязки TURN")
	}
	client := &http.Client{
		Timeout:       30 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	if pin := os.Getenv("MRTT_BINDING_PIN"); pin != "" {
		digest, err := base64.StdEncoding.Strict().DecodeString(strings.TrimPrefix(pin, "sha256/"))
		if !strings.HasPrefix(pin, "sha256/") || err != nil || len(digest) != sha256.Size {
			return nil, errors.New("неверный отпечаток сервера привязки")
		}
		// App-managed deployments pin the certificate DER; key pins are also supported.
		transport := http.DefaultTransport.(*http.Transport).Clone()
		transport.TLSClientConfig = &tls.Config{
			MinVersion: tls.VersionTLS12, InsecureSkipVerify: true,
			VerifyConnection: func(state tls.ConnectionState) error {
				if len(state.PeerCertificates) == 0 {
					return errors.New("сервер не предъявил сертификат")
				}
				cert := state.PeerCertificates[0]
				now := time.Now()
				key := sha256.Sum256(cert.RawSubjectPublicKeyInfo)
				certificate := sha256.Sum256(cert.Raw)
				matches := subtle.ConstantTimeCompare(digest, certificate[:]) | subtle.ConstantTimeCompare(digest, key[:])
				if now.Before(cert.NotBefore) || now.After(cert.NotAfter) || matches != 1 {
					return errors.New("сертификат сервера привязки не совпадает с профилем")
				}
				return nil
			},
		}
		client.Transport = transport
	}
	dns, err := loadDNSTunnel(networkDNS)
	if err != nil {
		return nil, err
	}
	if dns != nil {
		if os.Getenv("MRTT_BINDING_PIN") == "" {
			// Without the pinned certificate nothing proves the DNS path ends at our server.
			return nil, errors.New("для MDTT в профиле нет отпечатка сертификата сервера")
		}
		// MDTT reports ready only after its DNS session is up, so this covers
		// one HTTPS exchange: the server bounds the provider call to 25 s.
		// A stall past it restarts MDTT (noteResult) within the start window.
		client.Timeout = 45 * time.Second
	}
	var alternates [3]boundService
	taken, count := []string{provider}, 0
	for _, prefix := range []string{"MRTT_BINDING_ALT", "MRTT_BINDING_ALT2", "MRTT_BINDING_ALT3"} {
		if service, grant := loadAlternateGrant(prefix, taken...); service != "" {
			alternates[count] = boundService{service, grant}
			taken, count = append(taken, service), count+1
		}
	}
	altProvider := alternates[0].provider
	allMode := os.Getenv("MRTT_BINDING_ALL") == "1" && altProvider != ""
	bothMode := (allMode || os.Getenv("MRTT_BINDING_BOTH") == "1") && altProvider != ""
	var callSession string
	if provider != "max" || altProvider != "" {
		var id [16]byte
		if _, err := rand.Read(id[:]); err != nil {
			return nil, err
		}
		callSession = base64.RawURLEncoding.EncodeToString(id[:])
	}
	var relayEndpoint string
	var relayClient *http.Client
	if rawRelay := strings.TrimSpace(os.Getenv("MRTT_BINDING_RELAY_URL")); rawRelay != "" {
		if rp, rErr := url.Parse(rawRelay); rErr == nil && rp.Scheme == "https" && rp.Hostname() != "" && rp.User == nil {
			relayEndpoint = rawRelay
			relayClient = &http.Client{
				Timeout:       15 * time.Second,
				CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
			}
		}
	}
	beaconURL := strings.TrimSpace(os.Getenv("MRTT_BEACON_URL"))
	beaconKey := strings.TrimSpace(os.Getenv("MRTT_BEACON_KEY"))
	return &turnBinding{
		provider: provider, endpoint: endpoint, relayEndpoint: relayEndpoint,
		beaconURL: beaconURL, beaconKey: beaconKey, grant: grant,
		altProvider: altProvider, altGrant: alternates[0].grant,
		alt2Provider: alternates[1].provider, alt2Grant: alternates[1].grant,
		alt3Provider: alternates[2].provider, alt3Grant: alternates[2].grant,
		bothMode: bothMode, allMode: allMode, pinned: os.Getenv("MRTT_BINDING_PINNED") == "1",
		peer: peer, callSession: callSession, client: client, relayClient: relayClient, dns: dns,
		requestSlot: make(chan struct{}, 32),
	}, nil
}

func (b *turnBinding) currentProvider() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.provider
}

func (b *turnBinding) isBothMode() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.bothMode && b.altProvider != "" && b.altGrant != ""
}

func (b *turnBinding) currentCallSession() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.callSession
}

// boundService — сервис конфига и привязка к нему.
type boundService struct{ provider, grant string }

func validServiceName(p string) bool { return p == "vk" || p == "max" || p == "ok" || p == "wb" }

// loadAlternateGrant читает запасную привязку из окружения и убирает её оттуда.
func loadAlternateGrant(prefix string, taken ...string) (string, string) {
	provider, grant := os.Getenv(prefix+"_PROVIDER"), os.Getenv(prefix+"_GRANT")
	os.Unsetenv(prefix + "_GRANT")
	secret, err := base64.RawURLEncoding.Strict().DecodeString(grant)
	if !validServiceName(provider) || err != nil || len(secret) != 32 {
		return "", ""
	}
	for _, t := range taken {
		if t == provider {
			return "", ""
		}
	}
	return provider, grant
}

// servicesLocked — все привязки конфига, основная первой. Вызывать под b.mu.
func (b *turnBinding) servicesLocked() []boundService {
	list := []boundService{{b.provider, b.grant}}
	if b.altProvider != "" && b.altGrant != "" {
		list = append(list, boundService{b.altProvider, b.altGrant})
	}
	if b.alt2Provider != "" && b.alt2Grant != "" {
		list = append(list, boundService{b.alt2Provider, b.alt2Grant})
	}
	if b.alt3Provider != "" && b.alt3Grant != "" {
		list = append(list, boundService{b.alt3Provider, b.alt3Grant})
	}
	return list
}

// rotationLocked — между какими сервисами делятся группы, всегда в порядке
// VK, MAX, OK. «VK + MAX» не берёт OK, если VK и MAX есть оба. WB Chat работает
// только отдельно: у него своя выдача и свой путь до сервера.
func (b *turnBinding) rotationLocked() []string {
	if !b.bothMode {
		return nil
	}
	have := map[string]bool{}
	for _, service := range b.servicesLocked() {
		have[service.provider] = true
	}
	var out []string
	for _, p := range []string{"vk", "max", "ok"} {
		if have[p] && (b.allMode || p != "ok" || !have["vk"] || !have["max"]) {
			out = append(out, p)
		}
	}
	if len(out) < 2 {
		return nil
	}
	return out
}

// modeTitle — чем сейчас набираются воркеры, для лога.
func (b *turnBinding) modeTitle() string {
	b.mu.Lock()
	rotation, provider := b.rotationLocked(), b.provider
	b.mu.Unlock()
	if len(rotation) == 0 {
		return providerDisplayName(provider)
	}
	names := make([]string, 0, len(rotation))
	for _, p := range rotation {
		names = append(names, providerDisplayName(p))
	}
	return strings.Join(names, " + ")
}

// servedSlot — какой сервис и звонок обслуживает группу на самом деле.
type servedSlot struct {
	provider string
	callSlot int
}

func (b *turnBinding) noteServedSlot(slot int, served, requested string, callSlot int) {
	if !validServiceName(served) {
		served = requested
	}
	if slot < 0 || slot >= len(b.served) {
		return
	}
	previous := b.served[slot].Swap(&servedSlot{served, callSlot})
	if served != requested {
		log.Printf("[ПРИВЯЗКА] Группа #%d: %s сейчас не выдаёт TURN, работает %s", slot+1,
			providerDisplayName(requested), providerDisplayName(served))
	} else if previous != nil && previous.provider != served {
		log.Printf("[ПРИВЯЗКА] Группа #%d перешла с %s на %s", slot+1,
			providerDisplayName(previous.provider), providerDisplayName(served))
	}
}

// groupService — сервис и звонок группы для подписи воркера.
func (b *turnBinding) groupService(slot int) (string, int) {
	if !b.isBothMode() && slot >= int(b.callSlots.Load()) {
		slot = 0
	}
	if slot >= 0 && slot < len(b.served) {
		if s := b.served[slot].Load(); s != nil {
			return s.provider, s.callSlot
		}
	}
	provider, callSlot, _ := b.slotTarget(slot)
	return provider, callSlot
}

func (b *turnBinding) slotTarget(slot int) (reqProvider string, callSlot int, callSession string) {
	b.mu.Lock()
	rotation := b.rotationLocked()
	reqProvider = b.provider
	session := b.callSession
	b.mu.Unlock()

	callSlot = slot
	if len(rotation) > 0 {
		reqProvider = rotation[slot%len(rotation)]
		callSlot = slot / len(rotation)
		limits := map[string]*atomic.Int32{"vk": &b.vkCallSlots, "max": &b.maxCallSlots, "ok": &b.okCallSlots}
		if limit := int(limits[reqProvider].Load()); limit > 0 && callSlot >= limit {
			callSlot %= limit
		}
	} else if limit := int(b.callSlots.Load()); limit > 0 && callSlot >= limit {
		callSlot = 0
	}
	if reqProvider == "vk" || reqProvider == "ok" {
		callSession = session
	}
	return reqProvider, callSlot, callSession
}

func (b *turnBinding) ensureCallSessionLocked() {
	if b.callSession != "" {
		return
	}
	var id [16]byte
	if _, err := rand.Read(id[:]); err == nil {
		b.callSession = base64.RawURLEncoding.EncodeToString(id[:])
	}
}

func (b *turnBinding) applyServerSync(actualProvider, defaultProvider string, boundProviders []string) {
	target := defaultProvider
	if !validServiceName(target) && target != "both" && target != "all" {
		target = actualProvider
	}
	multi := target == "both" || target == "all"
	if !multi && !validServiceName(target) {
		return
	}
	var switched bool
	var emitLine string

	b.mu.Lock()
	if b.pinned {
		// Телефон держится своего выбора. О смене сервиса на сервере узнаёт
		// приложение по строке ниже и само решает, переподключаться ли.
	} else if multi {
		if b.altProvider != "" && b.altGrant != "" {
			if !b.bothMode || b.allMode != (target == "all") {
				b.bothMode, b.allMode = true, target == "all"
				switched = true
			}
			b.ensureCallSessionLocked()
		}
	} else {
		if b.bothMode {
			b.bothMode, b.allMode = false, false
			switched = true
		}
		// Запасная привязка нужного сервиса становится основной.
		if target == b.altProvider && b.altGrant != "" {
			b.provider, b.altProvider = b.altProvider, b.provider
			b.grant, b.altGrant = b.altGrant, b.grant
			switched = true
		} else if target == b.alt2Provider && b.alt2Grant != "" {
			b.provider, b.alt2Provider = b.alt2Provider, b.provider
			b.grant, b.alt2Grant = b.alt2Grant, b.grant
			switched = true
		} else if target == b.alt3Provider && b.alt3Grant != "" {
			b.provider, b.alt3Provider = b.alt3Provider, b.provider
			b.grant, b.alt3Grant = b.alt3Grant, b.grant
			switched = true
		}
		if b.provider == "vk" || b.provider == "ok" {
			b.ensureCallSessionLocked()
		}
	}
	var cleanBound []string
	for _, p := range boundProviders {
		if validServiceName(p) {
			cleanBound = append(cleanBound, p)
		}
	}
	syncKey := target + "|" + strings.Join(cleanBound, ",")
	if syncKey != b.lastSyncKey {
		b.lastSyncKey = syncKey
		emitLine = "MRTT_BINDING_SYNC|" + syncKey
	}
	b.mu.Unlock()

	if switched {
		for i := range b.leases {
			b.leases[i].mu.Lock()
			b.leases[i].reuseUntil = time.Time{}
			b.leases[i].refreshUntil = time.Time{}
			b.leases[i].mu.Unlock()
		}
		fmt.Printf("[СИНК] Сервер переключил транспорт на %s (ссылка остаётся прежней)\n", b.modeTitle())
	}
	if emitLine != "" {
		fmt.Println(emitLine)
	}
}

const (
	// Просьба присылать смену сервиса в туннель. Первый байт не похож ни на IPv4-пакет,
	// ни на keepalive, поэтому сервер прежних сборок кадр пропустит.
	bindWatchFrame     = "\x01MRTT-BINDWATCH"
	providerPushPrefix = "\x01MRTT-BIND:"
)

// applyProviderPush применяет «сервис|привязанные сервисы», присланное сервером по
// туннелю сразу после смены. Пустой сервис: сервер выбор не делал, решает телефон,
// пока его сервис остаётся привязан.
func (b *turnBinding) applyProviderPush(state string) {
	provider, list, ok := strings.Cut(state, "|")
	if !ok {
		return
	}
	var bound []string
	for _, p := range strings.Split(list, ",") {
		if validServiceName(p) {
			bound = append(bound, p)
		}
	}
	if len(bound) == 0 {
		return
	}
	if provider == "" {
		if b.isBothMode() || slices.Contains(bound, b.currentProvider()) {
			return
		}
		provider = bound[0]
	}
	b.applyServerSync("", provider, bound)
}

// warmUp raises the DNS tunnel ahead of time, so its setup is not counted as
// latency by whatever measures the first request.
func (b *turnBinding) warmUp(ctx context.Context) error {
	if b == nil || b.dns == nil {
		return nil
	}
	_, err := b.dns.start(ctx)
	return err
}

func (b *turnBinding) credentials(ctx context.Context) (string, string, []string, error) {
	return b.requestCredentials(ctx, false)
}

// paceGate пропускает не чаще раза в interval и спит, пока никто не ждёт: обычный
// таймер будил бы телефон десятки раз в секунду всё время работы туннеля.
func paceGate(ctx context.Context, interval time.Duration) <-chan time.Time {
	gate := make(chan time.Time)
	go func() {
		for {
			select {
			case gate <- time.Now():
			case <-ctx.Done():
				return
			}
			select {
			case <-time.After(interval):
			case <-ctx.Done():
				return
			}
		}
	}()
	return gate
}

func (b *turnBinding) allocateGate(ctx context.Context) <-chan time.Time {
	b.allocateOnce.Do(func() {
		// Было 20 мс: сто воркеров стартовали не быстрее двух секунд, а с
		// повторами — заметно дольше. Десять миллисекунд по-прежнему берегут
		// VK от шквала аллокаций, но пул набирается вдвое быстрее.
		b.allocateTick = paceGate(ctx, 10*time.Millisecond)
	})
	return b.allocateTick
}

func (b *turnBinding) requestCredentials(ctx context.Context, fresh bool) (string, string, []string, error) {
	return b.requestCallCredentials(ctx, fresh, 0)
}

func (b *turnBinding) requestCallCredentials(ctx context.Context, fresh bool, slot int) (_ string, _ string, _ []string, requestErr error) {
	if slot < 0 || slot >= len(b.leases) {
		return "", "", nil, errors.New("неверный номер группы TURN")
	}
	// На первом старте callSlots ещё 0: слоты 1..9 ждут первого ответа слота 0,
	// чтобы узнать реальное число слотов сервера (например 10) и не бить все разом в слот 0.
	if !b.isBothMode() && slot > 0 && b.callSlots.Load() == 0 {
		s0 := &b.leases[0]
		s0.mu.Lock()
		waitCh := s0.inFlight
		s0.mu.Unlock()
		if waitCh != nil {
			select {
			case <-waitCh:
			case <-ctx.Done():
				return "", "", nil, ctx.Err()
			}
		}
	}
	if !b.isBothMode() && slot >= int(b.callSlots.Load()) {
		slot = 0
	}
	cache := &b.leases[slot]
	// Singleflight по слоту: если другая горутина уже запрашивает этот же слот,
	// ждём её результат вместо отправки дублирующего HTTP-запроса на сервер.
	for {
		cache.mu.Lock()
		cacheNow := time.Now()
		if (!fresh && cacheNow.Before(cache.reuseUntil)) || (fresh && cacheNow.Before(cache.refreshUntil)) {
			cached, err := cache.recent, cache.refreshErr
			cache.mu.Unlock()
			if fresh && err != nil {
				return "", "", nil, err
			}
			return cached.User, cached.Pass, cloneStringSlice(cached.TurnURLs), nil
		}
		if cacheNow.Before(cache.busyUntil) {
			err := cache.busyErr
			cache.mu.Unlock()
			return "", "", nil, err
		}
		if cache.inFlight != nil {
			waitCh := cache.inFlight
			cache.mu.Unlock()
			select {
			case <-waitCh:
				continue
			case <-ctx.Done():
				return "", "", nil, ctx.Err()
			}
		}
		flight := make(chan struct{})
		cache.inFlight = flight
		cache.mu.Unlock()
		defer func() {
			cache.mu.Lock()
			if cache.inFlight == flight {
				cache.inFlight = nil
			}
			cache.mu.Unlock()
			close(flight)
		}()
		break
	}
	if b.requestSlot != nil {
		select {
		case b.requestSlot <- struct{}{}:
			defer func() { <-b.requestSlot }()
		case <-ctx.Done():
			return "", "", nil, ctx.Err()
		}
	}
	defer func() {
		if requestErr == nil || ctx.Err() != nil {
			return
		}
		cache.mu.Lock()
		defer cache.mu.Unlock()
		if errors.Is(requestErr, errBindingBusy) {
			cache.busyUntil = time.Now().Add(3 * time.Second)
			cache.busyErr = requestErr
			return
		}
		if fresh {
			cache.refreshUntil = time.Now().Add(15 * time.Second)
			cache.refreshErr = requestErr
		}
	}()
	reqProvider, callSlot, callSession := b.slotTarget(slot)
	report := b.workers.report(false)
	report.Provider = reqProvider
	report.CallSlot = callSlot
	report.CallSession = callSession
	var raw []byte
	for attempt := 0; attempt < 2; attempt++ {
		if attempt > 0 {
			select {
			case <-ctx.Done():
				return "", "", nil, ctx.Err()
			case <-time.After(400 * time.Millisecond):
			}
		}
		resp, err := b.request(ctx, report)
		if err != nil {
			if attempt == 0 {
				continue
			}
			var startErr *mdttStartError
			if errors.As(err, &startErr) {
				// Причина (MDTT не поднялся: домен/NS, DNS-серверы) видна в логе,
				// а не только общая фраза про TLS.
				return "", "", nil, fmt.Errorf("сервер не выдал TURN: туннель MDTT не поднялся (%v)", startErr.err)
			}
			if b.dns != nil {
				return "", "", nil, errors.New("сервер не выдал TURN через MDTT или не прошёл проверку TLS")
			}
			return "", "", nil, errors.New("сервер привязки TURN недоступен или не прошёл проверку TLS")
		}
		statusCode := resp.StatusCode
		vkStage := resp.Header.Get("MRTT-VK-Stage")
		maxStage := resp.Header.Get("MRTT-MAX-Stage")
		okStage := resp.Header.Get("MRTT-OK-Stage")
		okDetail := bindingDetail(resp.Header.Get("MRTT-OK-Detail"))
		wbStage, wbDetail := resp.Header.Get("MRTT-WB-Stage"), bindingDetail(resp.Header.Get("MRTT-WB-Detail"))
		bodyBytes, readErr := io.ReadAll(io.LimitReader(resp.Body, 16<<10+1))
		_ = resp.Body.Close()

		if statusCode == http.StatusOK && readErr == nil && len(bodyBytes) > 0 {
			raw = bodyBytes
			break
		}
		transient := statusCode == http.StatusOK && (readErr != nil || len(bodyBytes) == 0)
		if transient && attempt == 0 {
			continue
		}
		switch statusCode {
		case http.StatusOK:
			// Пустой ответ при плановом обновлении не должен сбрасывать живой кэш.
			if fresh {
				cache.mu.Lock()
				cached := cache.recent
				cache.mu.Unlock()
				if cached.User != "" && cached.Pass != "" && len(cached.TurnURLs) > 0 {
					return cached.User, cached.Pass, cloneStringSlice(cached.TurnURLs), nil
				}
			}
			return "", "", nil, fmt.Errorf("%w (пустой ответ сервера привязки)", errBindingBusy)
		case http.StatusUnauthorized, http.StatusForbidden:
			return "", "", nil, errors.New("на сервере к этому конфигу не привязан аккаунт " + providerDisplayName(reqProvider) +
				": выберите его в настройках конфига на экране сервера")
		case http.StatusConflict:
			if reqProvider == "max" {
				return "", "", nil, errors.New("MAX отклонил сессию привязки: владелец сервера должен заново привязать аккаунт")
			}
			return "", "", nil, errors.New("сессия серверной привязки недоступна")
		case http.StatusBadGateway:
			if reqProvider == "vk" {
				return "", "", nil, vkBindingRefusal(vkStage)
			}
			if reqProvider == "max" {
				switch maxStage {
				case "socket":
					return "", "", nil, errors.New("MAX: выход с VPS к WebSocket MAX недоступен")
				case "init":
					return "", "", nil, errors.New("MAX: не ответил на инициализацию сессии (INIT)")
				case "login":
					return "", "", nil, errors.New("MAX: не удалось восстановить сессию (LOGIN)")
				case "call-token":
					return "", "", nil, errors.New("MAX: не выдал токен звонка (158)")
				case "calls-login":
					return "", "", nil, errors.New("MAX: токен звонка получен, но вход в Calls не удался")
				case "authorization":
					return "", "", nil, errors.New("MAX: сервер не смог авторизовать сессию звонков")
				case "call":
					return "", "", nil, errors.New("MAX: сервер не смог создать звонок в привязанной группе")
				case "call-missing":
					return "", "", nil, errors.New("MAX: звонок недоступен, сервер не смог восстановить его")
				case "turn":
					return "", "", nil, errors.New("MAX: сервер не получил пригодные параметры TURN")
				}
			}
			if reqProvider == "ok" {
				if okDetail != "" {
					log.Printf("[ПРИВЯЗКА] OK (Beta), этап %q: %s", okStage, okDetail)
				}
				switch okStage {
				case "call-token":
					return "", "", nil, errors.New("OK (Beta): не удалось получить call-токен (войдите в OK заново)")
				case "calls-login":
					return "", "", nil, errors.New("OK (Beta): не удалось авторизоваться в Calls API")
				case "start-call":
					return "", "", nil, errors.New("OK (Beta): не удалось создать звонок в Одноклассниках")
				case "turn":
					return "", "", nil, errors.New("OK (Beta): сервер не получил параметры TURN")
				default:
					return "", "", nil, errors.New("OK (Beta): сервер привязки не смог выдать TURN (HTTP 502)")
				}
			}
			if reqProvider == "wb" {
				if wbDetail != "" {
					log.Printf("[ПРИВЯЗКА] WB Chat, этап %q: %s", wbStage, wbDetail)
				}
				return "", "", nil, wbBindingRefusal(wbStage)
			}
			return "", "", nil, errors.New("сервер привязки сейчас не выдаёт TURN-доступ (HTTP 502)")
		case http.StatusTooManyRequests:
			return "", "", nil, fmt.Errorf("%w (HTTP 429)", errBindingBusy)
		case http.StatusServiceUnavailable:
			return "", "", nil, fmt.Errorf("%w (HTTP 503)", errBindingBusy)
		default:
			return "", "", nil, fmt.Errorf("сервер привязки не выдал TURN-доступ (HTTP %d)", statusCode)
		}
	}
	var result struct {
		Username        string   `json:"username"`
		Password        string   `json:"password"`
		URLs            []string `json:"urls"`
		ExpiresAt       int64    `json:"expires_at"`
		FairWorkers     int      `json:"fair_workers"`
		VKCallSlots     int32    `json:"vk_call_slots"`
		MAXLeaseSlots   int32    `json:"max_lease_slots"`
		DNSDomain       string   `json:"dns_domain"`
		Provider        string   `json:"provider"`
		DefaultProvider string   `json:"default_provider"`
		BoundProviders  []string `json:"bound_providers"`
		RelayPeers      []string `json:"relay_peers"`
	}
	if len(raw) > 16<<10 || json.Unmarshal(raw, &result) != nil {
		return "", "", nil, fmt.Errorf("%w (повреждённый ответ сервера привязки)", errBindingBusy)
	}
	now := time.Now().Unix()
	urls := normalizeTurnURLs(result.URLs)
	if len(result.Username) == 0 || len(result.Username) > 512 || len(result.Password) == 0 ||
		len(result.Password) > 512 || len(urls) == 0 || len(urls) > 8 ||
		result.ExpiresAt <= now+10 || result.ExpiresAt > now+600 {
		return "", "", nil, errors.New("сервер выдал неполный или просроченный TURN-доступ")
	}
	b.applyServerSync(result.Provider, result.DefaultProvider, result.BoundProviders)
	b.noteServedSlot(slot, result.Provider, reqProvider, callSlot)
	usedProv := result.Provider
	if !validServiceName(usedProv) {
		usedProv = reqProvider
	}
	logServedProvider(usedProv, reqProvider, result.DefaultProvider, result.BoundProviders)
	log.Printf("[ВЫДАЧА] Группа #%d: %s, звонок %d, TURN %s, ещё %d с", slot+1, providerDisplayName(usedProv), callSlot,
		turnHostsForLog(urls), result.ExpiresAt-now)
	if usedProv == "vk" || usedProv == "ok" {
		slots := max(1, result.VKCallSlots)
		if usedProv == "ok" {
			b.okCallSlots.Store(slots)
		} else {
			b.vkCallSlots.Store(slots)
		}
		if !b.isBothMode() {
			b.callSlots.Store(slots)
		}
	}
	if usedProv == "wb" && !b.isBothMode() {
		b.callSlots.Store(max(1, result.VKCallSlots))
	}
	if relays := b.setRelayPeers(result.Username, result.Password, result.RelayPeers); relays > 0 {
		log.Printf("[ВЫДАЧА] Группа #%d: до сервера идём через его каналы на TURN WB: %d", slot+1, relays)
	}
	if usedProv == "max" {
		slots := max(1, result.MAXLeaseSlots)
		b.maxCallSlots.Store(slots)
		if !b.isBothMode() {
			b.callSlots.Store(slots)
		}
		b.workers.apply(result.FairWorkers)
	}
	if b.dns != nil {
		b.dns.follow(result.DNSDomain)
	}
	// Each group reuses its own lease when supported by the server.
	cache.mu.Lock()
	cache.recent = Credentials{User: result.Username, Pass: result.Password, TurnURLs: cloneStringSlice(urls)}
	cacheNow := time.Now()
	expires := time.Unix(result.ExpiresAt, 0).Add(-10 * time.Second)
	cache.reuseUntil = expires
	if fresh {
		cache.refreshUntil = cacheNow.Add(15 * time.Second)
		cache.refreshErr = nil
	}
	if cache.refreshErr == nil && expires.Before(cache.refreshUntil) {
		cache.refreshUntil = expires
	}
	cache.mu.Unlock()
	return result.Username, result.Password, urls, nil
}

func (b *turnBinding) setTunnelParams(tp *TurnParams, peer *net.UDPAddr) {
	b.mu.Lock()
	b.tp = tp
	b.peerAddr = peer
	b.mu.Unlock()
}

// request просит креды выбранного сервиса. Если сервис выбран на телефоне, запасные
// привязки идут только вторым запросом, после отказа: получив их сразу, сервер
// выдал бы свой сервис по умолчанию вместо выбранного.
func (b *turnBinding) request(ctx context.Context, payload bindingWorkerRequest) (*http.Response, error) {
	resp, err := b.requestWith(ctx, payload, !b.pinned)
	if !b.pinned || payload.Only || err != nil {
		return resp, err
	}
	switch resp.StatusCode {
	case http.StatusForbidden, http.StatusConflict, http.StatusBadGateway:
	default:
		return resp, nil
	}
	if b.altGrant == "" {
		return resp, nil
	}
	spare, spareErr := b.requestWith(ctx, payload, true)
	if spareErr != nil {
		return resp, nil
	}
	if spare.StatusCode != http.StatusOK {
		_ = spare.Body.Close()
		return resp, nil
	}
	_ = resp.Body.Close()
	log.Printf("[ПРИВЯЗКА] %s сейчас не выдаёт TURN, сервер дал запасной сервис", providerDisplayName(payload.Provider))
	return spare, nil
}

func (b *turnBinding) requestWith(ctx context.Context, payload bindingWorkerRequest, spares bool) (*http.Response, error) {
	endpoint := b.endpoint
	if b.dns != nil && payload.Only {
		// Отчёт о потоках (раз в 5 с, срок 10 с) только пользуется уже
		// поднятым MDTT: подъём занимает до 20 с, и фоновый отчёт обрывал бы
		// его по своему сроку, перезапуская MDTT по кругу. Поднимает туннель
		// запрос кредов.
		viaDNS := b.dns.running()
		if viaDNS == "" {
			return nil, errMDTTNotRunning
		}
		endpoint = viaDNS
	} else if b.dns != nil {
		viaDNS, err := b.dns.start(ctx)
		if err != nil {
			return nil, &mdttStartError{err}
		}
		endpoint = viaDNS
	}
	b.mu.Lock()
	services := b.servicesLocked()
	primary := 0
	for i, service := range services {
		if service.provider == payload.Provider {
			primary = i
			break
		}
	}
	payload.Provider = services[primary].provider
	grant := services[primary].grant
	rest := append(append([]boundService{}, services[primary+1:]...), services[:primary]...)
	if !spares {
		rest = nil
	}
	if len(rest) > 0 {
		payload.AltProvider, payload.AltGrant = rest[0].provider, rest[0].grant
	}
	if len(rest) > 1 {
		payload.Alt2Provider, payload.Alt2Grant = rest[1].provider, rest[1].grant
	}
	if len(rest) > 2 {
		payload.Alt3Provider, payload.Alt3Grant = rest[2].provider, rest[2].grant
	}
	payload.Peer = b.peer
	hasBootstrap := b.tp != nil && b.peerAddr != nil
	skipDirect := b.dns == nil && (hasBootstrap || b.relayEndpoint != "") && time.Now().Before(b.directBlockedUntil)
	b.mu.Unlock()
	body, _ := json.Marshal(payload)

	var resp *http.Response
	var err error
	connected := false // сервер ответил на рукопожатие: сеть его не закрывает
	if skipDirect {
		err = errors.New("direct HTTPS skipped (recently blocked)")
	} else {
		// С запасными путями прямой HTTPS проверяется коротко: в сетях с белым
		// списком надо быстро перейти к ним.
		resp, connected, err = b.requestDirect(ctx, endpoint, grant, body, b.dns == nil && (hasBootstrap || b.relayEndpoint != ""))
	}
	// Fallback 1: optional HTTPS relay URL if configured.
	if err != nil && b.dns == nil && b.relayEndpoint != "" && b.relayClient != nil && ctx.Err() == nil {
		if relayReq, rErr := http.NewRequestWithContext(ctx, http.MethodPost, b.relayEndpoint, bytes.NewReader(body)); rErr == nil {
			relayReq.Header.Set("Authorization", "Bearer "+grant)
			relayReq.Header.Set("Content-Type", "application/json")
			if rResp, rDoErr := b.relayClient.Do(relayReq); rDoErr == nil {
				b.mu.Lock()
				b.directBlockedUntil = time.Now().Add(3 * time.Minute)
				b.mu.Unlock()
				return rResp, nil
			}
		}
	}
	// Fallback 2 (zero-config, free, no MDTT, no domains/registrations):
	// race Yandex Beacon, Direct UDP RTP-obfs (:56000) and anonymous VK Teams TURN (:56000).
	if err != nil && b.dns == nil && hasBootstrap && ctx.Err() == nil {
		bResp, bErr := b.requestViaBootstrapCascade(ctx, grant, body)
		if bErr == nil {
			if !connected {
				b.mu.Lock()
				b.directBlockedUntil = time.Now().Add(3 * time.Minute)
				b.mu.Unlock()
			}
			return bResp, nil
		}
		log.Printf("[ПРИВЯЗКА] До сервера не удалось дойти ни одним путём: %v", bErr)
	}
	if b.dns != nil && ctx.Err() == nil {
		if err != nil {
			b.dns.noteResult(endpoint, err) // сетевой отказ: туннель под подозрением
		} else {
			// Заголовки ещё не значат, что туннель жив: тело (lease) могло
			// застрять. Исход учитывается, когда тело дочитано или оборвалось.
			resp.Body = &mdttBody{ReadCloser: resp.Body, note: func(err error) {
				if ctx.Err() == nil {
					b.dns.noteResult(endpoint, err)
				}
			}}
		}
	}
	return resp, err
}

const (
	directConnectTimeout = 2500 * time.Millisecond
	directAnswerTimeout  = 15 * time.Second
)

// requestDirect отправляет запрос на сервер по HTTPS. quick — есть запасные пути:
// на соединение даётся directConnectTimeout, а когда оно установлено, сервер ждём
// дольше: он в это время входит в сервис и создаёт звонок. Раньше срок был один на
// всё, и долгий вход в MAX обрывался на 2,5 с и начинался заново.
//
// Срок снимается вместе с закрытием тела ответа: снятый раньше, он обрывал чтение
// уже выданных кредов, и клиент запрашивал их повторно.
func (b *turnBinding) requestDirect(ctx context.Context, endpoint, grant string, body []byte, quick bool) (_ *http.Response, connected bool, _ error) {
	reqCtx, cancel := context.WithCancel(ctx)
	var ready atomic.Bool
	if quick {
		timer := time.AfterFunc(directConnectTimeout, cancel)
		reqCtx = httptrace.WithClientTrace(reqCtx, &httptrace.ClientTrace{GotConn: func(info httptrace.GotConnInfo) {
			// Готовое соединение могло умереть вместе с сетью, поэтому ему
			// верим меньше: срок остаётся коротким.
			if !info.Reused && timer.Stop() {
				ready.Store(true)
				timer.Reset(directAnswerTimeout)
			}
		}})
		stop := cancel
		cancel = func() { timer.Stop(); stop() }
	}
	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, endpoint, bytes.NewReader(body))
	if err != nil {
		cancel()
		return nil, false, err
	}
	req.Header.Set("Authorization", "Bearer "+grant)
	req.Header.Set("Content-Type", "application/json")
	resp, err := b.client.Do(req)
	if err != nil {
		cancel()
		return nil, ready.Load(), err
	}
	resp.Body = &cancelBody{resp.Body, cancel}
	return resp, true, nil
}

// cancelBody снимает срок запроса, когда тело ответа больше не нужно.
type cancelBody struct {
	io.ReadCloser
	cancel context.CancelFunc
}

func (b *cancelBody) Close() error {
	err := b.ReadCloser.Close()
	b.cancel()
	return err
}

// mdttBody сообщает исход чтения ответа через MDTT один раз: EOF — туннель
// жив, ошибка (таймаут клиента) — нет. Закрытие без чтения тела (ответ с
// кодом отказа) — ответ пришёл, туннель жив.
type mdttBody struct {
	io.ReadCloser
	note func(error)
	done bool
}

func (r *mdttBody) report(err error) {
	if !r.done {
		r.done = true
		r.note(err)
	}
}

func (r *mdttBody) Read(p []byte) (int, error) {
	n, err := r.ReadCloser.Read(p)
	if err == io.EOF {
		r.report(nil)
	} else if err != nil {
		r.report(err)
	}
	return n, err
}

func (r *mdttBody) Close() error {
	r.report(nil)
	return r.ReadCloser.Close()
}

var errMDTTNotRunning = errors.New("MDTT сейчас не поднят")

// mdttStartError — запрос не ушёл: не поднялся сам DNS-туннель.
type mdttStartError struct{ err error }

func (e *mdttStartError) Error() string { return "MDTT: " + e.err.Error() }
func (e *mdttStartError) Unwrap() error { return e.err }

func vkBindingRefusal(stage string) error {
	switch stage {
	case "session":
		return errors.New("VK: VPS не получил токен из сохранённой сессии VK")
	case "token-ip":
		return errors.New("VK: токен привязан к другому IP, требуется заново сохранить сессию VK на сервере")
	case "call-token":
		return errors.New("VK: VPS не получил токен звонка (messages.getCallToken)")
	case "calls-login":
		return errors.New("VK: VPS не смог войти в сервис звонков VK Calls")
	case "start-call":
		return errors.New("VK: VPS не смог создать звонок")
	case "call-missing":
		return errors.New("VK: звонок недоступен, сервер не смог его восстановить")
	case "turn":
		return errors.New("VK: сервер не получил пригодные параметры TURN звонка")
	case "save":
		return errors.New("VK: VPS не смог сохранить новый звонок")
	default:
		return errors.New("VK: серверная выдача TURN завершилась ошибкой (HTTP 502)")
	}
}

// turnHostsForLog — адреса TURN без логинов и паролей.
func turnHostsForLog(urls []string) string {
	var hosts []string
	seen := map[string]bool{}
	for _, raw := range urls {
		_, rest, ok := strings.Cut(raw, ":")
		if !ok {
			continue
		}
		rest, _, _ = strings.Cut(rest, "?")
		if host, _, err := net.SplitHostPort(rest); err == nil {
			rest = host
		}
		if rest != "" && !seen[rest] {
			seen[rest] = true
			hosts = append(hosts, rest)
		}
	}
	return strings.Join(hosts, ",")
}
