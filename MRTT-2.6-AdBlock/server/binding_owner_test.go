package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestIssueProfileWithBothProviders(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	key := filepath.Join(dir, "key")
	if err := os.WriteFile(key, []byte(base64.StdEncoding.EncodeToString(make([]byte, 32))), 0600); err != nil {
		t.Fatal(err)
	}
	store, err := openMAXAccountStore(dir, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.importAccount("vk1", strings.NewReader(`{"transport":"vk","token":"vk-secret","device_id":"vk-device"}`)); err != nil {
		t.Fatal(err)
	}
	if err := store.importAccount("max1", strings.NewReader(`{"transport":"web","token":"max-secret","device_id":"max-device","group_id":"-100","user_agent":{"deviceType":"WEB"}}`)); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "grants.json")
	if err := os.WriteFile(path, []byte(`{"grants":{}}`), 0600); err != nil {
		t.Fatal(err)
	}
	secrets, err := store.issueBindings(path, strings.NewReader(`{"accounts":["vk1","max1"],"peer":"example.test:56000","days":30,"password":"client-password"}`))
	if err != nil || len(secrets) != 2 {
		t.Fatalf("issue failed: %v", err)
	}
	registry, err := readBindingRegistry(path)
	if err != nil || len(registry.Grants) != 2 {
		t.Fatalf("invalid registry: %v", err)
	}
	for provider, id := range map[string]string{"vk": "vk1", "max": "max1"} {
		decoded, err := base64.RawURLEncoding.DecodeString(secrets[provider])
		if err != nil || len(decoded) != 32 {
			t.Fatal("invalid grant size")
		}
		digest := sha256.Sum256(decoded)
		grant := registry.Grants[hex.EncodeToString(digest[:])]
		if grant.Provider != provider || grant.Account != id || grant.Peer != "example.test:56000" || grant.PasswordID != wrapKeyID("client-password") {
			t.Fatal("incorrect grant scope")
		}
	}
	// Same vector as the Android test: the app derives this key from the config link.
	if secrets["max"] != "4zicLEvdPHwTvSca36INz4Hxmu3TobRKMdo8t888fz4" {
		t.Fatal("binding key is not derived from the config password")
	}
	if _, err := store.issueBindings(path, strings.NewReader(`{"accounts":["max1"],"peer":"example.test:56000","days":30,"password":"client-password"}`)); err != nil {
		t.Fatal(err)
	}
	if rebound, _ := readBindingRegistry(path); len(rebound.Grants) != 1 {
		t.Fatal("rebinding must replace the config's previous accounts")
	}
	if _, err := store.issueBindings(path, strings.NewReader(`{"accounts":["vk1","max1"],"peer":"example.test:56000","days":30,"password":"client-password"}`)); err != nil {
		t.Fatal(err)
	}
	registry, _ = readBindingRegistry(path)
	listed, err := listConfigBindings(path, strings.NewReader(`{"passwords":["other","client-password"]}`))
	if err != nil || len(listed) != 2 || len(listed[0]) != 0 ||
		len(listed[1]["vk"]) != 1 || listed[1]["vk"][0] != "vk1" ||
		len(listed[1]["max"]) != 1 || listed[1]["max"][0] != "max1" {
		t.Fatalf("config bindings not reported: %v %v", listed, err)
	}
	previousDB := db
	t.Cleanup(func() { db = previousDB })
	db = &Database{Passwords: map[string]*PasswordEntry{"client-password": {}}}
	for _, grant := range registry.Grants {
		if !grant.passwordActive() {
			t.Fatal("active client password rejected")
		}
	}
	delete(db.Passwords, "client-password")
	for _, grant := range registry.Grants {
		if grant.passwordActive() {
			t.Fatal("deleted client password still authorizes TURN")
		}
	}
	before, _ := os.ReadFile(path)
	if _, err := store.issueBindings(path, strings.NewReader(`{"accounts":["missing-acc"],"peer":"example.test:56000","days":30,"password":"client-password"}`)); err == nil {
		t.Fatal("accepted unknown account")
	}
	after, _ := os.ReadFile(path)
	if string(before) != string(after) {
		t.Fatal("rejected batch changed the registry")
	}
	if err := store.removeAccount(path, "max1"); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(dir, "max1.enc")); !os.IsNotExist(err) {
		t.Fatal("MAX account file was not removed")
	}
	registry, err = readBindingRegistry(path)
	if err != nil || len(registry.Grants) != 1 {
		t.Fatalf("expected the unrelated grant to survive: %v", err)
	}
	for _, grant := range registry.Grants {
		if grant.Account != "vk1" {
			t.Fatal("removed MAX account still has a grant")
		}
	}
}

