package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Local service requests share the existing RAW session. Only replies matching
// packets emitted by the in-process stack are passed to it.
type tunnelFetchProxy struct {
	packets     netstackPackets
	transport   *http.Transport
	activeUntil atomic.Int64 // unix nanos of the furthest tracked flow deadline; 0 when idle
	mu          sync.Mutex
	flows       map[fetchFlow]time.Time
}

type fetchFlow struct {
	remote                uint32
	remotePort, localPort uint16
	protocol              byte
}

func fetchPacketFlow(packet []byte, incoming bool) (fetchFlow, bool) {
	if len(packet) < 24 || packet[0]>>4 != 4 || packet[9] != 6 && packet[9] != 17 ||
		binary.BigEndian.Uint16(packet[6:8])&0x1fff != 0 {
		return fetchFlow{}, false
	}
	start := int(packet[0]&15) * 4
	if start < 20 || start+4 > len(packet) {
		return fetchFlow{}, false
	}
	from, to := binary.BigEndian.Uint16(packet[start:]), binary.BigEndian.Uint16(packet[start+2:])
	if incoming {
		return fetchFlow{binary.BigEndian.Uint32(packet[12:16]), from, to, packet[9]}, true
	}
	return fetchFlow{binary.BigEndian.Uint32(packet[16:20]), to, from, packet[9]}, true
}

func (p *tunnelFetchProxy) receive(packet []byte) bool {
	until := p.activeUntil.Load()
	if until == 0 {
		return false
	}
	now := time.Now()
	if now.UnixNano() > until {
		p.mu.Lock()
		if now.UnixNano() > p.activeUntil.Load() {
			clear(p.flows)
			p.activeUntil.Store(0)
		}
		p.mu.Unlock()
		return false
	}
	flow, ok := fetchPacketFlow(packet, true)
	if !ok {
		return false
	}
	p.mu.Lock()
	expires := p.flows[flow]
	p.mu.Unlock()
	if now.After(expires) {
		return false
	}
	_, _ = p.packets.Write(packet)
	return true
}

func startTunnelFetch(ctx context.Context, d *Dispatcher, address, dnsCSV, mtu, socket string) error {
	device, network, err := newTunnelNetwork(address, dnsCSV, mtu)
	if err != nil {
		return err
	}
	transport := &http.Transport{DialContext: network.DialContext, DisableKeepAlives: true}
	proxy := &tunnelFetchProxy{packets: netstackPackets{device}, transport: transport, flows: make(map[fetchFlow]time.Time)}
	d.httpProxy.Store(proxy)
	context.AfterFunc(ctx, func() {
		d.httpProxy.Store(nil)
		proxy.packets.Close()
	})
	go func() {
		buffer := make([]byte, 2048)
		nextCleanup := time.Now()
		for {
			n, err := proxy.packets.Read(buffer)
			if err != nil {
				return
			}
			packet := buffer[:n]
			flow, ok := fetchPacketFlow(packet, false)
			if !ok {
				continue
			}
			now := time.Now()
			proxy.mu.Lock()
			if now.After(nextCleanup) {
				maps.DeleteFunc(proxy.flows, func(_ fetchFlow, deadline time.Time) bool { return now.After(deadline) })
				nextCleanup = now.Add(time.Minute)
			}
			deadline := now.Add(90 * time.Second)
			proxy.flows[flow] = deadline
			if ns := deadline.UnixNano(); ns > proxy.activeUntil.Load() {
				proxy.activeUntil.Store(ns)
			}
			proxy.mu.Unlock()
			d.stats.TotalBytesUp.Add(int64(n))
			d.dispatchPacket(packet)
		}
	}()
	listener, err := net.Listen("unix", socket)
	if err != nil {
		return err
	}
	if err := os.Chmod(socket, 0600); err != nil {
		listener.Close()
		return err
	}
	context.AfterFunc(ctx, func() { listener.Close() })
	connectInfo := startTunnelConnectProxy(ctx, network.DialContext)
	client := &http.Client{
		Timeout:       4 * time.Minute,
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	slots := make(chan struct{}, 4)
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			select {
			case slots <- struct{}{}:
				go func() {
					defer func() { <-slots }()
					serveTunnelFetch(ctx, client, connectInfo, conn)
				}()
			default:
				conn.Close()
			}
		}
	}()
	return nil
}

type tunnelConnectInfo struct {
	port  int
	token string
}

