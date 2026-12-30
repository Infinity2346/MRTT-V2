package main

// DNS для VK (login.vk.ru, api.vk.me и т.п.) с запасным вариантом.
//
// Раньше «второй сервер» пресета фактически не использовался: UDP-«connect»
// всегда успешен, и недоступный DNS выяснялся только по таймауту запроса,
// после чего переключения не было. DoH перебирал свои адреса, но дальше не
// шёл. Если выбранный DNS был заблокирован, подключиться было нельзя.
//
// Теперь все запросы идут через цепочку: сначала выбранные серверы (UDP или
// DoH), затем DNS текущей сети — мобильного оператора или роутера Wi-Fi
// (приложение передаёт их флагом -dns-fallback). Не ответивший сервер
// пропускается 30 с, чтобы каждый запрос не ждал его таймаут заново.
// Пресет «operator» — наоборот: сначала DNS сети, запасной — Яндекс.

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	dnsUDPTimeout   = 1500 * time.Millisecond
	dnsTCPTimeout   = 2500 * time.Millisecond
	dnsDoHTimeout   = 4 * time.Second
	dnsFailCooldown = 30 * time.Second
)

type dnsUpstream struct {
	kind    string
	addr    string // host:port или URL для DoH
	network bool   // DNS текущей сети (оператор / роутер Wi-Fi)
	backup  bool   // запасной: используется, только если основные не ответили
}

func (u dnsUpstream) String() string {
	if u.kind == "doh" {
		return dohEndpointLabel(u.addr)
	}
	return u.addr
}

// Кэш ответов цепочки: у каждого резолвера (пресет, кастомный DNS) свой
// экземпляр dnsChain, поэтому кэш изолирован по построению — ответ одного
// индивидуального DNS никогда не попадает в запросы другого приложения.
// Кэшируются только успешные ответы (rcode 0/NXDOMAIN) с уважением TTL.
const (
	dnsChainCacheMax = 1024
	// Прошлый адрес сайта выдаётся сразу и после своего срока, пока новый
	// запрашивается в фоне. Дольше суток он не живёт.
	dnsStaleMax   = 24 * time.Hour
	dnsStaleTTL   = 5 // секунд: приложение быстро спросит снова и получит новый
	dnsStaleRetry = 10 * time.Second
	dnsStaleFetch = 6 * time.Second
)

type dnsChainCacheEntry struct {
	resp  []byte
	until time.Time // срок, заданный DNS
	stale time.Time // до этого времени адрес можно отдать, пока идёт новый запрос
	used  time.Time
	tried time.Time // последний фоновый запрос
}

type dnsChain struct {
	label       string
	upstreams   []dnsUpstream
	client      *http.Client // для DoH, создаётся лениво
	dialContext func(ctx context.Context, network, addr string) (net.Conn, error)

	mu          sync.Mutex
	failedUntil map[int]time.Time
	announced   map[int]bool // уже писали в лог, что перешли на этот сервер

	// Кэш ответов защищён тем же mu: записи короткие, критическая секция
	// не удерживается во время сетевого обмена.
	cache map[string]*dnsChainCacheEntry
	// serveStale включён только для DNS приложений через туннель.
	serveStale bool
	refreshing map[string]bool
	baseCtx    context.Context

	// exchangeFn подменяется в тестах.
	exchangeFn func(ctx context.Context, u dnsUpstream, query []byte) ([]byte, error)
}

func newDNSChain(label string, upstreams []dnsUpstream) *dnsChain {
	c := &dnsChain{
		label:       label,
		upstreams:   upstreams,
		failedUntil: map[int]time.Time{},
		announced:   map[int]bool{},
		cache:       map[string]*dnsChainCacheEntry{},
		refreshing:  map[string]bool{},
	}
	c.exchangeFn = c.exchange
	return c
}

// dnsChainCacheKey — ключ кэша: ровно один вопрос запроса (имя в нижнем
// регистре, тип, класс). Случайный ID и регистр имени не входят в ключ:
// ID подставляется в ответ заново при выдаче из кэша.
func dnsChainCacheKey(query []byte) string {
	var p dnsmessage.Parser
	if _, err := p.Start(query); err != nil {
		return ""
	}
	qs, err := p.AllQuestions()
	if err != nil || len(qs) != 1 {
		return ""
	}
	q := qs[0]
	return strings.ToLower(q.Name.String()) + "|" + strconv.Itoa(int(q.Type)) + "|" + strconv.Itoa(int(q.Class))
}

