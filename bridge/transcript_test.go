package main

import (
	"os"
	"path/filepath"
	"slices"
	"testing"
)

func TestTranscriptFormats(t *testing.T) {
	for kind, lines := range map[string][]string{
		"agy": {
			`{"type":"USER_INPUT","source":"USER_EXPLICIT","content":"<USER_REQUEST>ask</USER_REQUEST><ADDITIONAL_METADATA>hide</ADDITIONAL_METADATA>"}`,
			`{"type":"PLANNER_RESPONSE","source":"MODEL","tool_calls":[{"name":"read"}]}`,
			`{"type":"PLANNER_RESPONSE","source":"MODEL","content":"answer"}`},
		"claude": {
			`{"type":"user","message":{"content":"ask"}}`,
			`{"type":"assistant","message":{"content":[{"type":"tool_use","name":"read"}]}}`,
			`{"type":"user","message":{"content":[{"type":"tool_result","content":"hide"}]}}`,
			`{"type":"assistant","message":{"content":[{"type":"text","text":"answer"}]}}`},
		"codex": {
			`{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"# AGENTS.md instructions"}]}}`,
			`{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"<environment_context>hide"}]}}`,
			`{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"ask"}]}}`,
			`{"type":"response_item","payload":{"type":"function_call","name":"read"}}`,
			`{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"answer"}]}}`},
		"pi": {
			`{"type":"message","id":"sys1","message":{"role":"system","content":"prompt"}}`,
			`{"type":"message","id":"u1","timestamp":"2027-01-02T00:03:26Z","message":{"role":"user","content":[{"type":"text","text":"ask"}]}}`,
			`{"type":"message","id":"a1","timestamp":"2027-01-02T00:03:30Z","message":{"role":"assistant","content":[{"type":"thinking","thinking":"hmm"},{"type":"toolCall","name":"read","arguments":{}}]}}`,
			`{"type":"message","id":"tr1","message":{"role":"toolResult","toolName":"read","content":[{"type":"text","text":"hide"}]}}`,
			`{"type":"message","id":"a2","timestamp":"2027-01-02T00:03:35Z","message":{"role":"assistant","content":[{"type":"thinking","thinking":"done"},{"type":"text","text":"answer"}]}}`},
	} {
		var j journal
		for _, line := range lines {
			if err := j.consume(kind, []byte(line)); err != nil {
				t.Fatal(kind, err)
			}
		}
		entries := j.messages(40)
		if len(entries) != 2 || entries[0].Role != "user" || entries[0].Text != "ask" || entries[1].Role != "assistant" || entries[1].Text != "answer" || !slices.Equal(entries[1].Tools, []string{"read"}) {
			t.Errorf("%s: %+v", kind, entries)
		}
	}
}
func TestSeenAndFooter(t *testing.T) {
	v := view{terminal: terminal{Turn: 3, Labels: map[string]string{"herdr.seen": "4"}}}
	v.Status.State = "done"
	if status, _, unread := v.status(); status != "idle" || unread {
		t.Fatalf("%s, unread=%v", status, unread)
	}
	if !isWaiting("· 2 background tasks") || isWaiting("· 2 background tasks\n• esc to interrupt") {
		t.Fatal("working footer misclassified")
	}
}

func TestResolveClaudeByPID(t *testing.T) {
	home := t.TempDir()
	id := "65bcb071-fd24-445c-b12a-b95c8a8c0d95"
	projDir := filepath.Join(home, ".claude/projects/-tmp-my-project-dir")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	want := filepath.Join(projDir, id+".jsonl")
	if err := os.WriteFile(want, []byte("{}\n"), 0644); err != nil {
		t.Fatal(err)
	}
	sessDir := filepath.Join(home, ".claude/sessions")
	if err := os.MkdirAll(sessDir, 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(sessDir, "34435.json"), []byte(`{"pid":34435,"sessionId":"`+id+`","cwd":"/tmp/my_project_dir"}`), 0644); err != nil {
		t.Fatal(err)
	}
	got, err := resolveClaudeByPID(home, "", 34435)
	if err != nil || got != want {
		t.Fatalf("got %q, err=%v; want %q", got, err, want)
	}
}
