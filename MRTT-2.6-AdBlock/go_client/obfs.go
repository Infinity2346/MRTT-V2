// SPDX-License-Identifier: MIT
// Each encrypted datagram is wrapped in a 12-byte RTP header.
//
// Packet format:
//   [RTP Header 12 bytes][ChaCha20-Poly1305 payload+tag][Padding 0-N bytes][PadLen 1 byte]
// With negotiated concealed padding, the RTP P bit is clear and the padding
// and its length move inside the AEAD payload.
//
// The RTP header fields (SSRC + SeqNum + Timestamp) form the 12-byte AEAD
// nonce, so no separate nonce prefix is needed. The 12-byte header is the
// AEAD's associated data.
//
// Unwrap still recognizes a 24-byte (base + RFC 8285 one-byte-header
// extension) variant on receive by checking the X bit — that longer format
// existed briefly and some deployed servers may still send it — but this
// client always WRITES the plain 12-byte form.

package main

import (
	"bytes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	randv2 "math/rand/v2"
	"strings"
	"sync"
	"sync/atomic"

	"golang.org/x/crypto/chacha20poly1305"
)

// aeadSlot — закэшированный шифр вместе с ключом, которым он создан.
//
// Раньше кэш был sync.Map по string(key): на КАЖДЫЙ пакет делалась аллокация
// строки из ключа плюс бокс в any. Ключ один на сессию, поэтому достаточно
// одной ячейки: сравнение ключа идёт bytes.Equal без аллокаций, а чтение —
// через atomic без блокировок.
type aeadSlot struct {
	key  [wrapKeyLen]byte
	aead cipher.AEAD
}

var aeadCurrent atomic.Pointer[aeadSlot]

const replayWindowSpan = uint64(4096 * 961)

const (
	replayPageSize = 512
	replayPages    = 16
)

// replayWindow отсекает повторы. На каждый номер пакета по модулю 8192 хранится
// только последнее время, а память берётся страницами по 2 КБ по мере надобности:
// таблица на каждый воркер занимала до 400 КБ и при 100 воркерах съедала десятки МБ.
type replayWindow struct {
	mu          sync.Mutex
	pages       [replayPages]*[replayPageSize]uint32
	ssrc        uint32
	highestTime uint64
	initialized bool
}

func (w *replayWindow) accept(wire []byte) bool {
	if len(wire) < rtpHeaderLenLegacy {
		return false
	}
	ssrc := binary.BigEndian.Uint32(wire[8:12])
	seq := binary.BigEndian.Uint16(wire[2:4])
	ts := binary.BigEndian.Uint32(wire[4:8])
	w.mu.Lock()
	defer w.mu.Unlock()
	if !w.initialized {
		w.ssrc = ssrc
		w.highestTime = (uint64(1) << 32) | uint64(ts)
		w.initialized = true
	} else if w.ssrc != ssrc {
		return false
	}
	base := w.highestTime &^ uint64(0xffffffff)
	extended := base | uint64(ts)
	if extended+(1<<31) < w.highestTime {
		extended += 1 << 32
	} else if extended > w.highestTime+(1<<31) && extended >= 1<<32 {
		extended -= 1 << 32
	}
	if extended+replayWindowSpan < w.highestTime {
		return false
	}
	index := int(seq) % (replayPageSize * replayPages)
	page := &w.pages[index/replayPageSize]
	if *page == nil {
		*page = new([replayPageSize]uint32)
	}
	// 0 — место свободно. Время с тем же номером обязано расти: равное или
	// меньшее — это повтор или пакет, который опоздал на весь круг.
	last := &(*page)[index%replayPageSize]
	if *last != 0 && int32(ts-*last) <= 0 {
		return false
	}
	if ts == 0 {
		ts = 1
	}
	*last = ts
	if extended > w.highestTime {
		w.highestTime = extended
	}
	return true
}

func getAEAD(key []byte) (cipher.AEAD, error) {
	if len(key) != wrapKeyLen {
		return nil, fmt.Errorf("obfs: key must be %d bytes", wrapKeyLen)
	}
	if slot := aeadCurrent.Load(); slot != nil && bytes.Equal(slot.key[:], key) {
		return slot.aead, nil
	}
	aead, err := chacha20poly1305.New(key)
	if err != nil {
		return nil, err
	}
	slot := &aeadSlot{aead: aead}
	copy(slot.key[:], key)
	aeadCurrent.Store(slot)
	return aead, nil
}

