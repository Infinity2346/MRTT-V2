package main

// Реклама внутри плееров Kodik.
//
// Плеер получает рекламу по HTTPS с собственных адресов, поэтому на уровне DNS
// её не отделить от видео. Здесь клиент сам отвечает плееру вместо сервера
// Kodik: на пустой адрес рекламы, на вырезанную рекламу в списке m3u8. Для
// этого пользователь должен установить сертификат, который приложение создаёт
// на телефоне. Без сертификата разбор сам отключается, и видео идёт как обычно.
//
// Сертификат действует только для доменов из videoAdDomains: ни банк, ни почту
// с ним прочитать нельзя, даже если ключ украдут.

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

var videoAdDomains = []string{
	"kodik.info", "kodik.biz", "kodik.cc", "kodikplayer.com", "kodikapi.com",
	"kodik-storage.com", "kodik-cdn.com", "solodcdn.com", "aniqit.com",
}

const (
	videoCACert       = "video-ca.crt"
	videoCAKey        = "video-ca.key"
	videoBodyLimit    = 8 << 20
	videoRejectsLimit = 3
	videoPause        = 10 * time.Minute
)

type videoAdProxy struct {
	enabled atomic.Bool
	d       atomic.Pointer[Dispatcher]

	mu       sync.Mutex
	hosts    map[string][4]byte
	names    map[[4]byte]string
	next     byte
	leafs    map[string]*tls.Certificate
	ca       *x509.Certificate
	caKey    *ecdsa.PrivateKey
	rejects  int // подряд отказов «сертификат неизвестен»
	paused   time.Time
	stack    *gvisorDirectStack
	secure   connQueue
	plain    connQueue
	logged   map[string]bool
	upstream http.RoundTripper // подменяется в тестах
}

var videoAds = newVideoAdProxy()

func newVideoAdProxy() *videoAdProxy {
	return &videoAdProxy{
		hosts: map[string][4]byte{}, names: map[[4]byte]string{}, leafs: map[string]*tls.Certificate{},
		logged: map[string]bool{}, secure: newConnQueue(), plain: newConnQueue(),
	}
}

// ─── Сертификат ───

// ensureVideoCA создаёт сертификат при первом обращении.
func ensureVideoCA(dir string) (*x509.Certificate, *ecdsa.PrivateKey, error) {
	certPath, keyPath := filepath.Join(dir, videoCACert), filepath.Join(dir, videoCAKey)
	certPEM, certErr := os.ReadFile(certPath)
	keyPEM, keyErr := os.ReadFile(keyPath)
	if certErr == nil && keyErr == nil {
		pair, err := tls.X509KeyPair(certPEM, keyPEM)
		if err == nil {
			cert, err := x509.ParseCertificate(pair.Certificate[0])
			key, ok := pair.PrivateKey.(*ecdsa.PrivateKey)
			if err == nil && ok && time.Now().Before(cert.NotAfter) && len(cert.PermittedDNSDomains) == len(videoAdDomains) {
				return cert, key, nil
			}
		}
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, nil, err
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 120))
	if err != nil {
		return nil, nil, err
	}
	template := &x509.Certificate{
		SerialNumber: serial,
		Subject:      pkix.Name{CommonName: "MRTT: реклама в плеере Kodik", Organization: []string{"MRTT"}},
		NotBefore:    time.Now().Add(-24 * time.Hour), NotAfter: time.Now().AddDate(10, 0, 0),
		KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageCRLSign, BasicConstraintsValid: true, IsCA: true, MaxPathLenZero: true,
		PermittedDNSDomainsCritical: true, PermittedDNSDomains: videoAdDomains,
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		return nil, nil, err
	}
	keyDER, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return nil, nil, err
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, nil, err
	}
	if err := os.WriteFile(keyPath, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER}), 0o600); err != nil {
		return nil, nil, err
	}
	if err := os.WriteFile(certPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600); err != nil {
		return nil, nil, err
	}
	cert, err := x509.ParseCertificate(der)
	return cert, key, err
}

