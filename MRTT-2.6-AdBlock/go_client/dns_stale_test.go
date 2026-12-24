package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func staleReply(id uint16, name string, ip [4]byte, ttl uint32) []byte {
	return buildDNSAddressReply(dnsQueryA(id, name), ip, ttl)
}

func expireDNSEntry(t *testing.T, c *dnsChain, name string, ago time.Duration) {
	t.Helper()
	c.mu.Lock()
	defer c.mu.Unlock()
	e := c.cache[dnsChainCacheKey(dnsQueryA(1, name))]
	if e == nil {
		t.Fatalf("%s нет в памяти DNS", name)
	}
	shift := time.Until(e.until) + ago
	e.until, e.stale = e.until.Add(-shift), e.stale.Add(-shift)
}

func waitDNSRefresh(t *testing.T, c *dnsChain) {
	t.Helper()
	for range 200 {
		c.mu.Lock()
		busy := len(c.refreshing)
		c.mu.Unlock()
		if busy == 0 {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("фоновый запрос DNS не закончился")
}

func TestDNSServesPreviousAddressWhileRefreshing(t *testing.T) {
	c := newDNSChain("test", []dnsUpstream{{kind: "udp", addr: "1.1.1.1:53"}})
	c.serveStale = true
	var calls atomic.Int32
	var gate sync.WaitGroup
	c.exchangeFn = func(_ context.Context, _ dnsUpstream, q []byte) ([]byte, error) {
		if calls.Add(1) == 1 {
			return staleReply(uint16(q[0])<<8|uint16(q[1]), "a.example", [4]byte{1, 2, 3, 4}, 60), nil
		}
		gate.Wait()
		return staleReply(uint16(q[0])<<8|uint16(q[1]), "a.example", [4]byte{5, 6, 7, 8}, 60), nil
	}
	if _, err := c.resolve(context.Background(), dnsQueryA(1, "a.example")); err != nil {
		t.Fatal(err)
	}
	expireDNSEntry(t, c, "a.example", time.Hour)
	gate.Add(1)
	for id := uint16(2); id < 12; id++ {
		started := time.Now()
		resp, err := c.resolve(context.Background(), dnsQueryA(id, "a.example"))
		if err != nil || time.Since(started) > 500*time.Millisecond {
			t.Fatalf("прошлый адрес должен прийти сразу: %v", err)
		}
		if resp[0] != byte(id>>8) || resp[1] != byte(id) || dnsIPv4Answers(resp)[0] != [4]byte{1, 2, 3, 4} {
			t.Fatal("ответ не на наш запрос")
		}
		if ttl := dnsChainCacheTTL(resp); ttl != dnsStaleTTL*time.Second {
			t.Fatalf("срок прошлого адреса %v", ttl)
		}
	}
	for i := 0; i < 200 && calls.Load() < 2; i++ {
		time.Sleep(5 * time.Millisecond)
	}
	if calls.Load() != 2 {
		t.Fatalf("запросов %d, нужен один фоновый", calls.Load())
	}
	gate.Done()
	waitDNSRefresh(t, c)
	resp, err := c.resolve(context.Background(), dnsQueryA(20, "a.example"))
	if err != nil || dnsIPv4Answers(resp)[0] != [4]byte{5, 6, 7, 8} {
		t.Fatal("новый адрес не применился")
	}
}

func TestDNSPreviousAddressLimits(t *testing.T) {
	c := newDNSChain("test", []dnsUpstream{{kind: "udp", addr: "1.1.1.1:53"}})
	c.serveStale = true
	mode := "ok"
	c.exchangeFn = func(_ context.Context, _ dnsUpstream, q []byte) ([]byte, error) {
		switch mode {
		case "ok":
			return buildDNSAddressReply(q, [4]byte{1, 2, 3, 4}, 60), nil
		case "gone":
			return buildDNSStatusReply(q, 3), nil
		}
		return nil, errors.New("нет связи")
	}
	ask := func() ([]byte, error) { return c.resolve(context.Background(), dnsQueryA(1, "b.example")) }

	// Старше суток не выдаём.
	_, _ = ask()
	expireDNSEntry(t, c, "b.example", dnsStaleMax+time.Minute)
	mode = "down"
	if _, err := ask(); err == nil {
		t.Fatal("адрес старше суток выдан")
	}
	// Связи нет: прошлый адрес остаётся и после неудачного обновления.
	mode = "ok"
	_, _ = ask()
	expireDNSEntry(t, c, "b.example", time.Hour)
	mode = "down"
	for range 3 {
		if _, err := ask(); err != nil {
			t.Fatal("прошлый адрес пропал после неудачного обновления")
		}
		waitDNSRefresh(t, c)
	}
	// «Такого сайта нет» отменяет прошлый адрес.
	mode = "gone"
	c.mu.Lock()
	for _, e := range c.cache {
		e.tried = time.Time{}
	}
	c.mu.Unlock()
	_, _ = ask()
	waitDNSRefresh(t, c)
	if resp, err := ask(); err != nil || !bytes.Equal(resp[3:4], []byte{0x83}) {
		t.Fatal("удалённый сайт продолжает отдавать прошлый адрес")
	}
	// Сайт не открылся по адресу: память о нём очищается.
	mode = "ok"
	c.forget("b.example")
	_, _ = ask()
	c.forget("B.Example.")
	c.mu.Lock()
	left := len(c.cache)
	c.mu.Unlock()
	if left != 0 {
		t.Fatal("адрес не забыт")
	}
}

func TestDNSNetworkResolverNeverServesExpired(t *testing.T) {
	c := newDNSChain("operator", []dnsUpstream{{kind: "udp", addr: "192.168.1.1:53", network: true}})
	calls := 0
	c.exchangeFn = func(_ context.Context, _ dnsUpstream, q []byte) ([]byte, error) {
		calls++
		return buildDNSAddressReply(q, [4]byte{1, 2, 3, 4}, 60), nil
	}
	_, _ = c.resolve(context.Background(), dnsQueryA(1, "c.example"))
	expireDNSEntry(t, c, "c.example", time.Second)
	_, _ = c.resolve(context.Background(), dnsQueryA(1, "c.example"))
	if calls != 2 {
		t.Fatalf("запросов %d", calls)
	}
}

func TestDNSCacheEvictsOldestOnly(t *testing.T) {
	c := newDNSChain("test", nil)
	for i := range dnsChainCacheMax {
		name := fmt.Sprintf("s%d.example", i)
		c.cachePut(dnsChainCacheKey(dnsQueryA(1, name)), staleReply(1, name, [4]byte{1, 1, 1, 1}, 60), time.Minute)
	}
	first := dnsQueryA(1, "s0.example")
	if got, _ := c.cacheGet(dnsChainCacheKey(first), first); got == nil {
		t.Fatal("s0 пропал раньше времени")
	}
	c.cachePut(dnsChainCacheKey(dnsQueryA(1, "new.example")), staleReply(1, "new.example", [4]byte{1, 1, 1, 1}, 60), time.Minute)
	if got, _ := c.cacheGet(dnsChainCacheKey(first), first); got == nil {
		t.Fatal("вытеснен сайт, которым только что пользовались")
	}
	if n := len(c.cache); n < dnsChainCacheMax*3/4 || n > dnsChainCacheMax {
		t.Fatalf("в памяти осталось %d", n)
	}
}

func BenchmarkDNSKnownSiteExpired(b *testing.B) {
	c := newDNSChain("test", []dnsUpstream{{kind: "udp", addr: "1.1.1.1:53"}})
	c.serveStale = true
	c.exchangeFn = func(_ context.Context, _ dnsUpstream, q []byte) ([]byte, error) {
		time.Sleep(40 * time.Millisecond)
		return buildDNSAddressReply(q, [4]byte{1, 2, 3, 4}, 60), nil
	}
	q := dnsQueryA(1, "d.example")
	_, _ = c.resolve(context.Background(), q)
	c.mu.Lock()
	for _, e := range c.cache {
		e.until = time.Now().Add(-time.Second)
	}
	c.mu.Unlock()
	b.ResetTimer()
	for range b.N {
		_, _ = c.resolve(context.Background(), q)
	}
}