// forgetAEAD сбрасывает кэш шифра (например, при смене ключа сессии).
func forgetAEAD() {
	aeadCurrent.Store(nil)
}

// ─── Configuration ───

// ObfsConfig holds per-session obfuscation parameters.
type ObfsConfig struct {
	SSRC        uint32 // Synchronization Source — random per session
	PayloadType uint8  // RTP payload type (111 = OPUS dynamic)
	PaddingMax  int    // Max random padding bytes appended
	Unified     bool
}

// NewObfsConfig creates a config with random SSRC and sane defaults.
// mode: "audio" (OPUS-like, PT 111) or "video" (H264-like, PT 96).
func NewObfsConfig(mode string) (*ObfsConfig, error) {
	var buf [4]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return nil, err
	}

	pt := uint8(111)
	pad := 24
	if normalizeObfsMode(mode) == "video" {
		pt = 96
		pad = 60
	}

	return &ObfsConfig{
		SSRC:        binary.BigEndian.Uint32(buf[:]),
		PayloadType: pt,
		PaddingMax:  pad,
		Unified:     normalizeObfsMode(mode) == "unified",
	}, nil
}

func normalizeObfsMode(mode string) string {
	switch normalized := strings.ToLower(strings.TrimSpace(mode)); normalized {
	case "video", "unified":
		return normalized
	}
	return "audio"
}

// ─── Per-direction state (sequence + timestamp counters) ───

// ObfsState tracks monotonically increasing RTP sequence number and timestamp using a 48-bit packet counter.
type ObfsState struct {
	initSeq    uint16
	initTs     uint32
	count      atomic.Uint64
	videoCount atomic.Uint64
	dual       atomic.Bool
}

const (
	obfsVideoSSRCMask  uint32 = 0x80000000
	obfsVideoThreshold        = 320
)

type mediaReplay struct {
	primary replayWindow
	video   replayWindow
}

// Only inspect the capability bit after authenticating the RTP header.
func (r *mediaReplay) accept(wire []byte, state *ObfsState, acceptsDual bool) bool {
	if len(wire) < 12 {
		return false
	}
	marked := acceptsDual && wire[1]&0x80 != 0
	window := &r.primary
	if (marked || state.dual.Load()) && wire[1]&0x7f == 96 {
		window = &r.video
	}
	if !window.accept(wire) {
		return false
	}
	if marked {
		state.dual.Store(true)
	}
	return true
}

// NewObfsState creates a state with random initial seq/ts and count=0.
func NewObfsState() (*ObfsState, error) {
	var buf [6]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return nil, err
	}
	return &ObfsState{
		initSeq: binary.BigEndian.Uint16(buf[0:2]),
		initTs:  binary.BigEndian.Uint32(buf[2:6]),
	}, nil
}

// ─── Nonce derivation ───

// obfsBuildNonce deterministically builds a 12-byte AEAD nonce from RTP fields.
//
//	[SSRC 4B][SeqNum 2B][0x00 0x00][Timestamp 4B]
func obfsBuildNonce(ssrc uint32, seq uint16, ts uint32) [12]byte {
	var n [12]byte
	binary.BigEndian.PutUint32(n[0:4], ssrc)
	binary.BigEndian.PutUint16(n[4:6], seq)
	// n[6], n[7] = 0x00 — zero padding for unique nonce space
	binary.BigEndian.PutUint32(n[8:12], ts)
	return n
}

func fillObfsPadding(dst []byte) {
	for len(dst) >= 8 {
		binary.LittleEndian.PutUint64(dst, randv2.Uint64())
		dst = dst[8:]
	}
	if len(dst) > 0 {
		v := randv2.Uint64()
		for i := range dst {
			dst[i] = byte(v)
			v >>= 8
		}
	}
}

