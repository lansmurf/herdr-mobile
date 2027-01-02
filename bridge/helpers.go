package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"maps"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
)

type helperInfo struct {
	Address string `json:"address"`
	Name    string `json:"name"`
	App     string `json:"app"`
	Status  string `json:"status"`
	Host    string `json:"host"`
	Title   string `json:"title"`
	Kind    string `json:"kind"`
}

var brainIDRE = regexp.MustCompile(`/brain/([0-9a-f-]{36})/`)

func (m *mac) agySubagents(ctx context.Context, transcriptPath string) []helperInfo {
	match := brainIDRE.FindStringSubmatch(transcriptPath)
	if match == nil {
		return nil
	}
	convID := match[1]
	dbPath := filepath.Join(m.home, ".gemini/antigravity-cli/conversation_summaries.db")
	if _, err := os.Stat(dbPath); err != nil {
		return nil
	}
	db, err := openRO(dbPath)
	if err != nil {
		return nil
	}
	defer db.Close()
	rows, err := db.QueryContext(ctx,
		`SELECT conversation_id, agent_name, status, title, preview
		 FROM conversation_summaries
		 WHERE (parent_conversation_id = ? OR spawner_conversation_id = ?) AND killed = 0
		 ORDER BY last_modified_time DESC LIMIT 12`, convID, convID)
	if err != nil {
		return nil
	}
	defer rows.Close()
	var out []helperInfo
	for rows.Next() {
		var id, agent, st, title, preview sql.NullString
		if rows.Scan(&id, &agent, &st, &title, &preview) != nil {
			continue
		}
		status := "idle"
		switch st.String {
		case "CASCADE_RUN_STATUS_RUNNING", "CASCADE_RUN_STATUS_BUSY":
			status = "working"
		case "CASCADE_RUN_STATUS_CANCELING":
			status = "waiting"
		}
		name := first(strings.TrimSpace(title.String), strings.TrimSpace(agent.String), "subagent")
		out = append(out, helperInfo{
			Address: "",
			Name:    clip(name, 60),
			App:     "antigravity",
			Status:  status,
			Host:    m.id.Name,
			Title:   clip(headline(preview.String), 100),
			Kind:    "subagent",
		})
	}
	return out
}

func (m *mac) helpersFor(ctx context.Context, s snapshot, a string) []helperInfo {
	var out []helperInfo
	for _, v := range s.terms {
		if v.Parent == "" {
			continue
		}
		p := v.Parent
		if _, ok := s.terms[p]; !ok {
			p = short(p)
		}
		if p != a {
			continue
		}
		st, _, _ := v.status()
		host := m.id.Name
		if prefix, _, ok := strings.Cut(v.Address, "/"); ok && prefix != "" {
			host = prefix
		}
		out = append(out, helperInfo{
			Address: v.Address,
			Name:    first(strings.TrimSpace(v.Name), short(v.Address)),
			App:     first(v.Status.App, v.kind()),
			Status:  st,
			Host:    host,
			Title:   clip(first(headline(v.Status.Msg), strings.TrimSpace(v.Status.Title)), 100),
			Kind:    "headless",
		})
	}
	if v, ok := s.terms[a]; ok && v.path != "" {
		out = append(out, m.agySubagents(ctx, v.path)...)
	}
	slices.SortStableFunc(out, func(x, y helperInfo) int {
		if rank[y.Status] != rank[x.Status] {
			return rank[y.Status] - rank[x.Status]
		}
		return strings.Compare(x.Name, y.Name)
	})
	return out
}

func (m *mac) tailHandler(w http.ResponseWriter, r *http.Request) {
	a := strings.TrimSpace(r.URL.Query().Get("terminal"))
	if !validTerm.MatchString(a) {
		fail(w, 400, "invalid terminal")
		return
	}
	out, err := command(r.Context(), 5, m.hc, "read", "--lines", "80", a)
	if err != nil {
		fail(w, 502, "hc read failed: "+err.Error())
		return
	}
	clean := strings.TrimSpace(ansi.ReplaceAllString(string(out), ""))
	runes := []rune(clean)
	if len(runes) > 4000 {
		clean = string(runes[len(runes)-4000:])
	}
	reply(w, 200, object{"ok": true, "terminal": a, "tail": clean})
}

