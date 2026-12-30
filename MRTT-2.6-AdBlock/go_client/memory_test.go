package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"strings"
	"testing"
	"time"
)

func replayPacket(ssrc uint32, count uint64, seq uint16, ts uint32) []byte {
	wire := make([]byte, 12)
	binary.BigEndian.PutUint16(wire[2:4], seq+uint16(count))
	binary.BigEndian.PutUint32(wire[4:8], ts+uint32(count)*960+uint32(count>>16))
	binary.BigEndian.PutUint32(wire[8:12], ssrc)
	return wire
}

func TestReplayWindow(t *testing.T) {
	// Номер и время переходят через ноль посреди потока.
	const seq, ts = uint16(65000), uint32(0xffff0000)
	var w replayWindow
	if !w.accept(replayPacket(7, 10, seq, ts)) || !w.accept(replayPacket(7, 3, seq, ts)) {
		t.Fatal("пакеты вразнобой должны проходить")
	}
	if w.accept(replayPacket(7, 3, seq, ts)) || w.accept(replayPacket(8, 11, seq, ts)) {
		t.Fatal("повтор и чужой поток не должны проходить")
	}
	for count := uint64(11); count < 200_000; count++ {
		packet := replayPacket(7, count, seq, ts)
		if !w.accept(packet) {
			t.Fatalf("пакет %d отброшен", count)
		}
		if w.accept(packet) || w.accept(replayPacket(7, count-min(count-10, 2000), seq, ts)) {
			t.Fatalf("после пакета %d прошёл повтор", count)
		}
	}
	for _, old := range []uint64{5000, 100_000, 190_000} {
		if w.accept(replayPacket(7, old, seq, ts)) {
			t.Fatalf("прошёл старый пакет %d", old)
		}
	}
}

func TestReplayWindowIdleMemory(t *testing.T) {
	var w replayWindow
	for count := uint64(0); count < 100; count++ {
		w.accept(replayPacket(1, count, 0, 1))
	}
	used := 0
	for _, page := range w.pages {
		if page != nil {
			used++
		}
	}
	if used != 1 {
		t.Fatalf("для 100 пакетов занято страниц: %d", used)
	}
}

func TestAdRulesFormats(t *testing.T) {
	text := "\r\n  Exact.TEST \r\n+.Wide.test\n@@good.wide.test\nexact.test\n"
	rules := parseAdRules(text)
	if len(rules.exact) != 1 || len(rules.suffix) != 1 || len(rules.allow) != 1 {
		t.Fatalf("разобрано %d/%d/%d", len(rules.exact), len(rules.suffix), len(rules.allow))
	}
	for host, want := range map[string]bool{
		"exact.test": true, "a.exact.test": false, "wide.test": true, "a.b.wide.test": true,
		"good.wide.test": false, "x.good.wide.test": false, "test": false, "": false,
	} {
		if rules.matches(host) != want {
			t.Errorf("%q: ожидалось %v", host, want)
		}
	}
}

func BenchmarkAdRules(b *testing.B) {
	var list strings.Builder
	for i := range 300_000 {
		fmt.Fprintf(&list, "+.ad%d.example%d.com\n", i, i%977)
	}
	data := []byte(list.String())
	b.Run("load", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			_, _ = readAdRules(bytes.NewReader(data))
		}
	})
	rules := parseAdRules(list.String())
	b.Run("match", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			rules.matches("a.b.c.not-listed.example.org")
		}
	})
}

func TestShareSocketBuffers(t *testing.T) {
	defer udpSocketBuf.Store(0)
	for workers, want := range map[int]int{0: 4 << 20, 1: 4 << 20, 50: 2 << 20, 100: 1 << 20, 1000: 1 << 20} {
		if shareSocketBuffers(workers); socketBuffer() != want {
			t.Errorf("%d воркеров: %d", workers, socketBuffer())
		}
	}
}

func TestPaceGate(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	gate := paceGate(ctx, 20*time.Millisecond)
	started := time.Now()
	for range 5 {
		<-gate
	}
	if took := time.Since(started); took < 80*time.Millisecond {
		t.Fatalf("5 проходов за %v", took)
	}
}
