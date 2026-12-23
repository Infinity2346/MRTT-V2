package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const (
	okDefaultCallTokenURL = "https://ok.ru/web-api/v2/videochat/getCallToken"
	okWebOrigin           = "https://ok.ru"
	// okPortalKey — публичный ключ приложения веб-версии ok.ru в API звонков.
	okPortalKey     = "CPCCMQKGDIHBABABA"
	okCallsEndpoint = "https://calls.okcdn.ru/fb.do"
	okCallsFallback = "https://api.ok.ru/fb.do"
)

type okCookieJar struct{ source, current string }

type okBindingError struct {
	stage string
	err   error
}

func (e *okBindingError) Error() string { return e.err.Error() }
func (e *okBindingError) Unwrap() error { return e.err }

type okCallTokenResult struct {
	Token   string
	APIBase string
}

func (p *accountBindingProvider) okLease(ctx context.Context, grant bindingGrant, account maxAccount) (bindingLease, error) {
	call := account.callState(grant.callSlot)
	previousID := call.ID
	lease, err := p.okLeaseForCall(ctx, grant, account, &call)
	if err != nil || previousID == call.ID {
		return lease, err
	}
	account.setCallState(grant.callSlot, call)
	if err := p.store.save(grant.Account, account); err != nil {
		return bindingLease{}, &okBindingError{stage: "save", err: err}
	}
	return lease, nil
}

func (p *accountBindingProvider) okCallTokenEndpoint() string {
	if p.okAPI != "" {
		return p.okAPI
	}
	return okDefaultCallTokenURL
}

func (p *accountBindingProvider) getCachedOKToken(accountID string) (okCallTokenResult, bool) {
	p.okCacheMu.Lock()
	defer p.okCacheMu.Unlock()
	if p.okTokens == nil {
		return okCallTokenResult{}, false
	}
	entry, ok := p.okTokens[accountID]
	if !ok || !time.Now().Before(entry.expires) {
		delete(p.okTokens, accountID)
		return okCallTokenResult{}, false
	}
	return entry.result, true
}

func (p *accountBindingProvider) putCachedOKToken(accountID string, res okCallTokenResult) {
	p.okCacheMu.Lock()
	defer p.okCacheMu.Unlock()
	if p.okTokens == nil {
		p.okTokens = make(map[string]cachedOKToken)
	}
	p.okTokens[accountID] = cachedOKToken{
		result:  res,
		expires: time.Now().Add(45 * time.Second),
	}
}

func (p *accountBindingProvider) clearCachedOK(accountID string) {
	p.okCacheMu.Lock()
	defer p.okCacheMu.Unlock()
	delete(p.okTokens, accountID)
}

// okCookies — куки аккаунта OK с учётом ротации. ok.ru меняет JSESSIONID и
// AUTHCODE через Set-Cookie; новые значения держим в памяти, пока в аккаунте
// записаны те же исходные куки (новый вход их сбрасывает).
func (p *accountBindingProvider) okCookies(accountID string, account maxAccount) string {
	p.okCacheMu.Lock()
	defer p.okCacheMu.Unlock()
	if jar, ok := p.okJars[accountID]; ok && jar.source == account.Cookies {
		return jar.current
	}
	return account.Cookies
}

func (p *accountBindingProvider) rememberOKCookies(accountID string, account maxAccount, current string) {
	p.okCacheMu.Lock()
	defer p.okCacheMu.Unlock()
	if p.okJars == nil {
		p.okJars = make(map[string]okCookieJar)
	}
	p.okJars[accountID] = okCookieJar{source: account.Cookies, current: current}
}

// mergeOKCookies накладывает Set-Cookie на строку Cookie, сохраняя порядок.
func mergeOKCookies(header string, updates []*http.Cookie) string {
	var names []string
	values := make(map[string]string)
	put := func(name, value string) {
		if _, ok := values[name]; !ok {
			names = append(names, name)
		}
		values[name] = value
	}
	for _, part := range strings.Split(header, ";") {
		if name, value, ok := strings.Cut(strings.TrimSpace(part), "="); ok && name != "" {
			put(name, value)
		}
	}
	for _, c := range updates {
		// Пустое значение или MaxAge<0 — просьба удалить куку. Сессию вошедшего
		// аккаунта так не теряем: OK присылает это и на анонимные куки.
		if c.Name == "" || c.Value == "" || c.MaxAge < 0 || strings.ContainsAny(c.Value, "\r\n;") {
			continue
		}
		put(c.Name, c.Value)
	}
	parts := make([]string, 0, len(names))
	for _, name := range names {
		parts = append(parts, name+"="+values[name])
	}
	merged := strings.Join(parts, "; ")
	if len(merged) > 16384 {
		return header
	}
	return merged
}

const okUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

// refreshOKCookies открывает главную и раздел сообщений, как это делает
// браузер, и забирает обновлённые куки сессии.
func (p *accountBindingProvider) refreshOKCookies(ctx context.Context, cookies string) string {
	base, err := url.Parse(p.okCallTokenEndpoint())
	if err != nil {
		return cookies
	}
	for _, path := range []string{"/", "/messages"} {
		reqCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
		req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, base.Scheme+"://"+base.Host+path, nil)
		if err == nil {
			req.Header.Set("Accept", "text/html,application/xhtml+xml")
			req.Header.Set("User-Agent", okUserAgent)
			req.Header.Set("Cookie", cookies)
			if resp, doErr := p.http.Do(req); doErr == nil {
				_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<20))
				resp.Body.Close()
				cookies = mergeOKCookies(cookies, resp.Cookies())
			}
		}
		cancel()
	}
	return cookies
}

func (p *accountBindingProvider) fetchOKCallToken(ctx context.Context, accountID string, account maxAccount) (okCallTokenResult, error) {
	legacy := map[string]any{}
	if account.GroupID != "" {
		legacy["groupId"] = account.GroupID
	}
	cookies := p.okCookies(accountID, account)
	// Так токен берёт сам сайт ok.ru. Прежнее тело запроса — последний вариант.
	portal := map[string]any{"id": 30}
	res, rotated, firstErr := p.requestOKCallToken(ctx, cookies, portal)
	if firstErr != nil && ctx.Err() == nil {
		rotated = p.refreshOKCookies(ctx, rotated)
		var err error
		if res, rotated, err = p.requestOKCallToken(ctx, rotated, portal); err != nil && ctx.Err() == nil {
			res, rotated, err = p.requestOKCallToken(ctx, rotated, legacy)
		}
		if err != nil {
			return okCallTokenResult{}, firstErr
		}
	}
	if res.Token == "" {
		return okCallTokenResult{}, firstErr
	}
	if rotated != cookies {
		p.rememberOKCookies(accountID, account, rotated)
	}
	return res, nil
}

func (p *accountBindingProvider) requestOKCallToken(ctx context.Context, cookies string, body map[string]any) (okCallTokenResult, string, error) {
	rawBody, _ := json.Marshal(body)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, p.okCallTokenEndpoint(), bytes.NewReader(rawBody))
	if err != nil {
		return okCallTokenResult{}, cookies, err
	}
	req.Header.Set("Content-Type", "text/plain;charset=UTF-8")
	req.Header.Set("Accept", "application/json, text/javascript, */*; q=0.01")
	req.Header.Set("Origin", okWebOrigin)
	req.Header.Set("Referer", okWebOrigin+"/messages")
	req.Header.Set("X-Requested-With", "XMLHttpRequest")
	req.Header.Set("User-Agent", okUserAgent)
	if cookies != "" {
		req.Header.Set("Cookie", cookies)
	}
	resp, err := p.http.Do(req)
	if err != nil {
		return okCallTokenResult{}, cookies, fmt.Errorf("OK: getCallToken: нет связи с ok.ru (%s)", transportCause(err))
	}
	defer resp.Body.Close()
	cookies = mergeOKCookies(cookies, resp.Cookies())
	data, err := io.ReadAll(io.LimitReader(resp.Body, 64<<10+1))
	if err != nil {
		return okCallTokenResult{}, cookies, fmt.Errorf("OK: getCallToken: ответ не дочитан (%s)", transportCause(err))
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return okCallTokenResult{}, cookies, errors.New("OK: сессия Одноклассников истекла, войдите заново")
	}
	if resp.StatusCode != http.StatusOK {
		return okCallTokenResult{}, cookies, fmt.Errorf("OK: videochat/getCallToken вернул HTTP %d", resp.StatusCode)
	}
	var parsed map[string]json.RawMessage
	if json.Unmarshal(data, &parsed) != nil {
		return okCallTokenResult{}, cookies, errors.New("OK: некорректный ответ getCallToken (войдите в аккаунт OK заново)")
	}
	extract := func(m map[string]json.RawMessage) okCallTokenResult {
		var res okCallTokenResult
		for _, k := range []string{"token", "callToken", "auth_token", "authToken"} {
			var v string
			if raw, ok := m[k]; ok && json.Unmarshal(raw, &v) == nil && v != "" && len(v) <= 8192 {
				res.Token = v
				break
			}
		}
		for _, k := range []string{"apiUrl", "api_base_url", "apiBaseUrl", "endpoint", "callsApiUrl"} {
			var v string
			if raw, ok := m[k]; ok && json.Unmarshal(raw, &v) == nil && v != "" {
				res.APIBase = v
				break
			}
		}
		return res
	}
	res := extract(parsed)
	if res.Token == "" {
		for _, wrapper := range []string{"result", "response", "data"} {
			var nested map[string]json.RawMessage
			if raw, ok := parsed[wrapper]; ok && json.Unmarshal(raw, &nested) == nil {
				res = extract(nested)
				if res.Token != "" {
					break
				}
			}
		}
	}
	keys := make([]string, 0, len(parsed))
	for k := range parsed {
		keys = append(keys, k)
	}
	debugLogf("[OK (Beta)] getCallToken ответ: keys=%v token_len=%d api_base=%v", keys, len(res.Token), res.APIBase != "")
	if res.Token == "" {
		return okCallTokenResult{}, cookies, fmt.Errorf("OK: в ответе getCallToken нет токена звонка (keys=%v)", keys)
	}
	return res, cookies, nil
}

