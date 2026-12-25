package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	wbDefaultOrigin = "https://chat.wb.ru"
	// Креды звонка WB живут около трёх часов. Каждое обновление — короткий вызов
	// второму аккаунту, поэтому сервер держит их у себя и раздаёт всем.
	wbRenewBefore   = 30 * time.Minute
	wbUnknownExpiry = 2 * time.Hour
	wbLeaseTerm     = 9 * time.Minute
	wbPoolIdle      = 20 * time.Minute
	wbRouteRecheck  = 10 * time.Minute
	wbUserAgent     = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
)

var wbUserID = regexp.MustCompile(`^[A-Za-z0-9_.:-]{1,128}$`)

// wbBindingError называет шаг, на котором отказал WB. rang — второй аккаунт
// уже получил вызов: с повтором не торопимся, чтобы не звонить ему снова и снова.
type wbBindingError struct {
	stage string
	rang  bool
	err   error
}

func (e *wbBindingError) Error() string { return e.err.Error() }
func (e *wbBindingError) Unwrap() error { return e.err }

// wbAccountState — рабочие креды одного аккаунта WB.
type wbAccountState struct {
	turn     chan struct{} // очередь к полям ниже
	source   string        // от каких данных входа эти креды
	creds    wbTURN
	expires  time.Time
	route    wbRoute
	checked  time.Time // когда путь проверен в последний раз
	renewing bool

	failure     error
	failures    int
	failedToken string
	retryAt     time.Time
}

func (a maxAccount) validWB() bool {
	return len(a.Token) > 0 && len(a.Token) <= 8192 && !strings.ContainsAny(a.Token, " \r\n\t") &&
		wbUserID.MatchString(a.UserID) &&
		(a.CalleeID == "" || wbUserID.MatchString(a.CalleeID) && a.CalleeID != a.UserID) &&
		len(a.ValidationKey) <= 1024 && !strings.ContainsAny(a.ValidationKey, " \r\n\t;") &&
		len(a.Cookies) <= 16384 && !strings.ContainsAny(a.Cookies, "\r\n") &&
		len(a.DeviceID) <= 128 && len(a.VKCalls) == 0 && len(a.UserAgent) == 0 &&
		a.ConversationID == "" && a.GroupID == ""
}

func (p *accountBindingProvider) wbState(account string) *wbAccountState {
	p.wbMu.Lock()
	defer p.wbMu.Unlock()
	if p.wbStates == nil {
		p.wbStates = make(map[string]*wbAccountState)
	}
	s := p.wbStates[account]
	if s == nil {
		s = &wbAccountState{turn: make(chan struct{}, 1)}
		p.wbStates[account] = s
	}
	return s
}

