package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"log"
	"maps"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/fsnotify/fsnotify"
)

var ansi = regexp.MustCompile(`\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)`)
var active = regexp.MustCompile(`(?m)(?:^|[·•])\s*esc to (?:interrupt|cancel)\b|^\s*\S \S+… \(`)
var background = regexp.MustCompile(`[·•]\s*\d+ (?:shells?\b|monitors?\b|(?:background |local |remote )?(?:tasks?\b|agents?\b|task\(s\)))|Waiting for \d+ background|\d+ shells? still running`)

func isWaiting(screen string) bool {
	var lines []string
	for line := range strings.SplitSeq(ansi.ReplaceAllString(screen, ""), "\n") {
		if strings.TrimSpace(line) != "" {
			lines = append(lines, line)
		}
	}
	footer := strings.Join(lines[max(0, len(lines)-16):], "\n")
	return !active.MatchString(footer) && background.MatchString(footer)
}

type signal chan struct{}

func (s signal) wake() {
	select {
	case s <- struct{}{}:
	default:
	}
}

type subscription struct {
	term                    string
	spaces, transcript, apk signal
}
type hub struct {
	mu           sync.Mutex
	clients      map[*subscription]bool
	boardVersion atomic.Uint64
}

func (h *hub) subscribe(term string) (*subscription, func()) {
	s := &subscription{term, make(signal, 1), make(signal, 1), make(signal, 1)}
	h.mu.Lock()
	if h.clients == nil {
		h.clients = map[*subscription]bool{}
	}
	h.clients[s] = true
	h.mu.Unlock()
	return s, func() { h.mu.Lock(); delete(h.clients, s); h.mu.Unlock() }
}
func (h *hub) boardsChanged(term string) {
	h.boardVersion.Add(1)
	h.publish(term, true)
}
func (h *hub) publish(term string, spaces bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for s := range h.clients {
		if spaces {
			s.spaces.wake()
		}
		if s.term != "" && (term == s.term || term == "*") {
			s.transcript.wake()
		}
		if term == "apk" {
			s.apk.wake()
		}
	}
}

// Watch the file itself, switching to its nearest existing parent on rotation.
// kqueue opens every sibling of a directory watch, expensive for rollout folders.
func startWatch(ctx context.Context, path string, changed signal) context.CancelFunc {
	child, stop := context.WithCancel(ctx)
	go watch(child, path, changed)
	return stop
}
func watch(ctx context.Context, path string, changed signal) {
	w, err := fsnotify.NewWatcher()
	if err != nil {
		log.Printf("watch %s: %v", path, err)
		return
	}
	defer w.Close()
	current := ""
	arm := func() error {
		p := path
		for {
			if current == p {
				return nil
			}
			err := w.Add(p)
			if err == nil {
				if current != "" {
					if err := w.Remove(current); err != nil && !errors.Is(err, fsnotify.ErrNonExistentWatch) {
						log.Print(err)
					}
				}
				current = p
				if p != path {
					if _, e := os.Stat(path); e == nil {
						changed.wake()
						p = path
						continue
					}
				}
				return nil
			}
			if !errors.Is(err, os.ErrNotExist) || p == filepath.Dir(p) {
				return err
			}
			p = filepath.Dir(p)
		}
	}
	if err := arm(); err != nil {
		log.Printf("watch %s: %v", path, err)
		return
	}
	changed.wake()
	for {
		select {
		case <-ctx.Done():
			return
		case err, ok := <-w.Errors:
			if !ok {
				return
			}
			log.Printf("watch %s: %v", path, err)
			changed.wake()
		case e, ok := <-w.Events:
			if !ok {
				return
			}
			if e.Name != path && e.Name != current && !strings.HasPrefix(path, e.Name+string(os.PathSeparator)) {
				continue
			}
			if e.Has(fsnotify.Remove) || e.Has(fsnotify.Rename) || current != path || e.Has(fsnotify.Create) {
				if e.Name == current && (e.Has(fsnotify.Remove) || e.Has(fsnotify.Rename)) {
					current = ""
				}
				if err := arm(); err != nil {
					log.Printf("watch %s: %v", path, err)
					return
				}
			}
			if e.Name == path || current == path {
				changed.wake()
			}
		}
	}
}
func (l *local) watchLocal(ctx context.Context, h *hub, _ bool) {
	if l.db == nil || l.dbPath == "" {
		return
	}
	changes := make(signal, 1)
	apks := make(signal, 1)
	for _, path := range []string{l.dbPath, l.dbPath + "-wal", l.dbPath + "-journal"} {
		go watch(ctx, path, changes)
	}
	var db, apk <-chan time.Time
	for {
		select {
		case <-ctx.Done():
			return
		case <-changes:
			if db == nil {
				db = time.After(150 * time.Millisecond)
			}
		case <-apks:
			if apk == nil {
				apk = time.After(150 * time.Millisecond)
			}
		case <-db:
			db = nil
			h.boardsChanged("*")
		case <-apk:
			apk = nil
			h.publish("apk", false)
		}
	}
}

