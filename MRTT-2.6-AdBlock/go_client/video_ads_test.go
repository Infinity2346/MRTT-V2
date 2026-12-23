package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
)

func movie(from, to int, dir string) string {
	var b strings.Builder
	for i := from; i <= to; i++ {
		fmt.Fprintf(&b, "#EXTINF:10.0,\n%s/seg-%d.ts\n", dir, i)
	}
	return b.String()
}

func TestPlaylistAdsAreCut(t *testing.T) {
	head := "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n"
	ad := "#EXT-X-DISCONTINUITY\n#EXTINF:5,\n/promo/x1.ts\n#EXTINF:5,\n/promo/x2.ts\n#EXT-X-DISCONTINUITY\n"
	body := head + movie(1, 10, "/video") + ad + movie(11, 20, "/video") + "#EXT-X-ENDLIST\n"
	out, cut := cutPlaylistAds([]byte(body))
	if cut != 10 || strings.Contains(string(out), "/promo/") || strings.Count(string(out), "#EXTINF") != 20 {
		t.Fatalf("вырезано %.0f с:\n%s", cut, out)
	}
	// Отрезок 11 был тринадцатым по счёту: его номер для расшифровки 5+12.
	if !strings.Contains(string(out), fmt.Sprintf("IV=0x%032x\n#EXTINF:10.0,\n/video/seg-11.ts", 17)) &&
		!strings.Contains(string(out), fmt.Sprintf("IV=0x%032x\n", 17)) {
		t.Fatalf("номер отрезка для расшифровки потерян:\n%s", out)
	}
	if !strings.HasSuffix(string(out), "#EXT-X-ENDLIST\n") || !strings.HasPrefix(string(out), "#EXTM3U\n") {
		t.Fatal("испорчены границы списка")
	}
}

func TestPlaylistsWithoutAdsStay(t *testing.T) {
	for name, body := range map[string]string{
		"обычный": "#EXTM3U\n" + movie(1, 30, "/v") + "#EXT-X-ENDLIST\n",
		"прямой эфир": "#EXTM3U\n" + movie(1, 5, "/v") +
			"#EXT-X-DISCONTINUITY\n#EXTINF:5,\n/ads/1.ts\n#EXT-X-DISCONTINUITY\n" + movie(6, 9, "/v"),
		"главный":        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n720.m3u8\n#EXT-X-ENDLIST\n",
		"части фильма":   "#EXTM3U\n" + movie(1, 9, "/v") + "#EXT-X-DISCONTINUITY\n" + movie(10, 18, "/v") + "#EXT-X-DISCONTINUITY\n" + movie(19, 30, "/v") + "#EXT-X-ENDLIST\n",
		"слишком много":  "#EXTM3U\n" + movie(1, 3, "/v") + "#EXT-X-DISCONTINUITY\n" + movie(1, 4, "/ads") + "#EXT-X-DISCONTINUITY\n" + movie(4, 6, "/v") + "#EXT-X-ENDLIST\n",
		"заставка своя":  "#EXTM3U\n#EXTINF:5,\n/intro/a.ts\n#EXT-X-DISCONTINUITY\n" + movie(1, 30, "/v") + "#EXT-X-ENDLIST\n",
		"вообще не m3u8": "hello",
	} {
		if out, cut := cutPlaylistAds([]byte(body)); cut != 0 || string(out) != body {
			t.Errorf("%s: список изменён (%.0f с)", name, cut)
		}
	}
}

func TestPlayerPageLosesAds(t *testing.T) {
	page := `<script src="//pagead2.googlesyndication.com/x.js"></script><script src="/assets/js/app.player.js"></script>` +
		`<ins class="adsbygoogle"></ins><script>playerSettings.forceAdvertCount = 2;</script>`
	out := string(cleanPlayerPage([]byte(page)))
	if strings.Contains(out, "googlesyndication") || strings.Contains(out, "<ins") ||
		!strings.Contains(out, "forceAdvertCount = 0") || !strings.Contains(out, "app.player.js") {
		t.Fatal(out)
	}
}

func TestVideoCAWorksOnlyForPlayer(t *testing.T) {
	dir := t.TempDir()
	ca, key, err := ensureVideoCA(dir)
	if err != nil {
		t.Fatal(err)
	}
	again, _, err := ensureVideoCA(dir)
	if err != nil || !again.Equal(ca) {
		t.Fatal("сертификат не сохранился")
	}
	v := newVideoAdProxy()
	v.ca, v.caKey = ca, key
	roots := x509.NewCertPool()
	roots.AddCert(ca)
	leaf, err := v.leaf("cloud.kodik-storage.com")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := leaf.Leaf.Verify(x509.VerifyOptions{Roots: roots, DNSName: "cloud.kodik-storage.com"}); err != nil {
		t.Fatal(err)
	}
	if _, err := v.leaf("online.sberbank.ru"); err == nil {
		t.Fatal("выдан сертификат на чужой сайт")
	}
}

type roundTrip func(*http.Request) (*http.Response, error)

func (f roundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// Полный путь: приложение → наш HTTPS → ответ плеера уже без рекламы.
func TestVideoProxyReplacesVAST(t *testing.T) {
	ca, key, err := ensureVideoCA(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	v := newVideoAdProxy()
	v.ca, v.caKey = ca, key
	v.upstream = roundTrip(func(r *http.Request) (*http.Response, error) {
		if r.URL.Scheme != "https" || r.URL.Host != "kodik.info" {
			t.Errorf("запрос ушёл на %s", r.URL)
		}
		body := `<?xml version="1.0"?><VAST version="3.0"><Ad id="1"></Ad></VAST>`
		return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": {"text/xml"}}, Body: io.NopCloser(strings.NewReader(body)), Request: r}, nil
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	v.serve(ctx)
	roots := x509.NewCertPool()
	roots.AddCert(ca)
	client := &http.Client{Transport: &http.Transport{
		DialContext: func(context.Context, string, string) (net.Conn, error) {
			app, ours := net.Pipe()
			v.secure.push(ours)
			return app, nil
		},
		TLSClientConfig: &tls.Config{RootCAs: roots},
	}}
	resp, err := client.Get("https://kodik.info/vast.xml")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if body, _ := io.ReadAll(resp.Body); string(body) != emptyVAST {
		t.Fatalf("%s", body)
	}
}
