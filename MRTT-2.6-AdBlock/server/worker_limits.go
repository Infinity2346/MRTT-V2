// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
)

const maxBindingWorkers = 100

// Keep the SSH flag and the existing file so upgrades preserve link defaults.
func manageWorkerLimits(path string, input io.Reader) (any, error) {
	var request struct {
		Op        string   `json:"op"`
		Passwords []string `json:"passwords"`
		Password  string   `json:"password"`
		Provider  string   `json:"provider"`
	}
	if json.NewDecoder(io.LimitReader(input, 1<<20)).Decode(&request) != nil || len(request.Passwords) > 4096 {
		return nil, errors.New("invalid provider defaults request")
	}
	lock, err := lockServerFile(path + ".lock")
	if err != nil {
		return nil, err
	}
	defer lock.Close()

	settings := struct {
		Defaults map[string]string `json:"defaults"`
	}{}
	raw, err := os.ReadFile(path)
	if !errors.Is(err, os.ErrNotExist) &&
		(err != nil || len(raw) > 1<<20 || json.Unmarshal(raw, &settings) != nil) {
		return nil, errors.New("invalid provider defaults file")
	}
	switch request.Op {
	case "get":
		defaults := make([]string, len(request.Passwords))
		for i, password := range request.Passwords {
			defaults[i] = settings.Defaults[wrapKeyID(password)]
		}
		return map[string]any{"defaults": defaults}, nil
	case "default":
		if request.Password == "" || len(request.Password) > 256 ||
			(request.Provider != "" && request.Provider != "vk" && request.Provider != "max" && request.Provider != "both") {
			return nil, errors.New("invalid default service")
		}
	default:
		return nil, errors.New("only default service configuration is supported")
	}
	if settings.Defaults == nil {
		settings.Defaults = make(map[string]string)
	}
	if request.Provider == "" {
		delete(settings.Defaults, wrapKeyID(request.Password))
	} else {
		settings.Defaults[wrapKeyID(request.Password)] = request.Provider
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".worker-limits-")
	if err != nil {
		return nil, err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if err := json.NewEncoder(file).Encode(settings); err != nil {
		return nil, err
	}
	if err := file.Close(); err != nil {
		return nil, err
	}
	if err := os.Rename(file.Name(), path); err != nil {
		return nil, err
	}
	return map[string]string{"status": "ok"}, nil
}

// readDefaultProvider returns the server-configured default transport provider
// ("vk" or "max") for passwordID from worker-limits.json, or "" if unset/missing.
func readDefaultProvider(path, passwordID string) string {
	if path == "" || passwordID == "" {
		return ""
	}
	raw, err := os.ReadFile(path)
	if err != nil || len(raw) > 1<<20 {
		return ""
	}
	var settings struct {
		Defaults map[string]string `json:"defaults"`
	}
	if json.Unmarshal(raw, &settings) != nil {
		return ""
	}
	if p := settings.Defaults[passwordID]; p == "vk" || p == "max" || p == "both" {
		return p
	}
	return ""
}
