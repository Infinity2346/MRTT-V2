package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type fakePacketItem struct {
	data []byte
	err  error
}

type fakePacketConn struct {
	mu     sync.Mutex
	items  []fakePacketItem
	reads  int
	local  net.Addr
	remote net.Addr
}

func (c *fakePacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.reads >= len(c.items) {
		return 0, c.remote, io.EOF
	}
	item := c.items[c.reads]
	c.reads++
	if item.err != nil {
		return 0, c.remote, item.err
	}
	n := copy(p, item.data)
	return n, c.remote, nil
}

func (c *fakePacketConn) WriteTo(p []byte, _ net.Addr) (int, error) { return len(p), nil }
func (c *fakePacketConn) Close() error                              { return nil }
func (c *fakePacketConn) LocalAddr() net.Addr                       { return c.local }
func (c *fakePacketConn) SetDeadline(time.Time) error               { return nil }
func (c *fakePacketConn) SetReadDeadline(time.Time) error           { return nil }
func (c *fakePacketConn) SetWriteDeadline(time.Time) error          { return nil }

func TestDirectConnReadReturnsCloseErrors(t *testing.T) {
	remote := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000}
	var buf [64]byte
	for _, want := range []error{io.EOF, io.ErrClosedPipe, net.ErrClosed, context.Canceled} {
		pc := &fakePacketConn{
			remote: remote,
			items:  []fakePacketItem{{err: want}, {err: want}},
		}
		dc := &directConn{pc: pc, addr: remote}
		_, err := dc.Read(buf[:])
		if !errors.Is(err, want) {
			t.Fatalf("Read() err = %v, want %v", err, want)
		}
		if pc.reads != 1 {
			t.Fatalf("Read() polled inner conn %d times for %v, want 1", pc.reads, want)
		}
	}
}

func TestWrapPacketConnDropsCorruptAndReplayAfterSelect(t *testing.T) {
	key := bytes.Repeat([]byte{0x42}, wrapKeyLen)
	cfg, err := NewObfsConfig("audio")
	if err != nil {
		t.Fatal(err)
	}
	clientState, err := NewObfsState()
	if err != nil {
		t.Fatal(err)
	}
	serverState, err := NewObfsState()
	if err != nil {
		t.Fatal(err)
	}
	pkt1, err := obfsWrapPacket(key, []byte("first"), cfg, clientState, nil)
	if err != nil {
		t.Fatal(err)
	}
	pkt2, err := obfsWrapPacket(key, []byte("second"), cfg, clientState, nil)
	if err != nil {
		t.Fatal(err)
	}
	corrupt := append([]byte(nil), pkt1...)
	corrupt[len(corrupt)-1] ^= 0xff

	pc := &fakePacketConn{
		local:  &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 56000},
		remote: &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000},
		items: []fakePacketItem{
			{data: pkt1},
			{data: corrupt},
			{data: pkt1}, // replay
			{data: []byte("junk")},
			{data: pkt2},
			{err: io.EOF},
		},
	}
	wc := &wrapPacketConn{
		inner:     pc,
		key:       key,
		obfsCfg:   cfg,
		obfsWrite: serverState,
	}
	atomic.StoreInt32(&wc.selected, 1)

	var out [256]byte
	n, _, err := wc.ReadFrom(out[:])
	if err != nil || string(out[:n]) != "first" {
		t.Fatalf("first read = (%q, %v), want (\"first\", nil)", string(out[:n]), err)
	}
	n, _, err = wc.ReadFrom(out[:])
	if err != nil || string(out[:n]) != "second" {
		t.Fatalf("second read = (%q, %v), want (\"second\", nil)", string(out[:n]), err)
	}
	if _, _, err := wc.ReadFrom(out[:]); !errors.Is(err, io.EOF) {
		t.Fatalf("third read err = %v, want io.EOF", err)
	}
}