func (v *videoAdProxy) leaf(host string) (*tls.Certificate, error) {
	host = normHost(host)
	if !domainIn(videoAdDomains, host) {
		return nil, errors.New("чужой домен")
	}
	v.mu.Lock()
	defer v.mu.Unlock()
	if c := v.leafs[host]; c != nil && time.Now().Before(c.Leaf.NotAfter.Add(-time.Hour)) {
		return c, nil
	}
	if v.ca == nil {
		return nil, errors.New("нет сертификата")
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 120))
	if err != nil {
		return nil, err
	}
	template := &x509.Certificate{
		SerialNumber: serial, Subject: pkix.Name{CommonName: host}, DNSNames: []string{host},
		NotBefore: time.Now().Add(-24 * time.Hour), NotAfter: time.Now().AddDate(0, 3, 0),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, v.ca, &key.PublicKey, v.caKey)
	if err != nil {
		return nil, err
	}
	parsed, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	c := &tls.Certificate{Certificate: [][]byte{der, v.ca.Raw}, PrivateKey: key, Leaf: parsed}
	if len(v.leafs) > 256 {
		clear(v.leafs)
	}
	v.leafs[host] = c
	return c, nil
}

// ─── Перехват ───

// attach готовит разбор к работе; включает его turnOn.
func (v *videoAdProxy) attach(ctx context.Context, d *Dispatcher) {
	v.d.Store(d)
	v.serve(ctx)
}

// turnOn включает вырезание рекламы. dir — папка с сертификатом.
func (v *videoAdProxy) turnOn(dir string) {
	ca, key, err := ensureVideoCA(dir)
	if err != nil {
		log.Printf("[РЕКЛАМА] Плееры Kodik: сертификат недоступен: %v", err)
		return
	}
	v.mu.Lock()
	v.ca, v.caKey = ca, key
	clear(v.leafs)
	v.rejects, v.paused = 0, time.Time{}
	v.mu.Unlock()
	if !v.enabled.Swap(true) {
		log.Printf("[РЕКЛАМА] Плееры Kodik: вырезаю рекламу из видео (нужен установленный сертификат MRTT)")
	}
}

func (v *videoAdProxy) serve(ctx context.Context) {
	if v.upstream == nil {
		v.upstream = &http.Transport{
			DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				host, port, err := net.SplitHostPort(addr)
				if err != nil {
					return nil, err
				}
				d := v.d.Load()
				ip, err := siteDNS.lookup(d, host)
				if err != nil {
					return nil, err
				}
				return d.dialTunnel(ctx, network, net.JoinHostPort(netip.AddrFrom4(ip).String(), port))
			},
			ForceAttemptHTTP2: true, MaxIdleConnsPerHost: 8, IdleConnTimeout: time.Minute,
			TLSHandshakeTimeout: 10 * time.Second, ResponseHeaderTimeout: 30 * time.Second,
		}
	}
	handler := func(scheme string) http.Handler {
		proxy := &httputil.ReverseProxy{
			Transport: v.upstream,
			Rewrite: func(r *httputil.ProxyRequest) {
				r.Out.URL.Scheme, r.Out.URL.Host, r.Out.Host = scheme, r.In.Host, r.In.Host
				r.Out.Header.Del("Accept-Encoding") // сжатие снимет сам клиент
			},
			ModifyResponse: v.rewrite,
			ErrorLog:       log.New(io.Discard, "", 0),
		}
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			host := r.Host
			if h, _, err := net.SplitHostPort(host); err == nil {
				host = h
			}
			if !domainIn(videoAdDomains, normHost(host)) {
				http.Error(w, "чужой домен", http.StatusMisdirectedRequest)
				return
			}
			proxy.ServeHTTP(w, r)
		})
	}
	secure := &http.Server{Handler: handler("https"), ErrorLog: log.New(videoTLSErrors{v}, "", 0), ReadHeaderTimeout: 30 * time.Second,
		ConnState: func(_ net.Conn, state http.ConnState) {
			if state == http.StateActive { // рукопожатие прошло: сертификату верят
				v.mu.Lock()
				v.rejects = 0
				v.mu.Unlock()
			}
		}}
	plain := &http.Server{Handler: handler("http"), ErrorLog: log.New(io.Discard, "", 0), ReadHeaderTimeout: 30 * time.Second}
	go secure.Serve(tls.NewListener(v.secure, &tls.Config{
		MinVersion: tls.VersionTLS12, NextProtos: []string{"http/1.1"},
		GetCertificate: func(hello *tls.ClientHelloInfo) (*tls.Certificate, error) { return v.leaf(hello.ServerName) },
	}))
	go plain.Serve(v.plain)
	context.AfterFunc(ctx, func() { secure.Close(); plain.Close() })
}

// videoTLSErrors замечает, что приложение не доверяет сертификату.
type videoTLSErrors struct{ v *videoAdProxy }

