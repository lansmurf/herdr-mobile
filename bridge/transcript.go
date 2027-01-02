package main

import (
	"bufio"
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

func first(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}
func command(ctx context.Context, seconds int, bin string, args ...string) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, time.Duration(seconds)*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, bin, args...)
	cmd.WaitDelay = time.Second
	if len(args) > 0 && args[0] == "send" {
		cmd.Env = append(os.Environ(), "HC_DIRECT=user mobile turn via pixel 10")
	}
	out, err := cmd.Output()
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	var exit *exec.ExitError
	if errors.As(err, &exit) && len(exit.Stderr) > 0 {
		err = fmt.Errorf("%w: %s", exit, strings.TrimSpace(string(exit.Stderr)))
	}
	return out, err
}

type process struct {
	PID       int
	Cwd, Name string
	Argv      []string
}
type terminal struct {
	Address, State, Parent, Name string
	PID                          int
	Argv                         []string
	Cwd                          string
	Foreground                   process
	Status                       struct{ App, State, Title, Msg string }
	Turn                         int64
	StatusMS                     int64 `json:"status_ms"`
	CreatedMS                    int64 `json:"created_ms"`
	Labels                       map[string]string
}

func (t terminal) proc() process {
	p := t.Foreground
	if p.PID == 0 {
		p.PID = t.PID
	}
	if len(p.Argv) == 0 {
		p.Argv = t.Argv
	}
	if p.Cwd == "" {
		p.Cwd = t.Cwd
	}
	return p
}
func (t terminal) kind() string {
	p := t.proc()
	app := first(t.Status.App, p.Name)
	name := ""
	if len(p.Argv) > 0 {
		name = filepath.Base(p.Argv[0])
	}
	switch {
	case app == "antigravity" || app == "agy" || name == "agy":
		return "agy"
	case app == "claude-code" || app == "claude" || name == "claude":
		return "claude"
	case app == "codex" || name == "codex":
		return "codex"
	case app == "pi" || name == "pi":
		return "pi"
	}
	return "shell"
}

var uuidRE = regexp.MustCompile(`^[0-9a-f-]{36}$`)
var agyPath = regexp.MustCompile(`antigravity-cli/(?:presence|conversations)/([0-9a-f-]{36})\.(?:lock|db)`)
var claudeFile = regexp.MustCompile(`/\.claude/projects/[^/]+/[0-9a-f-]{36}\.jsonl$`)
var claudeSlugRE = regexp.MustCompile(`[^A-Za-z0-9-]+`)
var piStampRE = regexp.MustCompile(`^(\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}-\d{3}Z)_`)

func claudeProjectFile(home, cwd, id string) (string, error) {
	if !uuidRE.MatchString(id) {
		return "", nil
	}
	var patterns []string
	if cwd != "" {
		encoded := claudeSlugRE.ReplaceAllString(cwd, "-")
		patterns = append(patterns, filepath.Join(home, ".claude/projects", encoded, id+".jsonl"))
	}
	patterns = append(patterns, filepath.Join(home, ".claude/projects", "*", id+".jsonl"))
	for _, pat := range patterns {
		files, err := filepath.Glob(pat)
		if err != nil {
			return "", err
		}
		if len(files) > 0 {
			return files[len(files)-1], nil
		}
	}
	return "", nil
}

func resolveClaudeByPID(home, fallbackCwd string, pids ...int) (string, error) {
	for _, pid := range pids {
		if pid <= 0 {
			continue
		}
		raw, err := os.ReadFile(filepath.Join(home, ".claude/sessions", strconv.Itoa(pid)+".json"))
		if err != nil {
			continue
		}
		var sess struct {
			SessionID string `json:"sessionId"`
			Cwd       string `json:"cwd"`
		}
		if json.Unmarshal(raw, &sess) != nil || sess.SessionID == "" {
			continue
		}
		if path, err := claudeProjectFile(home, first(sess.Cwd, fallbackCwd), sess.SessionID); err != nil || path != "" {
			return path, err
		}
	}
	return "", nil
}