type layoutSpace struct {
	ID, Name, Folder string
	Active           bool
	Tabs             []struct {
		ID, Name  string
		Terminals []struct{ Terminal, App string }
	}
}
type view struct {
	terminal
	waiting   bool
	path      string
	latest    replySummary
	messages  []message
	readError error
}
type snapshot struct {
	terms    map[string]view
	spaces   []layoutSpace
	online   bool
	machines []string
}
type mac struct {
	*local
	id            *identity
	iroh          *bool
	tlsPort       string
	home, hc, app string
	hub           hub
	mu            sync.RWMutex
	state         snapshot
	refresh       chan terminal
	turns         sync.Map
}

func (m *mac) snapshot() snapshot {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return snapshot{maps.Clone(m.state.terms), m.state.spaces, m.state.online, m.state.machines}
}
func (m *mac) layout(ctx context.Context) ([]layoutSpace, error) {
	b, err := command(ctx, 4, m.app, "ls")
	if err != nil {
		return nil, err
	}
	var data struct{ Spaces []layoutSpace }
	if err := json.Unmarshal(b, &data); err != nil {
		return nil, err
	}
	return data.Spaces, nil
}

type event struct {
	Channel   *string
	Method    string
	Terminals []terminal
	Params    struct {
		Type, Terminal string
		Data           json.RawMessage
	}
	disconnected bool
}

// Apply complete facts directly. A partial status or a new foreground
// process needs one hc get at the end of the burst.
func (e event) apply(t terminal) terminal {
	switch e.Params.Type {
	case "removed", "deleted", "finished", "exited":
		return terminal{Address: e.Params.Terminal, State: "finished"}
	case "labels":
		var d struct{ Labels map[string]string }
		if json.Unmarshal(e.Params.Data, &d) == nil && d.Labels != nil {
			t.Labels = d.Labels
			return t
		}
	case "turn":
		var d struct{ Turn *int64 }
		if json.Unmarshal(e.Params.Data, &d) == nil && d.Turn != nil {
			t.Turn = *d.Turn
			return t
		}
	case "status":
		var d terminal
		if json.Unmarshal(e.Params.Data, &d) == nil && d.StatusMS != 0 && d.Status.State != "" && d.Status.App == t.Status.App && t.proc().PID > 0 {
			t.Status = d.Status
			t.StatusMS = d.StatusMS
			return t
		}
	}
	return terminal{}
}
func (m *mac) listen(ctx context.Context, events chan<- event) {
	backoff := time.Second
	missed := 0
	for ctx.Err() == nil {
		cmd := exec.CommandContext(ctx, m.hc, "events")
		cmd.Stderr = os.Stderr
		pipe, err := cmd.StdoutPipe()
		if err == nil {
			err = cmd.Start()
		}
		isMissed := false
		if err == nil {
			scanner := bufio.NewScanner(pipe)
			scanner.Buffer(nil, 64<<20)
		loop:
			for scanner.Scan() {
				var e event
				if err = json.Unmarshal(scanner.Bytes(), &e); err != nil {
					break
				}
				if e.Method == "missed" || e.Params.Type == "missed" {
					isMissed = true
					err = errors.New("missed events")
					break
				}
				if e.Terminals != nil {
					backoff = time.Second
					missed = 0
				}
				switch e.Params.Type {
				case "title", "screen", "output", "resize", "size", "doc", "keep":
					continue
				}
				select {
				case events <- e:
				case <-ctx.Done():
					break loop
				}
			}
			err = errors.Join(err, scanner.Err())
			if err != nil {
				if e := cmd.Process.Kill(); e != nil && !errors.Is(e, os.ErrProcessDone) {
					log.Print(e)
				}
			}
			err = errors.Join(err, cmd.Wait())
		}
		if ctx.Err() != nil {
			return
		}
		if isMissed && missed < 2 {
			missed++
			log.Printf("hc events missed; fast-reconnecting without offline flash")
			select {
			case <-time.After(150 * time.Millisecond):
			case <-ctx.Done():
				return
			}
			continue
		}
		log.Printf("hc events ended: %v, reconnecting in %s", err, backoff)
		select {
		case events <- event{disconnected: true}:
		case <-ctx.Done():
			return
		}
		select {
		case <-time.After(backoff):
		case <-ctx.Done():
			return
		}
		backoff = min(15*time.Second, backoff*2)
	}
}
func (m *mac) get(ctx context.Context, addr string) (terminal, error) {
	var t terminal
	b, err := command(ctx, 4, m.hc, "get", addr, "--json")
	var exit *exec.ExitError
	if errors.As(err, &exit) && exit.ExitCode() == 3 {
		return terminal{Address: addr, State: "finished"}, nil
	}
	if err == nil {
		err = json.Unmarshal(b, &t)
	}
	if err == nil && t.Address == "" {
		err = errors.New("hc get missing address")
	}
	return t, err
}