func (e videoTLSErrors) Write(p []byte) (int, error) {
	text := string(p)
	if !strings.Contains(text, "TLS handshake error") || !strings.Contains(text, "certificate") {
		return len(p), nil
	}
	e.v.mu.Lock()
	e.v.rejects++
	pause := e.v.rejects >= videoRejectsLimit
	if pause {
		e.v.rejects, e.v.paused = 0, time.Now().Add(videoPause)
	}
	e.v.mu.Unlock()
	if pause {
		log.Printf("[РЕКЛАМА] Плееры Kodik: приложение не доверяет сертификату MRTT. 10 минут видео идёт без вырезания рекламы")
	}
	return len(p), nil
}

func (v *videoAdProxy) wants(host string) bool {
	if !v.enabled.Load() || !domainIn(videoAdDomains, host) || adFilter == nil || adFilter.disabled.Load() {
		return false
	}
	v.mu.Lock()
	defer v.mu.Unlock()
	return time.Now().After(v.paused)
}

// addressFor выдаёт домену служебный адрес 198.18.1.x.
func (v *videoAdProxy) addressFor(host string) [4]byte {
	v.mu.Lock()
	defer v.mu.Unlock()
	if ip, ok := v.hosts[host]; ok {
		return ip
	}
	v.next = v.next%250 + 1
	ip := [4]byte{198, 18, 1, v.next}
	if old := v.names[ip]; old != "" {
		delete(v.hosts, old)
	}
	v.hosts[host], v.names[ip] = ip, host
	return ip
}

func (v *videoAdProxy) inject(d *Dispatcher, pkt []byte) bool {
	if !v.enabled.Load() || pkt[18] != 1 {
		return false
	}
	v.mu.Lock()
	st := v.stack
	if st == nil {
		mtu := int(d.tunMTU.Load())
		if mtu <= 0 {
			mtu = appDNSDefaultMTU
		}
		var err error
		st, err = newGvisorStack(netip.AddrFrom4([4]byte(pkt[12:16])), mtu,
			func(out []byte) { _, _ = d.tunFile.Write(out) },
			func(id stack.TransportEndpointID, conn net.Conn) {
				switch id.LocalPort {
				case 443:
					v.secure.push(conn)
				case 80:
					v.plain.push(conn)
				default:
					conn.Close()
				}
			}, nil)
		if err != nil {
			v.mu.Unlock()
			v.enabled.Store(false)
			log.Printf("[РЕКЛАМА] Плееры Kodik: разбор видео не запустился: %v", err)
			return false
		}
		v.stack = st
	}
	v.mu.Unlock()
	st.Inject(pkt)
	return true
}

// connQueue — net.Listener поверх соединений из стека.
type connQueue struct {
	conns chan net.Conn
	done  chan struct{}
	once  *sync.Once
}

func newConnQueue() connQueue {
	return connQueue{conns: make(chan net.Conn, 64), done: make(chan struct{}), once: &sync.Once{}}
}

func (q connQueue) push(conn net.Conn) {
	select {
	case q.conns <- conn:
	case <-q.done:
		conn.Close()
	}
}

func (q connQueue) Accept() (net.Conn, error) {
	select {
	case c := <-q.conns:
		return c, nil
	case <-q.done:
		return nil, net.ErrClosed
	}
}

func (q connQueue) Close() error   { q.once.Do(func() { close(q.done) }); return nil }
func (q connQueue) Addr() net.Addr { return &net.TCPAddr{IP: net.IPv4(198, 18, 1, 0), Port: 443} }

// ─── Вырезание ───

const emptyVAST = `<?xml version="1.0" encoding="UTF-8"?><VAST version="3.0"></VAST>`

var (
	playerScript  = regexp.MustCompile(`(?is)<script\b[^>]*\bsrc\s*=\s*["']?([^"'\s>]+)[^>]*>\s*</script>`)
	playerAdSlot  = regexp.MustCompile(`(?is)<ins\b[^>]*adsbygoogle[^>]*>.*?</ins>`)
	playerAdCount = regexp.MustCompile(`(forceAdvertCount["']?\s*[:=]\s*)["']?\d+["']?`)
	adSegment     = regexp.MustCompile(`(?i)adjump|(^|/)(ads?|adv|advert|vast|preroll|midroll)(/|[-_]\d)`)
	segmentNumber = regexp.MustCompile(`(\d+)\D*$`)
)

