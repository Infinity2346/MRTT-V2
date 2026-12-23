package main

import (
	"encoding/base64"
	"encoding/json"
	"log"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"
)

const (
	deviceInfoPrefix = "DEVICEINFO:"
	// deviceInfoField — то же самое полем запроса GETCONF_RAW: клиент шлёт его
	// после отказа по лимиту, чтобы сервер узнал уже привязанный телефон.
	deviceInfoField  = "dev="
	maxDeviceInfoLen = 640
)

// deviceInfo — что телефон сообщает о себе. Hardware — отпечаток самого
// телефона: он не меняется после переустановки приложения, а ANDROID_ID может.
type deviceInfo struct {
	Hardware string `json:"h,omitempty"`
	Brand    string `json:"b,omitempty"`
	Model    string `json:"m,omitempty"`
	Name     string `json:"n,omitempty"`
}

func parseDeviceInfo(encoded string) (deviceInfo, bool) {
	var info deviceInfo
	if len(encoded) == 0 || len(encoded) > maxDeviceInfoLen {
		return info, false
	}
	data, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil || json.Unmarshal(data, &info) != nil {
		return deviceInfo{}, false
	}
	if len(info.Hardware) != 32 || strings.Trim(info.Hardware, "0123456789abcdef") != "" {
		info.Hardware = ""
	}
	info.Brand = cleanDeviceText(info.Brand, 32)
	info.Model = cleanDeviceText(info.Model, 48)
	info.Name = cleanDeviceText(info.Name, 64)
	return info, info != deviceInfo{}
}

func cleanDeviceText(text string, limit int) string {
	text = strings.Join(strings.FieldsFunc(text, func(r rune) bool {
		return unicode.IsSpace(r) || !unicode.IsPrint(r)
	}), " ")
	if runes := []rune(text); len(runes) > limit {
		text = strings.TrimSpace(string(runes[:limit]))
	}
	return text
}

func deviceInfoFromFields(fields []string) (deviceInfo, bool) {
	for _, field := range fields {
		if encoded, ok := strings.CutPrefix(field, deviceInfoField); ok {
			return parseDeviceInfo(encoded)
		}
	}
	return deviceInfo{}, false
}

func (d *ClientDevice) info() deviceInfo {
	return deviceInfo{Hardware: d.Hardware, Brand: d.Brand, Model: d.Model, Name: d.Name}
}

// rememberDeviceLocked записывает название телефона и сводит его прежние записи
// в одну: переустановка приложения больше не занимает второе место в лимите.
// Возвращает ключи заменённых записей, их соединения закрывает вызывающий.
// Запись, которая сейчас на связи, трогается только при force: у дешёвых
// аппаратов отпечаток бывает одинаковым, и два телефона выбивали бы друг друга.
// Под dbMutex.
func rememberDeviceLocked(password, wireDeviceID string, info deviceInfo, force bool) (replaced []string, busy bool, err error) {
	isMain := password != "" && password == db.MainPassword
	entry := db.Passwords[password]
	if !isMain && entry == nil {
		return nil, busy, nil
	}
	key := rawDeviceKeyLocked(wireDeviceID, password, isMain, entry)
	if !authorizeDeviceOwnerLocked(key, password, isMain, entry) {
		return nil, busy, nil
	}
	owner := wrapKeyID(password)
	var old []string
	if info.Hardware != "" {
		for id, dev := range db.Devices {
			if id == key || dev == nil || dev.Hardware != info.Hardware {
				continue
			}
			if claimed, ok := deviceOwnerIDLocked(id); ok && claimed == owner {
				if !force && deviceOnline(id) {
					busy = true
					continue
				}
				old = append(old, id)
			}
		}
		slices.SortFunc(old, func(a, b string) int {
			if d := db.Devices[b].LastSeen - db.Devices[a].LastSeen; d != 0 {
				return int(max(-1, min(1, d)))
			}
			return strings.Compare(a, b)
		})
	}
	current := db.Devices[key]
	if current == nil && len(old) == 0 || current != nil && len(old) == 0 && current.info() == info {
		return nil, busy, nil
	}
	if len(old) > 0 {
		// Трафик прежней записи, ещё не попавший в базу, не должен потеряться.
		flushRawDeviceTrafficLocked()
	}

	next := *db
	next.Devices = maps.Clone(db.Devices)
	var updated ClientDevice
	rest := old
	if current != nil {
		updated = *current
	} else {
		// Телефон ещё не подключался под новым ключом: адрес и трафик прежние.
		updated = *db.Devices[old[0]]
		rest = old[1:]
	}
	updated.DeviceID = key
	updated.Hardware, updated.Brand, updated.Model, updated.Name = info.Hardware, info.Brand, info.Model, info.Name
	updated.LastSeen = time.Now().Unix()
	for _, id := range rest {
		updated.DownBytes += db.Devices[id].DownBytes
		updated.UpBytes += db.Devices[id].UpBytes
	}
	if len(old) > 0 && !isMain && entry.SubscriptionID != "" {
		updated.SubscriptionDeviceID = subscriptionDeviceID(entry.SubscriptionID, wireDeviceID)
		renameSubscriptionDevices(&next, entry.SubscriptionID, old, updated.SubscriptionDeviceID)
	}
	for _, id := range old {
		delete(next.Devices, id)
	}
	next.Devices[key] = &updated

	if len(old) > 0 && !isMain {
		changed := *entry
		changed.DeviceIDs = nil
		bound := false
		for _, id := range entryDeviceIDs(entry) {
			if id == key || slices.Contains(old, id) {
				if bound {
					continue
				}
				id, bound = key, true
			}
			changed.DeviceIDs = append(changed.DeviceIDs, id)
		}
		switch len(changed.DeviceIDs) {
		case 0:
			changed.DeviceID = ""
		case 1:
			changed.DeviceID = changed.DeviceIDs[0]
		default:
			changed.DeviceID = "multi"
		}
		next.Passwords = maps.Clone(db.Passwords)
		next.Passwords[password] = &changed
	}
	if err := saveDatabase(&next); err != nil {
		return nil, busy, err
	}
	db = &next
	log.Printf("[УСТРОЙСТВО] %s — %s", shortDevice(key), updated.title())
	if len(old) > 0 {
		log.Printf("[УСТРОЙСТВО] %s: это уже привязанный телефон, прежних записей убрано: %d", shortDevice(key), len(old))
	}
	return old, busy, nil
}

