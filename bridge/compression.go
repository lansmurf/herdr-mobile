package main

import (
	"compress/gzip"
	"log"
	"net/http"
	"strconv"
	"strings"
)

func acceptsGzip(h http.Header) bool {
	wildcard := false
	for _, item := range strings.Split(strings.Join(h.Values("Accept-Encoding"), ","), ",") {
		name, option, hasQuality := strings.Cut(item, ";")
		allowed := true
		if hasQuality {
			key, value, _ := strings.Cut(option, "=")
			q, err := strconv.ParseFloat(strings.TrimSpace(value), 64)
			allowed = strings.EqualFold(strings.TrimSpace(key), "q") && err == nil && q > 0 && q <= 1
		}
		switch strings.ToLower(strings.TrimSpace(name)) {
		case "gzip":
			return allowed
		case "*":
			wildcard = allowed
		}
	}
	return wildcard
}

type compressedResponse struct {
	http.ResponseWriter
	gzip *gzip.Writer
}

func (w *compressedResponse) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *compressedResponse) WriteHeader(status int) {
	h := w.Header()
	size, _ := strconv.Atoi(h.Get("Content-Length"))
	if w.gzip == nil && (h.Get("Content-Type") == "text/event-stream" ||
		size >= 1024 && strings.HasPrefix(h.Get("Content-Type"), "application/json")) {
		h.Del("Content-Length")
		h.Set("Content-Encoding", "gzip")
		w.gzip = gzip.NewWriter(w.ResponseWriter)
	}
	w.ResponseWriter.WriteHeader(status)
}

func (w *compressedResponse) Write(b []byte) (int, error) {
	if w.gzip != nil {
		return w.gzip.Write(b)
	}
	return w.ResponseWriter.Write(b)
}

func (w *compressedResponse) FlushError() error {
	if w.gzip != nil {
		if err := w.gzip.Flush(); err != nil {
			return err
		}
	}
	return http.NewResponseController(w.ResponseWriter).Flush()
}

func compressResponses(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Add("Vary", "Accept-Encoding")
		if r.Method == "HEAD" || r.Header.Get("Range") != "" || !acceptsGzip(r.Header) {
			next.ServeHTTP(w, r)
			return
		}
		out := &compressedResponse{ResponseWriter: w}
		next.ServeHTTP(out, r)
		if out.gzip != nil {
			if err := out.gzip.Close(); err != nil {
				log.Printf("gzip response: %v", err)
			}
		}
	})
}