// rtpHeaderLenFull is the base 12-byte RTP header plus a one-byte-header RTP
// extension (RFC 8285) carrying abs-send-time (3 bytes) and
// transport-wide-cc (2 bytes), padded to a 4-byte boundary — the same shape
// real WebRTC clients (and VK calls) send on essentially every packet.
// rtpHeaderLenLegacy is the bare 12-byte header (no extension), for
// compatibility with servers running before this extension was added.
const (
	rtpHeaderLenFull   = 24
	rtpHeaderLenLegacy = 12
	obfsMaxOverhead    = rtpHeaderLenFull + chacha20poly1305.Overhead + 60
)

// ─── Wrap (encrypt + add RTP header) ───

// obfsWrapPacket wraps a plaintext payload into an RTP-like packet with authenticated encryption.
// The output looks like:
//
//	[V=2,P=1,X=0,CC=0 | PT | SeqNum | Timestamp | SSRC | encrypted_payload | padding | padLen]
func obfsWrapPacket(key, payload []byte, cfg *ObfsConfig, state *ObfsState) ([]byte, error) {
	return obfsWrapPacketTo(key, payload, cfg, state, nil)
}

func obfsWrapPacketTo(key, payload []byte, cfg *ObfsConfig, state *ObfsState, dst []byte) ([]byte, error) {
	aead, err := getAEAD(key)
	if err != nil {
		return nil, fmt.Errorf("obfs: cipher init: %w", err)
	}
	return sealObfsPacketTo(aead, payload, cfg, state, dst, false)
}

// Keep the authenticated padding format in sync between client and server.
const concealedPaddingBlock = 16

func sealObfsPacketTo(aead cipher.AEAD, payload []byte, cfg *ObfsConfig, state *ObfsState, dst []byte, concealed bool) ([]byte, error) {
	if len(payload) == 0 {
		return nil, errors.New("obfs: empty payload")
	}

	ssrc, pt := cfg.SSRC, cfg.PayloadType
	dual := state.dual.Load()
	step := uint32(960)
	// Счётчики — атомарные: мьютекс на каждый пакет был общим для приёма и
	// отправки одного воркера, то есть давал контеншн прямо в горячем пути.
	var c uint64
	if dual && len(payload) >= obfsVideoThreshold {
		ssrc ^= obfsVideoSSRCMask
		pt, step = 96, 3000
		c = state.videoCount.Add(1) - 1
	} else {
		c = state.count.Add(1) - 1
	}

	seq := state.initSeq + uint16(c)
	ts := state.initTs + uint32(c)*step + uint32(c>>16)

	// Build nonce from RTP fields
	nonce := obfsBuildNonce(ssrc, seq, ts)

	// Determine padding (non-cryptographic RTP padding uses fast math/rand/v2)
	padRand := 0
	if !concealed && cfg.PaddingMax > 0 {
		padRand = randv2.IntN(cfg.PaddingMax)
	}
	padTotal := padRand + 1
	if concealed {
		padTotal = concealedPaddingBlock - len(payload)%concealedPaddingBlock
	}

	headerLen := rtpHeaderLenLegacy

	// Allocate output: header + payload + AEAD tag + padTotal
	outLen := headerLen + len(payload) + chacha20poly1305.Overhead + padTotal
	out := dst
	if cap(out) < outLen {
		out = make([]byte, outLen)
	} else {
		out = out[:outLen]
	}

	// RTP Header (12 bytes, no extension).
	// Byte 0 bit layout: V(2) P(1) X(1) CC(4) — masks 0xC0/0x20/0x10/0x0F.
	out[0] = 0x80 | 0x20 // V=2, P=1 (padding present), X=0 (no extension)
	out[1] = pt & 0x7F
	if dual || cfg.Unified {
		out[1] |= 0x80
	}
	binary.BigEndian.PutUint16(out[2:4], seq)
	binary.BigEndian.PutUint32(out[4:8], ts)
	binary.BigEndian.PutUint32(out[8:12], ssrc)

	if concealed {
		out[0] &^= 0x20
		start := headerLen
		plain := out[start : start+len(payload)+padTotal]
		copy(plain, payload)
		clear(plain[len(payload):])
		plain[len(plain)-1] = byte(padTotal)
		aead.Seal(plain[:0], nonce[:], plain, out[:start])
		return out, nil
	}
	sealed := aead.Seal(out[headerLen:headerLen], nonce[:], payload, out[:headerLen])

	// Random padding bytes
	padStart := headerLen + len(sealed)
	if padRand > 0 {
		fillObfsPadding(out[padStart : padStart+padRand])
	}

	// Last byte = total padding count (RFC 3550 §5.1)
	out[outLen-1] = byte(padTotal)

	return out, nil
}

