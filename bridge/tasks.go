package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

var validTaskID = regexp.MustCompile(`^[A-Za-z0-9._-]{1,120}$`)
var validPriorities = []string{"critical", "core", "secondary", "park"}

func (m *mac) extensions() []string {
	if m.db == nil {
		return []string{}
	}
	out := []string{}
	var name string
	if err := m.db.QueryRow("SELECT name FROM sqlite_master WHERE type='table' AND name='todos'").Scan(&name); err == nil && name == "todos" {
		out = append(out, "tasks")
	}
	if m.hasCapturesTable() {
		out = append(out, "captures")
	}
	return out
}

func (m *mac) ctxBin() string {
	if p := strings.TrimSpace(os.Getenv("HERDR_CTX_BIN")); p != "" {
		return p
	}
	if p, err := exec.LookPath("ctx"); err == nil {
		return p
	}
	local := filepath.Join(m.home, ".local/bin/ctx")
	if _, err := os.Stat(local); err == nil {
		return local
	}
	return ""
}

func (m *mac) stepColumns(ctx context.Context) map[string]bool {
	cols := map[string]bool{}
	rows, err := m.query(ctx, "PRAGMA table_info(steps)")
	if err != nil {
		return cols
	}
	for _, r := range rows {
		cols[fmt.Sprint(r["name"])] = true
	}
	return cols
}

func (m *mac) todoColumns(ctx context.Context) map[string]bool {
	cols := map[string]bool{}
	rows, err := m.query(ctx, "PRAGMA table_info(todos)")
	if err != nil {
		return cols
	}
	for _, r := range rows {
		cols[fmt.Sprint(r["name"])] = true
	}
	return cols
}

type taskStep struct {
	Num    int    `json:"num"`
	Text   string `json:"text"`
	Detail string `json:"detail"`
	Ticket string `json:"ticket"`
	PRs    []int  `json:"prs"`
	Done   bool   `json:"done"`
}

type taskItem struct {
	ID               string     `json:"id"`
	Title            string     `json:"title"`
	Saga             string     `json:"saga"`
	Priority         string     `json:"priority"`
	Phase            string     `json:"phase"`
	Note             string     `json:"note"`
	Ticket           string     `json:"ticket"`
	PRs              []int      `json:"prs"`
	DueAt            string     `json:"due_at"`
	DoneAt           string     `json:"done_at"`
	At               string     `json:"at"`
	PeerRef          string     `json:"peer_ref"`
	Live             bool       `json:"live"`
	SharedTab        bool       `json:"shared_tab"`
	ExclusiveWorking bool       `json:"exclusive_working"`
	Resumable        bool       `json:"resumable"`
	Agent            string     `json:"agent"`
	Steps            []taskStep `json:"steps"`
}

func parsePRList(raw any) []int {
	s := strings.TrimSpace(fmt.Sprint(raw))
	if s == "" || s == "<nil>" {
		return []int{}
	}
	var out []int
	if json.Unmarshal([]byte(s), &out) != nil || out == nil {
		return []int{}
	}
	return out
}

func strVal(v any) string {
	if v == nil {
		return ""
	}
	return fmt.Sprint(v)
}

type liveTab struct {
	ref     string
	working bool
}
type taskLive struct {
	tabs          map[string]liveTab
	orchestrators map[string]bool
}

func (snap snapshot) taskLive() taskLive {
	order, places := snap.order()
	tabByID := map[string]liveTab{}
	orchWorking := map[string]bool{}
	for _, a := range order {
		v, p := snap.terms[a], places[a]
		st, _, _ := v.status()
		ref := p.space + "/" + p.name
		lt := liveTab{ref: ref, working: st == "working"}
		if p.id != "" {
			tabByID[p.id] = lt
			tabByID[short(p.id)] = lt
		}
		if p.name == "orchestrator" && st == "working" {
			orchWorking[p.space] = true
		}
	}

	return taskLive{tabByID, orchWorking}
}