func (s *wbAccountState) lock(ctx context.Context) error {
	select {
	case s.turn <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *wbAccountState) unlock() { <-s.turn }

func wbSource(a maxAccount, callee string) string {
	sum := sha256.Sum256([]byte(a.UserID + "\x00" + callee))
	return string(sum[:])
}

func (s *wbAccountState) usable(source string, now time.Time) bool {
	return s.source == source && s.creds.user != "" && now.Add(time.Minute).Before(s.expires)
}

// recheck проверяет путь ещё раз на тех же кредах, без нового звонка.
func (p *accountBindingProvider) recheckWB(ctx context.Context, grant bindingGrant, creds wbTURN) (wbRoute, error) {
	vps, err := resolvePeerIPv4(ctx, grant.Peer)
	if err != nil {
		return wbRoute{}, err
	}
	probe := p.wbProbe
	if probe == nil {
		probe = chooseWBRoute
	}
	return probe(ctx, creds, vps)
}

func (s *wbAccountState) setRoute(route wbRoute) {
	if old := s.route.pool; old != nil && old != route.pool {
		// Воркеры на прежних каналах доживают сами.
		go retireWBPool(old)
	}
	s.route, s.checked = route, time.Now()
}

// wbLease раздаёт сохранённые креды звонка и вовремя берёт новые.
func (p *accountBindingProvider) wbLease(ctx context.Context, grant bindingGrant) (bindingLease, error) {
	account, err := p.store.load(grant.Account)
	if err != nil {
		return bindingLease{}, &wbBindingError{stage: "session", err: err}
	}
	if account.Transport != "wb" {
		return bindingLease{}, &wbBindingError{stage: "session", err: errors.New("TURN binding: account belongs to another provider")}
	}
	callee, calleeFrom, err := p.wbCallee(grant.Account, account)
	if err != nil {
		return bindingLease{}, &wbBindingError{stage: "callee", err: err}
	}
	source := wbSource(account, callee)
	state := p.wbState(grant.Account)
	if err := state.lock(ctx); err != nil {
		return bindingLease{}, &wbBindingError{stage: "wait", err: errors.New("WB: сервер ещё получает доступ, повторите")}
	}
	defer state.unlock()
	now := time.Now()
	if state.usable(source, now) && state.route.pool != nil && len(state.route.pool.addresses()) == 0 {
		log.Printf("[WB] Аккаунт %s: каналов на TURN не осталось, открываю заново", grant.Account)
		if route, err := p.recheckWB(ctx, grant, state.creds); err == nil {
			state.setRoute(route)
			log.Printf("[WB] Аккаунт %s: %s", grant.Account, route.note)
		} else {
			log.Printf("[WB] Аккаунт %s: прежние креды больше не годятся: %v", grant.Account, err)
			state.creds = wbTURN{}
		}
	}
	if state.usable(source, now) {
		if state.route.pool == nil && now.Sub(state.checked) > wbRouteRecheck && !state.renewing {
			// WB меняет правила без предупреждения: прямой путь проверяем и дальше.
			state.renewing = true
			go p.recheckDirectWB(grant, state)
		}
		if now.Add(wbRenewBefore).After(state.expires) && !state.renewing && now.After(state.retryAt) {
			// Старые креды ещё живы: телефоны не ждут, пока сервер берёт новые.
			state.renewing = true
			go p.renewWB(grant, account, callee, calleeFrom, source, state)
		}
		return state.lease(grant, now)
	}
	if state.source == source && state.failure != nil && now.Before(state.retryAt) && state.failedToken == account.Token {
		return bindingLease{}, state.failure
	}
	creds, expires, route, err := p.fetchWB(ctx, grant, account, callee, calleeFrom)
	state.store(source, account.Token, creds, expires, route, err)
	if err != nil {
		return bindingLease{}, err
	}
	return state.lease(grant, time.Now())
}

func (p *accountBindingProvider) renewWB(grant bindingGrant, account maxAccount, callee, calleeFrom, source string, state *wbAccountState) {
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	creds, expires, route, err := p.fetchWB(ctx, grant, account, callee, calleeFrom)
	_ = state.lock(context.Background())
	defer state.unlock()
	state.renewing = false
	if err != nil {
		state.noteFailure(account.Token, err)
		log.Printf("[WB] Аккаунт %s: новые креды не получены, прежние действуют ещё %s: %v", grant.Account,
			time.Until(state.expires).Round(time.Minute), err)
		return
	}
	state.store(source, account.Token, creds, expires, route, nil)
}

func (p *accountBindingProvider) recheckDirectWB(grant bindingGrant, state *wbAccountState) {
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	_ = state.lock(context.Background())
	creds := state.creds
	state.unlock()
	route, err := p.recheckWB(ctx, grant, creds)
	_ = state.lock(context.Background())
	defer state.unlock()
	state.renewing, state.checked = false, time.Now()
	if err != nil {
		log.Printf("[WB] Аккаунт %s: повторная проверка пути не прошла: %v", grant.Account, err)
		return
	}
	if state.creds.user != creds.user {
		if route.pool != nil {
			route.pool.Close()
		}
		return
	}
	if route.pool != nil {
		log.Printf("[WB] Аккаунт %s: путь сменился — %s", grant.Account, route.note)
	}
	state.setRoute(route)
}

func (s *wbAccountState) noteFailure(token string, err error) {
	s.failure, s.failedToken = err, token
	s.failures++
	delay := min(20*time.Second*time.Duration(s.failures), 2*time.Minute)
	var wbErr *wbBindingError
	if errors.As(err, &wbErr) && wbErr.rang {
		delay = min(3*time.Minute*time.Duration(s.failures), 20*time.Minute)
	}
	s.retryAt = time.Now().Add(delay)
}

func (s *wbAccountState) store(source, token string, creds wbTURN, expires time.Time, route wbRoute, err error) {
	if s.source != source {
		s.failures = 0
	}
	s.source = source
	if err != nil {
		s.noteFailure(token, err)
		return
	}
	s.creds, s.expires = creds, expires
	s.setRoute(route)
	s.failure, s.failures, s.retryAt = nil, 0, time.Time{}
}

func retireWBPool(pool *wbRelayPool) {
	deadline := time.Now().Add(6 * time.Hour)
	for !pool.idle(wbPoolIdle) && time.Now().Before(deadline) {
		time.Sleep(time.Minute)
	}
	pool.Close()
}

func (s *wbAccountState) lease(grant bindingGrant, now time.Time) (bindingLease, error) {
	if s.route.pool != nil {
		s.route.pool.touch()
	}
	return bindingLease{
		Username: s.creds.user, Password: s.creds.password, URLs: slices.Clone(s.route.urls),
		ExpiresAt:  min(now.Add(wbLeaseTerm).Unix(), s.expires.Unix(), grant.ExpiresAt),
		RelayPeers: s.route.peers(),
	}, nil
}

// wbCallee — кому звонить. Самому себе WB звонить не даёт, нужен второй аккаунт:
// указанный при входе или другой аккаунт WB, добавленный на этот сервер.
func (p *accountBindingProvider) wbCallee(id string, account maxAccount) (callee, from string, _ error) {
	if account.CalleeID != "" {
		return account.CalleeID, "указан при входе", nil
	}
	accounts, err := p.store.listAccounts()
	if err != nil {
		return "", "", err
	}
	var ids []string
	for other, provider := range accounts {
		if provider == "wb" && other != id {
			ids = append(ids, other)
		}
	}
	slices.Sort(ids)
	for _, other := range ids {
		if second, err := p.store.load(other); err == nil && second.UserID != "" && second.UserID != account.UserID {
			return second.UserID, "аккаунт " + other, nil
		}
	}
	return "", "", errors.New("WB: некому звонить. Добавьте на сервер второй аккаунт WB или укажите при входе его ID, имя или ссылку")
}

func (p *accountBindingProvider) wbOrigin() string {
	if p.wbAPI != "" {
		return p.wbAPI
	}
	return wbDefaultOrigin
}

type wbHTTPError struct {
	status int
	detail string
}

func (e *wbHTTPError) Error() string {
	text := fmt.Sprintf("HTTP %d", e.status)
	switch e.status {
	case http.StatusUnauthorized:
		text += " (WB не принял вход)"
	case http.StatusForbidden:
		text += " (WB запретил)"
	case http.StatusTooManyRequests:
		text += " (слишком часто)"
	case 498:
		text += " (защита WB от роботов)"
	}
	if e.detail != "" {
		text += ": " + e.detail
	}
	return text
}

// wbErrorDetail — короткая причина из ответа WB. Только поля с текстом ошибки:
// токены и логины в журнал не попадают.
func wbErrorDetail(body []byte) string {
	var parsed map[string]any
	if json.Unmarshal(body, &parsed) != nil {
		return wbPlainDetail(body)
	}
	if nested, ok := parsed["error"].(map[string]any); ok {
		parsed = nested
	}
	var parts []string
	for _, key := range []string{"code", "message", "error", "reason", "detail"} {
		var text string
		switch v := parsed[key].(type) {
		case string:
			text = v
		case float64:
			text = strconv.FormatFloat(v, 'f', -1, 64)
		}
		text = strings.Map(func(r rune) rune {
			if r < ' ' {
				return ' '
			}
			return r
		}, text)
		if runes := []rune(text); len(runes) > 120 {
			text = string(runes[:120])
		}
		if text != "" && !slices.Contains(parts, text) {
			parts = append(parts, text)
		}
	}
	return strings.Join(parts, " ")
}

// wbPlainDetail — то же для ответа, который не разобрался как JSON.
func wbPlainDetail(body []byte) string {
	text := strings.Map(func(r rune) rune {
		if r < ' ' || r > '~' {
			return ' '
		}
		return r
	}, string(body))
	text = strings.Join(strings.Fields(text), " ")
	if text == "" || strings.HasPrefix(text, "<") {
		return ""
	}
	if runes := []rune(text); len(runes) > 120 {
		text = string(runes[:120])
	}
	return text
}

// wbAuthHint — чем WB объясняет отказ в заголовке ответа. По нему видно, какой
// вход WB теперь ждёт.
func wbAuthHint(header http.Header) string {
	if header == nil {
		return ""
	}
	return wbPlainDetail([]byte(header.Get("Www-Authenticate")))
}

// wbRequest — запрос к WB от имени вошедшего аккаунта.
func (p *accountBindingProvider) wbRequest(ctx context.Context, account maxAccount, method, path string, body, out any) (*http.Response, error) {
	var payload io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		payload = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, p.wbOrigin()+path, payload)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Origin", wbDefaultOrigin)
	req.Header.Set("Referer", wbDefaultOrigin+"/web/")
	req.Header.Set("User-Agent", wbUserAgent)
	req.Header.Set("Authorization", "Bearer "+account.Token)
	cookies := account.Cookies
	if account.ValidationKey != "" {
		// Без ключа WB через 15 минут отвечает 401. Сайт шлёт его и кукой.
		req.Header.Set("x-wbid-sdk-validation-key", account.ValidationKey)
		cookies = mergeOKCookies(cookies, []*http.Cookie{{Name: "wbid-sdk-validation-key", Value: account.ValidationKey}})
	}
	if cookies != "" {
		req.Header.Set("Cookie", cookies)
	}
	resp, err := p.http.Do(req)
	if err != nil {
		return nil, fmt.Errorf("нет связи с chat.wb.ru (%s)", transportCause(err))
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 256<<10))
	if err != nil {
		return resp, fmt.Errorf("ответ WB не дочитан (%s)", transportCause(err))
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		detail := strings.TrimSpace(wbErrorDetail(data) + " " + wbAuthHint(resp.Header))
		return resp, &wbHTTPError{resp.StatusCode, detail}
	}
	if out != nil && json.Unmarshal(data, out) != nil {
		return resp, errors.New("WB прислал непонятный ответ")
	}
	return resp, nil
}