// dnsChainCacheTTL — минимальный TTL из записей ответа (без OPT), зажатый
// в разумные пределы. 0 — кэшировать нельзя (нет записей и это не NXDOMAIN).
func dnsChainCacheTTL(resp []byte) time.Duration {
	var p dnsmessage.Parser
	hdr, err := p.Start(resp)
	if err != nil {
		return 0
	}
	if _, err := p.AllQuestions(); err != nil {
		return 0
	}
	var min uint32
	seen := false
	consider := func(ttl uint32) {
		if !seen || ttl < min {
			min, seen = ttl, true
		}
	}
	if answers, err := p.AllAnswers(); err == nil {
		for _, r := range answers {
			if r.Header.Type != dnsmessage.TypeOPT {
				consider(r.Header.TTL)
			}
		}
	}
	if authorities, err := p.AllAuthorities(); err == nil {
		for _, r := range authorities {
			if r.Header.Type != dnsmessage.TypeOPT {
				consider(r.Header.TTL)
			}
		}
	}
	if !seen {
		if hdr.RCode == dnsmessage.RCodeNameError {
			return 30 * time.Second
		}
		return 0
	}
	d := time.Duration(min) * time.Second
	if d < 5*time.Second {
		d = 5 * time.Second
	}
	if d > time.Hour {
		d = time.Hour
	}
	return d
}

// cacheGet выдаёт копию ответа с ID, подставленным из свежего запроса.
// expired — срок вышел, ответ нужно обновить в фоне.
func (c *dnsChain) cacheGet(key string, query []byte) (out []byte, expired bool) {
	if key == "" || len(query) < 2 {
		return nil, false
	}
	now := time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	e, ok := c.cache[key]
	if !ok {
		return nil, false
	}
	expired = !now.Before(e.until)
	if expired && !(c.serveStale && now.Before(e.stale)) {
		delete(c.cache, key)
		return nil, false
	}
	e.used = now
	out = append([]byte(nil), e.resp...)
	out[0], out[1] = query[0], query[1]
	if expired {
		clampDNSTTLs(out, dnsStaleTTL)
	}
	return out, expired
}

func (c *dnsChain) cachePut(key string, resp []byte, ttl time.Duration) {
	if key == "" || len(resp) < 12 {
		return
	}
	now := time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	if ttl <= 0 {
		// Новый ответ хранить нельзя, но прошлый адрес он уже отменил.
		delete(c.cache, key)
		return
	}
	e := &dnsChainCacheEntry{resp: append([]byte(nil), resp...), until: now.Add(ttl), used: now}
	e.stale = e.until
	// Отказ «такого сайта нет» и заглушки после срока не выдаём.
	if isUsableDNSResponse(resp) && binary.BigEndian.Uint16(resp[6:8]) > 0 {
		e.stale = now.Add(dnsStaleMax)
	}
	if _, known := c.cache[key]; !known && len(c.cache) >= dnsChainCacheMax {
		c.evictLocked()
	}
	c.cache[key] = e
}

// evictLocked освобождает восьмую часть кэша: сначала то, чем дольше всего не
// пользовались. Остальные сайты остаются в памяти.
func (c *dnsChain) evictLocked() {
	keys := make([]string, 0, len(c.cache))
	for k := range c.cache {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool { return c.cache[keys[i]].used.Before(c.cache[keys[j]].used) })
	for _, k := range keys[:max(1, len(keys)/8)] {
		delete(c.cache, k)
	}
}

// forget убирает адреса сайта: с ними он не открылся.
func (c *dnsChain) forget(host string) {
	prefix := strings.ToLower(strings.TrimSuffix(host, ".")) + ".|"
	c.mu.Lock()
	defer c.mu.Unlock()
	for k := range c.cache {
		if strings.HasPrefix(k, prefix) {
			delete(c.cache, k)
		}
	}
}