func (m *mac) tasksPayload(ctx context.Context) (object, error) {
	if m.db == nil {
		return object{"at": now(), "can_write": false, "orchestrators": map[string]bool{}, "items": []taskItem{}}, nil
	}
	tCols := m.todoColumns(ctx)
	dueExpr := "'' AS due_at"
	if tCols["due_at"] {
		dueExpr = "coalesce(due_at,'') AS due_at"
	}
	recent := time.Now().UTC().AddDate(0, 0, -14).Format(time.RFC3339)
	const selected = `deleted = 0 AND (done_at IS NULL OR done_at = '' OR done_at >= ?)`
	rows, err := m.query(ctx, `SELECT id, title, coalesce(saga,'') AS saga, coalesce(priority,'core') AS priority,
		coalesce(phase,'') AS phase, coalesce(note,'') AS note, coalesce(ticket,'') AS ticket,
		coalesce(prs,'[]') AS prs, coalesce(host,'') AS host, coalesce(tab,'') AS tab,
		coalesce(place,'') AS place, coalesce(agent,'') AS agent, coalesce(session,'') AS session,
		coalesce(done_at,'') AS done_at, `+dueExpr+`, coalesce(at,'') AS at
		FROM todos
		WHERE `+selected+`
		ORDER BY at DESC`, recent)
	if err != nil {
		return nil, err
	}

	sCols := m.stepColumns(ctx)
	detailExpr := "'' AS detail"
	if sCols["detail"] {
		detailExpr = "coalesce(detail,'') AS detail"
	}
	ticketExpr := "'' AS ticket"
	if sCols["ticket"] {
		ticketExpr = "coalesce(ticket,'') AS ticket"
	}
	stepRows, err := m.query(ctx, `SELECT todo, text, `+detailExpr+`, `+ticketExpr+`,
		coalesce(prs,'[]') AS prs, coalesce(done_at,'') AS done_at
		FROM steps WHERE todo IN (SELECT id FROM todos WHERE `+selected+`) ORDER BY at, id`, recent)
	if err != nil {
		return nil, err
	}
	stepsByTodo := map[string][]taskStep{}
	for _, r := range stepRows {
		tid := strVal(r["todo"])
		list := stepsByTodo[tid]
		list = append(list, taskStep{
			Num:    len(list) + 1,
			Text:   strVal(r["text"]),
			Detail: strVal(r["detail"]),
			Ticket: strVal(r["ticket"]),
			PRs:    parsePRList(r["prs"]),
			Done:   strVal(r["done_at"]) != "",
		})
		stepsByTodo[tid] = list
	}

	liveState := m.snapshot().taskLive()
	tabByID, orchWorking := liveState.tabs, liveState.orchestrators
	// Count how many active items claim each live tab so shared orchestrators never fake working state.
	claimCount := map[string]int{}
	for _, r := range rows {
		if strVal(r["done_at"]) != "" {
			continue
		}
		tabID := strVal(r["tab"])
		if tabID == "" {
			continue
		}
		if lt, ok := tabByID[tabID]; ok {
			claimCount[lt.ref]++
		} else if lt, ok := tabByID[short(tabID)]; ok {
			claimCount[lt.ref]++
		}
	}

	items := make([]taskItem, 0, len(rows))
	for _, r := range rows {
		id := strVal(r["id"])
		doneAt := strVal(r["done_at"])
		tabID := strVal(r["tab"])
		place := strVal(r["place"])
		agent := strVal(r["agent"])
		session := strVal(r["session"])

		var lt liveTab
		live := false
		if tabID != "" {
			if hit, ok := tabByID[tabID]; ok {
				lt, live = hit, true
			} else if hit, ok := tabByID[short(tabID)]; ok {
				lt, live = hit, true
			}
		}
		sharedTab := live && claimCount[lt.ref] > 1
		exclusiveWorking := doneAt == "" && live && !sharedTab && lt.working
		peerRef := place
		if live {
			peerRef = lt.ref
		}
		steps := stepsByTodo[id]
		if steps == nil {
			steps = []taskStep{}
		}
		items = append(items, taskItem{
			ID:               id,
			Title:            strVal(r["title"]),
			Saga:             strVal(r["saga"]),
			Priority:         first(strVal(r["priority"]), "core"),
			Phase:            strVal(r["phase"]),
			Note:             strVal(r["note"]),
			Ticket:           strVal(r["ticket"]),
			PRs:              parsePRList(r["prs"]),
			DueAt:            strVal(r["due_at"]),
			DoneAt:           doneAt,
			At:               strVal(r["at"]),
			PeerRef:          peerRef,
			Live:             live,
			SharedTab:        sharedTab,
			ExclusiveWorking: exclusiveWorking,
			Resumable:        !live && session != "" && agent != "",
			Agent:            agent,
			Steps:            steps,
		})
	}

	return object{
		"at":            now(),
		"can_write":     m.ctxBin() != "",
		"orchestrators": orchWorking,
		"items":         items,
	}, nil
}

