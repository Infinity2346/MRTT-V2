package main

import (
	"encoding/binary"
	"sync"
	"testing"
	"time"
)

func TestStripeServerOrderAndLoss(t *testing.T) {
	var mu sync.Mutex
	var got []uint32
	a := newStripeAssembler(func(b []byte) {
		mu.Lock()
		got = append(got, binary.BigEndian.Uint32(b))
		mu.Unlock()
	}, func(b []byte) []byte { return append([]byte(nil), b...) }, func([]byte) {})
	defer a.close()
	var wg sync.WaitGroup
	const total, relays = 600, 6
	for relay := range relays { // каждый relay идёт сам по себе, пакет 300 потерян
		wg.Add(1)
		go func() {
			defer wg.Done()
			for seq := relay; seq < total; seq += relays {
				if seq == 300 {
					continue
				}
				frame := make([]byte, stripeHdrLen+4)
				(&stripeFlow{id: 5, seq: uint32(seq)}).header(frame)
				binary.BigEndian.PutUint32(frame[stripeHdrLen:], uint32(seq))
				a.push(frame)
			}
		}()
	}
	wg.Wait()
	for end := time.Now().Add(3 * time.Second); time.Now().Before(end); time.Sleep(2 * time.Millisecond) {
		mu.Lock()
		n := len(got)
		mu.Unlock()
		if n == total-1 {
			break
		}
	}
	mu.Lock()
	defer mu.Unlock()
	if len(got) != total-1 {
		t.Fatalf("получено %d из %d", len(got), total-1)
	}
}

func TestStripeDownlinkOnlyForNewPhones(t *testing.T) {
	run := func(ready bool) (striped, plain int, used []int) {
		r, workers := testQueuedDownlinkWorkers(4, 512, 8)
		for i, w := range workers {
			w.stripe.ready.Store(ready)
			if i == 3 {
				w.stripe.noteSlow()
			}
		}
		for range 300 {
			pkt := getBufForSize(1300)
			copy(pkt, testDownlinkIPv4(6, 443, 40000, 1300))
			if !r.enqueueDownlink("10.0.0.2", pkt) {
				t.Fatal("пакет потерян")
			}
		}
		for _, w := range workers {
			n := 0
			for _, ch := range []chan []byte{w.sendCh, w.prioCh, w.orderedCh} {
				for len(ch) > 0 {
					if pkt := <-ch; pkt[0] == stripeMagic {
						striped++
						n++
					} else {
						plain++
					}
				}
			}
			used = append(used, n)
		}
		return
	}
	if striped, plain, _ := run(false); striped != 0 || plain != 300 {
		t.Fatalf("старому телефону: раздача %d, обычных %d", striped, plain)
	}
	striped, _, used := run(true)
	if striped < 200 || used[0] == 0 || used[1] == 0 || used[2] == 0 {
		t.Fatalf("раздача не пошла по всем воркерам: %d, %v", striped, used)
	}
	if used[3] > 1 {
		t.Fatalf("медленный воркер участвует: %v", used)
	}
}
