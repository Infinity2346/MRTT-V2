package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"golang.zx2c4.com/wireguard/tun/netstack"
)

func TestTunnelFetchSendsHTTPThroughDispatcher(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	dst := netip.MustParseAddr("10.77.0.1")
	peerDevice, peerNetwork, err := netstack.CreateNetTUN([]netip.Addr{dst}, nil, 1300)
	if err != nil {
		t.Fatal(err)
	}
	defer peerDevice.Close()
	listener, err := peerNetwork.ListenTCPAddrPort(netip.AddrPortFrom(dst, 8080))
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	respond := http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Profile-Title", "through-mrtt")
		io.WriteString(w, "routed")
	})}
	defer respond.Close()
	go respond.Serve(listener)

	// The test transport carries only raw packets. The endpoint isn't present
	// on the operating system network, so a direct fetch can't reach it.
	dispatcher := NewDispatcherPendingTUN(ctx, NewStats())
	defer dispatcher.Shutdown()
	worker := &WorkerSlot{ID: 1, SendCh: make(chan []byte, 32), PrioCh: make(chan []byte, 32), OrderedCh: make(chan []byte, 32)}
	dispatcher.Register(worker)
	socket := filepath.Join(t.TempDir(), "http.sock")
	if err := startTunnelFetch(ctx, dispatcher, "10.77.0.2", "", "1300", socket); err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			var packet []byte
			select {
			case packet = <-worker.SendCh:
			case packet = <-worker.PrioCh:
			case packet = <-worker.OrderedCh:
			case <-ctx.Done():
				return
			}
			_, _ = peerDevice.Write([][]byte{packet}, 0)
			putPktBuf(packet)
		}
	}()
	go func() {
		packets := netstackPackets{peerDevice}
		buf := make([]byte, 2048)
		for {
			n, err := packets.Read(buf)
			if err != nil {
				return
			}
			if proxy := dispatcher.httpProxy.Load(); proxy != nil {
				proxy.receive(buf[:n])
			}
		}
	}()

	conn, err := net.Dial("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	conn.SetDeadline(deadline)
	if err := json.NewEncoder(conn).Encode(map[string]any{"URL": "http://10.77.0.1:8080/", "Probe": true}); err != nil {
		t.Fatal(err)
	}
	var reply tunnelFetchHeader
	if err := json.NewDecoder(bufio.NewReader(conn)).Decode(&reply); err != nil {
		t.Fatal(err)
	}
	if reply.Code != 200 || reply.Headers.Get("Profile-Title") != "through-mrtt" || reply.Millis < 1 {
		t.Fatalf("unexpected tunneled response: %+v", reply)
	}
	commands := make(chan string, 1)
	results, output := io.Pipe()
	defer results.Close()
	defer output.Close()
	stop := context.AfterFunc(ctx, func() { output.Close() })
	defer stop()
	go serveHTTPPingCommands(ctx, dispatcher, commands, output)
	commands <- "42|http://10.77.0.1:8080/"
	line, err := bufio.NewReader(results).ReadString('\n')
	numeric, found := strings.CutPrefix(strings.TrimSpace(line), "HTTP_PING_RESULT|42|")
	ms, parseErr := strconv.ParseInt(numeric, 10, 64)
	if err != nil || !found || parseErr != nil || ms < 1 {
		t.Fatalf("active HTTP ping command returned %q: %v", line, err)
	}

	proxyQuery, err := net.Dial("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	defer proxyQuery.Close()
	proxyQuery.SetDeadline(deadline)
	if err := json.NewEncoder(proxyQuery).Encode(map[string]any{"Proxy": true}); err != nil {
		t.Fatal(err)
	}
	var proxyReply tunnelFetchHeader
	if err := json.NewDecoder(bufio.NewReader(proxyQuery)).Decode(&proxyReply); err != nil {
		t.Fatal(err)
	}
	if proxyReply.Code != 200 || proxyReply.Port <= 0 || proxyReply.Token == "" {
		t.Fatalf("unexpected proxy query reply: %+v", proxyReply)
	}

	proxyAddr := fmt.Sprintf("127.0.0.1:%d", proxyReply.Port)
	unauthConn, err := net.DialTimeout("tcp", proxyAddr, 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer unauthConn.Close()
	unauthConn.SetDeadline(deadline)
	_, _ = io.WriteString(unauthConn, "CONNECT 10.77.0.1:8080 HTTP/1.1\r\nHost: 10.77.0.1:8080\r\n\r\n")
	unauthStatus, err := bufio.NewReader(unauthConn).ReadString('\n')
	if err != nil || !strings.Contains(unauthStatus, "407") {
		t.Fatalf("expected 407 for unauthenticated CONNECT, got %q (%v)", unauthStatus, err)
	}

	authConn, err := net.DialTimeout("tcp", proxyAddr, 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer authConn.Close()
	authConn.SetDeadline(deadline)
	creds := base64.StdEncoding.EncodeToString([]byte("mrtt:" + proxyReply.Token))
	_, _ = fmt.Fprintf(authConn, "CONNECT 10.77.0.1:8080 HTTP/1.1\r\nHost: 10.77.0.1:8080\r\nProxy-Authorization: Basic %s\r\n\r\n", creds)
	br := bufio.NewReader(authConn)
	connectStatus, err := br.ReadString('\n')
	if err != nil || !strings.Contains(connectStatus, "200") {
		t.Fatalf("expected 200 for authenticated CONNECT, got %q (%v)", connectStatus, err)
	}
	for {
		hdr, err := br.ReadString('\n')
		if err != nil {
			t.Fatal(err)
		}
		if hdr == "\r\n" {
			break
		}
	}
	_, _ = io.WriteString(authConn, "GET / HTTP/1.1\r\nHost: 10.77.0.1:8080\r\nConnection: close\r\n\r\n")
	resp, err := http.ReadResponse(br, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode != 200 || string(body) != "routed" {
		t.Fatalf("unexpected tunneled CONNECT response: status=%d body=%q err=%v", resp.StatusCode, string(body), err)
	}

	// Verify JSch ProxyHTTP wire format (HTTP/1.0 CONNECT without Host header).
	jschConn, err := net.DialTimeout("tcp", proxyAddr, 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer jschConn.Close()
	jschConn.SetDeadline(deadline)
	_, _ = fmt.Fprintf(jschConn, "CONNECT 10.77.0.1:8080 HTTP/1.0\r\nProxy-Authorization: Basic %s\r\n\r\n", creds)
	jbr := bufio.NewReader(jschConn)
	jStatus, err := jbr.ReadString('\n')
	if err != nil || !strings.Contains(jStatus, "200") {
		t.Fatalf("expected 200 for HTTP/1.0 JSch CONNECT, got %q (%v)", jStatus, err)
	}
}

func TestDispatcherCountsPacketReadFromTUN(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	tun, peer := net.Pipe()
	defer peer.Close()
	dispatcher := NewDispatcherPendingTUN(ctx, NewStats())
	defer dispatcher.Shutdown()
	worker := &WorkerSlot{ID: 1, SendCh: make(chan []byte, 1), PrioCh: make(chan []byte, 1), OrderedCh: make(chan []byte, 1)}
	dispatcher.Register(worker)
	dispatcher.AttachTUN(tun)

	if deadline, ok := ctx.Deadline(); ok {
		_ = peer.SetWriteDeadline(deadline)
	}
	packet := make([]byte, 20)
	packet[0] = 0x45
	if _, err := peer.Write(packet); err != nil {
		t.Fatal(err)
	}
	select {
	case sent := <-worker.SendCh:
		putPktBuf(sent)
	case sent := <-worker.PrioCh:
		putPktBuf(sent)
	case sent := <-worker.OrderedCh:
		putPktBuf(sent)
	case <-ctx.Done():
		t.Fatal("TUN packet was not dispatched")
	}
	if count := dispatcher.tunReadCount.Load(); count != 1 {
		t.Fatalf("read count = %d, want 1", count)
	}
}
