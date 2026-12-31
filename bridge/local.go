package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	_ "modernc.org/sqlite"
)

type object = map[string]any

func now() string { return time.Now().UTC().Format(time.RFC3339Nano) }

func sha256Sum(b []byte) []byte {
	s := sha256.Sum256(b)
	return s[:]
}

func reply(w http.ResponseWriter, status int, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		log.Print(err)
		status = 500
		b = []byte(`{"error":"encoding response"}`)
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", fmt.Sprint(len(b)))
	w.WriteHeader(status)
	if _, err = w.Write(b); err != nil {
		log.Print(err)
	}
}

func fail(w http.ResponseWriter, code int, msg string) { reply(w, code, object{"error": msg}) }

func result(w http.ResponseWriter, v any, err error) {
	if err != nil {
		log.Print(err)
		fail(w, 500, err.Error())
		return
	}
	reply(w, 200, v)
}

func body(w http.ResponseWriter, r *http.Request) ([]byte, bool) {
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 25<<20))
	if err != nil {
		var size *http.MaxBytesError
		if errors.As(err, &size) {
			fail(w, 413, "payload too large")
		} else {
			fail(w, 400, err.Error())
		}
		return nil, false
	}
	return b, true
}

func clip(s string, n int) string {
	if r := []rune(s); len(r) > n {
		return string(r[:n])
	}
	return s
}

type local struct {
	db     *sql.DB
	dbPath string
	desk   string
	deskMu sync.Mutex
}

func openRO(path string) (*sql.DB, error) {
	u := url.URL{Scheme: "file", Path: path, RawQuery: "mode=ro&_pragma=busy_timeout(5000)"}
	return sql.Open("sqlite", u.String())
}

// openOptionalRO returns nil cleanly when the optional ctx store is not installed.
func openOptionalRO(path string) *sql.DB {
	if strings.TrimSpace(path) == "" {
		return nil
	}
	if _, err := os.Stat(path); err != nil {
		return nil
	}
	db, err := openRO(path)
	if err != nil {
		log.Printf("optional ctx store unavailable (%s): %v", path, err)
		return nil
	}
	return db
}

func (l *local) query(ctx context.Context, q string, args ...any) ([]object, error) {
	if l.db == nil {
		return []object{}, nil
	}
	rows, err := l.db.QueryContext(ctx, q, args...)
	if err != nil {
		return nil, fmt.Errorf("ctx query: %w", err)
	}
	defer rows.Close()
	cols, err := rows.Columns()
	if err != nil {
		return nil, err
	}
	out := []object{}
	for rows.Next() {
		values := make([]any, len(cols))
		dest := make([]any, len(cols))
		for i := range cols {
			dest[i] = &values[i]
		}
		if err := rows.Scan(dest...); err != nil {
			return nil, err
		}
		row := object{}
		for i, k := range cols {
			row[k] = values[i]
		}
		out = append(out, row)
	}
	return out, rows.Err()
}

var docName = regexp.MustCompile(`^[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*$`)
var docPatterns = []*regexp.Regexp{
	regexp.MustCompile(`\bctx doc(?: show)?\s+([A-Za-z0-9][A-Za-z0-9._/-]+)`),
	regexp.MustCompile(`\b([A-Za-z0-9]+(?:-[A-Za-z0-9]+)*-design)\b`),
}

func refs(text string, known map[string]bool) []string {
	names := []string{}
	for _, p := range docPatterns {
		for _, m := range p.FindAllStringSubmatch(text, -1) {
			if (known == nil || known[m[1]]) && !slices.Contains(names, m[1]) {
				names = append(names, m[1])
			}
		}
	}
	return names
}

func (l *local) waiting(ctx context.Context) ([]object, error) {
	rows, _, err := l.questions(ctx)
	return rows, err
}

func (l *local) questions(ctx context.Context) ([]object, map[string]bool, error) {
	if l.db == nil {
		return []object{}, map[string]bool{}, nil
	}
	docs, err := l.query(ctx, "SELECT DISTINCT name FROM docs")
	if err != nil {
		return []object{}, map[string]bool{}, nil
	}
	known := map[string]bool{}
	for _, d := range docs {
		known[fmt.Sprint(d["name"])] = true
	}
	rows, err := l.query(ctx, `SELECT q.id AS question_id,q.todo,coalesce(q.question,'') AS question,
 coalesce(q.recommendation,'') AS recommendation,q.at AS asked_at,q.updated_at,t.title,
 coalesce(nullif(t.saga,''),'general') AS saga,t.priority,
 coalesce(nullif(t.place,''),q.asked_by,'') AS owner,
 coalesce(nullif(q.asked_by,''),t.terminal,'') AS terminal
 FROM questions q JOIN todos t ON t.id=q.todo
 WHERE q.answer='' AND t.deleted=0 AND coalesce(t.done_at,'')=''
 ORDER BY CASE t.priority WHEN 'critical' THEN 0 WHEN 'core' THEN 1 ELSE 2 END,q.updated_at DESC`)
	if err != nil {
		return []object{}, known, nil
	}
	for _, r := range rows {
		t := fmt.Sprint(r["terminal"])
		r["terminal"] = t[strings.LastIndex(t, "/")+1:]
		r["linked_docs"] = refs(fmt.Sprint(r["question"]), known)
	}
	return rows, known, nil
}