func startTunnelConnectProxy(ctx context.Context, dial func(context.Context, string, string) (net.Conn, error)) tunnelConnectInfo {
	var rawToken [32]byte
	if _, err := rand.Read(rawToken[:]); err != nil {
		return tunnelConnectInfo{}
	}
	token := hex.EncodeToString(rawToken[:])
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return tunnelConnectInfo{}
	}
	tcpAddr, ok := listener.Addr().(*net.TCPAddr)
	if !ok || tcpAddr.Port <= 0 {
		listener.Close()
		return tunnelConnectInfo{}
	}
	context.AfterFunc(ctx, func() { listener.Close() })
	slots := make(chan struct{}, 32)
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			select {
			case slots <- struct{}{}:
				go func() {
					defer func() { <-slots }()
					serveTunnelConnect(ctx, dial, token, conn)
				}()
			default:
				conn.Close()
			}
		}
	}()
	return tunnelConnectInfo{port: tcpAddr.Port, token: token}
}

func verifyConnectProxyAuth(header, expectedToken string) bool {
	if expectedToken == "" {
		return false
	}
	scheme, encoded, ok := strings.Cut(strings.TrimSpace(header), " ")
	if !ok || !strings.EqualFold(scheme, "Basic") {
		return false
	}
	decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(encoded))
	if err != nil {
		return false
	}
	_, pass, ok := strings.Cut(string(decoded), ":")
	if !ok {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(pass), []byte(expectedToken)) == 1
}

