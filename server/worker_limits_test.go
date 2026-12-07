// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"path/filepath"
	"strings"
	"testing"
)

func TestWorkerLimitTakesTheSmallerOfAccountAndConfig(t *testing.T) {
	path := filepath.Join(t.TempDir(), "worker-limits.json")
	for _, request := range []string{
		`{"op":"account","account":"max-owner","workers":40}`,
		`{"op":"config","password":"p1","provider":"max","workers":20}`,
		`{"op":"config","password":"p2","provider":"vk","workers":70}`,
	} {
		if _, err := manageWorkerLimits(path, strings.NewReader(request)); err != nil {
			t.Fatal(err)
		}
	}
	limits, err := readWorkerLimits(path)
	if err != nil {
		t.Fatal(err)
	}
	if limits.limitFor(wrapKeyID("p1"), "max", "max-owner") != 20 ||
		limits.limitFor(wrapKeyID("p2"), "max", "max-owner") != 40 ||
		limits.limitFor(wrapKeyID("p2"), "vk", "vk-owner") != 70 ||
		limits.limitFor(wrapKeyID("p3"), "vk", "vk-owner") != maxBindingWorkers {
		t.Fatal("unexpected effective limits")
	}
	if _, err := manageWorkerLimits(path, strings.NewReader(`{"op":"default","password":"p2","provider":"max"}`)); err != nil {
		t.Fatal(err)
	}
	if got, _ := manageWorkerLimits(path, strings.NewReader(`{"op":"get","passwords":["p1","p2"]}`)); got.(map[string]any)["defaults"].([]string)[1] != "max" {
		t.Fatal("default service not stored")
	}
	if _, err := manageWorkerLimits(path, strings.NewReader(`{"op":"config","password":"p1","provider":"max","workers":101}`)); err == nil {
		t.Fatal("accepted a limit above the maximum")
	}
}

func TestRawSessionsStopAtTheLeaseLimit(t *testing.T) {
	id := wrapKeyID("limited-config")
	rememberLeaseLimit(id, 2)
	first, ok1 := acquireRawSession(id)
	second, ok2 := acquireRawSession(id)
	_, ok3 := acquireRawSession(id)
	if !ok1 || !ok2 || ok3 {
		t.Fatal("the third session must be refused")
	}
	first()
	if release, ok := acquireRawSession(id); !ok {
		t.Fatal("a freed slot must be reusable")
	} else {
		release()
	}
	second()
	if release, ok := acquireRawSession(wrapKeyID("own-account")); !ok {
		t.Fatal("configs without a server lease are not limited")
	} else {
		release()
	}
}