func (l *local) signals() ([]json.RawMessage, error) {
	l.deskMu.Lock()
	defer l.deskMu.Unlock()
	items := []json.RawMessage{}
	f, err := os.Open(l.desk)
	if errors.Is(err, os.ErrNotExist) {
		return items, nil
	}
	if err != nil {
		return nil, err
	}
	defer f.Close()
	s := bufio.NewScanner(f)
	for s.Scan() {
		if !json.Valid(s.Bytes()) {
			log.Print("invalid desk signal record")
			continue
		}
		items = append(items, slices.Clone(s.Bytes()))
		if len(items) > 50 {
			items = items[1:]
		}
	}
	return items, s.Err()
}

func (l *local) api(mux *http.ServeMux) {
	for _, prefix := range []string{"/", "/api/"} {
		mux.HandleFunc("GET "+prefix+"waiting", func(w http.ResponseWriter, r *http.Request) {
			items, err := l.waiting(r.Context())
			if err != nil {
				result(w, nil, err)
				return
			}
			signals, err := l.signals()
			if err != nil {
				result(w, nil, err)
				return
			}
			reply(w, 200, object{"at": now(), "items": items, "desk_signals": signals})
		})
		mux.HandleFunc("GET "+prefix+"docs", func(w http.ResponseWriter, r *http.Request) {
			if l.db == nil {
				reply(w, 200, object{"docs": []object{}})
				return
			}
			rows, err := l.query(r.Context(), `SELECT d.name,d.id,d.at,length(d.body) AS size FROM docs d
 JOIN (SELECT name,max(id) AS id FROM docs GROUP BY name) latest
 ON d.name=latest.name AND d.id=latest.id ORDER BY d.at DESC LIMIT 60`)
			if err != nil {
				result(w, nil, err)
				return
			}
			reply(w, 200, object{"docs": rows})
		})
		mux.HandleFunc("GET "+prefix+"doc", func(w http.ResponseWriter, r *http.Request) {
			if l.db == nil {
				fail(w, 404, "docs not enabled on this machine")
				return
			}
			name := strings.TrimSpace(r.URL.Query().Get("name"))
			if !docName.MatchString(name) {
				fail(w, 400, "invalid doc name")
				return
			}
			rows, err := l.query(r.Context(), "SELECT name,id,at,body FROM docs WHERE name=? ORDER BY id DESC LIMIT 1", name)
			if err != nil {
				result(w, nil, err)
				return
			}
			if len(rows) == 0 {
				fail(w, 404, "doc not found")
				return
			}
			reply(w, 200, rows[0])
		})
		mux.HandleFunc("POST "+prefix+"desk-signal", func(w http.ResponseWriter, r *http.Request) {
			raw, ok := body(w, r)
			if !ok {
				return
			}
			var in struct{ Todo, Question, Doc, Terminal, Reason string }
			in.Reason = "Needs desktop review"
			if err := json.Unmarshal(raw, &in); err != nil {
				fail(w, 400, "invalid JSON")
				return
			}
			if in.Question == "" {
				var q struct {
					ID string `json:"question_id"`
				}
				_ = json.Unmarshal(raw, &q)
				in.Question = q.ID
			}
			item := object{"at": now(), "todo": clip(in.Todo, 80), "question_id": clip(in.Question, 80),
				"doc": clip(in.Doc, 120), "terminal": clip(in.Terminal, 40), "reason": clip(in.Reason, 400)}
			line, err := json.Marshal(item)
			if err != nil {
				result(w, nil, err)
				return
			}
			l.deskMu.Lock()
			if err := os.MkdirAll(filepath.Dir(l.desk), 0700); err != nil {
				l.deskMu.Unlock()
				result(w, nil, err)
				return
			}
			f, err := os.OpenFile(l.desk, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
			if err == nil {
				_, err = f.Write(append(line, '\n'))
				err = errors.Join(err, f.Close())
			}
			l.deskMu.Unlock()
			if err != nil {
				result(w, nil, err)
				return
			}
			reply(w, 200, object{"ok": true, "signal": item})
		})
	}
}
