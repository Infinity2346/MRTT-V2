package main

import "sync"

// ==================== Пул буферов ====================

var bufPool = sync.Pool{
	New: func() interface{} {
		b := make([]byte, 1600)
		return &b
	},
}

func getBuf() *[]byte  { return bufPool.Get().(*[]byte) }
func putBuf(b *[]byte) { bufPool.Put(b) }

// Двухуровневый пул буферов под пакеты, передаваемые через каналы downlinkWorker:
// мелкие пакеты (TCP ACK, DNS, keepalive ≤ 256 Б) занимают 256 Б вместо 2048 Б
// (экономия 8x RAM в очередях), а полные MTU-пакеты — 1600 Б вместо 2048 Б.
var buf256Pool = sync.Pool{
	New: func() interface{} {
		return make([]byte, 256)
	},
}

var buf2048Pool = sync.Pool{
	New: func() interface{} {
		return make([]byte, 1600)
	},
}

func getBuf2048() []byte {
	return buf2048Pool.Get().([]byte)[:1600]
}

func getBufForSize(n int) []byte {
	if n <= 256 {
		return buf256Pool.Get().([]byte)[:n]
	}
	if n <= 1600 {
		return buf2048Pool.Get().([]byte)[:n]
	}
	return make([]byte, n)
}

func putBuf2048(b []byte) {
	switch cap(b) {
	case 256:
		buf256Pool.Put(b) //nolint:staticcheck // копия слайса безопасна между горутинами
	case 1600:
		buf2048Pool.Put(b) //nolint:staticcheck // копия слайса безопасна между горутинами
	}
}
