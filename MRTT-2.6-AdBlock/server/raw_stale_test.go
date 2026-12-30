package main

import (
	"testing"
	"time"
)

// Поток, который клиент уже заменил новым, не должен считаться последним.
func TestHasFreshPeerSeesOnlyOtherLiveWorkers(t *testing.T) {
	r := &rawRouter{sessions: map[string]*rawClientSessions{}}
	now := time.Now()
	silent, alive := newDownlinkWorker(nil, "d"), newDownlinkWorker(nil, "d")
	silent.noteRx(now.Add(-80 * time.Second))
	alive.noteRx(now)
	r.sessions["10.0.0.2"] = &rawClientSessions{workers: []*downlinkWorker{silent}}
	if r.hasFreshPeer("10.0.0.2", silent, now) {
		t.Fatal("the only worker of a sleeping client must not be dropped early")
	}
	r.sessions["10.0.0.2"].workers = append(r.sessions["10.0.0.2"].workers, alive)
	if !r.hasFreshPeer("10.0.0.2", silent, now) || r.hasFreshPeer("10.0.0.2", alive, now) {
		t.Fatal("a silent worker beside a live one must be recognised as abandoned")
	}
}