// refresh обновляет ответ в фоне. На один вопрос одновременно идёт один запрос.
func (c *dnsChain) refresh(key string, query []byte) {
	now := time.Now()
	c.mu.Lock()
	e := c.cache[key]
	if e == nil || c.refreshing[key] || now.Sub(e.tried) < dnsStaleRetry {
		c.mu.Unlock()
		return
	}
	e.tried = now
	c.refreshing[key] = true
	parent := c.baseCtx
	c.mu.Unlock()
	if parent == nil {
		parent = context.Background()
	}
	query = append([]byte(nil), query...)
	go func() {
		ctx, cancel := context.WithTimeout(parent, dnsStaleFetch)
		defer cancel()
		_, _ = c.fetch(ctx, key, query)
		c.mu.Lock()
		delete(c.refreshing, key)
		c.mu.Unlock()
	}()
}

// order — индексы серверов в порядке попыток: живые по приоритету, затем
// «остывающие» (если живых нет — лучше попробовать, чем сразу сдаться).
func (c *dnsChain) order(now time.Time) []int {
	c.mu.Lock()
	defer c.mu.Unlock()
	var alive, cooling []int
	for i := range c.upstreams {
		if now.Before(c.failedUntil[i]) {
			cooling = append(cooling, i)
		} else {
			alive = append(alive, i)
		}
	}
	return append(alive, cooling...)
}

func (c *dnsChain) markFailed(i int, err error) {
	c.mu.Lock()
	first := c.failedUntil[i].IsZero() || time.Now().After(c.failedUntil[i])
	c.failedUntil[i] = time.Now().Add(dnsFailCooldown)
	c.announced[i] = false
	c.mu.Unlock()
	if first {
		log.Printf("[DNS] %s не отвечает (%v) — пробуем следующий", c.upstreams[i], shortDNSErr(err))
	}
}

func (c *dnsChain) markOK(i int) {
	c.mu.Lock()
	delete(c.failedUntil, i)
	u := c.upstreams[i]
	announce := u.backup && !c.announced[i]
	c.announced[i] = true
	c.mu.Unlock()
	if announce {
		via := "Яндекс"
		if u.network {
			via = "DNS сети"
		}
		log.Printf("[DNS] Выбранный DNS не отвечает — запросы идут через %s (%s)", via, u)
	}
}

// resolve отправляет запрос по цепочке и возвращает первый годный ответ.
func (c *dnsChain) resolve(ctx context.Context, query []byte) ([]byte, error) {
	if len(c.upstreams) == 0 {
		return nil, errors.New("dns: нет серверов")
	}
	cacheKey := dnsChainCacheKey(query)
	if cached, expired := c.cacheGet(cacheKey, query); cached != nil {
		if expired {
			c.refresh(cacheKey, query)
		}
		return cached, nil
	}
	return c.fetch(ctx, cacheKey, query)
}

// fetch спрашивает серверы, минуя память, и запоминает ответ.
func (c *dnsChain) fetch(ctx context.Context, cacheKey string, query []byte) ([]byte, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var lastErr error
	order := c.order(time.Now())
	for position, i := range order {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		attemptCtx := ctx
		cancel := func() {}
		if deadline, ok := ctx.Deadline(); ok && position+1 < len(order) {
			attemptCtx, cancel = context.WithTimeout(ctx, time.Until(deadline)/time.Duration(len(order)-position))
		}
		resp, err := c.exchangeFn(attemptCtx, c.upstreams[i], query)
		attemptExpired := attemptCtx.Err() != nil
		cancel()
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if err == nil {
			err = validateDNSReply(query, resp)
		}
		if err != nil {
			lastErr = err
			if !attemptExpired {
				c.markFailed(i, err)
			}
			continue
		}
		// Anti-spoof guard (Red Atlas / ТСПУ): plain UDP:53 to 1.1.1.1 / 8.8.8.8 (or any UDP DNS)
		// can receive forged NXDOMAIN or sinkhole IPs (0.0.0.0 / 127.x.x.x) from ISP interceptors.
		// Verify suspicious UDP replies over TCP:53 / DoH so ANY chosen DNS works unspoofed!
		if c.upstreams[i].kind == "udp" && isSuspiciousUDPDNSReply(resp) {
			if verified, ok := c.verifyUnspoofedReply(ctx, c.upstreams[i], query); ok {
				resp = verified
			}
		}
		c.markOK(i)
		// SERVFAIL/REFUSED отсеяны валидацией — здесь только проверенный ответ.
		c.cachePut(cacheKey, resp, dnsChainCacheTTL(resp))
		return resp, nil
	}
	return nil, fmt.Errorf("dns: ни один сервер не ответил: %w", lastErr)
}

