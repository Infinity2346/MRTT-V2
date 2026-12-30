package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"testing"
	"time"
)

func TestBootstrapFailureNamesTimeout(t *testing.T) {
	const silent = "нет ответа за отведённое время"
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(-time.Second))
	_, _, timeout := conn.ReadFrom(make([]byte, 1))
	conn.Close()
	_, _, closed := conn.ReadFrom(make([]byte, 1))
	for _, err := range []error{timeout, closed, context.DeadlineExceeded, errors.New("read: use of closed network connection")} {
		if got := bootstrapFailure(fmt.Errorf("direct UDP: %w", err)); got != silent {
			t.Errorf("%v: %q", err, got)
		}
	}
	if got := bootstrapFailure(errors.New("HTTP 403")); got != "HTTP 403" {
		t.Errorf("real refusal hidden: %q", got)
	}
}