var safeFileRE = regexp.MustCompile(`[^A-Za-z0-9._-]+`)

func sanitizeFilename(name string) string {
	base := filepath.Base(strings.TrimSpace(name))
	base = safeFileRE.ReplaceAllString(base, "_")
	base = strings.Trim(base, "._")
	if base == "" {
		return "attachment.bin"
	}
	if len(base) > 90 {
		ext := filepath.Ext(base)
		base = base[:min(90-len(ext), len(base))] + ext
	}
	return base
}

func (m *mac) uploadHandler(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 25<<20)
	if err := r.ParseMultipartForm(25 << 20); err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			fail(w, 413, "file too large (25 MB max)")
		} else {
			fail(w, 400, "bad multipart form: "+err.Error())
		}
		return
	}
	defer r.MultipartForm.RemoveAll()

	term := strings.TrimSpace(r.FormValue("terminal"))
	if !validTerm.MatchString(term) {
		fail(w, 400, "invalid terminal")
		return
	}
	turnID := clip(strings.TrimSpace(first(r.FormValue("turn_id"), r.Header.Get("X-Turn-Id"))), 64)
	if turnID == "" {
		turnID = uuid.NewString()[:12]
	}
	caption := strings.TrimSpace(r.FormValue("text"))

	current := &turn{done: make(chan struct{})}
	if prev, ok := m.turns.LoadOrStore(turnID, current); ok {
		t := prev.(*turn)
		select {
		case <-t.done:
			receipt := maps.Clone(t.receipt)
			if t.status == 200 {
				receipt["deduplicated"] = true
			}
			reply(w, t.status, receipt)
			return
		case <-r.Context().Done():
			fail(w, 503, r.Context().Err().Error())
			return
		}
	}

	file, header, err := r.FormFile("file")
	if err != nil {
		m.turns.Delete(turnID)
		close(current.done)
		fail(w, 400, "missing file: "+err.Error())
		return
	}
	defer file.Close()

	filename := sanitizeFilename(header.Filename)
	dir, err := os.MkdirTemp("", "herdr-upload-*")
	if err != nil {
		m.turns.Delete(turnID)
		close(current.done)
		fail(w, 500, "temp dir: "+err.Error())
		return
	}
	defer os.RemoveAll(dir)

	localPath := filepath.Join(dir, filename)
	dst, err := os.Create(localPath)
	if err != nil {
		m.turns.Delete(turnID)
		close(current.done)
		fail(w, 500, "create file: "+err.Error())
		return
	}
	if _, err := io.Copy(dst, file); err != nil {
		dst.Close()
		m.turns.Delete(turnID)
		close(current.done)
		fail(w, 500, "save file: "+err.Error())
		return
	}
	if err := dst.Close(); err != nil {
		m.turns.Delete(turnID)
		close(current.done)
		fail(w, 500, "close file: "+err.Error())
		return
	}

	bgCtx := context.WithoutCancel(r.Context())
	tInfo, err := m.get(bgCtx, term)
	if err != nil {
		current.status, current.receipt = 502, object{"error": "hc get failed: " + err.Error()}
	} else if tInfo.State != "live" {
		current.status, current.receipt = 404, object{"error": "terminal " + term + " is not live"}
	} else {
		putOut, err := command(bgCtx, 25, m.hc, "put", term, localPath)
		if err != nil {
			current.status, current.receipt = 502, object{"error": "hc put failed: " + err.Error()}
		} else {
			landed := strings.TrimSpace(string(putOut))
			if landed == "" {
				landed = filename
			}
			msg := fmt.Sprintf("[Attached file: %s]", landed)
			if caption != "" {
				msg = caption + "\n\n" + msg
			}
			if _, err := command(bgCtx, 10, m.hc, "send", term, msg); err != nil {
				current.status, current.receipt = 502, object{"error": "hc send failed: " + err.Error()}
			} else {
				log.Printf("uploaded %s -> %s (%s)", filename, term, landed)
				current.status, current.receipt = 200, object{
					"ok": true, "turn_id": turnID, "terminal": term, "kind": tInfo.kind(),
					"mode": "file", "path": landed, "filename": filename, "deduplicated": false,
				}
			}
		}
	}
	close(current.done)
	if current.status != 200 {
		m.turns.Delete(turnID)
	}
	reply(w, current.status, current.receipt)
}

