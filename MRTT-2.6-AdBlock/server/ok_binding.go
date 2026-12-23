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

const okDefaultCallTokenURL = "https://ok.ru/web-api/v2/videochat/getCallToken"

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

func (p *accountBindingProvider) fetchOKCallToken(ctx context.Context, account maxAccount) (okCallTokenResult, error) {
	bodyMap := map[string]any{}
	if account.GroupID != "" {
		bodyMap["groupId"] = account.GroupID
	}
	rawBody, _ := json.Marshal(bodyMap)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, p.okCallTokenEndpoint(), bytes.NewReader(rawBody))
	if err != nil {
		return okCallTokenResult{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json, text/plain, */*")
	req.Header.Set("Origin", "https://ok.ru")
	req.Header.Set("Referer", "https://ok.ru/")
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36")
	if account.Cookies != "" {
		req.Header.Set("Cookie", account.Cookies)
	}
	resp, err := p.http.Do(req)
	if err != nil {
		return okCallTokenResult{}, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 64<<10+1))
	if err != nil {
		return okCallTokenResult{}, err
	}
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return okCallTokenResult{}, errors.New("OK: сессия Одноклассников истекла, войдите заново")
	}
	if resp.StatusCode != http.StatusOK {
		return okCallTokenResult{}, fmt.Errorf("OK: videochat/getCallToken вернул HTTP %d", resp.StatusCode)
	}
	var parsed map[string]json.RawMessage
	if json.Unmarshal(data, &parsed) != nil {
		return okCallTokenResult{}, errors.New("OK: некорректный ответ getCallToken (войдите в аккаунт OK заново)")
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
		for _, k := range []string{"api_base_url", "apiBaseUrl", "endpoint", "callsApiUrl"} {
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
		for _, wrapper := range []string{"response", "data", "result"} {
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
		return okCallTokenResult{}, fmt.Errorf("OK: в ответе getCallToken нет токена звонка (keys=%v)", keys)
	}
	return res, nil
}

func (p *accountBindingProvider) okLeaseForCall(ctx context.Context, grant bindingGrant, account maxAccount, callState *vkCallState) (_ bindingLease, err error) {
	const origin = "https://ok.ru"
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
		tokenRes, err = p.fetchOKCallToken(ctx, account)
		if err != nil {
			return lease, err
		}
		p.putCachedOKToken(grant.Account, tokenRes)
	}

	endpoint := p.calls
	if tokenRes.APIBase != "" {
		if verified, vErr := verifiedVKCallsEndpoint(tokenRes.APIBase); vErr == nil {
			endpoint = verified
		}
	}

	stage = "calls-login"
	deviceID := account.DeviceID
	if deviceID == "" {
		deviceID = newCallID()
	}
	type loginAttempt struct {
		appKey     string
		clientType string
		version    int
		directKey  bool
	}
	loginWith := func(at loginAttempt) (string, error) {
		if at.directKey {
			return tokenRes.Token, nil
		}
		attemptCtx, attemptCancel := context.WithTimeout(ctx, 4*time.Second)
		defer attemptCancel()
		session := map[string]any{
			"auth_token":     tokenRes.Token,
			"device_id":      deviceID,
			"client_type":    at.clientType,
			"client_version": "1.1",
			"version":        at.version,
		}
		data, _ := json.Marshal(session)
		login, err := p.postProviderCalls(attemptCtx, endpoint, origin, at.appKey, "auth.anonymLogin", url.Values{
			"session_data": {string(data)},
			"device_id":    {deviceID},
		})
		if err != nil {
			return "", err
		}
		var sessionKey string
		if json.Unmarshal(login["session_key"], &sessionKey) != nil || sessionKey == "" {
			return "", errors.New("нет session_key в ответе")
		}
		return sessionKey, nil
	}
	// Пробуем варианты авторизации Calls API с коротким таймаутом на каждый,
	// чтобы один зависший вариант не съедал весь контекст.
	attempts := []loginAttempt{
		{"CGMMEJLGDIHBABABA", "PORTAL", 3, false},
		{"CGMMEJLGDIHBABABA", "WEB", 3, false},
		{"CNHIJPLGDIHBABABA", "SDK_JS", 3, false},
		{"CGMMEJLGDIHBABABA", "SDK_JS", 3, false},
		{"CGMMEJLGDIHBABABA", "PORTAL", 2, false},
		{"CGMMEJLGDIHBABABA", "", 0, true},
	}
	appKey := attempts[0].appKey
	var sessionKey string
	var attemptErrs []string
	tryLogin := func() bool {
		attemptErrs = attemptErrs[:0]
		for i, at := range attempts {
			if ctx.Err() != nil {
				break
			}
			sk, lerr := loginWith(at)
			if lerr == nil {
				appKey = at.appKey
				sessionKey = sk
				if at.directKey {
					debugLogf("[OK (Beta)] Используем токен getCallToken напрямую как session_key (после отказов: %s)", strings.Join(attemptErrs, "; "))
				}
				return true
			}
			msg := lerr.Error()
			if len(msg) > 80 {
				msg = msg[:80]
			}
			attemptErrs = append(attemptErrs, fmt.Sprintf("#%d(%s) %s", i+1, at.clientType, msg))
		}
		return false
	}
	if !tryLogin() && cached {
		p.clearCachedOK(grant.Account)
		if freshRes, fErr := p.fetchOKCallToken(ctx, account); fErr == nil {
			tokenRes = freshRes
			p.putCachedOKToken(grant.Account, tokenRes)
			tryLogin()
		}
	}
	if sessionKey == "" {
		return lease, fmt.Errorf("OK: вход в Calls не удался (%s)", strings.Join(attemptErrs, "; "))
	}

	post := func(method string, values url.Values) (map[string]json.RawMessage, error) {
		return p.postProviderCalls(ctx, endpoint, origin, appKey, method, values)
	}

	startNewCall := func() (string, bindingLease, error) {
		id := newCallID()
		payload := `{"is_video":false,"with_join_link":false,"join_by_link":false}`
		vals := url.Values{
			"session_key":     {sessionKey},
			"conversationId":  {id},
			"protocolVersion": {"5"},
			"isVideo":         {"false"},
			"createJoinLink":  {"false"},
			"payload":         {payload},
		}
		if account.GroupID != "" {
			vals.Set("chatId", account.GroupID)
		}
		call, err := post("vchat.startConversation", vals)
		if err != nil {
			return "", bindingLease{}, err
		}
		for _, field := range []string{"id", "conversationId"} {
			var returned string
			if json.Unmarshal(call[field], &returned) == nil && maxConversationID.MatchString(returned) {
				id = returned
				break
			}
		}
		directLease := parseCallsTURNParameters(call)
		return id, directLease, nil
	}

	conversationID := callState.ID
	if conversationID == "" {
		stage = "start-call"
		var directLease bindingLease
		conversationID, directLease, err = startNewCall()
		if err != nil {
			return lease, err
		}
		directLease.ExpiresAt = min(time.Now().Add(2*time.Minute).Unix(), grant.ExpiresAt)
		if validBindingLease(directLease, grant) {
			callState.ID = conversationID
			debugLogf("[OK (Beta)] Выдан TURN-доступ (из startConversation) account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(directLease.URLs))
			return directLease, nil
		}
	}

	stage = "turn"
	response, err := post("vchat.getConversationParams", url.Values{
		"session_key":    {sessionKey},
		"conversationId": {conversationID},
	})
	if err != nil && errors.Is(err, errCallsGone) && callState.ID != "" {
		// Saved OK conversation expired: start a fresh one and retry immediately.
		stage = "start-call"
		var directLease bindingLease
		conversationID, directLease, err = startNewCall()
		if err != nil {
			return lease, err
		}
		directLease.ExpiresAt = min(time.Now().Add(2*time.Minute).Unix(), grant.ExpiresAt)
		if validBindingLease(directLease, grant) {
			callState.ID = conversationID
			debugLogf("[OK (Beta)] Выдан TURN-доступ (после пересоздания) account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(directLease.URLs))
			return directLease, nil
		}
		stage = "turn"
		response, err = post("vchat.getConversationParams", url.Values{
			"session_key":    {sessionKey},
			"conversationId": {conversationID},
		})
	}
	if err != nil {
		return lease, err
	}
	lease = parseCallsTURNParameters(response)
	lease.ExpiresAt = min(time.Now().Add(2*time.Minute).Unix(), grant.ExpiresAt)
	if !validBindingLease(lease, grant) {
		return bindingLease{}, errors.New("OK: unusable TURN parameters")
	}
	callState.ID = conversationID
	debugLogf("[OK (Beta)] Выдан TURN-доступ account=%s slot=%d urls=%d", grant.Account, grant.callSlot, len(lease.URLs))
	return lease, nil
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