func isWBStatus(err error, status int) bool {
	var httpErr *wbHTTPError
	return errors.As(err, &httpErr) && httpErr.status == status
}

// wbTokenExpiry — срок токена из него самого; ноль, если не читается.
func wbTokenExpiry(token string) time.Time {
	parts := strings.Split(token, ".")
	if len(parts) < 2 {
		return time.Time{}
	}
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(parts[1], "="))
	if err != nil {
		return time.Time{}
	}
	var claims struct {
		Exp float64 `json:"exp"`
	}
	if json.Unmarshal(raw, &claims) != nil || claims.Exp <= 0 {
		return time.Time{}
	}
	return time.Unix(int64(claims.Exp), 0)
}

// wbTokenHint — что посоветовать человеку, когда WB не принял вход. Если срок
// токена ещё не вышел, дело не в сроке: менять вход бессмысленно.
func wbTokenHint(token string) string {
	if end := wbTokenExpiry(token); end.IsZero() || time.Now().Before(end) {
		// Вход живой: значит дело не в сроке, а в том, что WB перестал принимать
		// этот токен в API звонков. Входить заново бессмысленно — так и скажем.
		return "вход ещё действителен, но WB не принимает токен в API звонков (Token validation failed) — адресов для туннеля он больше не выдаёт"
	}
	return "вход истёк, войдите в WB Chat заново"
}

