package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

// Смена сервиса на сервере (VK, MAX, OK и их сочетания) должна дойти до телефона сразу:
//   - подключённому телефону новый сервис отправляется прямо в туннель (кадр providerPushPrefix);
//   - открытому приложению без подключения отвечает /api/profile/watch — запрос ждёт перемены.
//
// Файлы привязок пишут разные процессы (API, SSH-команды приложения, бот), поэтому
// перемены видны по самим файлам, а не по событиям внутри сервера.

const (
	providerWatchTick = 400 * time.Millisecond
	// Меньше WriteTimeout HTTPS API (35 с) и таймаутов мобильных NAT.
	providerWatchHold = 25 * time.Second
	maxProviderWaits  = 1024

	// Первый байт не похож на IPv4-пакет и keepalive: сборки, которые кадра не знают, его пропустят.
	bindWatchFrame     = "\x01MRTT-BINDWATCH"
	providerPushPrefix = "\x01MRTT-BIND:"
	// Кадр может потеряться в UDP, поэтому он уходит через несколько потоков телефона.
	providerPushCopies = 4
)

// configProviderState — сервис конфига, выбранный на сервере, и сервисы с привязанными
// аккаунтами. Пустой provider значит «сервер сервис не выбирал».
type configProviderState struct {
	provider string
	bound    []string
}

func (s configProviderState) key() string {
	return s.provider + "|" + strings.Join(s.bound, ",")
}

func providerWorkerLimitsPath() string {
	return filepath.Join(filepath.Dir(turnBindingsPath), "worker-limits.json")
}

func readConfigProviderState(passwordID string) (configProviderState, error) {
	var state configProviderState
	registry, err := readBindingRegistry(turnBindingsPath)
	if err != nil {
		return state, err
	}
	return configProviderStateFrom(registry, passwordID), nil
}

func configProviderStateFrom(registry bindingRegistry, passwordID string) configProviderState {
	bound := boundProvidersForPasswordID(registry, passwordID, time.Now().Unix())
	state := configProviderState{bound: bound}
	limits := providerWorkerLimitsPath()
	// Когда выбора на сервере нет, а аккаунтов несколько, решает телефон.
	if len(bound) == 1 || readDefaultProvider(limits, passwordID) != "" {
		state.provider = effectiveDefaultProvider(limits, passwordID, bound, "")
	}
	return state
}

type providerSubscriber struct {
	passwordID string
	last       string
	conns      []net.Conn
}

type providerWatcher struct {
	mu      sync.Mutex
	started bool
	changed chan struct{} // закрывается при каждой перемене файлов
	waits   int
	devices map[string]*providerSubscriber
}

var providerChanges = &providerWatcher{changed: make(chan struct{}), devices: make(map[string]*providerSubscriber)}

// providerFilesStamp меняется вместе с файлами привязок и сервисов по умолчанию.
func providerFilesStamp() string {
	var out strings.Builder
	for _, path := range []string{turnBindingsPath, providerWorkerLimitsPath()} {
		if info, err := os.Stat(path); err == nil {
			var inode uint64 // файлы заменяются целиком, поэтому меняется и номер
			if stat, ok := info.Sys().(*syscall.Stat_t); ok {
				inode = uint64(stat.Ino)
			}
			fmt.Fprintf(&out, "%d:%d:%d;", info.ModTime().UnixNano(), info.Size(), inode)
		} else {
			out.WriteString("-;")
		}
	}
	return out.String()
}

func (w *providerWatcher) startLocked() {
	if w.started {
		return
	}
	w.started = true
	go w.run()
}

func (w *providerWatcher) run() {
	stamp := providerFilesStamp()
	for range time.Tick(providerWatchTick) {
		w.mu.Lock()
		idle := w.waits == 0 && len(w.devices) == 0
		w.mu.Unlock()
		if idle {
			continue
		}
		if next := providerFilesStamp(); next != stamp {
			stamp = next
			w.notify()
		}
	}
}

// notify будит ожидающие запросы и отправляет новый сервис подключённым телефонам.
func (w *providerWatcher) notify() {
	registry, err := readBindingRegistry(turnBindingsPath)
	w.mu.Lock()
	close(w.changed)
	w.changed = make(chan struct{})
	type push struct {
		frame string
		conns []net.Conn
	}
	var pushes []push
	if err == nil {
		for _, device := range w.devices {
			state := configProviderStateFrom(registry, device.passwordID)
			if key := state.key(); key != device.last {
				device.last = key
				pushes = append(pushes, push{providerPushPrefix + key, device.freshest()})
			}
		}
	}
	w.mu.Unlock()
	for _, p := range pushes {
		for _, conn := range p.conns {
			writeProviderPush(conn, p.frame)
		}
	}
}

