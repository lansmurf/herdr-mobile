package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// proxyBridge mirrors an upstream Herdr bridge (for example, an always-on server
// caching a sleeping laptop's spaces and relaying requests when the laptop is awake).
type proxyBridge struct {
	*local
	id        *identity
	iroh      *bool
	upstream  string
	token     string
	cacheFile string
	client    *http.Client
	hub       hub
	cacheMu   sync.Mutex
}

func (p *proxyBridge) request(ctx context.Context, method, path, query string, headers http.Header, raw []byte) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, p.upstream+path, bytes.NewReader(raw))
	if err != nil {
		return nil, err
	}
	req.URL.RawQuery = query
	if p.token != "" {
		req.Header.Set("Authorization", "Bearer "+p.token)
	}
	if headers != nil {
		for _, k := range []string{"Content-Type", "X-Turn-Id"} {
			if v := headers.Get(k); v != "" {
				req.Header.Set(k, v)
			}
		}
	}
	return p.client.Do(req)
}

func (p *proxyBridge) cache(raw []byte) {
	var parsed map[string]any
	if json.Unmarshal(raw, &parsed) != nil || parsed["online"] != true {
		return
	}
	p.cacheMu.Lock()
	defer p.cacheMu.Unlock()
	if err := os.MkdirAll(filepath.Dir(p.cacheFile), 0700); err != nil {
		log.Printf("cache spaces: %v", err)
		return
	}
	f, err := os.CreateTemp(filepath.Dir(p.cacheFile), ".spaces-*")
	if err != nil {
		log.Printf("cache spaces: %v", err)
		return
	}
	_, err = f.Write(raw)
	err = errors.Join(err, f.Sync(), f.Close())
	if err == nil {
		err = os.Rename(f.Name(), p.cacheFile)
	}
	if err != nil {
		log.Printf("cache spaces: %v", errors.Join(err, os.Remove(f.Name())))
	}
}

func (p *proxyBridge) offline(ctx context.Context, reason string, compact bool) (object, error) {
	waiting, err := p.waiting(ctx)
	if err != nil {
		return nil, err
	}
	var cached struct {
		At     string                       `json:"at"`
		Peers  json.RawMessage              `json:"peers"`
		Spaces []map[string]json.RawMessage `json:"spaces"`
	}
	cached.Peers, cached.Spaces = json.RawMessage("[]"), []map[string]json.RawMessage{}
	if b, err := os.ReadFile(p.cacheFile); err == nil {
		if err := json.Unmarshal(b, &cached); err != nil {
			return nil, fmt.Errorf("parse cached spaces: %w", err)
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("read cached spaces: %w", err)
	}
	// Keep the original complete frame on disk. Restore nested tabs in layout
	// order only when a legacy reader asks for a compact snapshot.
	var byTerm map[string]json.RawMessage
	for _, sp := range cached.Spaces {
		if compact {
			delete(sp, "tabs")
		} else if sp["tabs"] == nil {
			if byTerm == nil {
				var peers []json.RawMessage
				if err := json.Unmarshal(cached.Peers, &peers); err != nil {
					return nil, err
				}
				byTerm = make(map[string]json.RawMessage, len(peers))
				for _, raw := range peers {
					var peer struct{ Terminal string }
					if err := json.Unmarshal(raw, &peer); err != nil {
						return nil, err
					}
					byTerm[peer.Terminal] = raw
				}
			}
			var order []string
			if raw := sp["tab_order"]; raw != nil {
				if err := json.Unmarshal(raw, &order); err != nil {
					return nil, err
				}
			}
			tabs := make([]json.RawMessage, 0, len(order))
			for _, term := range order {
				tab, ok := byTerm[term]
				if !ok {
					return nil, fmt.Errorf("missing cached tab %s", term)
				}
				tabs = append(tabs, tab)
			}
			raw, err := json.Marshal(tabs)
			if err != nil {
				return nil, err
			}
			sp["tabs"] = raw
		}
		delete(sp, "tab_order")
	}
	return object{
		"host":           p.id.Name,
		"online":         false,
		"offline_reason": reason,
		"at":             first(cached.At, now()),
		"waiting":        waiting,
		"peers":          cached.Peers,
		"spaces":         cached.Spaces,
	}, nil
}

func (p *proxyBridge) proxy(w http.ResponseWriter, r *http.Request) {
	path := strings.TrimPrefix(r.URL.Path, "/api")
	method := "GET"
	timeout := 8 * time.Second
	switch path {
	case "/spaces":
		if r.Method == "POST" {
			timeout = 20 * time.Second
		} else {
			timeout = 5 * time.Second
		}
	case "/spaces/rename", "/spaces/close":
		timeout = 20 * time.Second
	case "/send":
		timeout = 20 * time.Second
	case "/peers":
		timeout = 25 * time.Second
	case "/upload":
		timeout = 45 * time.Second
	}
	a := strings.TrimSpace(r.URL.Query().Get("terminal"))
	if path == "/transcript" && !validTerm.MatchString(a) {
		fail(w, 400, "invalid terminal")
		return
	}
	var raw []byte
	if r.Method == "POST" {
		method = "POST"
		var ok bool
		raw, ok = body(w, r)
		if !ok {
			return
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), timeout)
	defer cancel()
	resp, err := p.request(ctx, method, path, r.URL.RawQuery, r.Header, raw)
	var data []byte
	if err == nil {
		defer resp.Body.Close()
		data, err = io.ReadAll(resp.Body)
		if err == nil && !json.Valid(data) {
			err = fmt.Errorf("invalid response from upstream: %s", resp.Status)
		}
		if path == "/spaces" && r.Method == "GET" && resp.StatusCode != 200 {
			err = fmt.Errorf("upstream: %s", resp.Status)
		}
	}
	if err != nil {
		if path == "/spaces" && r.Method == "GET" {
			data, e := p.offline(r.Context(), err.Error(), r.URL.Query().Get("compact") == "1")
			result(w, data, e)
			return
		}
		out := object{"error": "upstream unreachable: " + err.Error()}
		if path == "/transcript" {
			out["terminal"] = a
		}
		reply(w, 503, out)
		return
	}
	if path == "/spaces" && r.Method == "GET" {
		p.cache(data)
	}
	reply(w, resp.StatusCode, json.RawMessage(data))
}

func (p *proxyBridge) api(m *http.ServeMux) {
	for _, prefix := range []string{"/", "/api/"} {
		m.HandleFunc("GET "+prefix+"health", func(w http.ResponseWriter, r *http.Request) {
			irohOn := p.iroh != nil && *p.iroh
			irohID := ""
			if irohOn && p.id != nil {
				irohID = p.id.IrohID
			}
			reply(w, 200, object{
				"ok":         true,
				"machine_id": p.id.MachineID,
				"host":       p.id.Name,
				"mode":       "proxy",
				"quic":       true,
				"iroh":       irohOn,
				"iroh_id":    irohID,
				"ctx":        p.db != nil,
			})
		})
	}
	for _, route := range []string{
		"GET /api/spaces", "POST /api/spaces", "POST /api/spaces/rename", "POST /api/spaces/close",
		"GET /api/transcript", "GET /api/tail",
		"POST /api/send", "POST /api/upload", "POST /api/peers", "POST /api/seen",
	} {
		m.HandleFunc(route, p.proxy)
	}
	m.HandleFunc("GET /api/events", p.events)
}