func resolvePi(home string, t terminal, p process) (string, error) {
	for i, a := range p.Argv {
		if i+1 >= len(p.Argv) {
			break
		}
		if a == "--session" || a == "-s" || a == "--resume" || a == "-r" {
			v := p.Argv[i+1]
			if strings.HasSuffix(v, ".jsonl") {
				if _, err := os.Stat(v); err == nil {
					return v, nil
				}
			}
			if files, _ := filepath.Glob(filepath.Join(home, ".pi/agent/sessions/*/*"+v+"*.jsonl")); len(files) > 0 {
				return files[len(files)-1], nil
			}
		}
	}
	var patterns []string
	if p.Cwd != "" {
		encoded := "--" + strings.ReplaceAll(strings.Trim(p.Cwd, "/"), "/", "-") + "--"
		patterns = append(patterns, filepath.Join(home, ".pi/agent/sessions", encoded, "*.jsonl"))
	}
	patterns = append(patterns, filepath.Join(home, ".pi/agent/sessions", "*", "*.jsonl"))

	var candidates []string
	for _, pat := range patterns {
		files, err := filepath.Glob(pat)
		if err != nil {
			return "", err
		}
		if len(files) > 0 {
			candidates = files
			break
		}
	}
	if len(candidates) == 0 {
		return "", nil
	}

	absDiff := func(a, b int64) int64 {
		if a > b {
			return a - b
		}
		return b - a
	}
	best := ""
	var bestScore int64 = 1<<62 - 1
	var bestMod int64
	for _, f := range candidates {
		info, err := os.Stat(f)
		if err != nil {
			continue
		}
		modMS := info.ModTime().UnixMilli()
		var score int64
		if t.StatusMS > 0 {
			score = absDiff(modMS, t.StatusMS)
		} else {
			score = -modMS
		}
		if t.CreatedMS > 0 {
			if m := piStampRE.FindStringSubmatch(filepath.Base(f)); m != nil {
				if ts, err := time.Parse("2006-01-02T15-04-05-000Z", m[1]); err == nil {
					// Penalize sessions started long before this terminal existed.
					if ts.UnixMilli()+60_000 < t.CreatedMS {
						score += 3600_000
					} else {
						score += absDiff(ts.UnixMilli(), t.CreatedMS) / 10
					}
				}
			}
		}
		if best == "" || score < bestScore || (score == bestScore && modMS > bestMod) {
			best = f
			bestScore = score
			bestMod = modMS
		}
	}
	return best, nil
}