var slugRE = regexp.MustCompile(`[^a-z0-9]+`)

func slugifyPeer(name, prompt, agent string) string {
	raw := strings.TrimSpace(name)
	if raw == "" && strings.TrimSpace(prompt) != "" {
		fields := strings.Fields(prompt)
		if len(fields) > 3 {
			fields = fields[:3]
		}
		raw = strings.Join(fields, "-")
	}
	if raw == "" {
		raw = first(strings.TrimSpace(agent), "neon")
	}
	slug := strings.Trim(slugRE.ReplaceAllString(strings.ToLower(raw), "-"), "-")
	if slug == "" {
		slug = "peer"
	}
	if len(slug) > 36 {
		slug = strings.TrimRight(slug[:36], "-")
	}
	return slug
}

func agentLaunch(agent string) ([]string, string, error) {
	switch strings.ToLower(strings.TrimSpace(agent)) {
	case "", "neon", "agy", "antigravity":
		return []string{"agy", "--dangerously-skip-permissions"}, "antigravity", nil
	case "astra", "codex":
		return []string{"codex", "--no-daemon", "--dangerously-bypass-hook-trust"}, "codex", nil
	case "claude", "opus", "claude-code":
		return []string{"claude", "--dangerously-skip-permissions"}, "claude-code", nil
	case "pi":
		return []string{"pi"}, "pi", nil
	default:
		return nil, "", fmt.Errorf("unknown agent: %s", agent)
	}
}

type createPeerInput struct {
	TurnID string `json:"turn_id"`
	Space  string `json:"space"`
	Name   string `json:"name"`
	Agent  string `json:"agent"`
	Prompt string `json:"prompt"`
}

func (m *mac) createPeerHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in createPeerInput
	if err := json.Unmarshal(raw, &in); err != nil {
		fail(w, 400, "invalid JSON: "+err.Error())
		return
	}
	spaceQuery := strings.TrimSpace(in.Space)
	if spaceQuery == "" {
		fail(w, 400, "space is required")
		return
	}
	argv, appName, err := agentLaunch(in.Agent)
	if err != nil {
		fail(w, 400, err.Error())
		return
	}
	turnID := clip(strings.TrimSpace(first(in.TurnID, r.Header.Get("X-Turn-Id"))), 64)
	if turnID == "" {
		turnID = uuid.NewString()[:12]
	}

	current := &turn{done: make(chan struct{})}
	if prev, ok := m.turns.LoadOrStore(turnID, current); ok {
		t := prev.(*turn)
		select {
		case <-t.done:
			receipt := maps.Clone(t.receipt)
			if t.status == 200 {
				receipt["deduplicated"] = true
			}
			reply(w, t.status, receipt)
			return
		case <-r.Context().Done():
			fail(w, 503, r.Context().Err().Error())
			return
		}
	}

	bgCtx := context.WithoutCancel(r.Context())
	spaces, err := m.layout(bgCtx)
	if err != nil {
		current.status, current.receipt = 502, object{"error": "herdr-app ls failed: " + err.Error()}
	} else {
		var target *layoutSpace
		for i := range spaces {
			if spaces[i].Name == spaceQuery || spaces[i].ID == spaceQuery {
				target = &spaces[i]
				break
			}
		}
		if target == nil {
			current.status, current.receipt = 404, object{"error": "space not found: " + spaceQuery}
		} else {
			slug := slugifyPeer(in.Name, in.Prompt, in.Agent)
			argvBytes, _ := json.Marshal(argv)
			args := []string{"do", "tab.new", "--space", target.ID, "--name", slug, "--argv", string(argvBytes), "--focus", "false"}
			if target.Folder != "" {
				args = append(args, "--folder", target.Folder)
			}
			prompt := strings.TrimSpace(in.Prompt)
			if prompt != "" {
				args = append(args, "--task", prompt)
			}
			out, err := command(bgCtx, 15, m.app, args...)
			if err != nil {
				current.status, current.receipt = 502, object{"error": "herdr-app tab.new failed: " + err.Error()}
			} else {
				var res struct {
					Terminal string `json:"terminal"`
				}
				if err := json.Unmarshal(out, &res); err != nil || strings.TrimSpace(res.Terminal) == "" {
					current.status, current.receipt = 502, object{"error": "unexpected tab.new response: " + clip(strings.TrimSpace(string(out)), 200)}
				} else {
					term := strings.TrimSpace(res.Terminal)
					if updated, err := m.get(bgCtx, term); err == nil {
						select {
						case m.refresh <- updated:
						default:
						}
					}
					log.Printf("created peer %s/%s (%s, %s)", target.Name, slug, appName, term)
					current.status, current.receipt = 200, object{
						"ok": true, "turn_id": turnID, "terminal": term,
						"space": target.Name, "name": slug, "app": appName,
						"deduplicated": false,
					}
				}
			}
		}
	}
	close(current.done)
	if current.status != 200 {
		m.turns.Delete(turnID)
	}
	reply(w, current.status, current.receipt)
}

