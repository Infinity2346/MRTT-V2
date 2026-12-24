package main

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func writeRoutes(t testing.TB, text string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "routes.txt")
	if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func newRouteTable() *siteRouteTable {
	return &siteRouteTable{direct: map[string]bool{}, ips: map[[4]byte]string{}}
}

func TestSavedRoutesDecide(t *testing.T) {
	table := newRouteTable()
	table.load(writeRoutes(t, "MRTT-ROUTES 1 abc\ns 5.0.0.0/8\nr 5.8.0.0/16\nr 5.9.0.0/16\nr 203.0.113.7/32\nr 255.255.255.0/24\nd Example.RU\nd bank.ru\n"))
	for ip, want := range map[[4]byte]bool{{5, 8, 0, 0}: true, {5, 9, 255, 255}: true, {5, 7, 255, 255}: false, {5, 10, 0, 0}: false,
		{203, 0, 113, 7}: true, {203, 0, 113, 8}: false, {255, 255, 255, 255}: true, {0, 0, 0, 0}: false} {
		if table.isDirect(ip) != want {
			t.Errorf("%v: %v", ip, !want)
		}
	}
	ip := [4]byte{198, 51, 100, 1}
	table.noteAnswer("cdn.example.ru", [][4]byte{ip})
	if !table.isDirect(ip) {
		t.Fatal("сайт из списка должен идти напрямую")
	}
	// ИИ вернул сайт в туннель: его решение важнее списка.
	table.set("example.ru|tunnel")
	table.noteAnswer("cdn.example.ru", [][4]byte{ip})
	if table.isDirect(ip) {
		t.Fatal("решение ИИ не учтено")
	}
	table.load("")
	if table.active.Load() || table.isDirect([4]byte{5, 8, 0, 1}) {
		t.Fatal("списки не сняты")
	}
}

// Списки вдесятеро больше обычных: память — сотни килобайт, решение — без выделений.
func TestSavedRoutesAreCheap(t *testing.T) {
	var text strings.Builder
	for i := range 110_000 {
		fmt.Fprintf(&text, "r %d.%d.%d.0/25\n", 20+i/65536, i/256%256, i%256)
	}
	for i := range 50_000 {
		fmt.Fprintf(&text, "d site%d.example.ru\n", i)
	}
	path := writeRoutes(t, text.String())
	text.Reset()
	table := newRouteTable()
	var before, after runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&before)
	table.load(path)
	runtime.GC()
	runtime.ReadMemStats(&after)
	if used := int64(after.HeapAlloc) - int64(before.HeapAlloc); used > 1_600_000 {
		t.Fatalf("списки занимают %d КБ", used/1024)
	}
	if n := testing.AllocsPerRun(1000, func() { table.isDirect([4]byte{20, 200, 3, 4}) }); n != 0 {
		t.Fatalf("выделений на пакет: %v", n)
	}
	runtime.KeepAlive(table)
}

func BenchmarkSavedRoutesIsDirect(b *testing.B) {
	var text strings.Builder
	for i := range 11_000 {
		fmt.Fprintf(&text, "r 20.%d.%d.0/25\n", i/256, i%256)
	}
	table := newRouteTable()
	table.load(writeRoutes(b, text.String()))
	for b.Loop() {
		table.isDirect([4]byte{20, 20, 3, 200})
	}
}