// freshest — последние подключившиеся потоки: они вероятнее всего живы.
func (s *providerSubscriber) freshest() []net.Conn {
	from := max(0, len(s.conns)-providerPushCopies)
	return append([]net.Conn(nil), s.conns[from:]...)
}

func writeProviderPush(conn net.Conn, frame string) {
	_ = conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	_, _ = conn.Write([]byte(frame))
}

// subscribe подписывает поток телефона на смену сервиса. Первый поток сразу
// получает текущий сервис: его могли сменить, пока телефон подключался.
func (w *providerWatcher) subscribe(password, deviceID string, conn net.Conn) (cancel func()) {
	if turnBindingsPath == "" {
		return func() {}
	}
	passwordID := wrapKeyID(password)
	key := passwordID + "\x00" + deviceID
	w.mu.Lock()
	w.startLocked()
	device := w.devices[key]
	first := device == nil
	if first {
		device = &providerSubscriber{passwordID: passwordID}
		w.devices[key] = device
	}
	device.conns = append(device.conns, conn)
	w.mu.Unlock()
	if first {
		if state, err := readConfigProviderState(passwordID); err == nil {
			w.mu.Lock()
			device.last = state.key()
			w.mu.Unlock()
			writeProviderPush(conn, providerPushPrefix+state.key())
		}
	}
	return func() {
		w.mu.Lock()
		defer w.mu.Unlock()
		for i, have := range device.conns {
			if have == conn {
				device.conns = append(device.conns[:i], device.conns[i+1:]...)
				break
			}
		}
		if len(device.conns) == 0 && w.devices[key] == device {
			delete(w.devices, key)
		}
	}
}

// wait возвращается, когда сервис конфига отличается от known, а если перемены нет —
// по истечении hold с прежним значением.
func (w *providerWatcher) wait(ctx context.Context, passwordID, known string, hold time.Duration) (configProviderState, error) {
	w.mu.Lock()
	if w.waits >= maxProviderWaits {
		hold = 0
	} else {
		w.startLocked()
		w.waits++
		defer func() {
			w.mu.Lock()
			w.waits--
			w.mu.Unlock()
		}()
	}
	w.mu.Unlock()
	timer := time.NewTimer(hold)
	defer timer.Stop()
	for {
		w.mu.Lock()
		changed := w.changed
		w.mu.Unlock()
		// Подписка раньше чтения: перемена между ними не потеряется.
		state, err := readConfigProviderState(passwordID)
		if err != nil || state.key() != known {
			return state, err
		}
		select {
		case <-changed:
		case <-timer.C:
			return state, nil
		case <-ctx.Done():
			return state, ctx.Err()
		}
	}
}

// handleAPIProfileWatch — сервис конфига, как в /api/profile/status, но с ожиданием
// перемены: known — ответ, который у приложения уже есть. В ответе сразу одноразовый
// код следующего запроса, чтобы не тратить на него отдельное обращение.
func handleAPIProfileWatch(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, `{"error":"Method not allowed"}`, http.StatusMethodNotAllowed)
		return
	}
	password, _, valid := authenticateProfileRequest(r, "watch")
	if !valid {
		http.Error(w, `{"error":"Unauthorized"}`, http.StatusUnauthorized)
		return
	}
	if turnBindingsPath == "" {
		http.Error(w, `{"error":"Not found"}`, http.StatusNotFound)
		return
	}
	// ReadTimeout сервера (10 с) оборвал бы ожидание на HTTP/1.1.
	_ = http.NewResponseController(w).SetReadDeadline(time.Now().Add(providerWatchHold + 5*time.Second))
	known := r.FormValue("known")
	state, err := providerChanges.wait(r.Context(), wrapKeyID(password), known, providerWatchHold)
	if r.Context().Err() != nil {
		return
	}
	if err != nil {
		http.Error(w, `{"error":"Unavailable"}`, http.StatusServiceUnavailable)
		return
	}
	dbMutex.Lock()
	entry := db.Passwords[password]
	active := entry != nil && !accessExpiredLocked(entry) && !accessDisabledLocked(entry)
	dbMutex.Unlock()
	if !active {
		http.Error(w, `{"error":"Unauthorized"}`, http.StatusUnauthorized)
		return
	}
	resp := map[string]any{"provider": state.provider, "bound_providers": append([]string{}, state.bound...), "state": state.key()}
	if nonce, err := issueProfileNonce(time.Now()); err == nil {
		resp["nonce"] = nonce
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(resp)
}