// renameSubscriptionDevices: у подписки одно устройство — один отпечаток на все
// её конфиги, поэтому прежний отпечаток меняется сразу везде.
func renameSubscriptionDevices(next *Database, subscriptionID string, old []string, digest string) {
	previous := map[string]bool{}
	for _, id := range old {
		if value := next.Devices[id].SubscriptionDeviceID; value != "" && value != digest {
			previous[value] = true
		}
	}
	if len(previous) == 0 {
		return
	}
	for id, dev := range next.Devices {
		if dev != nil && previous[dev.SubscriptionDeviceID] {
			changed := *dev
			changed.SubscriptionDeviceID = digest
			next.Devices[id] = &changed
		}
	}
	sub, found := next.Subscriptions[subscriptionID]
	if !found || !slices.ContainsFunc(sub.Admitted, func(id string) bool { return previous[id] }) {
		return
	}
	admitted := []string{digest}
	for _, id := range sub.Admitted {
		if !previous[id] && id != digest {
			admitted = append(admitted, id)
		}
	}
	sub.Admitted = admitted
	next.Subscriptions = maps.Clone(next.Subscriptions)
	next.Subscriptions[subscriptionID] = sub
}

func (d *ClientDevice) title() string {
	name := d.Name
	if name == "" {
		name = strings.TrimSpace(d.Brand + " " + d.Model)
	}
	if name == "" {
		return "название неизвестно"
	}
	if d.Model != "" && !strings.Contains(name, d.Model) {
		name += " (" + d.Model + ")"
	}
	return name
}

func deviceOnline(id string) bool {
	activeDevicesMu.Lock()
	defer activeDevicesMu.Unlock()
	return activeDevices[id] > 0
}

// deviceRecheckDelay больше срока, за который сервер закрывает замолчавшие
// соединения удалённого приложения (idleTimeout в handleConnRaw).
const deviceRecheckDelay = 170 * time.Second

var deviceRechecks sync.Map

// noteDeviceInfo — кадр от клиента, который уже подключён.
func noteDeviceInfo(password, wireDeviceID, encoded string) {
	info, ok := parseDeviceInfo(encoded)
	if !ok || !rememberDevice(password, wireDeviceID, info, false) {
		return
	}
	// Прежняя запись ещё числится на связи: проверим один раз, когда её
	// соединения истекут.
	key := wrapKeyID(password) + "|" + wireDeviceID
	if _, waiting := deviceRechecks.LoadOrStore(key, true); waiting {
		return
	}
	time.AfterFunc(deviceRecheckDelay, func() {
		deviceRechecks.Delete(key)
		rememberDevice(password, wireDeviceID, info, false)
	})
}

// rememberDevice сообщает, осталась ли прежняя запись этого телефона на связи.
func rememberDevice(password, wireDeviceID string, info deviceInfo, force bool) bool {
	dbMutex.Lock()
	replaced, busy, err := rememberDeviceLocked(password, wireDeviceID, info, force)
	dbMutex.Unlock()
	if err != nil {
		log.Printf("[УСТРОЙСТВО] Не удалось сохранить: %v", err)
	}
	for _, id := range replaced {
		disconnectCredentialDeviceConnections(password, id)
	}
	return busy
}

// adminDeviceView — устройство конфига для приложения владельца.
type adminDeviceView struct {
	ID       string `json:"id"`
	Name     string `json:"name,omitempty"`
	Brand    string `json:"brand,omitempty"`
	Model    string `json:"model,omitempty"`
	LastSeen int64  `json:"last_seen,omitempty"`
	Online   bool   `json:"online,omitempty"`
}

func adminDeviceViewLocked(id string, dev *ClientDevice, online bool) adminDeviceView {
	view := adminDeviceView{ID: id, Online: online}
	if dev != nil {
		view.Name, view.Brand, view.Model, view.LastSeen = dev.Name, dev.Brand, dev.Model, dev.LastSeen
	}
	return view
}

// subscriptionDeviceViewsLocked — названия устройств подписки по отпечаткам.
func subscriptionDeviceViewsLocked(digests []string) []adminDeviceView {
	views := make([]adminDeviceView, 0, len(digests))
	known := make(map[string]adminDeviceView, len(digests))
	activeDevicesMu.Lock()
	for id, dev := range db.Devices {
		if dev == nil || dev.SubscriptionDeviceID == "" {
			continue
		}
		view := adminDeviceViewLocked(dev.SubscriptionDeviceID, dev, activeDevices[id] > 0)
		if previous, seen := known[view.ID]; seen {
			view.Online = view.Online || previous.Online
			if view.Name == "" || previous.Name != "" && previous.LastSeen > view.LastSeen {
				previous.Online = view.Online
				view = previous
			}
		}
		known[view.ID] = view
	}
	activeDevicesMu.Unlock()
	for _, id := range digests {
		if view, ok := known[id]; ok {
			views = append(views, view)
		} else {
			views = append(views, adminDeviceView{ID: id})
		}
	}
	return views
}
