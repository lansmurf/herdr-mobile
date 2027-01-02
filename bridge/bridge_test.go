package main

import (
	"bufio"
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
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
	if id1.MachineID != id2.MachineID || id1.Token != id2.Token || id1.CertSHA256 != id2.CertSHA256 || id1.IrohID != id2.IrohID {
		t.Fatalf("identity not stable across reloads")
	}
	if len(id1.CertSHA256) != 64 {
		t.Fatalf("expected 64-char sha256 hex, got %d", len(id1.CertSHA256))
	}
	if len(id1.IrohID) != 64 {
		t.Fatalf("expected 64-char iroh id hex, got %d", len(id1.IrohID))
	}

	uri := buildPairingURI(id1, []string{"https://192.168.1.10:8444", "iroh://" + id1.IrohID, "https://studio.tail.ts.net:8443"})
	parsed, err := url.Parse(uri)
	if err != nil {
		t.Fatalf("parse uri: %v", err)
	}
	if parsed.Scheme != "herdr" || parsed.Host != "pair" {
		t.Fatalf("unexpected scheme/host: %s", uri)
	}
	q := parsed.Query()
	if q.Get("id") != id1.MachineID || q.Get("t") != id1.Token || q.Get("p") != id1.CertSHA256 || len(q["u"]) != 3 {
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

func TestSpaceHandlersValidationAndDedup(t *testing.T) {
	dir := t.TempDir()
	logFile := filepath.Join(dir, "app.log")
	fakeApp := filepath.Join(dir, "fake-app")
	script := "#!/bin/sh\n" +
		"if [ \"$1\" = \"ls\" ]; then\n" +
		"  printf '{\"spaces\":[{\"id\":\"s1\",\"name\":\"work\",\"folder\":\"/tmp/work\"}]}'\n" +
		"  exit 0\n" +
		"fi\n" +
		"printf '%s\\n' \"$*\" >> " + logFile + "\n" +
		"printf '{\"id\":\"s1\",\"name\":\"work\"}'\n"
	if err := os.WriteFile(fakeApp, []byte(script), 0755); err != nil {
		t.Fatal(err)
	}
	fakeHC := filepath.Join(dir, "fake-hc")
	hcScript := "#!/bin/sh\n" +
		"printf '{\"machines\":[{\"name\":\"box-b\",\"state\":\"connected\"},{\"name\":\"box-off\",\"state\":\"offline\"},{\"name\":\"box-a\",\"state\":\"connected\"}]}'\n"
	if err := os.WriteFile(fakeHC, []byte(hcScript), 0755); err != nil {
		t.Fatal(err)
	}

	m := &mac{app: fakeApp, hc: fakeHC}
	if got, err := m.hcMachines(context.Background()); err != nil || !slices.Equal(got, []string{"box-a", "box-b"}) {
		t.Fatalf("hcMachines got %v, error %v", got, err)
	}

	for _, tc := range []struct {
		name    string
		handler http.HandlerFunc
		body    string
	}{
		{"create empty name", m.createSpaceHandler, `{"name":"  "}`},
		{"create bad json", m.createSpaceHandler, `{`},
		{"rename missing id", m.renameSpaceHandler, `{"name":"next"}`},
		{"rename missing name", m.renameSpaceHandler, `{"id":"s1","name":""}`},
		{"close missing id", m.closeSpaceHandler, `{"confirmed":true}`},
		{"close unconfirmed", m.closeSpaceHandler, `{"id":"s1","confirmed":false}`},
	} {
		rec := httptest.NewRecorder()
		req := httptest.NewRequest("POST", "/api/spaces", strings.NewReader(tc.body))
		tc.handler(rec, req)
		if rec.Code != 400 {
			t.Fatalf("%s: expected 400, got %d (%s)", tc.name, rec.Code, rec.Body.String())
		}
	}

	body := `{"turn_id":"t-space-1","name":"work","folder":"/tmp/work"}`
	for i := range 2 {
		rec := httptest.NewRecorder()
		req := httptest.NewRequest("POST", "/api/spaces", strings.NewReader(body))
		m.createSpaceHandler(rec, req)
		if rec.Code != 200 {
			t.Fatalf("create %d: got %d (%s)", i, rec.Code, rec.Body.String())
		}
		var resp map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
			t.Fatal(err)
		}
		if wantDedup := i == 1; resp["deduplicated"] != wantDedup {
			t.Fatalf("create %d: deduplicated=%v, want %v", i, resp["deduplicated"], wantDedup)
		}
	}

	logged, err := os.ReadFile(logFile)
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSpace(string(logged)), "\n")
	if len(lines) != 1 || !strings.Contains(lines[0], `"machine":""`) || !strings.Contains(lines[0], `"focus":false`) {
		t.Fatalf("unexpected space.new calls: %q", string(logged))
	}
	if got := m.snapshot().spaces; len(got) != 1 || got[0].ID != "s1" {
		t.Fatalf("expected reloaded layout, got %+v", got)
	}
}

func TestCompactStreamCaptureChange(t *testing.T) {
	check := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	db, err := sql.Open("sqlite", filepath.Join(t.TempDir(), "board.db"))
	check(err)
	defer func() { check(db.Close()) }()
	_, err = db.Exec(`CREATE TABLE captures(id, url, raw_text, note, author, title, summary, area, kind, tags, media, status, at, archived);
        INSERT INTO captures(id, archived) VALUES ('first',0)`)
	check(err)
	m := &mac{local: &local{db: db}, id: &identity{}}
	m.state.spaces = []layoutSpace{{ID: "work"}}
	srv := httptest.NewServer(compressResponses(http.HandlerFunc(m.events)))
	defer srv.Close()
	client := &http.Client{Timeout: 5 * time.Second}
	resp, err := client.Get(srv.URL + "/api/events?compact=1&shelf=captures")
	check(err)
	defer func() { check(resp.Body.Close()) }()
	reader := bufio.NewReader(resp.Body)
	frame := func(name string) string {
		t.Helper()
		event, err := reader.ReadString('\n')
		check(err)
		data, err := reader.ReadString('\n')
		check(err)
		end, err := reader.ReadString('\n')
		check(err)
		if event != "event: "+name+"\n" || end != "\n" || strings.Contains(data, `"error":`) || !json.Valid([]byte(strings.TrimPrefix(data, "data: "))) {
			t.Fatalf("invalid %s frame: %s%s%s", name, event, data, end)
		}
		return data
	}
	if got := frame("spaces"); !resp.Uncompressed || !strings.Contains(got, `"name":"work"`) || strings.Contains(got, `"tabs":`) {
		t.Fatalf("expected compressed compact spaces, got %s", got)
	}
	frame("shelf")
	_, err = db.Exec(`UPDATE captures SET summary='ready'`)
	check(err)
	m.hub.boardsChanged("")
	frame("shelf")
}
