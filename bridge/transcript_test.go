package main

import (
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