type worker struct {
	updates signal
	stop    context.CancelFunc
}

func (m *mac) run(ctx context.Context) {
	events := make(chan event, 64)
	go m.listen(ctx, events)
	go m.watchMachines(ctx)
	workers := map[string]worker{}
	var batch <-chan time.Time
	pending := map[string]terminal{}
	reset := true
	fullSnapshot := false
	reload := true
	known := map[string]bool{}
	m.mu.Lock()
	m.state.terms = map[string]view{}
	m.mu.Unlock()
	for {
		select {
		case <-ctx.Done():
			return
		case e := <-events:
			if e.disconnected {
				m.mu.Lock()
				m.state.online = false
				m.mu.Unlock()
				m.hub.publish("*", true)
				reset = true
				fullSnapshot = false
				clear(pending)
				batch = nil
				continue
			}
			if e.Terminals != nil {
				if e.Channel == nil {
					fullSnapshot = true
				}
				for _, t := range e.Terminals {
					pending[t.Address] = t
				}
			} else if a := e.Params.Terminal; a != "" {
				t, ok := pending[a]
				if !ok {
					m.mu.RLock()
					t = m.state.terms[a].terminal
					m.mu.RUnlock()
				}
				pending[a] = e.apply(t)
			} else {
				continue
			}
			if batch == nil {
				batch = time.After(150 * time.Millisecond)
			}
			continue
		case t := <-m.refresh:
			pending[t.Address] = t
			if batch == nil {
				batch = time.After(150 * time.Millisecond)
			}
			continue
		case <-batch:
			batch = nil
		}
		for a, t := range pending {
			if t.Address == "" {
				fresh, err := m.get(ctx, a)
				if err != nil {
					log.Printf("hc get %s: %v", a, err)
					delete(pending, a)
					continue
				}
				t = fresh
				pending[a] = fresh
			}
			for _, k := range []string{"herdr.space", "herdr.tab"} {
				if id := t.Labels[k]; id != "" && !known[id] {
					known[id] = true
					reload = true
				}
			}
		}
		var layout []layoutSpace
		if reload {
			var err error
			layout, err = m.layout(ctx)
			if err != nil {
				log.Printf("herdr-app ls, using terminal labels: %v", err)
			}
			for _, s := range layout {
				known[s.ID] = true
				for _, t := range s.Tabs {
					known[t.ID] = true
				}
			}
			reload = false
		}
		changed := []string{}
		m.mu.Lock()
		if layout != nil {
			m.state.spaces = layout
		}
		if reset && fullSnapshot {
			for a := range m.state.terms {
				if _, ok := pending[a]; !ok {
					pending[a] = terminal{Address: a, State: "finished"}
				}
			}
		}
		m.state.online = true
		for a, t := range pending {
			v, exists := m.state.terms[a]
			if t.State != "live" {
				if w, ok := workers[a]; ok {
					w.stop()
					delete(workers, a)
				}
				delete(m.state.terms, a)
				if exists {
					changed = append(changed, a)
				}
				continue
			}
			if exists && reflect.DeepEqual(v.terminal, t) && !reset {
				continue
			}
			if t.proc().PID != v.proc().PID || t.kind() != v.kind() || !reflect.DeepEqual(t.proc().Argv, v.proc().Argv) {
				v = view{}
			}
			v.terminal = t
			if t.Status.State != "working" {
				v.waiting = false
			}
			m.state.terms[a] = v
			changed = append(changed, a)
			w, ok := workers[a]
			if !ok {
				child, stop := context.WithCancel(ctx)
				w = worker{make(signal, 1), stop}
				workers[a] = w
				go m.monitor(child, a, w.updates)
			}
			w.updates.wake()
		}
		m.mu.Unlock()
		if reset || layout != nil {
			m.hub.publish("*", true)
		} else {
			for _, a := range changed {
				m.hub.publish(a, true)
			}
		}
		if fullSnapshot {
			reset = false
			fullSnapshot = false
		}
		clear(pending)
	}
}