func conversation(ctx context.Context, base string, ids []string) (string, error) {
	slices.Sort(ids)
	ids = slices.Compact(ids)
	path := filepath.Join(base, "conversation_summaries.db")
	if _, err := os.Stat(path); errors.Is(err, os.ErrNotExist) {
		return ids[0], nil
	}
	db, err := openRO(path)
	if err != nil {
		return "", err
	}
	defer db.Close()
	for _, id := range ids {
		var parent sql.NullString
		err := db.QueryRowContext(ctx, "SELECT parent_conversation_id FROM conversation_summaries WHERE conversation_id=?", id).Scan(&parent)
		if errors.Is(err, sql.ErrNoRows) || err == nil && parent.String == "" {
			return id, nil
		}
		if err != nil {
			return "", err
		}
	}
	return ids[0], nil
}
func resolve(ctx context.Context, home string, t terminal) (string, error) {
	kind, p := t.kind(), t.proc()
	if kind == "shell" || strings.HasPrefix(t.Address, "devbox/") {
		return "", nil
	}
	if kind == "pi" {
		return resolvePi(home, t, p)
	}
	base := filepath.Join(home, ".gemini/antigravity-cli")
	agyFile := func(id string) string {
		full := filepath.Join(base, "brain", id, ".system_generated/logs/transcript_full.jsonl")
		if _, err := os.Stat(full); err == nil {
			return full
		}
		return filepath.Join(base, "brain", id, ".system_generated/logs/transcript.jsonl")
	}
	for i, a := range p.Argv {
		if kind == "agy" && strings.HasPrefix(a, "--conversation=") {
			if id := strings.TrimPrefix(a, "--conversation="); uuidRE.MatchString(id) {
				return agyFile(id), nil
			}
		}
		if i+1 >= len(p.Argv) || !uuidRE.MatchString(p.Argv[i+1]) {
			continue
		}
		id := p.Argv[i+1]
		if kind == "claude" && (a == "--resume" || a == "-r") {
			if path, err := claudeProjectFile(home, p.Cwd, id); err != nil || path != "" {
				return path, err
			}
			continue
		}
		var patterns []string
		if kind == "codex" && a == "resume" {
			patterns = []string{".codex/sessions/*/*/*/*" + id + ".jsonl"}
		}
		for _, pat := range patterns {
			files, err := filepath.Glob(filepath.Join(home, pat))
			if err != nil {
				return "", err
			}
			if len(files) > 0 {
				return files[len(files)-1], nil
			}
		}
	}
	if kind == "claude" {
		if path, err := resolveClaudeByPID(home, p.Cwd, p.PID, t.PID); err != nil || path != "" {
			return path, err
		}
	}
	if p.PID <= 0 {
		return "", nil
	}
	pid := strconv.Itoa(p.PID)
	kids, err := command(ctx, 2, "pgrep", "-P", pid)
	var exit *exec.ExitError
	if err != nil && !(errors.As(err, &exit) && exit.ExitCode() == 1) {
		return "", fmt.Errorf("pgrep: %w", err)
	}
	if kind == "claude" {
		var kidPIDs []int
		for _, s := range strings.Fields(string(kids)) {
			if kp, e := strconv.Atoi(s); e == nil && kp > 0 {
				kidPIDs = append(kidPIDs, kp)
			}
		}
		if path, err := resolveClaudeByPID(home, p.Cwd, kidPIDs...); err != nil || path != "" {
			return path, err
		}
	}
	out, err := command(ctx, 3, "lsof", "-nP", "-Fn", "-p", strings.Join(append([]string{pid}, strings.Fields(string(kids))...), ","))
	if err != nil && len(out) == 0 {
		return "", fmt.Errorf("lsof: %w", err)
	}
	if err != nil {
		log.Printf("partial lsof for %s: %v", t.Address, err)
	}
	if kind == "agy" {
		var ids []string
		for _, m := range agyPath.FindAllSubmatch(out, -1) {
			ids = append(ids, string(m[1]))
		}
		if len(ids) > 0 {
			id, err := conversation(ctx, base, ids)
			if err != nil {
				return "", err
			}
			return agyFile(id), nil
		}
	}
	path := ""
	for line := range strings.SplitSeq(string(out), "\n") {
		file := strings.TrimPrefix(line, "n")
		if kind == "codex" && strings.Contains(file, "/.codex/sessions/") && strings.HasSuffix(file, ".jsonl") || kind == "claude" && claudeFile.MatchString(file) {
			path = file
		}
	}
	return path, nil
}

type message struct {
	ID    string   `json:"id"`
	Role  string   `json:"role"`
	Text  string   `json:"text"`
	Tools []string `json:"tools"`
	At    string   `json:"at"`
}
type block struct {
	Type, Name, Text       string
	Args, Input, Arguments map[string]any
}
type record struct {
	Type, Source, Timestamp, UUID, ID string
	CustomType                        string `json:"customType"`
	Created                           string `json:"created_at"`
	Step                              *int   `json:"step_index"`
	Ordinal                           *int
	Content                           json.RawMessage
	Data                              json.RawMessage
	Calls                             []block `json:"tool_calls"`
	Message                           struct {
		Role    string
		Content json.RawMessage
	}
	Payload struct {
		Type, Role, Name string
		Content          json.RawMessage
	}
}

func tool(name string, args object, keys ...string) string {
	name = first(name, "tool")
	for _, key := range keys {
		if v := args[key]; v != nil {
			s := strings.Trim(strings.TrimSpace(fmt.Sprint(v)), `"`)
			if utf8.RuneCountInString(s) > 70 {
				s = clip(s, 67) + "..."
			}
			if s != "" {
				return name + ": " + s
			}
		}
	}
	return name
}