// validateDNSReply: ответ на наш запрос, и сервер не отказался его
// обрабатывать (SERVFAIL/REFUSED — повод спросить следующий сервер;
// NXDOMAIN — нормальный ответ).
func validateDNSReply(query, resp []byte) error {
	var request, reply dnsmessage.Parser
	req, reqErr := request.Start(query)
	res, resErr := reply.Start(resp)
	if reqErr != nil || resErr != nil || !res.Response || res.ID != req.ID || res.OpCode != req.OpCode {
		return errors.New("чужой или некорректный DNS-ответ")
	}
	q, qErr := request.AllQuestions()
	a, aErr := reply.AllQuestions()
	if qErr != nil || aErr != nil || len(q) == 0 || len(a) != len(q) {
		return errors.New("неверный вопрос DNS-ответа")
	}
	for i, question := range q {
		if question.Type != a[i].Type || question.Class != a[i].Class ||
			!strings.EqualFold(question.Name.String(), a[i].Name.String()) {
			return errors.New("DNS-ответ на другой вопрос")
		}
	}
	switch resp[3] & 0x0F {
	case 2:
		return errors.New("SERVFAIL")
	case 5:
		return errors.New("REFUSED")
	}
	return nil
}

// isSuspiciousUDPDNSReply returns true if a plain UDP:53 reply is NXDOMAIN (rcode=3)
// or contains a sinkhole A-record (0.0.0.0 or 127.x.x.x) — typical ISP/ТСПУ spoof signatures.
func isSuspiciousUDPDNSReply(resp []byte) bool {
	if len(resp) < 12 {
		return false
	}
	rcode := resp[3] & 0x0F
	if rcode == 3 {
		return true
	}
	if rcode != 0 {
		return false
	}
	var p dnsmessage.Parser
	if _, err := p.Start(resp); err != nil {
		return false
	}
	if err := p.SkipAllQuestions(); err != nil {
		return false
	}
	for {
		hdr, err := p.AnswerHeader()
		if err != nil {
			break
		}
		if hdr.Type == dnsmessage.TypeA {
			if a, err := p.AResource(); err == nil {
				if a.A[0] == 0 || a.A[0] == 127 {
					return true
				}
			}
		} else {
			_ = p.SkipAnswer()
		}
	}
	return false
}

// dohEquivalentForUDP maps common plain UDP DNS IPs to their official encrypted DoH endpoint.
func dohEquivalentForUDP(addr string) string {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = addr
	}
	switch host {
	case "1.1.1.1", "1.0.0.1":
		return "https://cloudflare-dns.com/dns-query"
	case "8.8.8.8", "8.8.4.4":
		return "https://dns.google/dns-query"
	case "9.9.9.9", "149.112.112.112":
		return "https://dns.quad9.net/dns-query"
	case "94.140.14.14", "94.140.15.15":
		return "https://dns.adguard-dns.com/dns-query"
	case "77.88.8.8", "77.88.8.1":
		return "https://common.dot.dns.yandex.net/dns-query"
	case "111.88.96.54", "111.88.96.55":
		return "https://xbox-dns.ru/dns-query"
	case "83.220.169.155", "212.109.195.93":
		return "https://dns.comss.one/dns-query"
	default:
		return ""
	}
}