// A single goroutine owns a terminal's journal and one-shot footer recheck.
func (m *mac) monitor(ctx context.Context, a string, updates signal) {
	var j journal
	var path, kind string
	var proc process
	var stop context.CancelFunc
	defer func() {
		if stop != nil {
			stop()
		}
	}()
	files := make(signal, 1)
	var quiet, appendDue <-chan time.Time
	for {
		check, read := false, false
		select {
		case <-ctx.Done():
			return
		case <-updates:
			check = true
			read = true
			quiet = nil
		case <-quiet:
			quiet = nil
			check = true
		case <-files:
			if appendDue == nil {
				appendDue = time.After(120 * time.Millisecond)
			}
			continue
		case <-appendDue:
			appendDue = nil
			read = true
		}
		m.mu.RLock()
		v, ok := m.state.terms[a]
		m.mu.RUnlock()
		if !ok || ctx.Err() != nil {
			return
		}
		if check && v.Status.State == "working" {
			screen, err := command(ctx, 3, m.hc, "read", "--lines", "0", a)
			if err != nil {
				log.Printf("footer %s: %v", a, err)
			} else {
				v.waiting = isWaiting(string(screen))
			}
			if read {
				quiet = time.After(2 * time.Second)
			}
		}
		if read {
			if proc.PID != v.proc().PID || kind != v.kind() || !reflect.DeepEqual(proc.Argv, v.proc().Argv) {
				if stop != nil {
					stop()
				}
				proc = v.proc()
				kind = v.kind()
				path = ""
				j = journal{}
			}
			if kind == "pi" && path != "" && v.StatusMS > 0 && j.info != nil && v.StatusMS-j.info.ModTime().UnixMilli() > 5000 {
				if fresh, err := resolve(ctx, m.home, v.terminal); err == nil && fresh != "" && fresh != path {
					if stop != nil {
						stop()
					}
					path = fresh
					j = journal{}
					stop = startWatch(ctx, path, files)
				}
			}
			if path == "" {
				var err error
				path, err = resolve(ctx, m.home, v.terminal)
				if err != nil {
					log.Printf("resolve %s: %v", a, err)
				}
				if path != "" {
					stop = startWatch(ctx, path, files)
				}
			}
			v.path = path
			v.readError = nil
			if path != "" {
				err := j.read(kind, path)
				if errors.Is(err, os.ErrNotExist) {
					v.path = ""
					j = journal{}
				} else if err != nil {
					log.Printf("read transcript %s: %v", a, err)
					v.readError = err
				}
				v.messages = j.messages(100)
				v.latest = j.latest
			}
		}
		m.mu.Lock()
		old, ok := m.state.terms[a]
		if !ok || ctx.Err() != nil || !reflect.DeepEqual(old.terminal, v.terminal) {
			m.mu.Unlock()
			continue
		}
		m.state.terms[a] = v
		m.mu.Unlock()
		spaces := old.waiting != v.waiting || old.latest != v.latest
		if spaces || old.path != v.path || old.readError != v.readError || !reflect.DeepEqual(old.messages, v.messages) {
			m.hub.publish(a, spaces)
		}
	}
}