func serveTunnelConnect(ctx context.Context, dial func(context.Context, string, string) (net.Conn, error), token string, conn net.Conn) {
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	br := bufio.NewReaderSize(conn, 4096)
	req, err := http.ReadRequest(br)
	if err != nil {
		return
	}
	if req.Method != http.MethodConnect {
		_, _ = io.WriteString(conn, "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
		return
	}
	if !verifyConnectProxyAuth(req.Header.Get("Proxy-Authorization"), token) {
		_, _ = io.WriteString(conn, "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"mrtt\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
		return
	}
	host, portStr, err := net.SplitHostPort(req.Host)
	port, portErr := strconv.Atoi(portStr)
	if err != nil || portErr != nil || host == "" || port < 1 || port > 65535 {
		_, _ = io.WriteString(conn, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
		return
	}
	dialCtx, dialCancel := context.WithTimeout(ctx, 15*time.Second)
	remote, err := dial(dialCtx, "tcp", net.JoinHostPort(host, portStr))
	dialCancel()
	if err != nil {
		_, _ = io.WriteString(conn, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
		return
	}
	defer remote.Close()
	_ = conn.SetReadDeadline(time.Time{})
	if _, err := io.WriteString(conn, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
		return
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		_, _ = io.Copy(remote, br)
		if cw, ok := remote.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
	}()
	_, _ = io.Copy(conn, remote)
	_ = conn.Close()
	_ = remote.Close()
	<-done
}

func serveHTTPPingCommands(ctx context.Context, d *Dispatcher, commands <-chan string, output io.Writer) {
	for {
		select {
		case <-ctx.Done():
			return
		case command := <-commands:
			id, target, ok := strings.Cut(command, "|")
			if _, err := strconv.ParseUint(id, 10, 64); !ok || err != nil {
				continue
			}
			proxy := d.httpProxy.Load()
			if proxy == nil {
				fmt.Fprintf(output, "HTTP_PING_RESULT|%s|pending\n", id)
				continue
			}
			ms, err := probeActiveHTTP(ctx, proxy, target)
			if err != nil {
				fmt.Printf("[HTTP] Пинг через активный туннель не удался (%T).\n", err)
				ms = -1
			}
			fmt.Fprintf(output, "HTTP_PING_RESULT|%s|%d\n", id, ms)
		}
	}
}

func probeActiveHTTP(ctx context.Context, proxy *tunnelFetchProxy, target string) (int64, error) {
	endpoint, err := url.Parse(target)
	if err != nil || endpoint.Hostname() == "" || endpoint.User != nil ||
		(endpoint.Scheme != "https" && endpoint.Scheme != "http") {
		return -1, fmt.Errorf("invalid HTTP probe URL")
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint.String(), nil)
	if err != nil {
		return -1, err
	}
	reply, err := measureHTTPProbe(req, proxy.transport)
	return reply.Millis, err
}

type tunnelFetchHeader struct {
	Code    int         `json:"code"`
	Headers http.Header `json:"headers,omitempty"`
	Error   string      `json:"error,omitempty"`
	Millis  int64       `json:"milliseconds,omitempty"`
	Port    int         `json:"port,omitempty"`
	Token   string      `json:"token,omitempty"`
}

const tunnelFetchLarge = 64 * 1024 * 1024

func serveTunnelFetch(ctx context.Context, client *http.Client, connectInfo tunnelConnectInfo, conn net.Conn) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(4 * time.Minute))
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	var input struct {
		URL    string
		Accept string
		Agent  string
		Probe  bool
		Proxy  bool
		Limit  int64
	}
	enc := json.NewEncoder(conn)
	reader := bufio.NewReaderSize(conn, 8192)
	line, err := reader.ReadSlice('\n')
	if err != nil || json.Unmarshal(line, &input) != nil {
		_ = enc.Encode(tunnelFetchHeader{Error: "invalid request"})
		return
	}
	if input.Proxy {
		if connectInfo.port <= 0 || connectInfo.token == "" {
			_ = enc.Encode(tunnelFetchHeader{Error: "tunnel proxy unavailable"})
			return
		}
		_ = enc.Encode(tunnelFetchHeader{Code: 200, Port: connectInfo.port, Token: connectInfo.token})
		return
	}
	endpoint, err := url.Parse(input.URL)
	if err != nil || endpoint.Hostname() == "" || endpoint.User != nil ||
		(endpoint.Scheme != "https" && !(input.Probe && endpoint.Scheme == "http")) {
		_ = enc.Encode(tunnelFetchHeader{Error: "invalid request URL"})
		return
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint.String(), nil)
	if err != nil {
		_ = enc.Encode(tunnelFetchHeader{Error: "invalid request URL"})
		return
	}
	req.Header.Set("Accept", input.Accept)
	req.Header.Set("User-Agent", input.Agent)
	if input.Probe {
		transport, ok := client.Transport.(*http.Transport)
		if !ok {
			_ = enc.Encode(tunnelFetchHeader{Error: "HTTP probe requires the tunnel transport"})
			return
		}
		result, err := measureHTTPProbe(req, transport)
		if err != nil {
			// A wrapped URL error contains the configured endpoint and its query.
			// Report the underlying error without including that URL in the log.
			cause := err
			if urlErr, ok := err.(*url.Error); ok {
				cause = urlErr.Err
			}
			fmt.Printf("[HTTP] Не удалось измерить задержку через туннель (%T).\n", cause)
			result.Error = "HTTP probe through MRTT failed"
		}
		_ = enc.Encode(result)
		return
	}
	if input.Limit > tunnelFetchLarge {
		// Обновление приложения весит десятки мегабайт: четырёх минут на медленном канале мало.
		_ = conn.SetDeadline(time.Now().Add(30 * time.Minute))
		slow := *client
		slow.Timeout = 30 * time.Minute
		client = &slow
	}
	response, err := client.Do(req)
	if err != nil {
		_ = enc.Encode(tunnelFetchHeader{Error: "HTTP request through MRTT failed"})
		return
	}
	defer response.Body.Close()
	header := tunnelFetchHeader{Code: response.StatusCode}
	header.Headers = make(http.Header)
	for _, name := range []string{"Location", "Profile-Title", "Content-Length"} {
		if value := response.Header.Get(name); value != "" && len(value) < 4096 {
			header.Headers.Set(name, value)
		}
	}
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_ = enc.Encode(header)
		return
	}
	limit := input.Limit
	if limit <= 0 || limit > 128*1024*1024 {
		limit = 2 * 1024 * 1024
	}
	if response.ContentLength > limit {
		_ = enc.Encode(tunnelFetchHeader{Error: "HTTP response is too large"})
		return
	}
	if err := enc.Encode(header); err != nil {
		return
	}

	buffer := make([]byte, 16*1024)
	var size [4]byte
	var total int64
	for {
		n, readErr := response.Body.Read(buffer)
		if n > 0 {
			total += int64(n)
			if total > limit {
				return
			}
			binary.BigEndian.PutUint32(size[:], uint32(n))
			if _, err := conn.Write(size[:]); err != nil {
				return
			}
			if _, err := conn.Write(buffer[:n]); err != nil {
				return
			}
		}
		if readErr == io.EOF {
			clear(size[:])
			_, _ = conn.Write(size[:])
			return
		}
		if readErr != nil {
			return
		}
	}
}