func (v *videoAdProxy) rewrite(resp *http.Response) error {
	if resp.StatusCode != http.StatusOK || resp.Request.Method == http.MethodHead {
		return nil
	}
	kind := strings.ToLower(resp.Header.Get("Content-Type"))
	name := strings.ToLower(resp.Request.URL.Path)
	isList := strings.Contains(kind, "mpegurl") || strings.HasSuffix(name, ".m3u8")
	if !isList && !strings.Contains(kind, "html") && !strings.Contains(kind, "xml") {
		return nil
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, videoBodyLimit+1))
	if err != nil {
		return err
	}
	if len(body) > videoBodyLimit {
		resp.Body = struct {
			io.Reader
			io.Closer
		}{io.MultiReader(bytes.NewReader(body), resp.Body), resp.Body}
		return nil
	}
	resp.Body.Close()
	out, what := body, ""
	head := body[:min(len(body), 1024)]
	switch {
	case isList:
		var cut float64
		if out, cut = cutPlaylistAds(body); cut > 0 {
			what = fmt.Sprintf("вырезано %.0f с рекламы из видео", cut)
		}
	case bytes.Contains(head, []byte("<VAST")) || bytes.Contains(head, []byte(":VMAP")):
		out, what = []byte(emptyVAST), "ответ рекламного сервера заменён пустым"
	case strings.Contains(kind, "html"):
		if out = cleanPlayerPage(body); !bytes.Equal(out, body) {
			what = "реклама убрана из страницы плеера"
		}
	}
	resp.Body = io.NopCloser(bytes.NewReader(out))
	resp.ContentLength = int64(len(out))
	resp.Header.Set("Content-Length", strconv.Itoa(len(out)))
	if what != "" {
		resp.Header.Del("ETag")
		v.report(resp.Request.URL.Hostname(), what)
	}
	return nil
}

func (v *videoAdProxy) report(host, what string) {
	v.mu.Lock()
	key := host + what
	seen := v.logged[key]
	if len(v.logged) > 512 {
		clear(v.logged)
	}
	v.logged[key] = true
	v.mu.Unlock()
	if !seen {
		log.Printf("[РЕКЛАМА] Плеер %s: %s", host, what)
	}
}

func cleanPlayerPage(page []byte) []byte {
	out := playerScript.ReplaceAllFunc(page, func(tag []byte) []byte {
		src := string(playerScript.FindSubmatch(tag)[1])
		if strings.HasPrefix(src, "//") {
			src = "https:" + src
		}
		u, err := url.Parse(src)
		if err != nil {
			return tag
		}
		host := normHost(u.Hostname())
		if domainIn(adNetworkRoots, host) || path.Base(u.Path) == "adsbygoogle.js" {
			return nil
		}
		return tag
	})
	out = playerAdSlot.ReplaceAll(out, nil)
	return playerAdCount.ReplaceAll(out, []byte("${1}0"))
}

type hlsSegment struct {
	lines    []string // теги этого отрезка, кроме ключа и разрыва
	uri      string
	seconds  float64
	key, mp  string // действующие #EXT-X-KEY и #EXT-X-MAP
	breakAt  bool   // перед отрезком был #EXT-X-DISCONTINUITY
	dir      string
	number   int
	numbered bool
}

