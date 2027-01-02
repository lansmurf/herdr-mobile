package main

import (
	"cmp"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"maps"
	"net"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"

	"github.com/google/uuid"
)

var validTerm = regexp.MustCompile(`^[A-Za-z0-9_][A-Za-z0-9_/-]*$`)
var rank = map[string]int{"blocked": 5, "done": 4, "working": 3, "waiting": 2, "idle": 1}

func (v view) status() (string, int64, bool) {
	seen, err := strconv.ParseInt(first(v.Labels["herdr.seen"], "0"), 10, 64)
	if err != nil {
		log.Printf("invalid seen label for %s", v.Address)
		seen = 0
	}
	status := v.Status.State
	switch {
	case status == "working" && v.waiting:
		status = "waiting"
	case status == "error":
		status = "blocked"
	case status == "done" && v.Turn > 0 && seen >= v.Turn || rank[status] == 0:
		status = "idle"
	}
	return status, seen, status == "done" || v.Turn > seen && v.Turn > 0
}
func short(a string) string  { return a[strings.LastIndex(a, "/")+1:] }
func (v view) where() string { return first(v.Labels["where"], v.Name, v.Address) }

type placement struct {
	spaceID, space, id, name, app string
	active                        bool
}

func (s snapshot) order() ([]string, map[string]placement) {
	order := []string{}
	locations := map[string]placement{}
	for _, sp := range s.spaces {
		for _, tab := range sp.Tabs {
			if len(tab.Terminals) == 0 {
				continue
			}
			lead := tab.Terminals[0]
			a := lead.Terminal
			v, ok := s.terms[a]
			if !ok {
				continue
			}
			if v.Labels["herdr.tab"] != "" && v.Labels["herdr.tab"] != tab.ID {
				continue
			}
			if v.Labels["herdr.space"] != "" && v.Labels["herdr.space"] != sp.ID {
				continue
			}
			order = append(order, a)
			locations[a] = placement{first(sp.ID, sp.Name), first(sp.Name, "general"), first(tab.ID, a), tab.Name, lead.App, sp.Active}
		}
	}
	for _, a := range slices.Sorted(maps.Keys(s.terms)) {
		v := s.terms[a]
		if _, ok := locations[a]; ok || v.Parent != "" {
			continue
		}
		space, name, found := strings.Cut(v.where(), "/")
		if !found {
			if strings.Contains(a, "/") && v.Labels["herdr.space"] == "" {
				continue
			}
			name = space
			space = "general"
		}
		space = strings.TrimSpace(space)
		order = append(order, a)
		locations[a] = placement{first(v.Labels["herdr.space"], space), space, first(v.Labels["herdr.tab"], a), strings.TrimSpace(name), v.Status.App, false}
	}
	return order, locations
}

type peer struct {
	ID       string   `json:"id"`
	Space    string   `json:"space"`
	Name     string   `json:"name"`
	Terminal string   `json:"terminal"`
	Host     string   `json:"host"`
	App      string   `json:"app"`
	Native   bool     `json:"native_audio"`
	Status   string   `json:"status"`
	Raw      string   `json:"raw_status"`
	Pinned   bool     `json:"pinned"`
	Turn     int64    `json:"turn"`
	Seen     int64    `json:"seen"`
	Unread   bool     `json:"unread"`
	MS       int64    `json:"status_ms"`
	Title    string   `json:"title"`
	Preview  string   `json:"preview"`
	Focus    string   `json:"focus"`
	Summary  string   `json:"summary"`
	Prompt   string   `json:"last_prompt"`
	Asks     bool     `json:"asks"`
	Goal     bool     `json:"goal"`
	Helpers  int      `json:"helper_count"`
	Waiting  int      `json:"waiting_count"`
	Titles   []string `json:"waiting_titles"`
}
type space struct {
	ID       string   `json:"id"`
	Name     string   `json:"name"`
	Folder   string   `json:"folder,omitempty"`
	Machine  string   `json:"machine,omitempty"`
	Active   bool     `json:"active"`
	Working  int      `json:"working_count"`
	Done     int      `json:"done_count"`
	Blocked  int      `json:"blocked_count"`
	Waiting  int      `json:"waiting_count"`
	Tabs     []peer   `json:"tabs,omitzero"`
	TabOrder []string `json:"tab_order,omitempty"`
}

func (m *mac) lanEndpoints() []string {
	port := first(m.tlsPort, "8444")
	ips := lanIPs()
	out := make([]string, 0, len(ips))
	for _, ip := range ips {
		out = append(out, "https://"+net.JoinHostPort(ip.String(), port))
	}
	return out
}