var wbJWT = regexp.MustCompile(`eyJ[\w-]{8,}\.[\w-]{8,}\.[\w-]{8,}`)

// wbClaims — открытая часть токена; nil, если это не JWT.
func wbClaims(token string) map[string]any {
	parts := strings.Split(token, ".")
	if len(parts) < 2 {
		return nil
	}
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(parts[1], "="))
	if err != nil {
		return nil
	}
	var claims map[string]any
	if json.Unmarshal(raw, &claims) != nil {
		return nil
	}
	return claims
}

// wbAuth — одна пара «токен и ключ», с которой можно прийти в WB.
type wbAuth struct {
	token, key string
	from       string
	score      int
}

const wbMaxAuths = 6

// wbAuths перечисляет, с чем идти в WB. В куках сайта лежит сразу несколько
// токенов: рабочий, для обновления входа и от других сайтов WB. Рабочий узнаётся
// по полю validation_key: токен привязан к ключу, сам ключ лежит в соседней куке.
func wbAuths(account maxAccount) []wbAuth {
	type cookie struct{ name, value string }
	var jar []cookie
	for _, part := range strings.Split(account.Cookies, ";") {
		name, value, ok := strings.Cut(strings.TrimSpace(part), "=")
		if !ok || name == "" {
			continue
		}
		if plain, err := url.QueryUnescape(value); err == nil && strings.Contains(value, "%") {
			value = plain
		}
		jar = append(jar, cookie{name, strings.Trim(value, "\"")})
	}
	keys := []string{account.ValidationKey}
	for _, c := range jar {
		if low := strings.ToLower(c.name); strings.Contains(low, "valid") && strings.Contains(low, "key") {
			keys = append(keys, c.value)
		}
	}
	keyFor := func(claim string) string {
		if claim == "" {
			return ""
		}
		check := func(value string) bool {
			sum := sha256.Sum256([]byte(value))
			return value == claim || strings.EqualFold(hex.EncodeToString(sum[:]), claim) ||
				base64.RawURLEncoding.EncodeToString(sum[:]) == strings.TrimRight(claim, "=") ||
				base64.StdEncoding.EncodeToString(sum[:]) == claim
		}
		for _, key := range keys {
			if key != "" && check(key) {
				return key
			}
		}
		for _, c := range jar {
			if len(c.value) >= 8 && len(c.value) <= 1024 && check(c.value) {
				return c.value
			}
		}
		return ""
	}
	var out []wbAuth
	add := func(token, from string, bonus int) {
		if token == "" || len(token) > 8192 || slices.ContainsFunc(out, func(a wbAuth) bool { return a.token == token }) {
			return
		}
		claims := wbClaims(token)
		if end := wbTokenExpiry(token); !end.IsZero() && time.Now().After(end) && bonus == 0 {
			return
		}
		a := wbAuth{token: token, from: from, score: bonus}
		if claim, _ := claims["validation_key"].(string); claim != "" {
			a.score += 8
			if a.key = keyFor(claim); a.key != "" {
				a.score += 4
				a.from += ", ключ от него"
			}
		}
		if a.key == "" {
			a.key = account.ValidationKey
		}
		if kind, _ := claims["type"].(string); strings.Contains(strings.ToLower(kind), "refresh") || claims["phone"] != nil {
			a.score -= 6
		}
		out = append(out, a)
	}
	add(account.Token, "сохранённый", 1)
	for _, c := range jar {
		for _, token := range wbJWT.FindAllString(c.value, 3) {
			add(token, "кука "+wbCookieName(c.name), 0)
		}
	}
	slices.SortStableFunc(out, func(a, b wbAuth) int { return b.score - a.score })
	for _, key := range keys {
		// Ключей бывает несколько: лучший токен пробуем и с остальными.
		if key != "" && len(out) > 0 && !slices.ContainsFunc(out, func(a wbAuth) bool { return a.token == out[0].token && a.key == key }) {
			best := out[0]
			best.key, best.from = key, best.from+", другой ключ"
			out = append(out, best)
		}
	}
	return out[:min(len(out), wbMaxAuths)]
}