// verifyUnspoofedReply re-queries over encrypted DoH (when available for that DNS) or TCP:53
// when a plain UDP:53 server returns a suspicious NXDOMAIN/sinkhole reply.
func (c *dnsChain) verifyUnspoofedReply(ctx context.Context, u dnsUpstream, query []byte) ([]byte, bool) {
	verifyCtx, cancel := context.WithTimeout(ctx, 1800*time.Millisecond)
	defer cancel()

	// 1. Prefer encrypted DoH for the exact same provider (1.1.1.1 -> DoH Cloudflare, 8.8.8.8 -> DoH Google, etc.)
	if dohURL := dohEquivalentForUDP(u.addr); dohURL != "" {
		dohUp := dnsUpstream{kind: "doh", addr: dohURL}
		if resp, err := c.exchangeFn(verifyCtx, dohUp, query); err == nil && validateDNSReply(query, resp) == nil {
			if (resp[3]&0x0F) == 0 && !isSuspiciousUDPDNSReply(resp) {
				log.Printf("[DNS-ANTISPOOF] Подмена UDP %s отбита через DoH (%s)", u.addr, dohURL)
				return resp, true
			}
		}
	}

	// 2. Fallback: verify over TCP:53 to the same DNS server (bypasses stateless UDP:53 spoofers).
	if resp, err := c.exchangeTCP(verifyCtx, u.addr, query); err == nil && validateDNSReply(query, resp) == nil {
		if (resp[3]&0x0F) == 0 && !isSuspiciousUDPDNSReply(resp) {
			log.Printf("[DNS-ANTISPOOF] Подмена UDP %s отбита через TCP:53", u.addr)
			return resp, true
		}
	}
	return nil, false
}

func (c *dnsChain) exchangeTCP(ctx context.Context, addr string, query []byte) ([]byte, error) {
	dial := c.dialContext
	if dial == nil {
		var d net.Dialer
		dial = d.DialContext
	}
	conn, err := dial(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	if dl, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(dl)
	}
	frame := make([]byte, 2+len(query))
	binary.BigEndian.PutUint16(frame[0:2], uint16(len(query)))
	copy(frame[2:], query)
	if _, err := conn.Write(frame); err != nil {
		return nil, err
	}
	lenBuf := make([]byte, 2)
	if _, err := io.ReadFull(conn, lenBuf); err != nil {
		return nil, err
	}
	respLen := int(binary.BigEndian.Uint16(lenBuf))
	if respLen < 12 || respLen > 4096 {
		return nil, errors.New("некорректная длина TCP DNS-ответа")
	}
	resp := make([]byte, respLen)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, err
	}
	return resp, nil
}

func (c *dnsChain) exchange(ctx context.Context, u dnsUpstream, query []byte) ([]byte, error) {
	if u.kind == "doh" {
		c.mu.Lock()
		if c.client == nil {
			c.client = newDoHHTTPClientWithDialer(c.dialContext)
		}
		client := c.client
		c.mu.Unlock()
		return dohExchange(ctx, client, u.addr, query, dnsDoHTimeout)
	}
	if u.kind == "tcp" || u.kind == "tls" {
		return streamDNSExchangeWithDial(ctx, u.addr, query, u.kind == "tls", c.dialContext)
	}
	resp, err := udpDNSExchangeWithDial(ctx, u.addr, query, c.dialContext)
	if err == nil && len(resp) > 2 && resp[2]&0x02 != 0 {
		if err := validateDNSReply(query, resp); err != nil {
			return nil, err
		}
		// Ответ обрезан (TC) — тот же сервер по TCP.
		return streamDNSExchangeWithDial(ctx, u.addr, query, false, c.dialContext)
	}
	return resp, err
}

func udpDNSExchange(ctx context.Context, addr string, query []byte) ([]byte, error) {
	return udpDNSExchangeWithDial(ctx, addr, query, nil)
}

func udpDNSExchangeWithDial(ctx context.Context, addr string, query []byte, dial func(context.Context, string, string) (net.Conn, error)) ([]byte, error) {
	dialCtx, cancel := context.WithTimeout(ctx, dnsUDPTimeout)
	defer cancel()
	if dial == nil {
		d := newDoHBootstrapDialer()
		d.Timeout = dnsUDPTimeout
		dial = d.DialContext
	}
	conn, err := dial(dialCtx, "udp", addr)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	deadline := time.Now().Add(dnsUDPTimeout)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = conn.SetDeadline(deadline)
	if _, err := conn.Write(query); err != nil {
		return nil, err
	}
	buf := make([]byte, 4096)
	for {
		n, err := conn.Read(buf)
		if err != nil {
			return nil, err
		}
		// Пропускаем запоздавшие ответы на чужие запросы.
		if n >= 2 && buf[0] == query[0] && buf[1] == query[1] {
			return append([]byte(nil), buf[:n]...), nil
		}
	}
}

func tcpDNSExchange(ctx context.Context, addr string, query []byte) ([]byte, error) {
	return streamDNSExchange(ctx, addr, query, false)
}