// okCallsLogin меняет токен звонка на session_key. Токен выписан веб-версией
// ok.ru и принимается только с ключом приложения самого портала: с ключами VK
// и MAX сервис отвечал «100 PARAM» и «4 REQUEST».
func (p *accountBindingProvider) okCallsLogin(ctx context.Context, endpoint, deviceID, token string) (sessionKey, usedEndpoint string, _ error) {
	session, _ := json.Marshal(map[string]any{
		"version": 3, "device_id": deviceID, "client_version": 1.1,
		"client_type": "SDK_JS", "auth_token": token,
	})
	endpoints := []string{endpoint}
	if endpoint == okCallsEndpoint {
		// Запасной адрес того же API: сеть VPS может не пускать на okcdn.ru.
		endpoints = append(endpoints, okCallsFallback)
	}
	var refusals []string
	for _, target := range endpoints {
		for try := 0; try < 2 && ctx.Err() == nil; try++ {
			attemptCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
			login, err := p.postProviderCalls(attemptCtx, target, okWebOrigin, okPortalKey, "auth.anonymLogin",
				url.Values{"session_data": {string(session)}})
			cancel()
			if err == nil {
				if json.Unmarshal(login["session_key"], &sessionKey) == nil && sessionKey != "" {
					return sessionKey, target, nil
				}
				err = errors.New("нет session_key в ответе")
			}
			host := target
			if u, parseErr := url.Parse(target); parseErr == nil {
				host = u.Host
			}
			refusals = append(refusals, host+": "+err.Error())
			if errors.Is(err, errCallsRefused) {
				break // отказ по существу, повтор того же запроса его не изменит
			}
		}
	}
	return "", "", fmt.Errorf("OK: вход в Calls не удался (%s)", strings.Join(refusals, "; "))
}

