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
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

type bindingGrant struct {
	Provider    string   `json:"provider"`
	Account     string   `json:"account"`
	Accounts    []string `json:"accounts,omitempty"`
	Peer        string   `json:"peer"`
	ExpiresAt   int64    `json:"expires_at"`
	PasswordID  string   `json:"password_id,omitempty"`
	callSlot    int
	callSession string
}

// accountList returns all unique non-empty account IDs attached to this grant.
func (g bindingGrant) accountList() []string {
	if len(g.Accounts) == 0 {
		if g.Account == "" {
			return nil
		}
		return []string{g.Account}
	}
	seen := make(map[string]bool, len(g.Accounts)+1)
	out := make([]string, 0, len(g.Accounts))
	for _, id := range g.Accounts {
		if id != "" && !seen[id] {
			seen[id] = true
			out = append(out, id)
		}
	}
	if len(out) == 0 && g.Account != "" {
		return []string{g.Account}
	}
	return out
}

// sameBinding — the grant names the same binding, whatever its term.
func (g bindingGrant) sameBinding(other bindingGrant) bool {
	return g.Provider == other.Provider &&
		g.Account == other.Account &&
		g.Peer == other.Peer &&
		g.PasswordID == other.PasswordID &&
		slices.Equal(g.accountList(), other.accountList())
}

type bindingRegistry struct {
	Sockets map[string]string       `json:"sockets"`
	Grants  map[string]bindingGrant `json:"grants"`
}

type bindingLease struct {
	Username        string   `json:"username"`
	Password        string   `json:"password"`
	URLs            []string `json:"urls"`
	ExpiresAt       int64    `json:"expires_at"`
	Workers         int      `json:"workers,omitempty"` // the most raw sessions the config may open
	FairWorkers     int      `json:"fair_workers,omitempty"`
	VKCallSlots     int      `json:"vk_call_slots,omitempty"`
	MAXLeaseSlots   int      `json:"max_lease_slots,omitempty"`
	DNSDomain       string   `json:"dns_domain,omitempty"`       // current MDTT domain: clients follow a change
	Provider        string   `json:"provider,omitempty"`         // actual provider used for this lease
	DefaultProvider string   `json:"default_provider,omitempty"` // server-selected provider for config sync
	BoundProviders  []string `json:"bound_providers,omitempty"`  // active bound providers for this config
	// RelayPeers — куда слать вместо обычного адреса сервера: его каналы на TURN WB.
	RelayPeers []string `json:"relay_peers,omitempty"`
}

// mdttDomainFile holds the MDTT domain deploy.sh configured; a client that
// still uses the previous one learns the new domain from its next lease.
var mdttDomainFile = "/etc/mdtt/current"

func currentMDTTDomain() string {
	raw, err := os.ReadFile(mdttDomainFile)
	if err != nil || len(raw) > 128 {
		return ""
	}
	return strings.TrimSpace(string(raw))
}

func readBindingRegistry(path string) (bindingRegistry, error) {
	var registry bindingRegistry
	file, err := os.Open(path)
	if err != nil {
		return registry, err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return registry, errors.New("реестр привязок должен быть закрытым обычным файлом")
	}
	const maxRegistry = 2 << 20
	raw, err := io.ReadAll(io.LimitReader(file, maxRegistry+1))
	if err != nil || len(raw) > maxRegistry || json.Unmarshal(raw, &registry) != nil ||
		registry.Grants == nil {
		return registry, errors.New("неверный реестр привязок TURN")
	}
	for provider, socket := range registry.Sockets {
		if !isValidBindingProvider(provider) || !filepath.IsAbs(socket) {
			return registry, errors.New("неверный адаптер привязки TURN")
		}
	}
	return registry, nil
}

// boundProvidersForPasswordID returns active bound providers ("vk", "max", "ok", "wb") for a config.
func boundProvidersForPasswordID(registry bindingRegistry, passwordID string, now int64) []string {
	if passwordID == "" {
		return nil
	}
	have := map[string]bool{}
	for _, g := range registry.Grants {
		if g.PasswordID == passwordID && g.Account != "" && g.Peer != "" && g.ExpiresAt > now {
			have[g.Provider] = true
		}
	}
	var out []string
	for _, provider := range bindingProviders {
		if have[provider] {
			out = append(out, provider)
		}
	}
	return out
}