func wbCookieName(name string) string {
	if len(name) > 40 {
		return name[:40]
	}
	return name
}

// describe — что за токен, без самого токена и номеров человека.
func (a wbAuth) describe() string {
	claims := wbClaims(a.token)
	var parts []string
	for _, name := range []string{"type", "client_id", "aud", "scope", "application", "version"} {
		if value, ok := claims[name]; ok {
			text := fmt.Sprint(value)
			if len(text) > 60 {
				text = strings.ToValidUTF8(text[:60], "")
			}
			parts = append(parts, name+"="+strconv.Quote(text))
		}
	}
	if end := wbTokenExpiry(a.token); !end.IsZero() {
		parts = append(parts, "до "+end.UTC().Format("02.01 15:04"))
	}
	if len(parts) == 0 {
		return a.from
	}
	return a.from + "; " + strings.Join(parts, " ")
}

// wbCookieValue достаёт значение куки по имени: часть входа WB лежит в куках,
// которые страница видит только как httpOnly.
func wbCookieValue(cookies, name string) string {
	for _, part := range strings.Split(cookies, ";") {
		key, value, ok := strings.Cut(strings.TrimSpace(part), "=")
		if !ok || !strings.EqualFold(strings.TrimSpace(key), name) {
			continue
		}
		if plain, err := url.QueryUnescape(value); err == nil && strings.Contains(value, "%") {
			value = plain
		}
		return strings.Trim(value, "\"")
	}
	return ""
}

