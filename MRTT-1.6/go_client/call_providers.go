package main

// Провайдеры звонков, у которых TURN берётся по гостевой ссылке на звонок:
// Яндекс Телемост и Одноклассники. VK и MAX остаются как были.
//
// Внутри клиента ссылка хранится как «хеш» с префиксом провайдера:
//
//	tm:<id>  — https://telemost.yandex.ru/j/<id>
//	ok:<id>  — https://ok.ru/call/<id>
//
// Хеши VK префикса не имеют, поэтому их разбор и поведение не меняются.

import (
	"context"
	"errors"
	"fmt"
	"net"
	neturl "net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	providerVK       = "vk"
	providerTelemost = "telemost"
	providerOK       = "ok"

	telemostHashPrefix = "tm:"
	okHashPrefix       = "ok:"

	// Потолок потоков: Телемост не любит много «участников» с одного адреса
	// (каждая группа из 10 потоков — отдельный участник конференции).
	telemostMaxWorkers = 3 * workersPerGroup
	okMaxWorkers       = 100
)

// callLinkError — ошибка со ссылкой на звонок или с доступом к нему: повторять
// запрос бессмысленно, нужно заменить ссылку.
type callLinkError struct{ msg string }

func (e *callLinkError) Error() string { return e.msg }

// callIDPattern — допустимый идентификатор звонка. Он попадает в путь URL,
// поэтому строгий: только буквы, цифры, «_» и «-».
var callIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{4,96}$`)

// callProviderOf определяет провайдера по «хешу» звонка.
func callProviderOf(link string) string {
	switch {
	case strings.HasPrefix(link, telemostHashPrefix):
		return providerTelemost
	case strings.HasPrefix(link, okHashPrefix):
		return providerOK
	default:
		return providerVK
	}
}

// callLinkID возвращает идентификатор звонка без префикса провайдера.
func callLinkID(link string) string {
	switch callProviderOf(link) {
	case providerTelemost:
		return strings.TrimPrefix(link, telemostHashPrefix)
	case providerOK:
		return strings.TrimPrefix(link, okHashPrefix)
	}
	return link
}

// normalizeCallLink распознаёт ссылку Телемоста или Одноклассников (полную,
// без схемы или уже с префиксом tm:/ok:) и приводит её к виду «tm:<id>» /
// «ok:<id>». Для всего остального (в том числе для VK) возвращает false.
func normalizeCallLink(input string) (string, bool) {
	s := strings.Trim(strings.TrimSpace(input), "<>\"'")
	if s == "" {
		return "", false
	}
	lower := strings.ToLower(s)

	for _, p := range []struct{ prefix, hash string }{
		{telemostHashPrefix, telemostHashPrefix},
		{okHashPrefix, okHashPrefix},
	} {
		if strings.HasPrefix(lower, p.prefix) {
			id := strings.TrimSpace(s[len(p.prefix):])
			if callIDPattern.MatchString(id) {
				return p.hash + id, true
			}
			return "", false
		}
	}

	if !strings.Contains(lower, "://") {
		if !strings.HasPrefix(lower, "telemost.") && !strings.HasPrefix(lower, "www.ok.ru") &&
			!strings.HasPrefix(lower, "ok.ru") && !strings.HasPrefix(lower, "m.ok.ru") &&
			!strings.HasPrefix(lower, "odnoklassniki.ru") && !strings.HasPrefix(lower, "www.odnoklassniki.ru") {
			return "", false
		}
		s = "https://" + s
	}
	u, err := neturl.Parse(s)
	if err != nil || u.Hostname() == "" {
		return "", false
	}
	host := strings.ToLower(u.Hostname())
	segments := splitPathSegments(u.Path)

	switch {
	case isTelemostHost(host):
		// https://telemost.yandex.ru/j/<id>
		for i, seg := range segments {
			if seg == "j" && i+1 < len(segments) && callIDPattern.MatchString(segments[i+1]) {
				return telemostHashPrefix + segments[i+1], true
			}
		}
	case isOKHost(host):
		// OK uses both short call URLs and the newer invite URL path:
		// /call/<id>, /call/join/<id>, /calls/<id>, /messages/join/<token>.
		for i, seg := range segments {
			if seg == "messages" && i+2 < len(segments) && segments[i+1] == "join" &&
				callIDPattern.MatchString(segments[i+2]) {
				return okHashPrefix + segments[i+2], true
			}
			if seg != "call" && seg != "calls" {
				continue
			}
			rest := segments[i+1:]
			if len(rest) > 0 && rest[0] == "join" {
				rest = rest[1:]
			}
			if len(rest) > 0 && callIDPattern.MatchString(rest[0]) {
				return okHashPrefix + rest[0], true
			}
		}
	}
	return "", false
}

func splitPathSegments(path string) []string {
	var out []string
	for _, seg := range strings.Split(path, "/") {
		if seg = strings.TrimSpace(seg); seg != "" {
			out = append(out, seg)
		}
	}
	return out
}

func isTelemostHost(host string) bool {
	// telemost.yandex.ru, telemost.yandex.com, telemost.360.yandex.ru и т.п.
	return strings.HasPrefix(host, "telemost.") && strings.Contains(host, ".yandex.")
}

func isOKHost(host string) bool {
	switch strings.TrimPrefix(host, "www.") {
	case "ok.ru", "m.ok.ru", "odnoklassniki.ru":
		return true
	}
	return false
}

// providerLabel — название провайдера для логов и диагностики.
func providerLabel(provider string) string {
	switch provider {
	case providerTelemost:
		return "Телемост"
	case providerOK:
		return "OK"
	}
	return "VK"
}

// providerMaxWorkers — потолок потоков для набора ссылок. Если в наборе
// смешаны провайдеры, берётся самый строгий.
func providerMaxWorkers(hashes []string) (limit int, provider string) {
	provider = providerVK
	for _, h := range hashes {
		switch callProviderOf(h) {
		case providerTelemost:
			return telemostMaxWorkers, providerTelemost
		case providerOK:
			provider = providerOK
		}
	}
	if provider == providerOK {
		return okMaxWorkers, providerOK
	}
	return 0, providerVK
}

// usesCallLinks сообщает, что хотя бы одна ссылка — Телемост или OK.
func usesCallLinks(hashes []string) bool {
	for _, h := range hashes {
		if callProviderOf(h) != providerVK {
			return true
		}
	}
	return false
}

// ─── Срок жизни кредов ───

// turnExpiryFromUsername вытаскивает срок действия из имени TURN REST
// («1767225600:abc» — unix-время до двоеточия). Если имя другого вида,
// возвращает false.
func turnExpiryFromUsername(username string, now time.Time) (time.Time, bool) {
	head, _, found := strings.Cut(username, ":")
	if !found || len(head) < 9 || len(head) > 13 {
		return time.Time{}, false
	}
	n, err := strconv.ParseInt(head, 10, 64)
	if err != nil || n <= 0 {
		return time.Time{}, false
	}
	var exp time.Time
	if n > 1e11 { // миллисекунды
		exp = time.UnixMilli(n)
	} else {
		exp = time.Unix(n, 0)
	}
	// Отсекаем явно левые значения: прошлое и «через год».
	if exp.Before(now) || exp.After(now.Add(48*time.Hour)) {
		return time.Time{}, false
	}
	return exp, true
}

// callCredsExpiry выбирает момент, когда креды пора менять: стандартные
// 10 минут минус запас, но не позже срока из имени TURN и срока ответа.
func callCredsExpiry(now time.Time, username string, serverExpiry time.Time) time.Time {
	exp := now.Add(credentialLifetime - cacheSafetyMargin)
	if e, ok := turnExpiryFromUsername(username, now); ok {
		if c := e.Add(-cacheSafetyMargin); c.Before(exp) {
			exp = c
		}
	}
	if !serverExpiry.IsZero() {
		if c := serverExpiry.Add(-cacheSafetyMargin); c.Before(exp) {
			exp = c
		}
	}
	// Слишком короткий срок хуже, чем частая перевыдача: минимум 45 секунд.
	if min := now.Add(45 * time.Second); exp.Before(min) {
		exp = min
	}
	return exp
}

// parseServerExpiry понимает срок в секундах и в миллисекундах unix-времени.
func parseServerExpiry(raw int64, now time.Time) time.Time {
	if raw <= 0 {
		return time.Time{}
	}
	var t time.Time
	if raw > 1e11 {
		t = time.UnixMilli(raw)
	} else {
		t = time.Unix(raw, 0)
	}
	if t.Before(now) || t.After(now.Add(24*time.Hour)) {
		return time.Time{}
	}
	return t
}

// ─── Очистка списка TURN ───

// iceServerEntry — запись iceServers из ответов Телемоста.
type iceServerEntry struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

// pickTurnServer выбирает из списка ICE-серверов первый, у которого есть
// пригодные TURN-адреса и логин с паролем. STUN-записи пропускаются.
// Адреса turn: идут раньше turns: — TURN поверх TLS клиент не умеет, поэтому
// turns: берётся только если других адресов нет.
func pickTurnServer(servers []iceServerEntry) (user, pass string, addrs []string, err error) {
	for _, s := range servers {
		if s.Username == "" || s.Credential == "" {
			continue
		}
		var plain, secure []string
		for _, u := range s.URLs {
			u = strings.TrimSpace(u)
			switch {
			case strings.HasPrefix(u, "turn:"):
				plain = append(plain, u)
			case strings.HasPrefix(u, "turns:"):
				secure = append(secure, u)
			}
		}
		chosen := plain
		if len(chosen) == 0 {
			chosen = secure
		}
		if list := dedupeStrings(turnURLsToAddresses(chosen)); len(list) > 0 {
			return s.Username, s.Credential, list, nil
		}
	}
	return "", "", nil, fmt.Errorf("в ответе нет TURN-сервера с логином и паролем")
}

func dedupeStrings(in []string) []string {
	seen := make(map[string]struct{}, len(in))
	out := make([]string, 0, len(in))
	for _, s := range in {
		if _, ok := seen[s]; ok || s == "" {
			continue
		}
		seen[s] = struct{}{}
		out = append(out, s)
	}
	return out
}

// ─── Проверка доступности TURN ───

// callProbeTransport — транспорт до TURN, выбранный в приложении (udp/tcp).
// Нужен, чтобы проверять доступность адресов тем же способом, каким потом
// будет идти трафик.
var callProbeTransport atomic.Value

func setCallProbeTransport(transport string) {
	callProbeTransport.Store(normalizeTurnTransport(transport))
}

func getCallProbeTransport() string {
	if v, _ := callProbeTransport.Load().(string); v != "" {
		return v
	}
	return turnTransportUDP
}

var turnProbeDial = func(ctx context.Context, network, addr string) (net.Conn, error) {
	d := net.Dialer{Timeout: 2 * time.Second}
	return d.DialContext(ctx, network, addr)
}

// orderReachableTurn выкидывает недоступные адреса, если доступен хотя бы
// один. Проверка только для TCP: там «соединение не установилось» — надёжный
// признак, а по UDP тишина ничего не доказывает (сервер может не отвечать на
// посторонние пакеты), поэтому для UDP список остаётся как есть.
func orderReachableTurn(ctx context.Context, addrs []string, transport string) []string {
	if len(addrs) < 2 || normalizeTurnTransport(transport) != turnTransportTCP {
		return addrs
	}
	type probe struct {
		addr string
		ok   bool
		rtt  time.Duration
	}
	results := make([]probe, len(addrs))
	var wg sync.WaitGroup
	for i, a := range addrs {
		wg.Add(1)
		go func(i int, a string) {
			defer wg.Done()
			host, port, err := splitHostPortDefault(a, defaultTURNPort)
			if err != nil {
				results[i] = probe{addr: a}
				return
			}
			start := time.Now()
			c, err := turnProbeDial(ctx, "tcp", net.JoinHostPort(host, port))
			if err != nil {
				results[i] = probe{addr: a}
				return
			}
			_ = c.Close()
			results[i] = probe{addr: a, ok: true, rtt: time.Since(start)}
		}(i, a)
	}
	wg.Wait()

	var good []probe
	for _, r := range results {
		if r.ok {
			good = append(good, r)
		}
	}
	if len(good) == 0 {
		return addrs // ничего не ответило: оставляем всё, пусть решает TURN-клиент
	}
	sort.SliceStable(good, func(i, j int) bool { return good[i].rtt < good[j].rtt })
	out := make([]string, len(good))
	for i, g := range good {
		out[i] = g.addr
	}
	return out
}

// ─── Анти-флуд: общий для провайдеров ограничитель частоты запросов ───

// callThrottle выдерживает минимальный интервал между запросами кредов к
// одному провайдеру и не даёт выдавать их параллельно.
type callThrottle struct {
	mu       sync.Mutex
	last     time.Time
	interval time.Duration
}

func newCallThrottle(interval time.Duration) *callThrottle {
	return &callThrottle{interval: interval}
}

// do выполняет fn под замком, выдержав паузу после предыдущего запроса.
func (t *callThrottle) do(ctx context.Context, fn func() error) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	if !t.last.IsZero() {
		if wait := t.interval - time.Since(t.last); wait > 0 {
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				return ctx.Err()
			case <-timer.C:
			}
		}
	}
	defer func() { t.last = time.Now() }()
	return fn()
}

// isCallLinkError сообщает, что ошибка — про саму ссылку на звонок.
func isCallLinkError(err error) bool {
	var e *callLinkError
	return errors.As(err, &e)
}