// ─── Unwrap (strip RTP header + decrypt) ───

// obfsUnwrapPacket strips the RTP header+extension, removes padding, and
// decrypts the payload. Returns number of plaintext bytes written to dst.
func obfsUnwrapPacket(key, wire, dst []byte) (int, error) {
	aead, err := getAEAD(key)
	if err != nil {
		return 0, fmt.Errorf("obfs: cipher init: %w", err)
	}
	return openObfsPacket(aead, wire, dst)
}

func openObfsPacket(aead cipher.AEAD, wire, dst []byte) (int, error) {
	return openObfsPacketWithPadding(aead, wire, dst, false)
}

func openObfsPacketWithPadding(aead cipher.AEAD, wire, dst []byte, concealed bool) (int, error) {
	if len(wire) < rtpHeaderLenLegacy+1 { // minimum: bare 12-byte header + at least 1 byte
		return 0, errors.New("obfs: packet too short")
	}

	// Validate RTP version
	if (wire[0] >> 6) != 2 {
		return 0, errors.New("obfs: not RTP v2")
	}

	// Header length is determined by the X bit (extension present) of the
	// INCOMING packet, not by our own LegacyHeader config — this lets a
	// single client transparently talk to both old (12-byte, no extension)
	// and new (24-byte, with extension) servers without needing to know in
	// advance which one it's receiving from.
	headerLen := rtpHeaderLenLegacy
	if wire[0]&0x10 != 0 { // X bit
		headerLen = rtpHeaderLenFull
	}
	if len(wire) < headerLen+1 {
		return 0, errors.New("obfs: packet too short for declared extension")
	}

	// Extract RTP fields for nonce
	seq := binary.BigEndian.Uint16(wire[2:4])
	ts := binary.BigEndian.Uint32(wire[4:8])
	ssrc := binary.BigEndian.Uint32(wire[8:12])

	// Handle padding (P bit)
	payloadEnd := len(wire)
	if wire[0]&0x20 != 0 {
		if concealed {
			return 0, errors.New("obfs: unexpected RTP padding")
		}
		padLen := int(wire[len(wire)-1])
		if padLen == 0 || padLen > payloadEnd-headerLen {
			return 0, fmt.Errorf("obfs: invalid padding length %d", padLen)
		}
		payloadEnd -= padLen
	}

	ciphertextLen := payloadEnd - headerLen
	if ciphertextLen <= chacha20poly1305.Overhead {
		return 0, errors.New("obfs: no payload after stripping header/padding")
	}
	if !concealed && ciphertextLen-chacha20poly1305.Overhead > len(dst) {
		return 0, errors.New("obfs: dst buffer too small")
	}

	// Build nonce and decrypt
	nonce := obfsBuildNonce(ssrc, seq, ts)
	body := wire[headerLen:payloadEnd]
	out := dst[:0]
	if concealed {
		out = body[:0]
	}
	plain, err := aead.Open(out, nonce[:], body, wire[:headerLen])
	if err != nil {
		return 0, fmt.Errorf("obfs: auth: %w", err)
	}

	if concealed {
		padding := int(plain[len(plain)-1])
		if len(plain)%concealedPaddingBlock != 0 || padding < 1 || padding > concealedPaddingBlock || padding >= len(plain) {
			return 0, errors.New("obfs: invalid concealed padding")
		}
		plain = plain[:len(plain)-padding]
		if len(plain) > len(dst) {
			return 0, errors.New("obfs: dst buffer too small")
		}
		copy(dst, plain)
	}
	return len(plain), nil
}

// ─── Detection ───

// obfsIsRTPPacket checks if a raw UDP packet looks like our obfuscated RTP.
// Used by the server and client to reject non-obfuscated packets.
func obfsIsRTPPacket(wire []byte) bool {
	if len(wire) < rtpHeaderLenLegacy+1 {
		return false
	}
	// RTP version must be 2
	if (wire[0] >> 6) != 2 {
		return false
	}
	// Our payload types: 111 (audio) or 96 (video)
	pt := wire[1] & 0x7F
	return pt == 111 || pt == 96
}
