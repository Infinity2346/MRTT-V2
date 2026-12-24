package main

import (
	"context"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"sync"
	"sync/atomic"
	"time"
)

type bindingWorkerRequest struct {
	Provider    string `json:"provider"`
	Peer        string `json:"peer"`
	AltProvider string `json:"alt_provider,omitempty"`
	AltGrant    string `json:"alt_grant,omitempty"`
	// Третий сервис; сервер прежних сборок поле пропускает.
	Alt2Provider string `json:"alt2_provider,omitempty"`
	Alt2Grant    string `json:"alt2_grant,omitempty"`
	Alt3Provider string `json:"alt3_provider,omitempty"`
	Alt3Grant    string `json:"alt3_grant,omitempty"`
	Device       string `json:"worker_device,omitempty"`
	Demand       int    `json:"worker_demand,omitempty"`
	Active       int    `json:"worker_active,omitempty"`
	Quota        bool   `json:"worker_quota,omitempty"`
	Only         bool   `json:"worker_budget_only,omitempty"`
	CallSlot     int    `json:"call_slot,omitempty"`
	CallSession  string `json:"call_session,omitempty"`
}

type bindingClientBudget struct {
	// Immutable after loading the profile.
	device string
	demand int
	stats  atomic.Pointer[Stats]
	quota  atomic.Bool

	mu      sync.Mutex
	limit   int
	changed chan struct{}
	running map[int]context.CancelFunc
}

func (b *bindingClientBudget) report(only bool) bindingWorkerRequest {
	request := bindingWorkerRequest{Device: b.device, Demand: b.demand, Only: only}
	if stats := b.stats.Load(); stats != nil {
		request.Active = min(b.demand, int(stats.ActiveConnections.Load()))
	}
	if only {
		request.Quota = b.quota.Swap(false)
	}
	return request
}

func (b *bindingClientBudget) negotiated() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.limit > 0
}

func (b *bindingClientBudget) apply(limit int) {
	if limit < 1 || limit > 100 {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.limit == limit {
		return
	}
	b.limit = limit
	if b.changed != nil {
		close(b.changed)
		b.changed = nil
	}
	for id, cancel := range b.running {
		if id > limit {
			cancel()
		}
	}
	log.Printf("[ПОТОКИ] Выделено для устройства %d.", limit)
}

func (b *bindingClientBudget) acquire(ctx context.Context, id int) (context.Context, func()) {
	for ctx.Err() == nil {
		b.mu.Lock()
		if b.limit == 0 || id <= b.limit {
			sctx, cancel := context.WithCancel(ctx)
			if b.running == nil {
				b.running = make(map[int]context.CancelFunc)
			}
			b.running[id] = cancel
			b.mu.Unlock()
			return sctx, func() {
				cancel()
				b.mu.Lock()
				delete(b.running, id)
				b.mu.Unlock()
			}
		}
		if b.changed == nil {
			b.changed = make(chan struct{})
		}
		changed := b.changed
		b.mu.Unlock()
		select {
		case <-ctx.Done():
		case <-changed:
		}
	}
	return ctx, func() {}
}

func (b *turnBinding) watchWorkerBudget(ctx context.Context, stats *Stats) {
	b.workers.stats.Store(stats)
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	syncTicks := 0
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		syncTicks++
		// Poll every 5s when MAX worker budget is negotiated; otherwise poll every 15s
		// so VK <-> MAX config switches on the server still sync promptly across devices.
		if !b.workers.negotiated() && syncTicks%3 != 0 {
			continue
		}
		request := b.workers.report(true)
		request.CallSession = b.currentCallSession()
		heartbeat, cancel := context.WithTimeout(ctx, 10*time.Second)
		response, err := b.request(heartbeat, request)
		if err == nil {
			var result struct {
				FairWorkers     int      `json:"fair_workers"`
				Provider        string   `json:"provider"`
				DefaultProvider string   `json:"default_provider"`
				BoundProviders  []string `json:"bound_providers"`
				DNSDomain       string   `json:"dns_domain"`
			}
			if response.StatusCode == http.StatusOK && json.NewDecoder(io.LimitReader(response.Body, 2048)).Decode(&result) == nil {
				if result.FairWorkers > 0 && b.workers.negotiated() {
					b.workers.apply(min(result.FairWorkers, b.workers.demand))
					request.Quota = false
				}
				if b.dns != nil && result.DNSDomain != "" {
					b.dns.follow(result.DNSDomain)
				}
				b.applyServerSync(result.Provider, result.DefaultProvider, result.BoundProviders)
			}
			response.Body.Close()
		}
		cancel()
		if request.Quota {
			b.workers.quota.Store(true)
		}
	}
}
