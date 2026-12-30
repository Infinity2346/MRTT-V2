package main

import (
	"encoding/base64"
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
)

const testHardware = "0123456789abcdef0123456789abcdef"

func deviceTestDB(t *testing.T, passwords map[string]*PasswordEntry) {
	t.Helper()
	previousDB, previousFile := db, dbFile
	t.Cleanup(func() { db, dbFile = previousDB, previousFile })
	db = &Database{MainPassword: "owner", Passwords: passwords, Devices: map[string]*ClientDevice{},
		Subscriptions: map[string]managedSubscription{}}
	dbFile = filepath.Join(t.TempDir(), "passwords.json")
}

func TestReinstalledPhoneKeepsItsDeviceSlot(t *testing.T) {
	deviceTestDB(t, map[string]*PasswordEntry{"key": {MaxDevices: 1}})
	phone := deviceInfo{Hardware: testHardware, Brand: "OnePlus", Model: "CPH2645", Name: "OnePlus 13R"}
	ip, _, denial := authorizeRawLocked("android-1", "key", true)
	if denial != "" {
		t.Fatal(denial)
	}
	if _, _, err := rememberDeviceLocked("key", "android-1", phone, false); err != nil {
		t.Fatal(err)
	}
	first := rawDeviceKeyLocked("android-1", "key", false, db.Passwords["key"])
	db.Devices[first].DownBytes = 500

	// Чужой телефон с тем же паролем по-прежнему упирается в лимит.
	stranger := deviceInfo{Hardware: strings.Repeat("f", 32), Name: "OnePlus 13R"}
	if replaced, _, err := rememberDeviceLocked("key", "stranger", stranger, false); err != nil || len(replaced) != 0 {
		t.Fatalf("stranger replaced %v, err %v", replaced, err)
	}
	if _, _, denial := authorizeRawLocked("stranger", "key", true); denial != "DENIED:device_limit" {
		t.Fatalf("stranger: %q", denial)
	}

	replaced, _, err := rememberDeviceLocked("key", "android-2", phone, false)
	if err != nil || len(replaced) != 1 || replaced[0] != first {
		t.Fatalf("replaced %v, err %v", replaced, err)
	}
	newIP, _, denial := authorizeRawLocked("android-2", "key", true)
	if denial != "" || newIP != ip {
		t.Fatalf("reinstalled phone: IP %q instead of %q, denial %q", newIP, ip, denial)
	}
	entry := db.Passwords["key"]
	view := toAdminPasswordView("key", entry)
	if len(entry.DeviceIDs) != 1 || len(db.Devices) != 1 || len(view.Devices) != 1 {
		t.Fatalf("duplicate devices: %+v %+v", entry, db.Devices)
	}
	if got := view.Devices[0]; got.Name != "OnePlus 13R" || got.Model != "CPH2645" || got.ID != entry.DeviceIDs[0] {
		t.Fatalf("view %+v", got)
	}
	if db.Devices[entry.DeviceIDs[0]].DownBytes != 500 {
		t.Fatal("traffic was lost")
	}
}

func TestConnectedPhoneReplacesItsOldRecord(t *testing.T) {
	deviceTestDB(t, map[string]*PasswordEntry{"key": {MaxDevices: -1}, "other": {MaxDevices: -1}})
	phone := deviceInfo{Hardware: testHardware, Name: "Galaxy S24"}
	for _, step := range [][2]string{{"android-1", "key"}, {"tablet", "key"}, {"android-1", "other"}, {"android-2", "key"}} {
		if _, _, denial := authorizeRawLocked(step[0], step[1], true); denial != "" {
			t.Fatal(denial)
		}
		if step[0] != "tablet" && step[0] != "android-2" {
			if _, _, err := rememberDeviceLocked(step[1], step[0], phone, false); err != nil {
				t.Fatal(err)
			}
		}
	}
	live, _, _ := authorizeRawLocked("android-2", "key", true)
	online := rawDeviceKeyLocked("android-1", "key", false, db.Passwords["key"])
	activeDevicesMu.Lock()
	activeDevices[online]++
	activeDevicesMu.Unlock()
	replaced, busy, err := rememberDeviceLocked("key", "android-2", phone, false)
	activeDevicesMu.Lock()
	delete(activeDevices, online)
	activeDevicesMu.Unlock()
	if err != nil || len(replaced) != 0 || !busy {
		t.Fatalf("a connected device was replaced: %v, busy %v, err %v", replaced, busy, err)
	}
	if replaced, _, err := rememberDeviceLocked("key", "android-2", phone, false); err != nil || len(replaced) != 1 {
		t.Fatalf("replaced %v, err %v", replaced, err)
	}
	if ip, _, denial := authorizeRawLocked("android-2", "key", false); denial != "" || ip != live {
		t.Fatalf("live address changed: %q -> %q, %q", live, ip, denial)
	}
	if n := len(db.Passwords["key"].DeviceIDs); n != 2 {
		t.Fatalf("key has %d devices, want the phone and the tablet", n)
	}
	if n := len(db.Passwords["other"].DeviceIDs); n != 1 || len(db.Devices) != 3 {
		t.Fatal("another config must keep its own record")
	}
	before := db
	if _, _, err := rememberDeviceLocked("key", "android-2", phone, false); err != nil || db != before {
		t.Fatal("repeated info must not rewrite the database")
	}
}

func TestReinstalledPhoneKeepsSubscriptionSlot(t *testing.T) {
	deviceTestDB(t, map[string]*PasswordEntry{
		"source": {MaxDevices: -1},
		"member": {MaxDevices: -1, SubscriptionID: "sub", SubscriptionSource: "source"},
	})
	db.Subscriptions["sub"] = managedSubscription{ID: "sub", Enabled: true, MaxDevices: 1,
		Admitted: []string{subscriptionDeviceID("sub", "android-1")}}
	phone := deviceInfo{Hardware: testHardware, Name: "Pixel 9"}
	if _, _, denial := authorizeRawLocked("android-1", "member", true); denial != "" {
		t.Fatal(denial)
	}
	if _, _, err := rememberDeviceLocked("member", "android-1", phone, false); err != nil {
		t.Fatal(err)
	}
	if _, _, denial := authorizeRawLocked("android-2", "member", true); denial != "DENIED:device_limit" {
		t.Fatalf("limit is not enforced: %q", denial)
	}
	if _, _, err := rememberDeviceLocked("member", "android-2", phone, false); err != nil {
		t.Fatal(err)
	}
	if _, _, denial := authorizeRawLocked("android-2", "member", true); denial != "" {
		t.Fatal(denial)
	}
	views := subscriptionViewsLocked()
	if len(views) != 1 || len(views[0].Devices) != 1 || views[0].Phones[0].Name != "Pixel 9" {
		t.Fatalf("%+v", views)
	}
}

func TestParseDeviceInfo(t *testing.T) {
	encode := func(info deviceInfo) string {
		data, _ := json.Marshal(info)
		return base64.RawURLEncoding.EncodeToString(data)
	}
	info, ok := parseDeviceInfo(encode(deviceInfo{Hardware: "../x", Name: " Redmi\nNote\u202e 13 ", Brand: strings.Repeat("я", 90)}))
	if !ok || info.Hardware != "" || info.Name != "Redmi Note 13" || len([]rune(info.Brand)) != 32 {
		t.Fatalf("%+v %v", info, ok)
	}
	for _, bad := range []string{"", "%%%", encode(deviceInfo{}), strings.Repeat("A", maxDeviceInfoLen+1)} {
		if _, ok := parseDeviceInfo(bad); ok {
			t.Fatalf("accepted %q", bad)
		}
	}
}