func effectiveDefaultProvider(workerLimitsPath, passwordID string, bound []string, fallback string) string {
	if def := readDefaultProvider(workerLimitsPath, passwordID); def != "" {
		if isMultiProvider(def) {
			return multiProviderFor(def, bound)
		}
		for _, p := range bound {
			if p == def {
				return def
			}
		}
		if len(bound) == 0 {
			return def
		}
	}
	if len(bound) == 1 {
		return bound[0]
	}
	if fallback != "" {
		for _, p := range bound {
			if p == fallback {
				return fallback
			}
		}
	}
	if len(bound) > 0 {
		return bound[0]
	}
	return fallback
}

var errBadLease = errors.New("сервис прислал пустой или просроченный доступ TURN")

const (
	// Сколько выдач одновременно ведёт один провайдер. Провайдеры независимы:
	// VK, MAX и OK никогда не стоят в одной очереди друг за другом.
	leaseSlotsPerProvider = 64
	// Сколько выдач терпит один аккаунт: клиент просит до 32 доступов сразу
	// (по одному на звонок), а с одного аккаунта бывает несколько телефонов.
	// Теснота здесь превращалась в «воркеры появляются по одному».
	leaseSlotsPerAccount = 48
	// Сколько ждём свободное место, прежде чем ответить 503 с Retry-After.
	// Лучше подождать две секунды, чем заставить клиента начинать вход заново.
	leaseWait = 2 * time.Second
)

