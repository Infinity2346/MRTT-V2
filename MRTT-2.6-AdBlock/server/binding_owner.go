package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"time"
)

func (s *maxAccountStore) listAccounts() (map[string]string, error) {
	files, err := os.ReadDir(s.dir)
	if err != nil {
		return nil, err
	}
	accounts := make(map[string]string)
	for _, file := range files {
		name := file.Name()
		if !file.Type().IsRegular() || filepath.Ext(name) != ".enc" {
			continue
		}
		id := name[:len(name)-4]
		if !maxAccountID.MatchString(id) {
			continue
		}
		account, err := s.load(id)
		if err != nil {
			continue
		}
		accounts[id] = accountProviderFor(account.Transport)
	}
	return accounts, nil
}

func (s *maxAccountStore) issueBindings(path string, input io.Reader) (map[string]string, error) {
	var request struct {
		Accounts []string `json:"accounts"`
		Peer     string   `json:"peer"`
		Days     int      `json:"days"`
		Password string   `json:"password"`
	}
	if json.NewDecoder(io.LimitReader(input, 16384)).Decode(&request) != nil ||
		len(request.Accounts) > 64 || request.Days < 1 || request.Days > 365 ||
		len(request.Password) == 0 || len(request.Password) > 256 {
		return nil, errors.New("invalid binding request")
	}
	host, port, err := net.SplitHostPort(request.Peer)
	portNum, portErr := strconv.Atoi(port)
	if err != nil || host == "" || len(host) > 253 || portErr != nil || portNum < 1 || portNum > 65535 {
		return nil, errors.New("invalid binding peer")
	}
	lock, err := lockServerFile(path + ".lock")
	if err != nil {
		return nil, err
	}
	defer lock.Close()
	registry, err := readBindingRegistry(path)
	if err != nil {
		return nil, err
	}
	result := make(map[string]string)
	now := time.Now()
	passwordID := wrapKeyID(request.Password)
	vkDigest := configBindingDigest("vk", request.Password)
	maxDigest := configBindingDigest("max", request.Password)
	okDigest := configBindingDigest("ok", request.Password)
	wbDigest := configBindingDigest("wb", request.Password)
	for key, grant := range registry.Grants {
		// The config's accounts are replaced as a whole; an empty list unbinds it
		// (including any legacy grant stored under the derived key without PasswordID).
		if grant.ExpiresAt <= now.Unix() || grant.PasswordID == passwordID || key == vkDigest || key == maxDigest || key == okDigest || key == wbDigest {
			delete(registry.Grants, key)
		}
	}
	byProvider := make(map[string][]string)
	seenAccount := make(map[string]bool, len(request.Accounts))
	for _, id := range request.Accounts {
		if !maxAccountID.MatchString(id) {
			return nil, errors.New("invalid account ID")
		}
		if seenAccount[id] {
			continue
		}
		seenAccount[id] = true
		account, err := s.load(id)
		if err != nil {
			return nil, err
		}
		provider := accountProviderFor(account.Transport)
		if registry.Sockets[provider] != "" {
			return nil, errors.New("external adapter configured for provider")
		}
		byProvider[provider] = append(byProvider[provider], id)
	}
	for provider, ids := range byProvider {
		secret := bindingSecret(provider, request.Password)
		digest := sha256.Sum256(secret[:])
		registry.Grants[hex.EncodeToString(digest[:])] = bindingGrant{
			Provider: provider, Account: ids[0], Accounts: ids, Peer: request.Peer,
			ExpiresAt: now.Add(time.Duration(request.Days) * 24 * time.Hour).Unix(), PasswordID: passwordID,
		}
		result[provider] = base64.RawURLEncoding.EncodeToString(secret[:])
	}
	if err := writeBindingRegistry(path, registry); err != nil {
		return nil, err
	}
	return result, nil
}

// turnBindingsPath is the registry the admin API keeps in step with config
// lifetimes; empty when this server has no TURN bindings.
var turnBindingsPath string

