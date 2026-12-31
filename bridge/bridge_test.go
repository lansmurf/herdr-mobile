package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

func TestIdentityAndCertPinStable(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("HERDR_MOBILE_CONFIG", dir)

	id1, err := loadIdentity(dir, "studio")
	if err != nil {
		t.Fatalf("loadIdentity 1: %v", err)
	}
	id2, err := loadIdentity(dir, "studio")
	if err != nil {
		t.Fatalf("loadIdentity 2: %v", err)
	}
	if id1.MachineID != id2.MachineID || id1.Token != id2.Token || id1.CertSHA256 != id2.CertSHA256 {
		t.Fatalf("identity not stable across reloads")
	}
	if len(id1.CertSHA256) != 64 {
		t.Fatalf("expected 64-char sha256 hex, got %d", len(id1.CertSHA256))
	}

	uri := buildPairingURI(id1, []string{"https://192.168.1.10:8444", "https://studio.tail.ts.net:8443"})
	parsed, err := url.Parse(uri)
	if err != nil {
		t.Fatalf("parse uri: %v", err)
	}
	if parsed.Scheme != "herdr" || parsed.Host != "pair" {
		t.Fatalf("unexpected scheme/host: %s", uri)
	}
	q := parsed.Query()
	if q.Get("id") != id1.MachineID || q.Get("t") != id1.Token || q.Get("p") != id1.CertSHA256 || len(q["u"]) != 2 {
		t.Fatalf("pairing query mismatch: %v", q)
	}
}

func TestBearerAuth(t *testing.T) {
	okHandler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reply(w, 200, object{"ok": true})
	})
	h := bearerAuth("secret-token", true, okHandler)

	req := httptest.NewRequest("GET", "/api/health", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 401 {
		t.Fatalf("expected 401 without token, got %d", rec.Code)
	}

	req = httptest.NewRequest("GET", "/api/health", nil)
	req.Header.Set("Authorization", "Bearer secret-token")
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Code != 200 {
		t.Fatalf("expected 200 with valid token, got %d", rec.Code)
	}
}

func TestOptionalCtxStore(t *testing.T) {
	l := &local{db: openOptionalRO("/nonexistent/boards.db")}
	if l.db != nil {
		t.Fatalf("expected nil db for nonexistent path")
	}
	q, docs, err := l.questions(context.Background())
	if err != nil || len(q) != 0 || len(docs) != 0 {
		t.Fatalf("expected empty ctx results when db is nil, got %v %v %v", q, docs, err)
	}
}

func TestSlugifyPeer(t *testing.T) {
	if got := slugifyPeer("  Pricing V2! ", "", "neon"); got != "pricing-v2" {
		t.Fatalf("got %q", got)
	}
	if got := slugifyPeer("", "Fix login redirect loop on mobile", "astra"); got != "fix-login-redirect" {
		t.Fatalf("got %q", got)
	}
	if got := slugifyPeer("", "", "claude"); got != "claude" {
		t.Fatalf("got %q", got)
	}
}
