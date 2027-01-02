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
	"reflect"
	"strings"
	"time"
)

const keepalive = 15 * time.Second

type stream struct {
	w       http.ResponseWriter
	control *http.ResponseController
}

func start(w http.ResponseWriter, r *http.Request) (stream, string, bool) {
	a := strings.TrimSpace(r.URL.Query().Get("terminal"))
	if a != "" && !validTerm.MatchString(a) {
		fail(w, 400, "invalid terminal")
		return stream{}, "", false
	}
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(200)
	if r.Method == "HEAD" {
		return stream{}, "", false
	}
	s := stream{w, http.NewResponseController(w)}
	return s, a, s.write(nil) == nil
}

func (s stream) write(b []byte) error {
	if err := s.control.SetWriteDeadline(time.Now().Add(10 * time.Second)); err != nil && !errors.Is(err, http.ErrNotSupported) {
		return err
	}
	defer s.control.SetWriteDeadline(time.Time{})
	if _, err := s.w.Write(b); err != nil {
		return err
	}
	return s.control.Flush()
}

func (s stream) event(name string, value any) error {
	b, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return s.write(fmt.Appendf(nil, "event: %s\ndata: %s\n\n", name, b))
}

func (s stream) failure(err error) error {
	log.Print(err)
	return s.event("error", object{"error": err.Error()})
}

func (m *mac) events(w http.ResponseWriter, r *http.Request) {
	s, a, ok := start(w, r)
	if !ok {
		return
	}
	ctx := r.Context()
	sub, unsubscribe := m.hub.subscribe(a)
	defer unsubscribe()
	compact := r.URL.Query().Get("compact") == "1"
	var lastSpaces, lastTranscript object
	// Database writes can leave the peer tree identical. Only inspect the
	// visible shelf, and compare its contents independently of spaces.
	var loadShelf func(context.Context) (object, error)
	shelf := r.URL.Query().Get("shelf")
	switch shelf {
	case "tasks":
		loadShelf = m.tasksPayload
	case "captures":
		loadShelf = m.capturesPayload
	}
	var lastShelf object
	var lastLive taskLive
	var lastVersion uint64
	checkShelf := func() error {
		if loadShelf == nil {
			return nil
		}
		version := m.hub.boardVersion.Load()
		var live taskLive
		if shelf == "tasks" {
			live = m.snapshot().taskLive()
		}
		if lastShelf != nil && version == lastVersion && reflect.DeepEqual(live, lastLive) {
			return nil
		}
		board, err := loadShelf(ctx)
		if err != nil {
			log.Print(err)
			lastShelf = nil
			return s.event("shelf", object{"error": err.Error()})
		}
		lastVersion, lastLive = version, live
		delete(board, "at")
		if reflect.DeepEqual(lastShelf, board) {
			return nil
		}
		lastShelf = board
		return s.event("shelf", object{})
	}
	send := func(name string) error {
		var data object
		var err error
		if name == "spaces" {
			data, err = m.spaces(ctx, compact)
		} else {
			data, err = m.transcript(ctx, a, 60)
		}
		if err != nil {
			return s.failure(err)
		}
		if name == "spaces" {
			if loadShelf != nil {
				data["shelf_events"] = true
			}
			if lastSpaces != nil {
				lastSpaces["at"] = data["at"]
			}
			if reflect.DeepEqual(lastSpaces, data) {
				return nil
			}
			lastSpaces = data
		} else {
			if compact {
				// Android reads peer status from spaces. Compare only its transcript fields.
				data = object{"terminal": a, "messages": data["messages"], "turn": data["turn"], "waiting": data["waiting"], "docs": data["docs"], "goal": data["goal"], "helpers": data["helpers"]}
			}
			if reflect.DeepEqual(lastTranscript, data) {
				return nil
			}
			lastTranscript = data
		}
		return s.event(name, data)
	}
	if send("spaces") != nil || a != "" && send("transcript") != nil || checkShelf() != nil {
		return
	}
	tick := time.NewTicker(keepalive)
	defer tick.Stop()
	var due <-chan time.Time
	for {
		select {
		case <-ctx.Done():
			return
		case <-sub.spaces:
			if due == nil {
				due = time.After(150 * time.Millisecond)
			}
		case <-due:
			due = nil
			if send("spaces") != nil || checkShelf() != nil {
				return
			}
		case <-sub.transcript:
			if send("transcript") != nil {
				return
			}
		case <-tick.C:
			if s.write([]byte(": keepalive\n\n")) != nil {
				return
			}
		}
	}
}