// syncBindingExpiry gives a config's existing grants its new lifetime. Grants
// carry their own expiry (capped at 365 days), so extending a config without
// changing its accounts used to leave the old binding term in force.
func syncBindingExpiry(path, passwordID string, expiresAt int64, now time.Time) error {
	if path == "" || passwordID == "" {
		return nil
	}
	lock, err := lockServerFileWait(path+".lock", 3*time.Second)
	if err != nil {
		return err
	}
	defer lock.Close()
	registry, err := readBindingRegistry(path)
	if err != nil {
		return err
	}
	if !syncGrantExpiry(registry.Grants, passwordID, expiresAt, now) {
		return nil
	}
	return writeBindingRegistry(path, registry)
}

func syncGrantExpiry(grants map[string]bindingGrant, passwordID string, expiresAt int64, now time.Time) bool {
	until := now.Add(365 * 24 * time.Hour).Unix()
	if expiresAt != 0 && expiresAt < until {
		until = expiresAt
	}
	changed := false
	for key, grant := range grants {
		if grant.PasswordID == passwordID && grant.ExpiresAt != until {
			grant.ExpiresAt = until
			grants[key] = grant
			changed = true
		}
	}
	return changed
}

// bindingSecret is derived from the config password, so the app computes the same
// key from an ordinary config link and binding an account never changes the link.
func bindingSecret(provider, password string) [32]byte {
	return sha256.Sum256([]byte("mrtt-turn-binding\x00" + provider + "\x00" + password))
}

func configBindingDigest(provider, password string) string {
	secret := bindingSecret(provider, password)
	digest := sha256.Sum256(secret[:])
	return hex.EncodeToString(digest[:])
}