func (m *mac) tasksHandler(w http.ResponseWriter, r *http.Request) {
	if m.db == nil {
		fail(w, 404, "tasks extension not enabled on this machine")
		return
	}
	data, err := m.tasksPayload(r.Context())
	result(w, data, err)
}

func (m *mac) runCtxTodo(ctx context.Context, args ...string) error {
	bin := m.ctxBin()
	if bin == "" {
		return fmt.Errorf("ctx command not found on host")
	}
	_, err := command(ctx, 15, bin, append([]string{"todo"}, args...)...)
	return err
}

func (m *mac) taskStepHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in struct {
		ID     string `json:"id"`
		Action string `json:"action"`
		Num    int    `json:"num"`
		Text   string `json:"text"`
	}
	if json.Unmarshal(raw, &in) != nil {
		fail(w, 400, "bad json")
		return
	}
	in.ID = strings.TrimSpace(in.ID)
	if !validTaskID.MatchString(in.ID) {
		fail(w, 400, "invalid task id")
		return
	}
	var err error
	switch in.Action {
	case "done", "open":
		if in.Num <= 0 {
			fail(w, 400, "invalid step number")
			return
		}
		err = m.runCtxTodo(r.Context(), "step", in.Action, in.ID, strconv.Itoa(in.Num))
	case "add":
		text := strings.TrimSpace(in.Text)
		if text == "" {
			fail(w, 400, "empty step text")
			return
		}
		err = m.runCtxTodo(r.Context(), "step", in.ID, text)
	default:
		fail(w, 400, "invalid step action")
		return
	}
	if err != nil {
		fail(w, 502, err.Error())
		return
	}
	m.hub.boardsChanged("")
	data, err := m.tasksPayload(r.Context())
	result(w, data, err)
}

func (m *mac) taskSetHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in struct {
		ID       string `json:"id"`
		Action   string `json:"action"`
		Priority string `json:"priority"`
		Due      string `json:"due"`
	}
	if json.Unmarshal(raw, &in) != nil {
		fail(w, 400, "bad json")
		return
	}
	in.ID = strings.TrimSpace(in.ID)
	if !validTaskID.MatchString(in.ID) {
		fail(w, 400, "invalid task id")
		return
	}
	var err error
	switch in.Action {
	case "priority":
		if !slices.Contains(validPriorities, in.Priority) {
			fail(w, 400, "invalid priority")
			return
		}
		err = m.runCtxTodo(r.Context(), "set", in.ID, "-p", in.Priority)
	case "due":
		due := strings.TrimSpace(in.Due)
		if due == "" {
			due = "none"
		}
		err = m.runCtxTodo(r.Context(), "set", in.ID, "--due="+due)
	case "done":
		err = m.runCtxTodo(r.Context(), "done", in.ID)
	case "open":
		err = m.runCtxTodo(r.Context(), "open", in.ID)
	case "drop":
		err = m.runCtxTodo(r.Context(), "rm", in.ID)
	default:
		fail(w, 400, "invalid task action")
		return
	}
	if err != nil {
		fail(w, 502, err.Error())
		return
	}
	m.hub.boardsChanged("")
	data, err := m.tasksPayload(r.Context())
	result(w, data, err)
}

func (m *mac) taskAddHandler(w http.ResponseWriter, r *http.Request) {
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in struct {
		Title    string `json:"title"`
		Saga     string `json:"saga"`
		Priority string `json:"priority"`
		Due      string `json:"due"`
	}
	if json.Unmarshal(raw, &in) != nil {
		fail(w, 400, "bad json")
		return
	}
	title := strings.TrimSpace(in.Title)
	if title == "" {
		fail(w, 400, "empty title")
		return
	}
	priority := first(strings.TrimSpace(in.Priority), "core")
	if !slices.Contains(validPriorities, priority) {
		fail(w, 400, "invalid priority")
		return
	}
	args := []string{"add", "--new", "-p", priority, "--nowhere"}
	if saga := strings.TrimSpace(in.Saga); saga != "" {
		args = append(args, "--saga="+saga)
	}
	if due := strings.TrimSpace(in.Due); due != "" {
		args = append(args, "--due="+due)
	}
	args = append(args, "--", title)
	if err := m.runCtxTodo(r.Context(), args...); err != nil {
		fail(w, 502, err.Error())
		return
	}
	m.hub.boardsChanged("")
	data, err := m.tasksPayload(r.Context())
	result(w, data, err)
}