// cutPlaylistAds убирает рекламные вставки из списка отрезков видео. Отрезки
// удаляются только целым блоком между разрывами и только при сильном признаке
// или двух слабых. Если вырезать пришлось бы больше 30%, список не меняется.
func cutPlaylistAds(body []byte) (result []byte, cut float64) {
	text := strings.ReplaceAll(string(body), "\r\n", "\n")
	if !strings.HasPrefix(strings.TrimPrefix(text, "\ufeff"), "#EXTM3U") || !strings.Contains(text, "#EXT-X-ENDLIST") ||
		strings.Contains(text, "#EXT-X-STREAM-INF") || strings.Contains(text, "#EXT-X-BYTERANGE") {
		return body, 0
	}
	var header, pending []string
	var segments []hlsSegment
	key, mp, gap, seconds := "", "", false, 0.0
	sequence := 0
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		switch {
		case line == "" || line == "#EXT-X-ENDLIST":
		case strings.HasPrefix(line, "#EXT-X-MEDIA-SEQUENCE:"):
			sequence, _ = strconv.Atoi(strings.TrimSpace(line[len("#EXT-X-MEDIA-SEQUENCE:"):]))
			header = append(header, line)
		case strings.HasPrefix(line, "#EXT-X-KEY:"):
			key = line
		case strings.HasPrefix(line, "#EXT-X-MAP:"):
			mp = line
		case line == "#EXT-X-DISCONTINUITY":
			gap = true
		case strings.HasPrefix(line, "#EXTINF:"):
			value, _, _ := strings.Cut(line[len("#EXTINF:"):], ",")
			seconds, _ = strconv.ParseFloat(strings.TrimSpace(value), 64)
			pending = append(pending, line)
		case strings.HasPrefix(line, "#"):
			if len(segments) == 0 && len(pending) == 0 && !strings.HasPrefix(line, "#EXT-X-PROGRAM-DATE-TIME") {
				header = append(header, line)
			} else {
				pending = append(pending, line)
			}
		default:
			s := hlsSegment{lines: pending, uri: line, seconds: seconds, key: key, mp: mp, breakAt: gap}
			clean, _, _ := strings.Cut(line, "?")
			s.dir = path.Dir(clean)
			if m := segmentNumber.FindStringSubmatch(strings.TrimSuffix(path.Base(clean), path.Ext(clean))); m != nil {
				if n, err := strconv.Atoi(m[1]); err == nil {
					s.number, s.numbered = n, true
				}
			}
			segments = append(segments, s)
			pending, gap, seconds = nil, false, 0
		}
	}
	if len(segments) == 0 {
		return body, 0
	}
	type block struct {
		from, to int
		seconds  float64
	}
	var blocks []block
	var total float64
	for i, s := range segments {
		if i == 0 || s.breakAt {
			blocks = append(blocks, block{from: i, to: i})
		}
		b := &blocks[len(blocks)-1]
		b.to, b.seconds = i+1, b.seconds+s.seconds
		total += s.seconds
	}
	// Само видео: каталог, на который приходится больше всего времени.
	perDir, mainDir, uses := map[string]float64{}, "", map[string]int{}
	for _, s := range segments {
		perDir[s.dir] += s.seconds
		uses[s.uri]++
		if mainDir == "" || perDir[s.dir] > perDir[mainDir] {
			mainDir = s.dir
		}
	}
	drop := make([]bool, len(segments))
	for i, b := range blocks {
		part := segments[b.from:b.to]
		marked, foreign, repeated, open := 0, 0, 0, 0
		for _, s := range part {
			if adSegment.MatchString(s.uri) {
				marked++
			}
			if s.dir != mainDir {
				foreign++
			}
			if uses[s.uri] > 1 {
				repeated++
			}
			if s.key == "" || strings.Contains(s.key, "METHOD=NONE") {
				open++
			}
		}
		n := len(part)
		if n == len(segments) || b.seconds > 90 || n > 30 {
			continue
		}
		strong := marked == n && perDir[mainDir] > b.seconds && part[0].dir != mainDir
		weak := 0
		if foreign == n {
			weak++
		}
		if repeated == n && n > 1 {
			weak++
		}
		if i > 0 && i+1 < len(blocks) {
			before, after := segments[b.from-1], segments[b.to]
			// Нумерация видео продолжается так, будто вставки нет.
			if before.numbered && after.numbered && before.dir == after.dir && after.number == before.number+1 {
				strong = strong || foreign == n || !part[0].numbered || part[0].number != before.number+1
			}
			encrypted := func(k string) bool { return k != "" && !strings.Contains(k, "METHOD=NONE") }
			if open == n && encrypted(before.key) && encrypted(after.key) {
				strong = true
			}
		}
		if strong || weak >= 2 {
			for j := b.from; j < b.to; j++ {
				drop[j] = true
			}
			cut += b.seconds
		}
	}
	if cut == 0 || cut > total*0.3 {
		return body, 0
	}
	var out strings.Builder
	for _, line := range header {
		out.WriteString(line + "\n")
	}
	lastKey, lastMap, wrote := "", "", false
	for i, s := range segments {
		if drop[i] {
			continue
		}
		if s.breakAt && wrote {
			out.WriteString("#EXT-X-DISCONTINUITY\n")
		}
		// Без IV плеер расшифровывает отрезок по его номеру, а номера после
		// вырезания сдвигаются. Записываем прежний номер явно.
		k := s.key
		if strings.Contains(k, "METHOD=AES-128") && !strings.Contains(k, "IV=") {
			k += fmt.Sprintf(",IV=0x%032x", sequence+i)
		}
		if k != lastKey {
			out.WriteString(k + "\n")
			lastKey = k
		}
		if s.mp != lastMap {
			out.WriteString(s.mp + "\n")
			lastMap = s.mp
		}
		for _, line := range s.lines {
			out.WriteString(line + "\n")
		}
		out.WriteString(s.uri + "\n")
		wrote = true
	}
	out.WriteString("#EXT-X-ENDLIST\n")
	return []byte(out.String()), cut
}