// Forward bytes before parsing. Cache only complete spaces frames so a broken
// stream cannot replace the last good snapshot with a truncated JSON object.
func (p *proxyBridge) relay(ctx context.Context, s stream, query string) (bool, error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	headers := time.AfterFunc(5*time.Second, cancel)
	resp, err := p.request(ctx, "GET", "/api/events", query, nil, nil)
	headers.Stop()
	if err != nil {
		return false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 || !strings.HasPrefix(resp.Header.Get("Content-Type"), "text/event-stream") {
		return false, fmt.Errorf("upstream events: %s, %s", resp.Status, resp.Header.Get("Content-Type"))
	}
	idle := time.AfterFunc(2*keepalive, cancel)
	defer idle.Stop()
	buffer := make([]byte, 32<<10)
	var frame []byte
	live := false
	for {
		n, err := resp.Body.Read(buffer)
		if n > 0 {
			idle.Reset(2 * keepalive)
			if e := s.write(buffer[:n]); e != nil {
				return live, fmt.Errorf("%w: %v", errDownstream, e)
			}
			live = true
			frame = append(frame, buffer[:n]...)
			for {
				i := bytes.Index(frame, []byte("\n\n"))
				if i < 0 {
					break
				}
				if data, ok := bytes.CutPrefix(frame[:i], []byte("event: spaces\ndata: ")); ok {
					p.cache(data)
				}
				frame = frame[i+2:]
			}
			if len(frame) > 64<<20 {
				return live, errors.New("upstream SSE frame exceeds 64 MiB")
			}
		}
		if err != nil {
			if len(frame) > 0 {
				if e := s.write([]byte("\n\n")); e != nil {
					return live, errDownstream
				}
			}
			if err == io.EOF {
				err = errors.New("upstream closed event stream")
			}
			return live, err
		}
	}
}

var errDownstream = errors.New("event client disconnected")

func (p *proxyBridge) events(w http.ResponseWriter, r *http.Request) {
	s, a, ok := start(w, r)
	if !ok {
		return
	}
	ctx := r.Context()
	sub, unsubscribe := p.hub.subscribe(a)
	defer unsubscribe()
	tick := time.NewTicker(keepalive)
	defer tick.Stop()
	var reason string
	var lastWaiting any
	offline := func() error {
		data, err := p.offline(ctx, reason, r.URL.Query().Get("compact") == "1")
		if err != nil {
			return s.failure(err)
		}
		if reflect.DeepEqual(lastWaiting, data["waiting"]) {
			return nil
		}
		lastWaiting = data["waiting"]
		if err = s.event("spaces", data); err != nil {
			return err
		}
		return s.event("waiting", object{"items": data["waiting"]})
	}
	delay := time.Second
	for ctx.Err() == nil {
		live, err := p.relay(ctx, s, r.URL.RawQuery)
		if ctx.Err() != nil || errors.Is(err, errDownstream) {
			return
		}
		if live {
			delay = time.Second
			reason = ""
			lastWaiting = nil
		}
		if reason == "" {
			reason = err.Error()
			log.Printf("offline: %s", reason)
			if offline() != nil {
				return
			}
		}
		retry := time.NewTimer(delay)
		delay = min(15*time.Second, delay*2)
	wait:
		for {
			select {
			case <-ctx.Done():
				retry.Stop()
				return
			case <-retry.C:
				break wait
			case <-sub.spaces:
				if offline() != nil {
					return
				}
			case <-tick.C:
				if s.write([]byte(": keepalive\n\n")) != nil {
					return
				}
			}
		}
	}
}