func (m *mac) spaces(ctx context.Context, compact bool) (object, error) {
	questions, err := m.waiting(ctx)
	if err != nil {
		return nil, err
	}
	s := m.snapshot()
	order, places := s.order()
	kids := map[string][]view{}
	for _, v := range s.terms {
		if v.Parent != "" {
			p := v.Parent
			if _, ok := s.terms[p]; !ok {
				p = short(p)
			}
			kids[p] = append(kids[p], v)
		}
	}
	spaces := []*space{}
	groups := map[string]*space{}
	byName := map[string]*space{}
	for _, ls := range s.spaces {
		id := first(ls.ID, ls.Name)
		if id == "" || groups[id] != nil {
			continue
		}
		machine := ""
		if prefix, _, ok := strings.Cut(ls.ID, "/"); ok {
			machine = prefix
		}
		name := first(ls.Name, id)
		sp := &space{ID: id, Name: name, Folder: ls.Folder, Machine: machine, Active: ls.Active, Tabs: []peer{}}
		groups[id] = sp
		if sID := short(id); sID != "" {
			groups[sID] = sp
		}
		byName[name] = sp
		spaces = append(spaces, sp)
	}
	peers := []peer{}
	for _, a := range order {
		v, p := s.terms[a], places[a]
		app := first(v.Status.App, p.app, v.kind())
		if app == "shell" && v.kind() == "shell" {
			continue
		}
		status, seen, _ := v.status()
		for _, k := range kids[a] {
			st := "idle"
			switch k.Status.State {
			case "error", "blocked":
				st = "blocked"
			case "working":
				st = "waiting"
			}
			if rank[st] > rank[status] {
				status = st
			}
		}
		preview := first(headline(v.Status.Msg), v.latest.preview, headline(v.Status.Title))
		if preview == "" && status == "waiting" {
			n := max(1, len(kids[a]))
			preview = fmt.Sprintf("%d background task", n)
			if n > 1 {
				preview += "s"
			}
		}
		titles, saga := []string{}, []string{}
		for _, q := range questions {
			if q["terminal"] == short(a) {
				titles = append(titles, fmt.Sprint(q["title"]))
			}
			if p.name == "orchestrator" && q["saga"] == p.space {
				saga = append(saga, fmt.Sprint(q["title"]))
			}
		}
		if len(titles) == 0 {
			titles = saga
		}
		tab := peer{
			ID: p.id, Space: p.space, Name: p.name, Terminal: a, Host: m.id.Name,
			App: app, Native: v.kind() == "agy", Status: status, Raw: first(v.Status.State, "idle"),
			Pinned: v.Labels["herdr.pinned"] != "", Turn: v.Turn, Seen: seen,
			Unread: status == "done" || v.Turn > 0 && v.Turn > seen && status != "working",
			MS:     v.StatusMS, Title: strings.TrimSpace(v.Status.Title), Preview: preview,
			Focus:   strings.TrimSpace(v.Labels["herdr.focus"]),
			Summary: first(v.latest.summary, preview), Prompt: v.latest.prompt,
			Asks:    v.latest.question && status != "working" && status != "waiting",
			Goal:    (v.latest.goal || v.Labels["herdr.goal"] != "") && (status == "working" || status == "waiting"),
			Helpers: len(kids[a]), Waiting: len(titles), Titles: titles[:min(2, len(titles))],
		}
		if tab.MS == 0 {
			tab.MS = v.CreatedMS
		}
		if prefix, _, ok := strings.Cut(a, "/"); ok && prefix != "" {
			tab.Host = prefix
		}
		sp := groups[p.spaceID]
		if sp == nil {
			sp = groups[short(p.spaceID)]
		}
		if sp == nil {
			sp = byName[p.space]
		}
		if sp == nil {
			sp = &space{ID: p.spaceID, Name: p.space, Active: p.active, Tabs: []peer{}}
			groups[p.spaceID] = sp
			byName[p.space] = sp
			spaces = append(spaces, sp)
		}
		switch status {
		case "waiting", "working":
			sp.Working++
		case "blocked":
			sp.Blocked++
		case "done":
			sp.Done++
		}
		sp.Waiting += tab.Waiting
		if compact {
			sp.TabOrder = append(sp.TabOrder, a)
		} else {
			sp.Tabs = append(sp.Tabs, tab)
		}
		peers = append(peers, tab)
	}
	if compact {
		for _, sp := range spaces {
			sp.Tabs = nil
		}
	}
	if s.machines == nil {
		s.machines = []string{}
	}
	slices.SortStableFunc(peers, func(a, b peer) int {
		if a.Pinned != b.Pinned {
			if a.Pinned {
				return -1
			}
			return 1
		}
		return cmp.Or(cmp.Compare(rank[b.Status], rank[a.Status]), cmp.Compare(b.MS, a.MS), cmp.Compare(a.Space, b.Space), cmp.Compare(a.Name, b.Name))
	})
	return object{"host": m.id.Name, "online": s.online, "at": now(), "waiting": questions, "spaces": spaces, "peers": peers, "hc_machines": s.machines, "extensions": m.extensions(), "lan_endpoints": m.lanEndpoints()}, nil
}
func (m *mac) transcript(ctx context.Context, a string, limit int) (object, error) {
	m.mu.RLock()
	v, ok := m.state.terms[a]
	m.mu.RUnlock()
	if !ok {
		v.Address = a
	}
	if v.readError != nil {
		return nil, v.readError
	}
	take := limit
	if len(v.messages) > 0 && v.messages[len(v.messages)-1].ID == "a-working" {
		take++
	}
	msgs := v.messages[max(0, len(v.messages)-take):]
	source := "terminal"
	if v.path != "" {
		source = "transcript"
	}
	if len(msgs) == 0 {
		msgs = []message{}
		if ok {
			out, err := command(ctx, 4, m.hc, "read", "--lines", "120", a)
			if err != nil {
				return nil, fmt.Errorf("terminal tail %s: %w", a, err)
			}
			clean := []rune(strings.TrimSpace(ansi.ReplaceAllString(string(out), "")))
			if len(clean) > 0 {
				msgs = append(msgs, message{"term-tail", "assistant", "```text\n" + string(clean[max(0, len(clean)-4000):]) + "\n```", []string{}, ""})
			}
		}
	}
	questions, known, err := m.questions(ctx)
	if err != nil {
		return nil, err
	}
	waiting := []object{}
	docs := []string{}
	add := func(names []string) {
		for _, d := range names {
			if !slices.Contains(docs, d) {
				docs = append(docs, d)
			}
		}
	}
	where := v.where()
	space, _, hasSpace := strings.Cut(where, "/")
	for _, q := range questions {
		if q["terminal"] == short(a) || hasSpace && strings.Contains(where, "orchestrator") && q["saga"] == strings.TrimSpace(space) {
			waiting = append(waiting, q)
			add(q["linked_docs"].([]string))
		}
	}
	for _, msg := range msgs[max(0, len(msgs)-6):] {
		add(refs(msg.Text, known))
	}
	status, seen, unread := v.status()
	helpers := m.helpersFor(ctx, m.snapshot(), a)
	if helpers == nil {
		helpers = []helperInfo{}
	}
	return object{"terminal": a, "where": where, "app": first(v.Status.App, v.kind()), "kind": v.kind(), "native_audio": v.kind() == "agy", "status": status, "goal": (v.latest.goal || v.Labels["herdr.goal"] != "") && (status == "working" || status == "waiting"), "turn": v.Turn, "seen": seen, "unread": unread, "title": v.Status.Title, "source": source, "messages": msgs, "waiting": waiting, "docs": docs, "helpers": helpers}, nil
}