func streamDNSExchange(ctx context.Context, addr string, query []byte, encrypted bool) ([]byte, error) {
	return streamDNSExchangeWithDial(ctx, addr, query, encrypted, nil)
}

func streamDNSExchangeWithDial(ctx context.Context, addr string, query []byte, encrypted bool, dial func(context.Context, string, string) (net.Conn, error)) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, dnsTCPTimeout)
	defer cancel()
	if dial == nil {
		dial = newDoHBootstrapDialer().DialContext
	}
	conn, err := dial(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	if encrypted {
		host, _, _ := net.SplitHostPort(addr)
		tlsConn := tls.Client(conn, &tls.Config{
			MinVersion: tls.VersionTLS12,
			ServerName: host,
		})
		if err := tlsConn.HandshakeContext(ctx); err != nil {
			_ = conn.Close()
			return nil, err
		}
		conn = tlsConn
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	_ = conn.SetDeadline(deadline)
	if _, err := conn.Write(frameDNSForTCP(query)); err != nil {
		return nil, err
	}
	var lenBuf [2]byte
	if _, err := io.ReadFull(conn, lenBuf[:]); err != nil {
		return nil, err
	}
	resp := make([]byte, binary.BigEndian.Uint16(lenBuf[:]))
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, err
	}
	return resp, nil
}

func dohExchange(ctx context.Context, client *http.Client, endpoint string, query []byte, timeout time.Duration) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(query))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/dns-message")
	req.Header.Set("Content-Type", "application/dns-message")
	if host := dohHostHeader(endpoint); host != "" {
		req.Host = host
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	kind, _, err := mime.ParseMediaType(resp.Header.Get("Content-Type"))
	if err != nil || kind != "application/dns-message" {
		return nil, errors.New("неверный Content-Type DoH")
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 65536))
	if err == nil && len(body) > 65535 {
		return nil, errors.New("ответ DoH слишком длинный")
	}
	return body, err
}

func shortDNSErr(err error) string {
	if err == nil {
		return ""
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return "таймаут"
	}
	s := err.Error()
	if len(s) > 80 {
		s = s[:80] + "…"
	}
	return s
}

// ─── net.Conn для net.Resolver ───

// chainConn — «соединение», которое отдаётся резолверу Go. Любой
// нестандартный net.Conn Go считает TCP-DNS (с 2-байтовой длиной), поэтому
// запрос приходит обрамлённым, а ответ возвращается так же.
type chainConn struct {
	chain *dnsChain
	ctx   context.Context

	mu       sync.Mutex
	response []byte
	readPos  int
	closed   bool
}

func (c *chainConn) Write(b []byte) (int, error) {
	query := stripDNSWireFrame(b)
	resp, err := c.chain.resolve(c.ctx, query)
	if err != nil {
		return 0, err
	}
	c.mu.Lock()
	c.response = frameDNSForTCP(resp)
	c.readPos = 0
	c.mu.Unlock()
	return len(b), nil
}

func (c *chainConn) Read(b []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return 0, net.ErrClosed
	}
	if c.response == nil {
		return 0, errors.New("dns: read before write")
	}
	if c.readPos >= len(c.response) {
		return 0, io.EOF
	}
	n := copy(b, c.response[c.readPos:])
	c.readPos += n
	return n, nil
}

func (c *chainConn) Close() error {
	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()
	return nil
}

func (c *chainConn) LocalAddr() net.Addr              { return &net.TCPAddr{IP: net.IPv4zero} }
func (c *chainConn) RemoteAddr() net.Addr             { return &net.TCPAddr{IP: net.IPv4zero, Port: 53} }
func (c *chainConn) SetDeadline(time.Time) error      { return nil }
func (c *chainConn) SetReadDeadline(time.Time) error  { return nil }
func (c *chainConn) SetWriteDeadline(time.Time) error { return nil }

// ─── Настройка ───

// parseDNSFallback разбирает -dns-fallback: IP через запятую (IPv4/IPv6,
// можно с портом). Возвращает host:port.
func parseDNSFallback(raw string) []string {
	var out []string
	seen := map[string]bool{}
	for _, part := range strings.Split(raw, ",") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		addr := part
		if ip := net.ParseIP(strings.Trim(part, "[]")); ip != nil {
			if ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() {
				continue
			}
			addr = net.JoinHostPort(ip.String(), "53")
		} else if _, _, err := net.SplitHostPort(part); err != nil {
			continue
		}
		if !seen[addr] {
			seen[addr] = true
			out = append(out, addr)
		}
	}
	return out
}