func (m *mac) reloadLayout(ctx context.Context) {
	layout, err := m.layout(ctx)
	if err != nil {
		log.Printf("reload layout: %v", err)
		return
	}
	m.mu.Lock()
	m.state.spaces = layout
	m.mu.Unlock()
	m.hub.publish("*", true)
}

func (m *mac) hcMachines(ctx context.Context) ([]string, error) {
	out := []string{}
	if m.hc == "" {
		return out, nil
	}
	raw, err := command(ctx, 2, m.hc, "machine", "ls", "--json")
	if err != nil {
		return nil, err
	}
	var res struct {
		Machines []struct {
			Name  string `json:"name"`
			State string `json:"state"`
		} `json:"machines"`
	}
	if err := json.Unmarshal(raw, &res); err != nil {
		return nil, err
	}
	for _, entry := range res.Machines {
		name := strings.TrimSpace(entry.Name)
		if entry.State == "connected" && name != "" && !slices.Contains(out, name) {
			out = append(out, name)
		}
	}
	slices.Sort(out)
	return out, nil
}

func (m *mac) watchMachines(ctx context.Context) {
	tick := time.NewTicker(keepalive)
	defer tick.Stop()
	for {
		names, err := m.hcMachines(ctx)
		if err != nil {
			log.Printf("hc machine ls: %v", err)
		} else {
			m.mu.Lock()
			changed := !slices.Equal(m.state.machines, names)
			m.state.machines = names
			m.mu.Unlock()
			if changed {
				m.hub.publish("", true)
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}

type createSpaceInput struct {
	TurnID  string `json:"turn_id"`
	Name    string `json:"name"`
	Folder  string `json:"folder"`
	Machine string `json:"machine"`
}

func (m *mac) createSpaceHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in createSpaceInput
	if err := json.Unmarshal(raw, &in); err != nil {
		fail(w, 400, "invalid JSON: "+err.Error())
		return
	}
	name := strings.TrimSpace(in.Name)
	if name == "" {
		fail(w, 400, "space name is required")
		return
	}
	folder := strings.TrimSpace(in.Folder)
	machine := strings.TrimSpace(in.Machine)
	turnID := clip(strings.TrimSpace(first(in.TurnID, r.Header.Get("X-Turn-Id"))), 64)
	if turnID == "" {
		turnID = uuid.NewString()[:12]
	}

	current := &turn{done: make(chan struct{})}
	if prev, ok := m.turns.LoadOrStore(turnID, current); ok {
		t := prev.(*turn)
		select {
		case <-t.done:
			receipt := maps.Clone(t.receipt)
			if t.status == 200 {
				receipt["deduplicated"] = true
			}
			reply(w, t.status, receipt)
			return
		case <-r.Context().Done():
			fail(w, 503, r.Context().Err().Error())
			return
		}
	}

	payload := object{
		"name":    name,
		"focus":   false,
		"machine": machine,
	}
	if folder != "" {
		payload["folder"] = folder
	}
	payloadBytes, _ := json.Marshal(payload)

	bgCtx := context.WithoutCancel(r.Context())
	out, err := command(bgCtx, 15, m.app, "do", "space.new", string(payloadBytes))
	if err != nil {
		current.status, current.receipt = 502, object{"error": "herdr-app space.new failed: " + err.Error()}
	} else {
		var res struct {
			ID    string `json:"id"`
			Space string `json:"space"`
			Name  string `json:"name"`
		}
		_ = json.Unmarshal(out, &res)
		spaceID := first(strings.TrimSpace(res.ID), strings.TrimSpace(res.Space))
		spaceName := first(strings.TrimSpace(res.Name), name)
		m.reloadLayout(bgCtx)
		if spaceID == "" {
			for i := len(m.snapshot().spaces) - 1; i >= 0; i-- {
				ls := m.snapshot().spaces[i]
				if ls.Name == spaceName {
					spaceID = first(ls.ID, ls.Name)
					break
				}
			}
		}
		log.Printf("created space %s (%s)", spaceName, spaceID)
		current.status, current.receipt = 200, object{
			"ok": true, "turn_id": turnID, "id": spaceID, "name": spaceName, "deduplicated": false,
		}
	}
	close(current.done)
	if current.status != 200 {
		m.turns.Delete(turnID)
	}
	reply(w, current.status, current.receipt)
}

type renameSpaceInput struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

func (m *mac) renameSpaceHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in renameSpaceInput
	if err := json.Unmarshal(raw, &in); err != nil {
		fail(w, 400, "invalid JSON: "+err.Error())
		return
	}
	id := strings.TrimSpace(in.ID)
	if id == "" {
		fail(w, 400, "space id is required")
		return
	}
	name := strings.TrimSpace(in.Name)
	if name == "" {
		fail(w, 400, "space name is required")
		return
	}
	payloadBytes, _ := json.Marshal(object{"id": id, "name": name})
	bgCtx := context.WithoutCancel(r.Context())
	if _, err := command(bgCtx, 15, m.app, "do", "space.rename", string(payloadBytes)); err != nil {
		fail(w, 502, "herdr-app space.rename failed: "+err.Error())
		return
	}
	m.reloadLayout(bgCtx)
	log.Printf("renamed space %s -> %s", id, name)
	reply(w, 200, object{"ok": true, "id": id, "name": name})
}

type closeSpaceInput struct {
	ID        string `json:"id"`
	Confirmed bool   `json:"confirmed"`
}

func (m *mac) closeSpaceHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in closeSpaceInput
	if err := json.Unmarshal(raw, &in); err != nil {
		fail(w, 400, "invalid JSON: "+err.Error())
		return
	}
	id := strings.TrimSpace(in.ID)
	if id == "" {
		fail(w, 400, "space id is required")
		return
	}
	if !in.Confirmed {
		fail(w, 400, "confirmation is required")
		return
	}
	payloadBytes, _ := json.Marshal(object{"id": id, "confirmed": true})
	bgCtx := context.WithoutCancel(r.Context())
	if _, err := command(bgCtx, 15, m.app, "do", "space.close", string(payloadBytes)); err != nil {
		fail(w, 502, "herdr-app space.close failed: "+err.Error())
		return
	}
	m.reloadLayout(bgCtx)
	log.Printf("closed space %s", id)
	reply(w, 200, object{"ok": true, "id": id})
}
