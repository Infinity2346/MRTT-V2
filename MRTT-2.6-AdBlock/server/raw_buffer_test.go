package main

import (
	"bytes"
	"net"
	"os"
	"sync"
	"syscall"
	"testing"
	"time"
)

type rawBufferCaptureConn struct {
	writes chan []byte
}

func (c *rawBufferCaptureConn) Read([]byte) (int, error) { return 0, os.ErrClosed }
func (c *rawBufferCaptureConn) Write(p []byte) (int, error) {
	c.writes <- append([]byte(nil), p...)
	return len(p), nil
}
func (c *rawBufferCaptureConn) Close() error                     { return nil }
func (c *rawBufferCaptureConn) LocalAddr() net.Addr              { return &net.UDPAddr{} }
func (c *rawBufferCaptureConn) RemoteAddr() net.Addr             { return &net.UDPAddr{} }
func (c *rawBufferCaptureConn) SetDeadline(time.Time) error      { return nil }
func (c *rawBufferCaptureConn) SetReadDeadline(time.Time) error  { return nil }
func (c *rawBufferCaptureConn) SetWriteDeadline(time.Time) error { return nil }

func TestRawDownlinkLoopTransfersBufferOwnership(t *testing.T) {
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_SEQPACKET, 0)
	if err != nil {
		t.Fatal(err)
	}
	readFile := os.NewFile(uintptr(fds[0]), "raw-test-tun")
	writeFile := os.NewFile(uintptr(fds[1]), "raw-test-writer")
	if readFile == nil || writeFile == nil {
		t.Fatal("could not create seqpacket files")
	}
	router := &rawRouter{file: readFile, sessions: make(map[string]*rawClientSessions)}
	conn := &rawBufferCaptureConn{writes: make(chan []byte, 4)}
	worker := router.register("10.0.0.2", conn, "buffer-ownership-test")
	done := make(chan struct{})
	go func() {
		router.downlinkLoop()
		close(done)
	}()
	var cleanupOnce sync.Once
	t.Cleanup(func() {
		cleanupOnce.Do(func() {
			_ = writeFile.Close()
			select {
			case <-done:
			case <-time.After(2 * time.Second):
				t.Error("downlinkLoop did not stop")
			}
			router.unregister("10.0.0.2", worker)
			_ = readFile.Close()
		})
	})

	packets := [][]byte{
		testDownlinkIPv4(17, 50000, 8443, 1300),
		testDownlinkIPv4(17, 50000, 8443, 1300),
	}
	for i, pkt := range packets {
		for j := 28; j < len(pkt); j++ {
			pkt[j] = byte(i + 1)
		}
		if _, err := writeFile.Write(pkt); err != nil {
			t.Fatal(err)
		}
	}
	for i, want := range packets {
		select {
		case got := <-conn.writes:
			if !bytes.Equal(got, want) {
				t.Fatalf("packet %d was overwritten or changed: got %d bytes, want %d", i, len(got), len(want))
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("packet %d was not delivered", i)
		}
	}
}