type turn struct {
	done    chan struct{}
	status  int
	receipt object
}
type input struct {
	Terminal, Text string
	Turn           int64
	ID             string `json:"turn_id"`
}

func (m *mac) send(ctx context.Context, in input) (int, object) {
	id := clip(strings.TrimSpace(in.ID), 64)
	if id == "" {
		id = uuid.NewString()[:12]
	}
	current := &turn{done: make(chan struct{})}
	if prev, ok := m.turns.LoadOrStore(id, current); ok {
		t := prev.(*turn)
		select {
		case <-t.done:
			receipt := maps.Clone(t.receipt)
			if t.status == 200 {
				receipt["deduplicated"] = true
			}
			return t.status, receipt
		case <-ctx.Done():
			return 503, object{"error": ctx.Err().Error()}
		}
	}
	current.status, current.receipt = m.deliver(context.WithoutCancel(ctx), in, id)
	close(current.done)
	if current.status != 200 {
		m.turns.Delete(id)
	}
	return current.status, current.receipt
}
func (m *mac) deliver(ctx context.Context, in input, id string) (int, object) {
	text := strings.TrimSpace(in.Text)
	if text == "" {
		return 400, object{"error": "empty message"}
	}
	t, err := m.get(ctx, in.Terminal)
	if err != nil {
		return 502, object{"error": "hc get failed: " + err.Error()}
	}
	if t.State != "live" {
		return 404, object{"error": "terminal " + in.Terminal + " is not live"}
	}
	if _, err := command(ctx, 10, m.hc, "send", in.Terminal, text); err != nil {
		return 502, object{"error": "hc send failed: " + err.Error()}
	}
	return 200, object{"ok": true, "turn_id": id, "terminal": in.Terminal, "kind": t.kind(), "mode": "text", "deduplicated": false}
}
func (m *mac) post(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in input
	if json.Unmarshal(raw, &in) != nil {
		fail(w, 400, "bad json")
		return
	}
	in.Terminal = strings.TrimSpace(in.Terminal)
	if !validTerm.MatchString(in.Terminal) {
		fail(w, 400, "invalid terminal")
		return
	}
	if strings.HasSuffix(r.URL.Path, "/send") {
		in.ID = first(in.ID, r.Header.Get("X-Turn-Id"))
		status, data := m.send(r.Context(), in)
		reply(w, status, data)
		return
	}
	seen := max(0, in.Turn)
	out, err := command(r.Context(), 4, m.hc, "label", in.Terminal, fmt.Sprintf("herdr.seen=%d", seen))
	if err != nil {
		fail(w, 502, "hc label failed: "+err.Error())
		return
	}
	var updated terminal
	if err := json.Unmarshal(out, &updated); err != nil || updated.Address == "" {
		updated, err = m.get(r.Context(), in.Terminal)
		if err != nil {
			fail(w, 502, "refresh seen: "+err.Error())
			return
		}
	}
	select {
	case m.refresh <- updated:
	case <-r.Context().Done():
		return
	}
	reply(w, 200, object{"ok": true, "terminal": in.Terminal, "seen": seen})
}
func (m *mac) api(mux *http.ServeMux) {
	for _, prefix := range []string{"/", "/api/"} {
		mux.HandleFunc("GET "+prefix+"health", func(w http.ResponseWriter, r *http.Request) {
			irohOn := m.iroh != nil && *m.iroh
			irohID := ""
			if irohOn && m.id != nil {
				irohID = m.id.IrohID
			}
			reply(w, 200, object{"ok": true, "machine_id": m.id.MachineID, "host": m.id.Name, "mode": "direct", "quic": true, "iroh": irohOn, "iroh_id": irohID, "ctx": m.db != nil, "extensions": m.extensions(), "lan_endpoints": m.lanEndpoints()})
		})
		mux.HandleFunc("GET "+prefix+"spaces", func(w http.ResponseWriter, r *http.Request) {
			data, err := m.spaces(r.Context(), r.URL.Query().Get("compact") == "1")
			result(w, data, err)
		})
		mux.HandleFunc("GET "+prefix+"transcript", func(w http.ResponseWriter, r *http.Request) {
			a := strings.TrimSpace(r.URL.Query().Get("terminal"))
			if !validTerm.MatchString(a) {
				fail(w, 400, "invalid terminal")
				return
			}
			limit, err := strconv.Atoi(first(r.URL.Query().Get("limit"), "60"))
			if err != nil {
				fail(w, 400, "invalid limit")
				return
			}
			data, err := m.transcript(r.Context(), a, max(5, min(limit, 100)))
			result(w, data, err)
		})
		mux.HandleFunc("GET "+prefix+"tail", m.tailHandler)
		mux.HandleFunc("POST "+prefix+"send", m.post)
		mux.HandleFunc("POST "+prefix+"upload", m.uploadHandler)
		mux.HandleFunc("POST "+prefix+"peers", m.createPeerHandler)
		mux.HandleFunc("POST "+prefix+"spaces", m.createSpaceHandler)
		mux.HandleFunc("POST "+prefix+"spaces/rename", m.renameSpaceHandler)
		mux.HandleFunc("POST "+prefix+"spaces/close", m.closeSpaceHandler)
		mux.HandleFunc("POST "+prefix+"seen", m.post)
		mux.HandleFunc("GET "+prefix+"events", m.events)
		mux.HandleFunc("GET "+prefix+"ext/tasks", m.tasksHandler)
		mux.HandleFunc("POST "+prefix+"ext/tasks/step", m.taskStepHandler)
		mux.HandleFunc("POST "+prefix+"ext/tasks/set", m.taskSetHandler)
		mux.HandleFunc("POST "+prefix+"ext/tasks/add", m.taskAddHandler)
		mux.HandleFunc("GET "+prefix+"ext/captures", m.capturesHandler)
		mux.HandleFunc("GET "+prefix+"ext/captures/media", m.captureMediaHandler)
		mux.HandleFunc("POST "+prefix+"ext/captures", m.captureAddHandler)
		mux.HandleFunc("POST "+prefix+"ext/captures/action", m.captureActionHandler)
	}
}