// buildDNSUpstreams — цепочка для аргумента -go-dns и DNS сети.
func buildDNSUpstreams(arg string, network []string) []dnsUpstream {
	var ups []dnsUpstream
	add := func(kind string, addrs []string, isNetwork, backup bool) {
		for _, a := range addrs {
			ups = append(ups, dnsUpstream{kind: kind, addr: a, network: isNetwork, backup: backup})
		}
	}
	arg = strings.TrimSpace(arg)
	switch {
	case strings.EqualFold(arg, "operator"):
		// DNS сети — основной, Яндекс — запасной. Если сеть не сообщила
		// адреса, Яндекс становится основным.
		add("udp", network, true, false)
		add("udp", goDNSServersForPreset("yandex"), false, len(network) > 0)
		return ups
	case strings.HasPrefix(strings.ToLower(arg), "custom:"):
		ups = parseCustomDNS(arg[len("custom:"):])
	case goDNSIsDoH(arg):
		add("doh", goDoHEndpointsForArg(arg), false, false)
	default:
		add("udp", goDNSServersForArg(arg), false, false)
	}
	add("udp", network, true, true)
	return ups
}

func parseCustomDNS(raw string) []dnsUpstream {
	var upstreams []dnsUpstream
	seen := map[dnsUpstream]bool{}
	for _, entry := range strings.Split(raw, ",") {
		if len(upstreams) == 8 {
			break
		}
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		if ip := net.ParseIP(strings.Trim(entry, "[]")); ip != nil {
			entry = "udp://" + net.JoinHostPort(ip.String(), "53")
		} else if !strings.Contains(entry, "://") {
			host, _, err := net.SplitHostPort(entry)
			if err != nil || net.ParseIP(host) == nil {
				continue
			}
			entry = "udp://" + entry
		}
		u, err := url.Parse(entry)
		if err != nil || u.Hostname() == "" || u.User != nil || u.Fragment != "" {
			continue
		}
		kind := strings.ToLower(u.Scheme)
		port := u.Port()
		if port != "" {
			if number, err := strconv.Atoi(port); err != nil || number < 1 || number > 65535 {
				continue
			}
		}
		switch kind {
		case "https":
			kind = "doh"
			entry = u.String()
		case "udp", "tcp", "tls":
			if u.Path != "" || u.RawQuery != "" {
				continue
			}
			if port == "" {
				port = "53"
				if kind == "tls" {
					port = "853"
				}
			}
			entry = net.JoinHostPort(u.Hostname(), port)
		default:
			continue
		}
		upstream := dnsUpstream{kind: kind, addr: entry}
		if !seen[upstream] {
			seen[upstream] = true
			upstreams = append(upstreams, upstream)
		}
	}
	return upstreams
}

func setupGlobalResolver(arg string, networkDNS []string) {
	ups := buildDNSUpstreams(arg, networkDNS)
	label := goDNSLabel(arg)
	var primary, fallback, network []string
	for _, u := range ups {
		if u.backup {
			fallback = append(fallback, u.String())
		} else {
			primary = append(primary, u.String())
		}
		if u.network {
			network = append(network, u.String())
		}
	}
	switch {
	case strings.EqualFold(strings.TrimSpace(arg), "operator"):
		log.Printf("[КЛИЕНТ] DNS: операторский — DNS сети (%s), запасной — Яндекс", orNone(network))
	case len(fallback) > 0:
		log.Printf("[КЛИЕНТ] DNS: %s (%s), запасной — DNS сети (%s)", label, strings.Join(primary, ", "), strings.Join(fallback, ", "))
	default:
		log.Printf("[КЛИЕНТ] DNS: %s (%s)", label, strings.Join(primary, ", "))
	}

	chain := newDNSChain(label, ups)
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			return &chainConn{chain: chain, ctx: ctx}, nil
		},
	}
}

func orNone(list []string) string {
	if len(list) == 0 {
		return "нет данных о DNS сети"
	}
	return strings.Join(list, ", ")
}
