package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/sys/unix"
)

var maxAccountID = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,64}$`)
var maxConversationID = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

const vkCallSlots = maxBindingWorkers / 10

type vkCallState struct {
	ID         string `json:"id"`
	LastRepair int64  `json:"last_repair,omitempty"`
}

type maxAccount struct {
	Transport      string            `json:"transport"`
	Token          string            `json:"token"`
	DeviceID       string            `json:"device_id"`
	UserAgent      map[string]string `json:"user_agent"`
	ConversationID string            `json:"conversation_id"`
	GroupID        string            `json:"group_id,omitempty"`
	LastRepair     int64             `json:"last_repair,omitempty"`
	// VK only: the session cookies this VPS takes its own token with (see vk_session.go).
	Cookies string        `json:"cookies,omitempty"`
	VKCalls []vkCallState `json:"vk_calls,omitempty"`
	// Только WB Chat: номер аккаунта, кому звонить и ключ проверки токена.
	UserID        string `json:"user_id,omitempty"`
	CalleeID      string `json:"callee_id,omitempty"`
	ValidationKey string `json:"validation_key,omitempty"`
}

func (a maxAccount) valid() bool {
	if a.Transport == "wb" {
		return a.validWB()
	}
	if a.UserID != "" || a.CalleeID != "" || a.ValidationKey != "" {
		return false
	}
	if a.Transport == "vk" {
		if len(a.VKCalls) >= vkCallSlots {
			return false
		}
		for _, call := range a.VKCalls {
			if call.ID != "" && !maxConversationID.MatchString(call.ID) {
				return false
			}
		}
		return len(a.Token) > 0 && len(a.Token) <= 8192 &&
			len(a.DeviceID) > 0 && len(a.DeviceID) <= 128 &&
			(a.ConversationID == "" || maxConversationID.MatchString(a.ConversationID)) &&
			a.GroupID == "" && len(a.UserAgent) == 0 &&
			len(a.Cookies) <= 16384 && !strings.ContainsAny(a.Cookies, "\r\n")
	}
	if a.Transport == "ok" {
		if len(a.VKCalls) >= vkCallSlots {
			return false
		}
		for _, call := range a.VKCalls {
			if call.ID != "" && !maxConversationID.MatchString(call.ID) {
				return false
			}
		}
		return len(a.Cookies) > 0 && len(a.Cookies) <= 16384 && !strings.ContainsAny(a.Cookies, "\r\n") &&
			len(a.Token) <= 8192 &&
			len(a.DeviceID) > 0 && len(a.DeviceID) <= 128 &&
			(a.ConversationID == "" || maxConversationID.MatchString(a.ConversationID)) &&
			len(a.GroupID) <= 128 && len(a.UserAgent) == 0
	}
	return a.Cookies == "" && len(a.VKCalls) == 0 && (a.Transport == "web" || a.Transport == "app") &&
		len(a.Token) > 0 && len(a.Token) <= 8192 &&
		len(a.DeviceID) > 0 && len(a.DeviceID) <= 128 &&
		len(a.UserAgent) > 0 && len(a.UserAgent) <= 32 &&
		(a.ConversationID == "" || maxConversationID.MatchString(a.ConversationID)) &&
		(a.ConversationID != "" || a.GroupID != "") && len(a.GroupID) <= 128
}

type maxAccountStore struct {
	dir  string
	aead cipher.AEAD
}

func openMAXAccountStore(dir, keyFile string) (*maxAccountStore, error) {
	info, err := os.Stat(dir)
	if err != nil || !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("MAX: account directory must exist and be private (0700)")
	}
	encoded, err := readMAXPrivateFile(keyFile, 128)
	if err != nil {
		return nil, err
	}
	key, err := base64.StdEncoding.Strict().DecodeString(strings.TrimSpace(string(encoded)))
	if err != nil || len(key) != 32 {
		return nil, errors.New("MAX: key file must contain 32 base64-encoded random bytes")
	}
	block, err := aes.NewCipher(key)
	clear(key)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCMWithRandomNonce(block)
	if err != nil {
		return nil, err
	}
	return &maxAccountStore{dir, aead}, nil
}

func readMAXPrivateFile(path string, limit int64) ([]byte, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("MAX: expected a private regular file (0600)")
	}
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil || int64(len(data)) > limit {
		return nil, errors.New("MAX: cannot read account file")
	}
	return data, nil
}

func (s *maxAccountStore) lock(id string) (*os.File, error) {
	if !maxAccountID.MatchString(id) {
		return nil, errors.New("MAX: invalid account ID")
	}
	return lockServerFile(filepath.Join(s.dir, "."+id+".lock"))
}

func (s *maxAccountStore) load(id string) (maxAccount, error) {
	var account maxAccount
	data, err := readMAXPrivateFile(filepath.Join(s.dir, id+".enc"), 32<<10)
	if err != nil {
		return account, err
	}
	plain, err := s.aead.Open(nil, nil, data, []byte("mrtt-max-account-v1:"+id))
	if err != nil {
		return account, errors.New("MAX: account cannot be decrypted")
	}
	defer clear(plain)
	if json.Unmarshal(plain, &account) != nil || !account.valid() {
		return maxAccount{}, errors.New("MAX: invalid account record")
	}
	return account, nil
}

func (s *maxAccountStore) save(id string, account maxAccount) error {
	if !account.valid() {
		return errors.New("MAX: invalid account record")
	}
	body, err := json.Marshal(account)
	if err != nil {
		return err
	}
	defer clear(body)
	if len(body) > 24<<10 {
		return errors.New("MAX: account record is too big")
	}
	file, err := os.CreateTemp(s.dir, ".max-account-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	data := s.aead.Seal(nil, nil, body, []byte("mrtt-max-account-v1:"+id))
	if _, err := file.Write(data); err != nil {
		return err
	}
	if err := file.Sync(); err != nil {
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	return os.Rename(file.Name(), filepath.Join(s.dir, id+".enc"))
}

func (s *maxAccountStore) importAccount(id string, from io.Reader) error {
	lock, err := s.lock(id)
	if err != nil {
		return err
	}
	defer lock.Close()
	var account maxAccount
	data, err := io.ReadAll(io.LimitReader(from, 24<<10+1))
	if err != nil || len(data) > 24<<10 || json.Unmarshal(data, &account) != nil {
		return errors.New("MAX: expected one account JSON object on stdin")
	}
	defer clear(data)
	previous, err := s.load(id)
	if err == nil && accountProviderFor(previous.Transport) != accountProviderFor(account.Transport) {
		return errors.New("account ID already belongs to a different provider")
	}
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	// «Обновить вход» номер второго аккаунта не спрашивает: прежний остаётся.
	if account.Transport == "wb" && account.CalleeID == "" && previous.CalleeID != account.UserID {
		account.CalleeID = previous.CalleeID
	}
	return s.save(id, account)
}

type cachedMaxToken struct {
	token   string
	expires time.Time
}

type cachedOKToken struct {
	result  okCallTokenResult
	expires time.Time
}

type cachedServerLease struct {
	lease   bindingLease
	expires time.Time
}

type leaseFlight struct {
	done  chan struct{}
	lease bindingLease
	err   error
}

type accountBindingProvider struct {
	store *maxAccountStore
	auth  maxAuthTransport
	calls string
	http  *http.Client
	vkAPI string
	okAPI string
	// Tokens taken here from VK sessions, per account.
	vkTokens vkSessionTokens
	// Карта звонков без общего мьютекса: иначе все аккаунты VK ждут друг друга
	// на входе в звонок. Записи живут 15 минут и сами убираются.
	vkCalls sync.Map // map[string]*vkSessionCalls
	vkCount atomic.Int64
	// Per-account MAX callToken cache (45 s) so multiple users/groups sharing
	// one server MAX account do not hammer MAX WebSocket LOGIN or block on flock,
	// while each group still gets its own unique TURN username via callLease.
	maxCacheMu sync.Mutex
	maxTokens  map[string]cachedMaxToken
	// Per-account OK callToken cache (45 s) for parallel OK (Beta) leases.
	okCacheMu sync.Mutex
	okTokens  map[string]cachedOKToken
	okJars    map[string]okCookieJar // ротированные куки ok.ru, только в памяти
	// Short-TTL (12 s) per-(provider, account, session, slot) lease cache + singleflight
	// so bursts of duplicate requests for the same slot do not hammer VK/MAX APIs.
	leaseMu      sync.Mutex
	leaseCache   map[string]cachedServerLease
	leaseFlights map[string]*leaseFlight
	wbProviderState
}

type vkSessionCalls struct {
	calls [vkCallSlots]vkCallState
	// slots guards each call while its lease is fetched; the account file lock
	// is not held for that network exchange.
	slots [vkCallSlots]sync.Mutex
	used  atomic.Int64 // время последнего обращения, наносекунды
}

func newAccountBindingProvider(store *maxAccountStore) *accountBindingProvider {
	client := &http.Client{
		Timeout:       8 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	return &accountBindingProvider{
		store: store, auth: maxAuthTransport{maxWebSocket, client, dialMAXApp},
		calls: "https://calls.okcdn.ru/fb.do", http: client,
		vkAPI: "https://api.vk.ru/method/messages.getCallToken?v=5.285&client_id=6287487",
	}
}

func (p *accountBindingProvider) getCachedMaxToken(accountID string) (string, bool) {
	p.maxCacheMu.Lock()
	defer p.maxCacheMu.Unlock()
	if p.maxTokens == nil {
		return "", false
	}
	entry, ok := p.maxTokens[accountID]
	if !ok || !time.Now().Before(entry.expires) {
		delete(p.maxTokens, accountID)
		return "", false
	}
	return entry.token, true
}

func (p *accountBindingProvider) putCachedMaxToken(accountID, token string) {
	p.maxCacheMu.Lock()
	defer p.maxCacheMu.Unlock()
	if p.maxTokens == nil {
		p.maxTokens = make(map[string]cachedMaxToken)
	}
	p.maxTokens[accountID] = cachedMaxToken{
		token:   token,
		expires: time.Now().Add(45 * time.Second),
	}
}

func (p *accountBindingProvider) clearCachedMax(accountID string) {
	p.maxCacheMu.Lock()
	defer p.maxCacheMu.Unlock()
	delete(p.maxTokens, accountID)
}

func (p *accountBindingProvider) leaseCacheKey(grant bindingGrant) string {
	if grant.callSession == "" {
		return ""
	}
	return fmt.Sprintf("%s:%s:%s:%d", grant.Provider, grant.Account, grant.callSession, grant.callSlot)
}

func (p *accountBindingProvider) lease(ctx context.Context, grant bindingGrant) (bindingLease, error) {
	cacheKey := p.leaseCacheKey(grant)
	if cacheKey != "" {
		p.leaseMu.Lock()
		if entry, ok := p.leaseCache[cacheKey]; ok && time.Now().Before(entry.expires) {
			p.leaseMu.Unlock()
			return entry.lease, nil
		}
		if fl, ok := p.leaseFlights[cacheKey]; ok {
			p.leaseMu.Unlock()
			select {
			case <-fl.done:
				return fl.lease, fl.err
			case <-ctx.Done():
				return bindingLease{}, ctx.Err()
			}
		}
		fl := &leaseFlight{done: make(chan struct{})}
		if p.leaseFlights == nil {
			p.leaseFlights = make(map[string]*leaseFlight)
		}
		p.leaseFlights[cacheKey] = fl
		p.leaseMu.Unlock()

		l, err := p.leaseUncached(ctx, grant)
		fl.lease, fl.err = l, err
		p.leaseMu.Lock()
		delete(p.leaseFlights, cacheKey)
		if err == nil {
			if p.leaseCache == nil {
				p.leaseCache = make(map[string]cachedServerLease)
			}
			now := time.Now()
			if len(p.leaseCache) > 1024 {
				for k, v := range p.leaseCache {
					if !now.Before(v.expires) {
						delete(p.leaseCache, k)
					}
				}
			}
			p.leaseCache[cacheKey] = cachedServerLease{
				lease:   l,
				expires: now.Add(12 * time.Second),
			}
		}
		p.leaseMu.Unlock()
		close(fl.done)
		return l, err
	}
	return p.leaseUncached(ctx, grant)
}

func (p *accountBindingProvider) leaseUncached(ctx context.Context, grant bindingGrant) (bindingLease, error) {
	var lease bindingLease
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	if grant.Provider == "wb" {
		// Свои блокировки: креды одного звонка общие для всех телефонов.
		return p.wbLease(ctx, grant)
	}
	// Fast parallel path for MAX when callToken is already warm: load the
	// account without holding flock across the HTTP callLease exchange so every
	// user and group gets its own unique TURN credentials in parallel.
	if grant.Provider == "max" {
		if cachedTok, ok := p.getCachedMaxToken(grant.Account); ok {
			if account, err := p.store.load(grant.Account); err == nil && account.Transport != "vk" && account.ConversationID != "" {
				if l, err := p.callLease(ctx, grant, account, cachedTok); err == nil {
					return l, nil
				}
				p.clearCachedMax(grant.Account)
			}
		}
	}
	lock, err := p.store.lock(grant.Account)
	if errors.Is(err, unix.EWOULDBLOCK) {
		retry := time.NewTicker(50 * time.Millisecond)
		defer retry.Stop()
		for errors.Is(err, unix.EWOULDBLOCK) {
			if grant.Provider == "max" {
				if cachedTok, ok := p.getCachedMaxToken(grant.Account); ok {
					if account, loadErr := p.store.load(grant.Account); loadErr == nil && account.Transport != "vk" && account.ConversationID != "" {
						if l, leaseErr := p.callLease(ctx, grant, account, cachedTok); leaseErr == nil {
							return l, nil
						}
					}
				}
			}
			select {
			case <-ctx.Done():
				return lease, ctx.Err()
			case <-retry.C:
				lock, err = p.store.lock(grant.Account)
			}
		}
	}
	if err != nil {
		return lease, err
	}
	unlock := sync.OnceFunc(func() { lock.Close() })
	defer unlock()
	account, err := p.store.load(grant.Account)
	if err != nil {
		return lease, err
	}
	if grant.Provider != accountProviderFor(account.Transport) {
		return lease, errors.New("TURN binding: account belongs to another provider")
	}
	if grant.callSession != "" && (grant.Provider == "vk" || grant.Provider == "ok") {
		calls := p.sessionCalls(grant.callSession)
		if calls == nil {
			return lease, errors.New("TURN: too many concurrent call sessions")
		}
		// This branch keeps its call in memory and writes nothing to disk, so the
		// account lock is released before the provider exchange (up to 25 s):
		// otherwise every other client of the account waited behind it.
		unlock()
		calls.slots[grant.callSlot].Lock()
		defer calls.slots[grant.callSlot].Unlock()
		call := &calls.calls[grant.callSlot]
		if grant.Provider == "ok" {
			lease, err := p.okLeaseForCall(ctx, grant, account, call)
			if errors.Is(err, errCallsGone) && call.ID != "" && time.Since(time.Unix(call.LastRepair, 0)) >= 5*time.Minute {
				call.ID, call.LastRepair = "", time.Now().Unix()
				return p.okLeaseForCall(ctx, grant, account, call)
			}
			return lease, err
		}
		lease, err := p.vkLeaseForCall(ctx, grant, account, call)
		if errors.Is(err, errCallsGone) && call.ID != "" && time.Since(time.Unix(call.LastRepair, 0)) >= 5*time.Minute {
			call.ID, call.LastRepair = "", time.Now().Unix()
			return p.vkLeaseForCall(ctx, grant, account, call)
		}
		return lease, err
	}
	// persisted is the record as it is on disk. A rotated MAX token is saved
	// into it, so a rotation during the call repair below does not also write
	// the cleared conversation before the provider confirms a new call.
	persisted := account
	persisted.VKCalls = slices.Clone(account.VKCalls)
	var fetch func(maxAccount) (bindingLease, error)
	if grant.Provider == "vk" {
		fetch = func(a maxAccount) (bindingLease, error) { return p.vkLease(ctx, grant, a) }
	} else if grant.Provider == "ok" {
		fetch = func(a maxAccount) (bindingLease, error) { return p.okLease(ctx, grant, a) }
	} else {
		fetch = func(a maxAccount) (bindingLease, error) {
			if cachedTok, ok := p.getCachedMaxToken(grant.Account); ok {
				if l, err := p.callLease(ctx, grant, a, cachedTok); err == nil {
					return l, nil
				}
				p.clearCachedMax(grant.Account)
			}
			token, err := p.auth.callToken(ctx, a, func(rotated string) error {
				account.Token, persisted.Token = rotated, rotated
				return p.store.save(grant.Account, persisted)
			})
			if err != nil {
				p.clearCachedMax(grant.Account)
				return lease, fmt.Errorf("%w: %w", errMAXAuthorize, err)
			}
			p.putCachedMaxToken(grant.Account, token)
			a.Token = account.Token
			return p.callLease(ctx, grant, a, token)
		}
	}
	call := account.callState(grant.callSlot)
	lease, err = fetch(account)
	if !errors.Is(err, errCallsGone) || call.ID == "" ||
		(account.Transport != "vk" && account.GroupID == "") || time.Now().Unix()-call.LastRepair < 300 {
		return lease, err
	}
	// Retain the old configuration until the provider confirms a new call.
	call.LastRepair = time.Now().Unix()
	account.setCallState(grant.callSlot, call)
	if err := p.store.save(grant.Account, account); err != nil {
		return lease, err
	}
	persisted = account
	persisted.VKCalls = slices.Clone(account.VKCalls)
	call.ID = ""
	account.setCallState(grant.callSlot, call)
	return fetch(account)
}

func (p *accountBindingProvider) sessionCalls(key string) *vkSessionCalls {
	now := time.Now().UnixNano()
	if value, ok := p.vkCalls.Load(key); ok {
		calls := value.(*vkSessionCalls)
		calls.used.Store(now)
		return calls
	}
	if p.vkCount.Load() >= 512 {
		p.pruneSessionCalls(now)
		if p.vkCount.Load() >= 512 {
			return nil
		}
	}
	fresh := &vkSessionCalls{}
	fresh.used.Store(now)
	value, loaded := p.vkCalls.LoadOrStore(key, fresh)
	if loaded {
		calls := value.(*vkSessionCalls)
		calls.used.Store(now)
		return calls
	}
	p.vkCount.Add(1)
	return fresh
}

// pruneSessionCalls убирает записи, к которым не обращались 15 минут.
func (p *accountBindingProvider) pruneSessionCalls(now int64) {
	stale := 15 * time.Minute.Nanoseconds()
	p.vkCalls.Range(func(key, value any) bool {
		if calls, ok := value.(*vkSessionCalls); ok && now-calls.used.Load() > stale {
			p.vkCalls.Delete(key)
			p.vkCount.Add(-1)
		}
		return true
	})
}

func (a maxAccount) callState(slot int) vkCallState {
	if slot == 0 {
		return vkCallState{ID: a.ConversationID, LastRepair: a.LastRepair}
	}
	if slot > len(a.VKCalls) {
		return vkCallState{}
	}
	return a.VKCalls[slot-1]
}

func (a *maxAccount) setCallState(slot int, call vkCallState) {
	if slot == 0 {
		a.ConversationID, a.LastRepair = call.ID, call.LastRepair
		return
	}
	for len(a.VKCalls) < slot {
		a.VKCalls = append(a.VKCalls, vkCallState{})
	}
	a.VKCalls[slot-1] = call
}