func (p *accountBindingProvider) okLeaseForCall(ctx context.Context, grant bindingGrant, account maxAccount, callState *vkCallState) (_ bindingLease, err error) {
	stage := "session"
	defer func() {
		if err != nil {
			err = &okBindingError{stage: stage, err: err}
		}
	}()
	var lease bindingLease
	stage = "call-token"
	tokenRes, cached := p.getCachedOKToken(grant.Account)
	if !cached {
		tokenRes, err = p.fetchOKCallToken(ctx, grant.Account, account)
		if err != nil {
			return lease, err
		}
		p.putCachedOKToken(grant.Account, tokenRes)
	}
	callsEndpoint := func() string {
		if tokenRes.APIBase != "" {
			if verified, vErr := verifiedVKCallsEndpoint(tokenRes.APIBase); vErr == nil {
				return verified
			}
		}
		return p.calls
	}

	stage = "calls-login"
	deviceID := account.DeviceID
	if !maxConversationID.MatchString(deviceID) {
		deviceID = newCallID() // Calls ждёт UUID
	}
	sessionKey, endpoint, err := p.okCallsLogin(ctx, callsEndpoint(), deviceID, tokenRes.Token)
	if err != nil {
		p.clearCachedOK(grant.Account)
		if !cached {
			return lease, err
		}
		// Токен из кэша мог устареть: берём новый и пробуем ещё раз.
		freshRes, fErr := p.fetchOKCallToken(ctx, grant.Account, account)
		if fErr != nil {
			return lease, err
		}
		tokenRes = freshRes
		if sessionKey, endpoint, err = p.okCallsLogin(ctx, callsEndpoint(), deviceID, tokenRes.Token); err != nil {
			return lease, err
		}
		p.putCachedOKToken(grant.Account, tokenRes)
	}

	post := func(method string, values url.Values) (map[string]json.RawMessage, error) {
		values.Set("session_key", sessionKey)
		return p.postProviderCalls(ctx, endpoint, okWebOrigin, okPortalKey, method, values)
	}
	usable := func(candidate bindingLease) (bindingLease, bool) {
		candidate.ExpiresAt = min(time.Now().Add(2*time.Minute).Unix(), grant.ExpiresAt)
		return candidate, validBindingLease(candidate, grant)
	}
	// Звонок создаётся так же, как на сайте: личный, со ссылкой, без группы.
	startNewCall := func() (id, joinLink string, direct bindingLease, _ error) {
		id = newCallID()
		call, err := post("vchat.startConversation", url.Values{
			"conversationId":  {id},
			"protocolVersion": {"5"},
			"isVideo":         {"false"},
			"createJoinLink":  {"true"},
		})
		if err != nil {
			return "", "", bindingLease{}, err
		}
		for _, field := range []string{"id", "conversationId"} {
			var returned string
			if json.Unmarshal(call[field], &returned) == nil && maxConversationID.MatchString(returned) {
				id = returned
				break
			}
		}
		for _, field := range []string{"join_link", "joinLink"} {
			var link string
			if json.Unmarshal(call[field], &link) == nil && link != "" {
				link, _, _ = strings.Cut(link, "?")
				link = strings.TrimRight(link, "/")
				joinLink = link[strings.LastIndex(link, "/")+1:]
				break
			}
		}
		return id, joinLink, parseCallsTURNParameters(call), nil
	}

	if callState.ID != "" {
		stage = "turn"
		response, paramErr := post("vchat.getConversationParams", url.Values{"conversationId": {callState.ID}})
		if paramErr == nil {
			if saved, ok := usable(parseCallsTURNParameters(response)); ok {
				debugLogf("[OK (Beta)] Выдан TURN-доступ account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(saved.URLs))
				return saved, nil
			}
		} else if !errors.Is(paramErr, errCallsGone) && !errors.Is(paramErr, errCallsRefused) {
			return lease, paramErr // сбой связи: звонок, скорее всего, жив
		}
		// Сохранённый звонок завершён или больше не выдаёт TURN: создаём новый.
	}

	stage = "start-call"
	conversationID, joinLink, direct, err := startNewCall()
	if err != nil {
		return lease, err
	}
	if ready, ok := usable(direct); ok {
		callState.ID = conversationID
		debugLogf("[OK (Beta)] Выдан TURN-доступ (из startConversation) account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(ready.URLs))
		return ready, nil
	}
	stage = "turn"
	response, err := post("vchat.getConversationParams", url.Values{"conversationId": {conversationID}})
	if err == nil {
		if ready, ok := usable(parseCallsTURNParameters(response)); ok {
			callState.ID = conversationID
			debugLogf("[OK (Beta)] Выдан TURN-доступ account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(ready.URLs))
			return ready, nil
		}
		err = errors.New("OK: в параметрах звонка нет TURN")
	}
	if joinLink == "" {
		return lease, err
	}
	// Последний путь: войти в свой же звонок по ссылке, как второй участник.
	joined, joinErr := post("vchat.joinConversationByLink", url.Values{
		"joinLink": {joinLink}, "isVideo": {"false"}, "protocolVersion": {"6"},
		"capabilities": {"253F"}, "anonymToken": {tokenRes.Token},
	})
	if joinErr != nil {
		return lease, errors.Join(err, joinErr)
	}
	ready, ok := usable(parseCallsTURNParameters(joined))
	if !ok {
		return lease, err
	}
	callState.ID = conversationID
	debugLogf("[OK (Beta)] Выдан TURN-доступ (по ссылке звонка) account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(ready.URLs))
	return ready, nil
}

func isValidBindingProvider(provider string) bool {
	return provider == "vk" || provider == "max" || provider == "ok"
}

func isValidDefaultProvider(provider string) bool {
	return provider == "vk" || provider == "max" || provider == "ok" || provider == "both"
}

func accountProviderFor(transport string) string {
	switch transport {
	case "vk":
		return "vk"
	case "ok":
		return "ok"
	default:
		return "max"
	}
}

func normalizeOKGroupID(raw string) string {
	s := strings.TrimSpace(raw)
	if len(s) > 128 {
		return ""
	}
	return s
}