var userRequest = regexp.MustCompile(`(?s)<USER_REQUEST>(.*?)</USER_REQUEST>`)
var metadata = regexp.MustCompile(`(?s)<ADDITIONAL_METADATA>.*?(?:</ADDITIONAL_METADATA>|$)`)

func cleanUser(s string) string {
	if m := userRequest.FindStringSubmatch(s); m != nil {
		return strings.TrimSpace(m[1])
	}
	return strings.TrimSpace(metadata.ReplaceAllString(s, ""))
}
func headline(text string) string {
	for line := range strings.SplitSeq(text, "\n") {
		if strings.HasPrefix(strings.TrimSpace(line), "```") {
			continue
		}
		line = strings.ReplaceAll(line, "`", "")
		s := strings.TrimSpace(strings.ReplaceAll(strings.TrimLeft(line, "#>*- \t"), "**", ""))
		if s != "" {
			return clip(s, 160)
		}
	}
	return ""
}

func excerpt(text string, limit int) string {
	inFence := false
	var parts []string
	total := 0
	for line := range strings.SplitSeq(text, "\n") {
		t := strings.TrimSpace(line)
		if strings.HasPrefix(t, "```") {
			inFence = !inFence
			continue
		}
		if inFence || t == "" || strings.HasPrefix(t, "┌") || strings.HasPrefix(t, "├") || strings.HasPrefix(t, "└") || t == "---" {
			continue
		}
		s := strings.ReplaceAll(t, "`", "")
		s = strings.TrimSpace(strings.ReplaceAll(strings.TrimLeft(s, "#>*- \t"), "**", ""))
		if s == "" {
			continue
		}
		parts = append(parts, s)
		total += utf8.RuneCountInString(s) + 1
		if total >= limit || len(parts) >= 4 {
			break
		}
	}
	return clip(strings.Join(parts, " "), limit)
}

type replySummary struct {
	preview  string
	summary  string
	prompt   string
	goal     bool
	question bool
}

// Keep the last 100 entries and the byte offset of the last complete JSON value.
// A writer may split a single record over multiple filesystem notifications.
type journal struct {
	info    os.FileInfo
	offset  int64
	count   int
	entries []message
	pending []string
	latest  replySummary
}