// refreshWBSession берёт у WB новый токен по сохранённым кукам и записывает его
// в аккаунт, чтобы вход не пришлось повторять каждый месяц.
func (p *accountBindingProvider) refreshWBSession(ctx context.Context, id string, account maxAccount) (maxAccount, error) {
	if account.Cookies == "" {
		return account, errors.New("нет сохранённых кук")
	}
	const path = "/oauth-bff/api/v1/token"
	// WB менял этот запрос несколько раз: GET, POST с пустым телом, POST с полями.
	// 405 и 400 значат «не так спросили», поэтому пробуем следующий вид, а чем
	// ответил каждый — пишем в журнал.
	type attempt struct {
		name, method string
		body         any
	}
	// WB отвечает: «Неверные параметры: clientId, grantType». Какой именно обмен
	// он ждёт, приходится выяснять по его же ответам, поэтому пробуем по очереди:
	// обмен по куке обновления (она httpOnly, но сервер её сохранил), затем
	// сессионные виды, и в конце старый GET.
	refresh := wbCookieValue(account.Cookies, "wbid-sdk-refresh")
	grants := []string{"refresh_token", "session", "cookie"}
	var attempts []attempt
	for _, grant := range grants {
		body := map[string]any{"clientId": "wb_workspace_web", "grantType": grant}
		if refresh != "" {
			body["refreshToken"] = refresh
		}
		if account.DeviceID != "" {
			body["deviceId"] = account.DeviceID
		}
		attempts = append(attempts, attempt{"POST grantType=" + grant, http.MethodPost, body})
	}
	attempts = append(attempts, attempt{"GET", http.MethodGet, nil})
	var answer map[string]any
	var resp *http.Response
	var err error
	for _, a := range attempts {
		answer = map[string]any{}
		resp, err = p.wbRequest(ctx, account, a.method, path, a.body, &answer)
		if err == nil {
			break
		}
		status := 0
		if resp != nil {
			status = resp.StatusCode
		}
		log.Printf("[WB] Аккаунт %s: обновление входа (%s): %v", id, a.name, err)
		if status != http.StatusMethodNotAllowed && status != http.StatusNotFound && status != http.StatusBadRequest {
			break
		}
	}
	if err != nil {
		return account, err
	}
	pick := func(names ...string) string {
		places := []map[string]any{answer}
		for _, name := range []string{"data", "result", "payload"} {
			if inner, ok := answer[name].(map[string]any); ok {
				places = append(places, inner)
			}
		}
		for _, place := range places {
			for _, name := range names {
				if text, ok := place[name].(string); ok && text != "" {
					return text
				}
			}
		}
		return ""
	}
	fresh := account
	fresh.Cookies = mergeOKCookies(account.Cookies, resp.Cookies())
	if key := pick("validationKey", "validation_key"); key != "" {
		fresh.ValidationKey = key
	}
	if token := pick("accessToken", "access_token", "token"); token != "" {
		fresh.Token = token
	} else if fresh.Cookies == account.Cookies {
		return account, errors.New("WB не прислал новый токен")
	} else if auths := wbAuths(fresh); len(auths) > 0 {
		// Новый токен пришёл кукой.
		fresh.Token, fresh.ValidationKey = auths[0].token, auths[0].key
	}
	if !fresh.validWB() {
		return account, errors.New("WB прислал непонятный токен")
	}
	p.saveWBSession(id, account.Token, fresh)
	return fresh, nil
}

// saveWBSession записывает вход, если за это время не вошли заново.
func (p *accountBindingProvider) saveWBSession(id, before string, fresh maxAccount) {
	lock, err := p.store.lock(id)
	if err != nil {
		return // запишем в следующий раз, токен уже годен
	}
	defer lock.Close()
	stored, err := p.store.load(id)
	if err != nil || stored.Token != before {
		return
	}
	fresh.CalleeID = stored.CalleeID
	if err := p.store.save(id, fresh); err != nil {
		log.Printf("[WB] Аккаунт %s: новый вход не записан: %v", id, err)
	}
}

type wbCall struct {
	CallID    string `json:"callId"`
	Version   any    `json:"version"`
	RTCConfig struct {
		ICEServers []struct {
			URLs       json.RawMessage `json:"urls"`
			URL        string          `json:"url"`
			Username   string          `json:"username"`
			Credential string          `json:"credential"`
		} `json:"iceServers"`
	} `json:"rtcConfig"`
}

func (c wbCall) version() string {
	switch v := c.Version.(type) {
	case string:
		if v != "" {
			return v
		}
	case float64:
		return strconv.FormatInt(int64(v), 10)
	}
	return "1"
}

func (c wbCall) turn() wbTURN {
	var out wbTURN
	for _, server := range c.RTCConfig.ICEServers {
		if server.Username == "" || server.Credential == "" {
			continue
		}
		var urls []string
		if json.Unmarshal(server.URLs, &urls) != nil {
			var one string
			if json.Unmarshal(server.URLs, &one) == nil {
				urls = []string{one}
			}
		}
		if server.URL != "" {
			urls = append(urls, server.URL)
		}
		if out.user != "" && (out.user != server.Username || out.password != server.Credential) {
			continue
		}
		for _, raw := range urls {
			scheme, _, _ := strings.Cut(raw, ":")
			if (strings.EqualFold(scheme, "turn") || strings.EqualFold(scheme, "turns")) &&
				len(raw) <= 512 && len(out.urls) < 8 && !slices.Contains(out.urls, raw) {
				out.urls = append(out.urls, raw)
				out.user, out.password = server.Username, server.Credential
			}
		}
	}
	return out
}