func turnBindingHandler(path string, accountProvider *accountBindingProvider) http.HandlerFunc {
	// Приём запросов широкий: двадцать одновременных стартов — обычное дело.
	requestAdmission := make(chan struct{}, 256)
	// Места выдачи считаются отдельно по каждому провайдеру.
	var slotsMu sync.Mutex
	slots := make(map[string]chan struct{})
	slotsFor := func(provider string) chan struct{} {
		slotsMu.Lock()
		defer slotsMu.Unlock()
		sem := slots[provider]
		if sem == nil {
			sem = make(chan struct{}, leaseSlotsPerProvider)
			slots[provider] = sem
		}
		return sem
	}
	var accountMu sync.Mutex
	inFlight := make(map[string]int)
	workerLimitsPath := filepath.Join(filepath.Dir(path), "worker-limits.json")
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if r.Method != http.MethodPost {
			w.Header().Set("Allow", http.MethodPost)
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		encoded, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		secret, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
		if !ok || err != nil || len(secret) != 32 {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		// Приём тоже с коротким ожиданием: одновременный старт двадцати клиентов
		// не должен превращаться в отказы.
		admit := time.NewTimer(leaseWait)
		select {
		case requestAdmission <- struct{}{}:
			admit.Stop()
			defer func() { <-requestAdmission }()
		case <-admit.C:
			w.Header().Set("Retry-After", "1")
			log.Printf("[ПРИВЯЗКА] Отказ 503: одновременно обрабатывается 256 запросов, клиент повторит")
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		registry, err := readBindingRegistry(path)
		if err != nil {
			log.Printf("[ПРИВЯЗКА] Отказ 503: файл привязок не читается: %v", err)
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		_ = http.NewResponseController(w).SetReadDeadline(time.Now().Add(5 * time.Second))
		var request struct {
			Provider    string `json:"provider"`
			Peer        string `json:"peer"`
			AltProvider string `json:"alt_provider,omitempty"`
			AltGrant    string `json:"alt_grant,omitempty"`
			// Третий сервис режима VK + MAX + OK (Beta). Старые клиенты поля не шлют.
			Alt2Provider string `json:"alt2_provider,omitempty"`
			Alt2Grant    string `json:"alt2_grant,omitempty"`
			// Четвёртый сервис конфига: появился вместе с WB Chat.
			Alt3Provider string `json:"alt3_provider,omitempty"`
			Alt3Grant    string `json:"alt3_grant,omitempty"`
			CallSlot     int    `json:"call_slot,omitempty"`
			CallSession  string `json:"call_session,omitempty"`
			bindingWorkerReport
		}
		if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&request) != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		now := time.Now().Unix()
		lookupGrant := func(rawSecret []byte, expectedProvider string) (bindingGrant, string, bool) {
			if len(rawSecret) != 32 {
				return bindingGrant{}, "", false
			}
			d := sha256.Sum256(rawSecret)
			key := hex.EncodeToString(d[:])
			g, exists := registry.Grants[key]
			if !exists || g.Account == "" || g.Peer == "" || g.ExpiresAt <= now || !g.passwordActive() {
				return bindingGrant{}, "", false
			}
			if g.Provider != expectedProvider || g.Peer != request.Peer {
				return bindingGrant{}, "", false
			}
			return g, key, true
		}

		primaryGrant, primaryKey, primaryOK := lookupGrant(secret, request.Provider)
		// Запасные сервисы конфига в порядке, в котором их прислал клиент.
		var alternates []bindingCandidate
		addAlternate := func(provider, rawGrant string) {
			if rawGrant == "" || !isValidBindingProvider(provider) || provider == request.Provider {
				return
			}
			altSecret, decErr := base64.RawURLEncoding.Strict().DecodeString(rawGrant)
			if decErr != nil {
				return
			}
			g, key, found := lookupGrant(altSecret, provider)
			if !found {
				return
			}
			// Security: every grant of one request must belong to the same config password.
			if primaryOK && primaryGrant.PasswordID != "" && g.PasswordID != "" && primaryGrant.PasswordID != g.PasswordID {
				return
			}
			for _, have := range alternates {
				if have.grant.Provider == g.Provider ||
					have.grant.PasswordID != "" && g.PasswordID != "" && have.grant.PasswordID != g.PasswordID {
					return
				}
			}
			alternates = append(alternates, bindingCandidate{g, key})
		}
		addAlternate(request.AltProvider, request.AltGrant)
		addAlternate(request.Alt2Provider, request.Alt2Grant)
		addAlternate(request.Alt3Provider, request.Alt3Grant)
		if !primaryOK && len(alternates) == 0 {
			debugLogf("[ПРИВЯЗКА] Отказ 403: у запроса %s нет действующей привязки (peer=%s, от %s)", providerTitle(request.Provider), request.Peer, r.RemoteAddr)
			w.WriteHeader(http.StatusForbidden)
			return
		}
		grant, profile := primaryGrant, primaryKey
		if !primaryOK {
			grant, profile = alternates[0].grant, alternates[0].key
		}
		boundProviders := boundProvidersForPasswordID(registry, grant.PasswordID, now)
		defaultProvider := effectiveDefaultProvider(workerLimitsPath, grant.PasswordID, boundProviders, grant.Provider)
		// If the admin switched the config's default provider on the server and
		// the client supplied a valid alternate grant for that provider, follow
		// the server automatically so existing links keep working seamlessly.
		// In the VK + MAX and VK + MAX + OK modes, keep the provider requested by this client slot.
		if primaryOK && !isMultiProvider(defaultProvider) {
			for _, alt := range alternates {
				if alt.grant.Provider == defaultProvider {
					debugLogf("[ПРИВЯЗКА] Клиент просил %s, но на сервере выбран %s: выдаём его", providerTitle(grant.Provider), providerTitle(defaultProvider))
					grant, profile = alt.grant, alt.key
					break
				}
			}
		}
		socket := registry.Sockets[grant.Provider]
		if request.CallSlot < 0 || request.CallSlot >= vkCallSlots ||
			request.CallSlot > 0 && grant.Provider == "max" && (socket != "" || accountProvider == nil) {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if request.CallSession != "" {
			decoded, err := base64.RawURLEncoding.Strict().DecodeString(request.CallSession)
			if (grant.Provider == "vk" || grant.Provider == "ok") && (err != nil || len(decoded) != 16) {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			if grant.Provider != "vk" && grant.Provider != "ok" {
				// Ignore call_session after auto-switching to MAX.
				request.CallSession = ""
			}
		}
		report := request.bindingWorkerReport
		hasReport := report.Device != "" && len(report.Device) <= 96 && report.Demand > 0 &&
			report.Demand <= maxBindingWorkers && report.Active >= 0 && report.Active <= report.Demand
		if report.Only {
			if !hasReport {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			// Always grant every user their full requested worker count (up to maxBindingWorkers)
			// instead of dividing one shared pool across users.
			share := min(maxBindingWorkers, report.Demand)
			writeAdminJSON(w, http.StatusOK, map[string]any{
				"workers":          maxBindingWorkers,
				"fair_workers":     share,
				"provider":         grant.Provider,
				"default_provider": defaultProvider,
				"bound_providers":  boundProviders,
				"dns_domain":       currentMDTTDomain(),
			})
			return
		}
		// Лёгкие хартбиты бюджета идут мимо очереди, тяжёлая выдача ждёт место
		// своего провайдера до двух секунд.
		sem := slotsFor(grant.Provider)
		wait := time.NewTimer(leaseWait)
		select {
		case sem <- struct{}{}:
			wait.Stop()
			defer func() { <-sem }()
		case <-wait.C:
			w.Header().Set("Retry-After", "1")
			log.Printf("[ВЫДАЧА] %s: отказ 503, заняты все %d мест провайдера, клиент повторит (звонок=%d)",
				providerTitle(grant.Provider), leaseSlotsPerProvider, request.CallSlot)
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}

		// Начатый вход в сервис доводим до конца, даже если клиент не дождался: его
		// повтор получит готовый ответ. Раньше обрыв запроса отменял вход в MAX, и
		// каждая попытка начинала его заново.
		leaseCtx, leaseCancel := context.WithTimeout(context.WithoutCancel(r.Context()), 30*time.Second)
		defer leaseCancel()

		errAccountBusy := errors.New("account busy")
		tryGrantLease := func(g bindingGrant, key string, callSession string) (bindingLease, string, int, error) {
			gSocket := registry.Sockets[g.Provider]
			accounts := g.accountList()
			if len(accounts) == 0 {
				return bindingLease{}, gSocket, http.StatusForbidden, errors.New("no accounts in grant")
			}
			if gSocket != "" {
				accKey := g.Provider + ":" + g.Account
				accountMu.Lock()
				if inFlight[accKey] >= leaseSlotsPerAccount {
					accountMu.Unlock()
					return bindingLease{}, gSocket, http.StatusTooManyRequests, errAccountBusy
				}
				inFlight[accKey]++
				accountMu.Unlock()
				defer func() {
					accountMu.Lock()
					if inFlight[accKey]--; inFlight[accKey] == 0 {
						delete(inFlight, accKey)
					}
					accountMu.Unlock()
				}()
				l, lErr := requestBindingLease(leaseCtx, gSocket, g)
				if lErr == nil && !validBindingLease(l, g) {
					lErr = errBadLease
				}
				if lErr != nil {
					log.Printf("[ВЫДАЧА] %s: ОТКАЗ внешнего модуля: %v", providerTitle(g.Provider), lErr)
					return bindingLease{}, gSocket, http.StatusBadGateway, lErr
				}
				return l, gSocket, http.StatusOK, nil
			}
			if !isValidBindingProvider(g.Provider) || accountProvider == nil {
				return bindingLease{}, "", http.StatusServiceUnavailable, errors.New("provider unavailable")
			}
			startIdx := 0
			if len(accounts) > 1 {
				startIdx = request.CallSlot % len(accounts)
			}
			var lastErr error
			lastStatus := http.StatusBadGateway
			allBusy := true
			for offset := 0; offset < len(accounts); offset++ {
				if r.Context().Err() != nil {
					return bindingLease{}, "", http.StatusBadGateway, r.Context().Err()
				}
				accID := accounts[(startIdx+offset)%len(accounts)]
				accKey := g.Provider + ":" + accID
				accountMu.Lock()
				if inFlight[accKey] >= leaseSlotsPerAccount {
					accountMu.Unlock()
					lastErr = errAccountBusy
					lastStatus = http.StatusTooManyRequests
					continue
				}
				inFlight[accKey]++
				accountMu.Unlock()
				allBusy = false

				providerGrant := g
				providerGrant.Account = accID
				if g.Provider == "vk" || g.Provider == "ok" {
					providerGrant.callSlot = request.CallSlot
					if callSession != "" {
						providerGrant.callSession = accID + ":" + key + ":" + callSession
					}
				} else {
					providerGrant.callSlot = request.CallSlot
					providerGrant.callSession = accID + ":" + key
				}
				leaseStarted := time.Now()
				l, lErr := accountProvider.lease(leaseCtx, providerGrant)

				accountMu.Lock()
				if inFlight[accKey]--; inFlight[accKey] == 0 {
					delete(inFlight, accKey)
				}
				accountMu.Unlock()

				if lErr == nil && !validBindingLease(l, g) {
					lErr = errBadLease
				}
				if lErr == nil {
					noteTurnHosts(g.Provider, l.URLs)
					debugLogf("[ВЫДАЧА] %s: аккаунт=%s звонок=%d TURN=%s за %d мс (действует %d с)%s", providerTitle(g.Provider), accID,
						request.CallSlot, turnHostsForLog(l.URLs), time.Since(leaseStarted).Milliseconds(), l.ExpiresAt-time.Now().Unix(), workersForLog(request.bindingWorkerReport))
					return l, "", http.StatusOK, nil
				}
				log.Printf("[ВЫДАЧА] %s: ОТКАЗ аккаунт=%s звонок=%d за %d мс: %v", providerTitle(g.Provider), accID,
					request.CallSlot, time.Since(leaseStarted).Milliseconds(), lErr)
				lastErr = lErr
				if errors.Is(lErr, errMAXLogin) {
					lastStatus = http.StatusConflict
				} else {
					lastStatus = http.StatusBadGateway
				}
			}
			if allBusy {
				return bindingLease{}, "", http.StatusTooManyRequests, errAccountBusy
			}
			return bindingLease{}, "", lastStatus, lastErr
		}

		lease, usedSocket, statusCode, err := tryGrantLease(grant, profile, request.CallSession)
		// In a multi-service mode, if all accounts of the requested provider failed,
		// fail over to the other bound services so the tunnel stays up.
		if err != nil && isMultiProvider(defaultProvider) && primaryOK {
			firstErr := err
			for _, alt := range alternates {
				if r.Context().Err() != nil {
					break
				}
				if alt.grant.Provider == grant.Provider || !multiProviderIncludes(defaultProvider, alt.grant.Provider, boundProviders) {
					continue
				}
				fbSession := ""
				if alt.grant.Provider == "vk" || alt.grant.Provider == "ok" {
					fbSession = request.CallSession
				}
				fbLease, fbSocket, fbStatus, fbErr := tryGrantLease(alt.grant, alt.key, fbSession)
				if fbErr != nil {
					continue
				}
				log.Printf("[ПРИВЯЗКА] %s не выдал TURN (звонок=%d: %v) — вместо него работает %s",
					providerTitle(grant.Provider), request.CallSlot, firstErr, providerTitle(alt.grant.Provider))
				grant, profile, lease, usedSocket, statusCode, err = alt.grant, alt.key, fbLease, fbSocket, fbStatus, nil
				break
			}
		}
		if statusCode == http.StatusTooManyRequests {
			log.Printf("[ВЫДАЧА] %s: отказ 429, аккаунт занят другими запросами (звонок=%d)", providerTitle(grant.Provider), request.CallSlot)
			w.WriteHeader(http.StatusTooManyRequests)
			return
		}
		if statusCode == http.StatusServiceUnavailable {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		if statusCode == http.StatusConflict || errors.Is(err, errMAXLogin) {
			w.WriteHeader(http.StatusConflict)
			return
		}
		if err != nil || !validBindingLease(lease, grant) {
			if grant.Provider == "vk" {
				stage := "turn"
				var vkErr *vkBindingError
				switch {
				case errors.Is(err, errCallsGone):
					stage = "call-missing"
				case errors.As(err, &vkErr):
					stage = vkErr.stage
				case err != nil:
					stage = "adapter"
				}
				w.Header().Set("MRTT-VK-Stage", stage)
			}
			if grant.Provider == "max" {
				stage := "turn"
				switch {
				case errors.Is(err, errMAXSocket):
					stage = "socket"
				case errors.Is(err, errMAXInit):
					stage = "init"
				case errors.Is(err, errMAXSession):
					stage = "login"
				case errors.Is(err, errMAXCallToken):
					stage = "call-token"
				case errors.Is(err, errMAXAuthorize):
					stage = "calls-login"
				case errors.Is(err, errMAXStartCall):
					stage = "call"
				case errors.Is(err, errCallsGone):
					stage = "call-missing"
				}
				w.Header().Set("MRTT-MAX-Stage", stage)
			}
			if grant.Provider == "ok" {
				stage := "turn"
				var okErr *okBindingError
				switch {
				case errors.Is(err, errCallsGone):
					stage = "call-missing"
				case errors.As(err, &okErr):
					stage = okErr.stage
				case err != nil:
					stage = "adapter"
				}
				w.Header().Set("MRTT-OK-Stage", stage)
				if err != nil {
					// Причина без токенов: помогает понять, какой шаг OK отказал.
					w.Header().Set("MRTT-OK-Detail", bindingDetail(err))
				}
			}
			if grant.Provider == "wb" {
				stage := "turn"
				var wbErr *wbBindingError
				if errors.As(err, &wbErr) {
					stage = wbErr.stage
				} else if err != nil {
					stage = "adapter"
				}
				w.Header().Set("MRTT-WB-Stage", stage)
				if err != nil {
					w.Header().Set("MRTT-WB-Detail", bindingDetail(err))
				}
			}
			// Error text names the refused step only; tokens never enter these errors.
			fmt.Fprintf(os.Stderr, "%s binding failed: %v\n", strings.ToUpper(grant.Provider), err)
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		current, err := readBindingRegistry(path)
		fresh := current.Grants[profile]
		// The same binding with a new term (the admin extended or shortened the
		// config meanwhile) keeps its lease under the current term; a replaced
		// account, peer or config, a revoked grant or a moved socket does not.
		if err != nil || !fresh.sameBinding(grant) ||
			current.Sockets[grant.Provider] != usedSocket || time.Now().Unix() >= fresh.ExpiresAt || !fresh.passwordActive() {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		lease.ExpiresAt = min(lease.ExpiresAt, fresh.ExpiresAt)
		if !validBindingLease(lease, fresh) {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		lease.Workers = maxBindingWorkers
		if hasReport {
			lease.FairWorkers = min(maxBindingWorkers, report.Demand)
		}
		lease.DNSDomain = currentMDTTDomain()
		lease.Provider = grant.Provider
		lease.BoundProviders = boundProvidersForPasswordID(current, fresh.PasswordID, time.Now().Unix())
		lease.DefaultProvider = effectiveDefaultProvider(workerLimitsPath, fresh.PasswordID, lease.BoundProviders, grant.Provider)
		if usedSocket == "" {
			if grant.Provider == "max" {
				lease.MAXLeaseSlots = vkCallSlots
			} else if grant.Provider == "wb" {
				lease.VKCallSlots = 1 // один звонок на всех: просить его десять раз незачем
			} else {
				lease.VKCallSlots = vkCallSlots
			}
		}
		writeAdminJSON(w, http.StatusOK, lease)
	}
}

// bindingDetail — причина отказа для заголовка, не длиннее 300 знаков.
func bindingDetail(err error) string {
	detail := []rune(err.Error())
	if len(detail) > 300 {
		detail = detail[:300]
	}
	return url.PathEscape(string(detail))
}

func (grant bindingGrant) passwordActive() bool {
	if grant.PasswordID == "" {
		return true
	} // Existing grants are still revoked through the registry.
	dbMutex.Lock()
	defer dbMutex.Unlock()
	if db == nil {
		return false
	}
	if db.MainPassword != "" && wrapKeyID(db.MainPassword) == grant.PasswordID {
		return true
	}
	for password, entry := range db.Passwords {
		if wrapKeyID(password) == grant.PasswordID {
			// Subscription members keep ExpiresAt 0: their term and on/off state
			// come from the subscription and its source config.
			return entry != nil && !accessExpiredLocked(entry) && !accessDisabledLocked(entry)
		}
	}
	return false
}

func requestBindingLease(ctx context.Context, socket string, grant bindingGrant) (bindingLease, error) {
	var lease bindingLease
	transport := &http.Transport{
		DisableKeepAlives: true,
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, "unix", socket)
		},
	}
	client := &http.Client{
		Transport: transport, Timeout: 8 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	body, _ := json.Marshal(map[string]string{"provider": grant.Provider, "account": grant.Account, "peer": grant.Peer})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://adapter/lease", bytes.NewReader(body))
	if err != nil {
		return lease, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		return lease, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return lease, errors.New("адаптер не выдал TURN-доступ")
	}
	const maxLease = 16 << 10
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxLease+1))
	if err != nil || len(raw) > maxLease || json.Unmarshal(raw, &lease) != nil {
		return lease, errors.New("адаптер выдал некорректный TURN-доступ")
	}
	return lease, nil
}

func validBindingLease(lease bindingLease, grant bindingGrant) bool {
	now := time.Now().Unix()
	if len(lease.Username) == 0 || len(lease.Username) > 512 || len(lease.Password) == 0 ||
		len(lease.Password) > 512 || len(lease.URLs) == 0 || len(lease.URLs) > 8 ||
		lease.ExpiresAt <= now+10 || lease.ExpiresAt > now+600 || lease.ExpiresAt > grant.ExpiresAt {
		return false
	}
	for _, address := range lease.URLs {
		scheme, _, hasScheme := strings.Cut(address, ":")
		if !hasScheme || (!strings.EqualFold(scheme, "turn") && !strings.EqualFold(scheme, "turns")) || len(address) > 512 {
			return false
		}
	}
	if len(lease.RelayPeers) > 16 {
		return false
	}
	for _, peer := range lease.RelayPeers {
		if addr, err := netip.ParseAddrPort(peer); err != nil || !addr.Addr().Is4() || addr.Port() == 0 {
			return false
		}
	}
	return true
}