// revokeConfigBindings removes any grants belonging to the given config passwords
// (by PasswordID or legacy derived-key digest) so deleted or newly issued configs
// never inherit stale server accounts.
func revokeConfigBindings(path string, passwords ...string) error {
	if path == "" || len(passwords) == 0 {
		return nil
	}
	ids := make(map[string]bool, len(passwords))
	digests := make(map[string]bool, len(passwords)*2)
	for _, password := range passwords {
		if password == "" {
			continue
		}
		ids[wrapKeyID(password)] = true
		for _, provider := range bindingProviders {
			digests[configBindingDigest(provider, password)] = true
		}
	}
	if len(ids) == 0 {
		return nil
	}
	if _, err := os.Stat(path); errors.Is(err, os.ErrNotExist) {
		return nil
	}
	lock, err := lockServerFileWait(path+".lock", 3*time.Second)
	if err != nil {
		return err
	}
	defer lock.Close()
	registry, err := readBindingRegistry(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	changed := false
	for key, grant := range registry.Grants {
		if (grant.PasswordID != "" && ids[grant.PasswordID]) || digests[key] {
			delete(registry.Grants, key)
			changed = true
		}
	}
	if !changed {
		return nil
	}
	return writeBindingRegistry(path, registry)
}

// migrateBindingKeys moves grants issued with random keys (the old links) under
// the key derived from their config password, so the app finds them from an
// ordinary config link. Grants whose password is gone are left untouched.
func migrateBindingKeys(path string) error {
	lock, err := lockServerFile(path + ".lock")
	if err != nil {
		return err
	}
	defer lock.Close()
	registry, err := readBindingRegistry(path)
	if err != nil {
		return err
	}
	passwords := map[string]string{}
	dbMutex.Lock()
	if db != nil {
		if db.MainPassword != "" {
			passwords[wrapKeyID(db.MainPassword)] = db.MainPassword
		}
		for password := range db.Passwords {
			passwords[wrapKeyID(password)] = password
		}
	}
	dbMutex.Unlock()
	changed := false
	for key, grant := range registry.Grants {
		password, ok := passwords[grant.PasswordID]
		if !ok || grant.PasswordID == "" {
			continue
		}
		secret := bindingSecret(grant.Provider, password)
		digest := sha256.Sum256(secret[:])
		derived := hex.EncodeToString(digest[:])
		if derived == key {
			continue
		}
		// The newest grant of a config and provider wins when several old links exist.
		if existing, ok := registry.Grants[derived]; !ok || existing.ExpiresAt < grant.ExpiresAt {
			registry.Grants[derived] = grant
		}
		delete(registry.Grants, key)
		changed = true
	}
	if !changed {
		return nil
	}
	return writeBindingRegistry(path, registry)
}

// listConfigBindings answers, for each config password in the request (same order),
// which VK/MAX accounts the server issues TURN from, so the app shows and keeps the choice.
func listConfigBindings(path string, input io.Reader) ([]map[string][]string, error) {
	var request struct {
		Passwords []string `json:"passwords"`
	}
	if json.NewDecoder(io.LimitReader(input, 1<<20)).Decode(&request) != nil || len(request.Passwords) > 4096 {
		return nil, errors.New("invalid binding list request")
	}
	return lookupConfigBindingsMulti(path, request.Passwords)
}

func lookupConfigBindings(path string, passwords []string) ([]map[string]string, error) {
	multi, err := lookupConfigBindingsMulti(path, passwords)
	if err != nil {
		return nil, err
	}
	result := make([]map[string]string, len(multi))
	for i, m := range multi {
		result[i] = make(map[string]string, len(m))
		for provider, ids := range m {
			if len(ids) > 0 {
				result[i][provider] = ids[0]
			}
		}
	}
	return result, nil
}

func lookupConfigBindingsMulti(path string, passwords []string) ([]map[string][]string, error) {
	result := make([]map[string][]string, len(passwords))
	byID := make(map[string][]int, len(passwords))
	byDigest := make(map[string][]int, len(passwords)*2)
	for i, password := range passwords {
		result[i] = map[string][]string{}
		if password == "" {
			continue
		}
		id := wrapKeyID(password)
		byID[id] = append(byID[id], i)
		for _, provider := range bindingProviders {
			digest := configBindingDigest(provider, password)
			byDigest[digest] = append(byDigest[digest], i)
		}
	}
	if path == "" || len(passwords) == 0 {
		return result, nil
	}
	registry, err := readBindingRegistry(path)
	if errors.Is(err, os.ErrNotExist) {
		return result, nil
	}
	if err != nil {
		return nil, err
	}
	now := time.Now().Unix()
	for key, grant := range registry.Grants {
		accounts := grant.accountList()
		if len(accounts) == 0 || grant.ExpiresAt <= now {
			continue
		}
		var indices []int
		if grant.PasswordID != "" {
			indices = byID[grant.PasswordID]
		} else {
			indices = byDigest[key]
		}
		for _, i := range indices {
			result[i][grant.Provider] = accounts
		}
	}
	return result, nil
}

func (s *maxAccountStore) removeAccount(path, id string) error {
	accountLock, err := s.lock(id)
	if err != nil {
		return err
	}
	defer accountLock.Close()
	registryLock, err := lockServerFile(path + ".lock")
	if err != nil {
		return err
	}
	defer registryLock.Close()
	registry, err := readBindingRegistry(path)
	if err != nil {
		return err
	}
	for key, grant := range registry.Grants {
		if registry.Sockets[grant.Provider] != "" {
			continue
		}
		list := grant.accountList()
		filtered := make([]string, 0, len(list))
		removed := false
		for _, acc := range list {
			if acc == id {
				removed = true
			} else {
				filtered = append(filtered, acc)
			}
		}
		if !removed {
			continue
		}
		if len(filtered) == 0 {
			delete(registry.Grants, key)
		} else {
			grant.Account = filtered[0]
			grant.Accounts = filtered
			registry.Grants[key] = grant
		}
	}
	if err := writeBindingRegistry(path, registry); err != nil {
		return err
	}
	err = os.Remove(filepath.Join(s.dir, id+".enc"))
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}

func writeBindingRegistry(path string, registry bindingRegistry) error {
	data, err := json.Marshal(registry)
	if err != nil {
		return err
	}
	if len(data) > 2<<20 {
		return errors.New("binding registry is full")
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".turn-bindings-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if _, err := file.Write(data); err != nil {
		return err
	}
	if err := file.Sync(); err != nil {
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	return os.Rename(file.Name(), path)
}