// wbCredsExpiry: логин TURN начинается со срока «<unix>:<кто>».
func wbCredsExpiry(user string, now time.Time) time.Time {
	stamp, _, _ := strings.Cut(user, ":")
	if at, err := strconv.ParseInt(stamp, 10, 64); err == nil && at > now.Unix() && at < now.Add(48*time.Hour).Unix() {
		return time.Unix(at, 0)
	}
	return now.Add(wbUnknownExpiry)
}

// fetchWB проходит весь путь: вход, вызов, отмена вызова, проверка TURN.
// Каждый шаг пишется в журнал сервера.
func (p *accountBindingProvider) fetchWB(ctx context.Context, grant bindingGrant, account maxAccount, callee, calleeFrom string) (wbTURN, time.Time, wbRoute, error) {
	id := grant.Account
	fail := func(stage string, rang bool, err error) (wbTURN, time.Time, wbRoute, error) {
		log.Printf("[WB] Аккаунт %s: ОТКАЗ на шаге «%s»: %v", id, stage, err)
		return wbTURN{}, time.Time{}, wbRoute{}, &wbBindingError{stage: stage, rang: rang, err: fmt.Errorf("WB: %w", err)}
	}
	started := time.Now()
	expiry := wbTokenExpiry(account.Token)
	term := "срок неизвестен"
	if !expiry.IsZero() {
		term = "действует до " + expiry.UTC().Format("02.01.2006 15:04") + " UTC"
	}
	log.Printf("[WB] Аккаунт %s: беру доступ. Токен %s, ключ проверки %s, куки %s, кому звонить: %s", id, term,
		presence(account.ValidationKey), presence(account.Cookies), calleeFrom)
	refreshed := false
	refresh := func(why string) error {
		refreshed = true
		fresh, err := p.refreshWBSession(ctx, id, account)
		if err != nil {
			log.Printf("[WB] Аккаунт %s: обновить вход не вышло (%s): %v", id, why, err)
			return err
		}
		account = fresh
		log.Printf("[WB] Аккаунт %s: вход обновлён (%s)", id, why)
		return nil
	}
	if !expiry.IsZero() && time.Until(expiry) < 72*time.Hour {
		if err := refresh("срок подходит к концу"); err != nil && time.Now().After(expiry) {
			return fail("token", false, errors.New("вход истёк, войдите в WB Chat заново"))
		}
	}

	var call wbCall
	initiate := func() error {
		call = wbCall{}
		_, err := p.wbRequest(ctx, account, http.MethodPost, "/api/vcs/v1/p2p/calls:initiateCall", map[string]any{
			"calleeId": callee, "callType": "CALL_TYPE_AUDIO", "idempotencyKey": newCallID(),
		}, &call)
		return err
	}
	// Отказ 401 никому не звонит, поэтому подходящий токен можно искать перебором.
	enter := func() (err error) {
		before := account
		for i, auth := range wbAuths(before) {
			account.Token, account.ValidationKey = auth.token, auth.key
			if err = initiate(); !isWBStatus(err, http.StatusUnauthorized) {
				if account.Token != before.Token || account.ValidationKey != before.ValidationKey {
					log.Printf("[WB] Аккаунт %s: подошёл токен %d (%s)", id, i+1, auth.describe())
					if err == nil {
						p.saveWBSession(id, before.Token, account)
					}
				}
				return err
			}
			log.Printf("[WB] Аккаунт %s: токен %d не принят (%s): %v", id, i+1, auth.describe(), err)
			if ctx.Err() != nil {
				break
			}
		}
		account = before
		return err
	}
	err := enter()
	if isWBStatus(err, http.StatusUnauthorized) && !refreshed {
		// Отказ вызова важнее отказа обновления: если обновить вход нечем, а
		// токен ещё жив, человеку надо сказать про токен, а не про «вход истёк».
		callErr := err
		if refreshErr := refresh("WB ответил 401"); refreshErr != nil {
			log.Printf("[WB] Аккаунт %s: обновить вход не вышло (%v), оставляю отказ вызова", id, refreshErr)
			err = callErr
		} else {
			err = enter()
		}
	}
	if isWBStatus(err, http.StatusForbidden) {
		// Звонки от незнакомых WB запрещает: добавляем друг друга в контакты.
		log.Printf("[WB] Аккаунт %s: звонок запрещён (%v), добавляю второй аккаунт в контакты и повторяю", id, err)
		p.introduceWB(ctx, id, account, callee)
		err = initiate()
	}
	if err != nil {
		switch {
		case isWBStatus(err, http.StatusUnauthorized):
			return fail("token", false, fmt.Errorf("%w; %s", err, wbTokenHint(account.Token)))
		case isWBStatus(err, http.StatusForbidden):
			return fail("start-call", false, fmt.Errorf("%w; второй аккаунт должен разрешить звонки в настройках приватности WB Chat или написать первому", err))
		}
		return fail("start-call", false, err)
	}
	if call.CallID == "" {
		return fail("start-call", true, errors.New("в ответе нет номера звонка"))
	}
	log.Printf("[WB] Аккаунт %s: звонок создан за %d мс", id, time.Since(started).Milliseconds())
	p.cancelWBCall(ctx, id, account, call)

	creds := call.turn()
	if creds.user == "" {
		return fail("turn", true, errors.New("в звонке нет TURN"))
	}
	expires := wbCredsExpiry(creds.user, time.Now())
	log.Printf("[WB] Аккаунт %s: TURN %s, действует %s", id, turnHostsForLog(creds.urls), time.Until(expires).Round(time.Minute))

	route, err := p.recheckWB(ctx, grant, creds)
	if err != nil {
		stage := "turn"
		if errors.Is(err, errWBRelayClosed) {
			stage = "relay-closed"
		}
		return fail(stage, true, err)
	}
	log.Printf("[WB] Аккаунт %s: готово за %d мс, %s", id, time.Since(started).Milliseconds(), route.note)
	return creds, expires, route, nil
}

