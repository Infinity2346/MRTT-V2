package main

import (
	"bytes"
	"compress/gzip"
	"io"
	"net/http"
	"strings"
	"sync"
)

const gzipMinBytes = 256

var gzipWriterPool = sync.Pool{
	New: func() any {
		w, _ := gzip.NewWriterLevel(io.Discard, gzip.BestSpeed)
		return w
	},
}

type gzipResponseWriter struct {
	http.ResponseWriter
	status      int
	wroteHeader bool
	buf         bytes.Buffer
}

func (g *gzipResponseWriter) Unwrap() http.ResponseWriter {
	return g.ResponseWriter
}

func (g *gzipResponseWriter) WriteHeader(code int) {
	if g.wroteHeader {
		return
	}
	g.status = code
	g.wroteHeader = true
}

func (g *gzipResponseWriter) Write(p []byte) (int, error) {
	if !g.wroteHeader {
		g.status = http.StatusOK
		g.wroteHeader = true
	}
	return g.buf.Write(p)
}

func (g *gzipResponseWriter) finish() {
	data := g.buf.Bytes()
	status := g.status
	if status == 0 {
		status = http.StatusOK
	}
	// Skip compression for tiny responses or when the handler already encoded the body.
	if len(data) < gzipMinBytes || g.Header().Get("Content-Encoding") != "" {
		g.ResponseWriter.WriteHeader(status)
		if len(data) > 0 {
			_, _ = g.ResponseWriter.Write(data)
		}
		return
	}
	var compressed bytes.Buffer
	gz := gzipWriterPool.Get().(*gzip.Writer)
	gz.Reset(&compressed)
	_, wErr := gz.Write(data)
	cErr := gz.Close()
	gzipWriterPool.Put(gz)

	if wErr != nil || cErr != nil || compressed.Len() >= len(data) {
		g.ResponseWriter.WriteHeader(status)
		_, _ = g.ResponseWriter.Write(data)
		return
	}
	h := g.ResponseWriter.Header()
	h.Del("Content-Length")
	h.Set("Content-Encoding", "gzip")
	h.Add("Vary", "Accept-Encoding")
	g.ResponseWriter.WriteHeader(status)
	_, _ = g.ResponseWriter.Write(compressed.Bytes())
}

// withGzipCompression transparently compresses HTTP responses (>= 256 B) with gzip
// whenever the client advertises Accept-Encoding: gzip (OkHttp and Go http.Client
// both support this automatically), shrinking JSON/log traffic by 3x-12x.
func withGzipCompression(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.EqualFold(r.Header.Get("Content-Encoding"), "gzip") && r.Body != nil {
			gzr, err := gzip.NewReader(r.Body)
			if err != nil {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			defer gzr.Close()
			r.Body = gzr
		}
		if !strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
			next.ServeHTTP(w, r)
			return
		}
		grw := &gzipResponseWriter{ResponseWriter: w}
		next.ServeHTTP(grw, r)
		grw.finish()
	})
}