func TestOldLinkGrantsMoveToTheConfigKey(t *testing.T) {
	path := filepath.Join(t.TempDir(), "grants.json")
	future := time.Now().Add(time.Hour).Unix()
	registry := bindingRegistry{Grants: map[string]bindingGrant{
		"aa": {Provider: "max", Account: "max1", Peer: "example.test:56000", ExpiresAt: future, PasswordID: wrapKeyID("client-password")},
		"bb": {Provider: "max", Account: "max1", Peer: "example.test:56000", ExpiresAt: future - 10, PasswordID: wrapKeyID("client-password")},
		"cc": {Provider: "vk", Account: "vk1", Peer: "example.test:56000", ExpiresAt: future, PasswordID: wrapKeyID("deleted-password")},
	}}
	if err := writeBindingRegistry(path, registry); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}
	previousDB := db
	t.Cleanup(func() { db = previousDB })
	db = &Database{Passwords: map[string]*PasswordEntry{"client-password": {}}}
	if err := migrateBindingKeys(path); err != nil {
		t.Fatal(err)
	}
	migrated, err := readBindingRegistry(path)
	if err != nil {
		t.Fatal(err)
	}
	secret := bindingSecret("max", "client-password")
	digest := sha256.Sum256(secret[:])
	if grant, ok := migrated.Grants[hex.EncodeToString(digest[:])]; !ok || grant.ExpiresAt != future || len(migrated.Grants) != 2 {
		t.Fatalf("old link grants were not moved to the config key: %v", migrated.Grants)
	}
	if _, ok := migrated.Grants["cc"]; !ok {
		t.Fatal("a grant without a known password must stay as it is")
	}
}

func TestLookupAndRevokeLegacyDigestBindings(t *testing.T) {
	path := filepath.Join(t.TempDir(), "grants.json")
	future := time.Now().Add(time.Hour).Unix()
	legacyKey := configBindingDigest("vk", "legacy-pass")
	registry := bindingRegistry{Grants: map[string]bindingGrant{
		legacyKey: {Provider: "vk", Account: "vk-owner", Peer: "example.test:56000", ExpiresAt: future},
		"expired": {Provider: "vk", Account: "vk-old", Peer: "example.test:56000", ExpiresAt: future - 7200, PasswordID: wrapKeyID("fresh-pass")},
		"other":   {Provider: "max", Account: "max1", Peer: "example.test:56000", ExpiresAt: future, PasswordID: wrapKeyID("keep-pass")},
	}}
	if err := writeBindingRegistry(path, registry); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}
	listed, err := lookupConfigBindings(path, []string{"legacy-pass", "fresh-pass", "keep-pass", "legacy-pass"})
	if err != nil {
		t.Fatal(err)
	}
	if listed[0]["vk"] != "vk-owner" || listed[3]["vk"] != "vk-owner" || len(listed[1]) != 0 || listed[2]["max"] != "max1" {
		t.Fatalf("unexpected bindings lookup: %+v", listed)
	}
	view := adminPasswordView{Password: "legacy-pass"}
	attachPasswordBindings(path, &view)
	if !view.BindingsKnown || view.Bindings["vk"] != "vk-owner" {
		t.Fatalf("attachPasswordBindings missed legacy grant: %+v", view)
	}
	if err := revokeConfigBindings(path, "legacy-pass"); err != nil {
		t.Fatal(err)
	}
	after, err := readBindingRegistry(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, exists := after.Grants[legacyKey]; exists {
		t.Fatal("legacy grant was not revoked")
	}
	if _, exists := after.Grants["other"]; !exists {
		t.Fatal("unrelated grant was revoked")
	}
}

func TestLegacyOKDigestLookupRevokeAndProviderList(t *testing.T) {
	path := filepath.Join(t.TempDir(), "grants.json")
	future := time.Now().Add(time.Hour).Unix()
	okKey := configBindingDigest("ok", "ok-pass")
	registry := bindingRegistry{Grants: map[string]bindingGrant{
		okKey: {Provider: "ok", Account: "ok-owner", Peer: "example.test:56000", ExpiresAt: future},
		"other": {Provider: "max", Account: "max-owner", Peer: "example.test:56000", ExpiresAt: future, PasswordID: wrapKeyID("keep-pass")},
	}}
	if err := writeBindingRegistry(path, registry); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0600); err != nil {
		t.Fatal(err)
	}

	listed, err := lookupConfigBindingsMulti(path, []string{"ok-pass"})
	if err != nil || len(listed) != 1 || len(listed[0]["ok"]) != 1 || listed[0]["ok"][0] != "ok-owner" {
		t.Fatalf("legacy OK digest was not found: %+v, %v", listed, err)
	}
	if err := revokeConfigBindings(path, "ok-pass"); err != nil {
		t.Fatal(err)
	}
	after, err := readBindingRegistry(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, exists := after.Grants[okKey]; exists {
		t.Fatal("legacy OK grant was not revoked")
	}
	if _, exists := after.Grants["other"]; !exists {
		t.Fatal("unrelated grant was revoked")
	}

	now := time.Now().Unix()
	bound := boundProvidersForPasswordID(bindingRegistry{Grants: map[string]bindingGrant{
		"vk": {Provider: "vk", Account: "vk-owner", Peer: "example.test:56000", PasswordID: "cfg", ExpiresAt: now + 60},
		"max": {Provider: "max", Account: "max-owner", Peer: "example.test:56000", PasswordID: "cfg", ExpiresAt: now + 60},
		"ok": {Provider: "ok", Account: "ok-owner", Peer: "example.test:56000", PasswordID: "cfg", ExpiresAt: now + 60},
	}}, "cfg", now)
	if strings.Join(bound, ",") != "vk,max,ok" || !hasDualBindingProviders(bound) {
		t.Fatalf("unexpected bound providers: %v", bound)
	}
	if hasDualBindingProviders([]string{"vk", "ok"}) {
		t.Fatal("VK + OK must not be treated as the VK + MAX dual mode")
	}
}