func presence(value string) string {
	if value == "" {
		return "нет"
	}
	return "есть"
}

func resolvePeerIPv4(ctx context.Context, peer string) (net.IP, error) {
	host, _, err := net.SplitHostPort(peer)
	if err != nil {
		return nil, errors.New("неверный адрес сервера в привязке")
	}
	if ip := net.ParseIP(host); ip != nil {
		if v4 := ip.To4(); v4 != nil {
			return v4, nil
		}
		return nil, errors.New("TURN WB работает только с IPv4, а у сервера адрес IPv6")
	}
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip4", host)
	if err != nil || len(ips) == 0 {
		return nil, fmt.Errorf("адрес сервера %s не находится", host)
	}
	return ips[0].To4(), nil
}

// cancelWBCall сразу кладёт трубку. Выданные креды после этого остаются рабочими.
func (p *accountBindingProvider) cancelWBCall(ctx context.Context, id string, account maxAccount, call wbCall) {
	// Не отменить звонок хуже, чем задержаться: второй аккаунт продолжит звонить.
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 6*time.Second)
	defer cancel()
	body := map[string]any{"callId": call.CallID, "expectedVersion": call.version()}
	_, err := p.wbRequest(ctx, account, http.MethodPost, "/api/vcs/v1/p2p/calls:cancelCall", body, nil)
	if err == nil {
		log.Printf("[WB] Аккаунт %s: звонок отменён", id)
		return
	}
	log.Printf("[WB] Аккаунт %s: отмена звонка не прошла (%v), завершаю его", id, err)
	body["endReason"] = "END_REASON_HANGUP"
	if _, err := p.wbRequest(ctx, account, http.MethodPost, "/api/vcs/v1/p2p/calls:endCall", body, nil); err != nil {
		log.Printf("[WB] Аккаунт %s: завершить звонок не вышло: %v", id, err)
	}
}

// introduceWB добавляет аккаунты друг другу в контакты; второй — только если он
// тоже добавлен на этот сервер.
func (p *accountBindingProvider) introduceWB(ctx context.Context, id string, account maxAccount, callee string) {
	add := func(owner string, from maxAccount, to string) {
		_, err := p.wbRequest(ctx, from, http.MethodPost,
			"/api/platform/v2/users/"+from.UserID+"/contacts?contactId="+to, map[string]string{"name": "MRTT", "lastName": ""}, nil)
		if err != nil {
			log.Printf("[WB] Аккаунт %s: контакт не добавлен: %v", owner, err)
		}
	}
	add(id, account, callee)
	accounts, err := p.store.listAccounts()
	if err != nil {
		return
	}
	for other, provider := range accounts {
		if provider != "wb" || other == id {
			continue
		}
		if second, err := p.store.load(other); err == nil && second.UserID == callee {
			add(other, second, account.UserID)
			return
		}
	}
}

type wbProviderState struct {
	wbMu     sync.Mutex
	wbStates map[string]*wbAccountState
	wbAPI    string // подмена адреса в тестах
	wbProbe  func(context.Context, wbTURN, net.IP) (wbRoute, error)
}