func (j *journal) consume(kind string, line []byte) error {
	var r record
	if err := json.Unmarshal(line, &r); err != nil {
		return err
	}
	id, at := strconv.Itoa(j.count), r.Timestamp
	var role string
	var raw json.RawMessage
	switch kind {
	case "agy":
		if r.Step != nil {
			id = strconv.Itoa(*r.Step)
		}
		at = r.Created
		switch {
		case r.Type == "USER_INPUT" && r.Source == "USER_EXPLICIT":
			role = "user"
		case r.Type == "PLANNER_RESPONSE" && r.Source == "MODEL":
			role = "assistant"
			for _, call := range r.Calls {
				j.pending = append(j.pending, tool(call.Name, call.Args, "toolSummary", "Path", "CommandLine"))
			}
		default:
			return nil
		}
		raw = r.Content
	case "claude":
		role = r.Type
		id = clip(first(r.UUID, id), 10)
		raw = r.Message.Content
	case "codex":
		if r.Type != "response_item" {
			return nil
		}
		if r.Ordinal != nil {
			id = strconv.Itoa(*r.Ordinal)
		}
		switch r.Payload.Type {
		case "function_call", "custom_tool_call":
			j.pending = append(j.pending, first(r.Payload.Name, "tool"))
			return nil
		case "message":
			role = r.Payload.Role
			raw = r.Payload.Content
		}
	case "pi":
		if r.Type == "custom" && r.CustomType == "goal-state" {
			var g struct{ Goal any }
			if json.Unmarshal(r.Data, &g) == nil {
				j.latest.goal = g.Goal != nil
			}
			return nil
		}
		if r.Type == "custom_message" && r.CustomType == "goal-contract" {
			var text string
			if json.Unmarshal(r.Content, &text) == nil && strings.Contains(text, "Goal mode is inactive") {
				j.latest.goal = false
			}
			return nil
		}
		if r.Type != "message" {
			return nil
		}
		role = r.Message.Role
		id = clip(first(r.ID, id), 10)
		raw = r.Message.Content
	}
	if role != "assistant" && role != "user" {
		return nil
	}
	var text string
	if len(raw) > 0 && raw[0] == '[' {
		var parts []block
		if err := json.Unmarshal(raw, &parts); err != nil {
			return err
		}
		var lines []string
		for _, b := range parts {
			switch b.Type {
			case "text", "input_text", "output_text":
				lines = append(lines, b.Text)
			case "tool_use":
				if role == "assistant" {
					j.pending = append(j.pending, tool(b.Name, b.Input, "description", "file_path", "command"))
				}
			case "toolCall":
				if role == "assistant" {
					j.pending = append(j.pending, tool(b.Name, b.Arguments, "command", "path", "file_path", "query", "url", "description"))
				}
			}
		}
		text = strings.Join(lines, "\n")
	} else if len(raw) > 0 {
		if err := json.Unmarshal(raw, &text); err != nil {
			return err
		}
	}
	text = strings.TrimSpace(text)
	tools := []string{}
	if role == "user" {
		if kind == "codex" && (strings.HasPrefix(text, "# AGENTS.md") || strings.HasPrefix(text, "<environment_context>") || strings.HasPrefix(text, "<permissions")) {
			return nil
		}
		text = cleanUser(text)
		if kind == "claude" && strings.HasPrefix(text, "<local-command") {
			return nil
		}
	}
	if text == "" {
		return nil
	}
	if role == "assistant" {
		tools = append(tools, j.pending...)
		j.pending = nil
		j.latest = replySummary{preview: headline(text), summary: excerpt(text, 360), prompt: j.latest.prompt, goal: j.latest.goal, question: strings.HasSuffix(text, "?")}
	} else if role == "user" && !strings.HasPrefix(strings.TrimSpace(text), "<hc from=") {
		j.latest.prompt = headline(text)
		low := strings.ToLower(strings.TrimSpace(text))
		j.latest.goal = low == "/goal" || strings.HasPrefix(low, "/goal ") || strings.HasPrefix(low, "/goal\n")
		if kind == "agy" && len(j.pending) > 0 && len(j.entries) > 0 {
			last := &j.entries[len(j.entries)-1]
			if last.Role == "assistant" {
				last.Tools = append(slices.Clone(last.Tools), j.pending...)
				j.pending = nil
			}
		}
	} else if kind == "agy" && len(j.pending) > 0 && len(j.entries) > 0 {
		last := &j.entries[len(j.entries)-1]
		if last.Role == "assistant" {
			last.Tools = append(slices.Clone(last.Tools), j.pending...)
			j.pending = nil
		}
	}
	j.entries = append(j.entries, message{role[:1] + "-" + id, role, text, tools, at})
	if len(j.entries) > 100 {
		j.entries = j.entries[1:]
	}
	j.count++
	return nil
}
func (j *journal) read(kind, path string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	if j.info == nil || !os.SameFile(j.info, info) || info.Size() < j.info.Size() || info.Size() == j.info.Size() && !info.ModTime().Equal(j.info.ModTime()) {
		*j = journal{}
	}
	j.info = info
	if _, err := f.Seek(j.offset, 0); err != nil {
		return err
	}
	reader := bufio.NewReader(f)
	for {
		line, err := reader.ReadBytes('\n')
		if err != nil && err != io.EOF {
			return err
		}
		if len(bytes.TrimSpace(line)) > 0 {
			if err == io.EOF && !json.Valid(line) {
				break
			}
			if e := j.consume(kind, line); e != nil {
				log.Printf("skipping malformed %s record at byte %d: %v", kind, j.offset, e)
			}
		}
		j.offset += int64(len(line))
		if err == io.EOF {
			break
		}
	}
	return nil
}
func (j *journal) messages(limit int) []message {
	base := j.entries[max(0, len(j.entries)-limit):]
	m := make([]message, 0, len(base)+1)
	m = append(m, base...)
	if len(j.pending) > 0 {
		m = append(m, message{"a-working", "assistant", "", slices.Clone(j.pending), ""})
	}
	return m
}
