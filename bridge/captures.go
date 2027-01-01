package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

var validCaptureID = regexp.MustCompile(`^[A-Za-z0-9._-]{1,120}$`)
var validMediaFile = regexp.MustCompile(`^[A-Za-z0-9._-]{1,80}$`)

type captureMedia struct {
	File string `json:"file"`
	URL  string `json:"url"`
}

type captureItem struct {
	ID      string         `json:"id"`
	URL     string         `json:"url"`
	RawText string         `json:"raw_text"`
	Note    string         `json:"note"`
	Author  string         `json:"author"`
	Title   string         `json:"title"`
	Summary string         `json:"summary"`
	Area    string         `json:"area"`
	Kind    string         `json:"kind"`
	Tags    []string       `json:"tags"`
	Media   []captureMedia `json:"media"`
	Status  string         `json:"status"`
	At      string         `json:"at"`
}

func (m *mac) hasCapturesTable() bool {
	if m.db == nil {
		return false
	}
	var name string
	return m.db.QueryRow("SELECT name FROM sqlite_master WHERE type='table' AND name='captures'").Scan(&name) == nil && name == "captures"
}

func (m *mac) captureMediaDir() string {
	stateDir := strings.TrimSpace(os.Getenv("CTX_STATE_DIR"))
	if stateDir == "" {
		stateDir = filepath.Join(m.home, ".local", "state", "ctx")
	}
	return filepath.Join(stateDir, "media")
}

func parseStringList(raw any) []string {
	s := strings.TrimSpace(fmt.Sprint(raw))
	if s == "" || s == "<nil>" {
		return []string{}
	}
	var out []string
	if json.Unmarshal([]byte(s), &out) != nil || out == nil {
		return []string{}
	}
	return out
}

func parseMediaList(raw any) []captureMedia {
	s := strings.TrimSpace(fmt.Sprint(raw))
	if s == "" || s == "<nil>" {
		return []captureMedia{}
	}
	var out []captureMedia
	if json.Unmarshal([]byte(s), &out) != nil || out == nil {
		return []captureMedia{}
	}
	return out
}

func (m *mac) capturesPayload(ctx context.Context) (object, error) {
	if !m.hasCapturesTable() {
		return object{"at": now(), "can_write": false, "items": []captureItem{}}, nil
	}
	rows, err := m.query(ctx, `SELECT id, coalesce(url,'') AS url, coalesce(raw_text,'') AS raw_text,
		coalesce(note,'') AS note, coalesce(author,'') AS author, coalesce(title,'') AS title,
		coalesce(summary,'') AS summary, coalesce(area,'') AS area, coalesce(kind,'') AS kind,
		coalesce(tags,'[]') AS tags, coalesce(media,'[]') AS media, coalesce(status,'pending') AS status,
		coalesce(at,'') AS at
		FROM captures
		WHERE archived = 0
		ORDER BY at DESC LIMIT 120`)
	if err != nil {
		return nil, err
	}
	items := make([]captureItem, 0, len(rows))
	for _, r := range rows {
		items = append(items, captureItem{
			ID:      strVal(r["id"]),
			URL:     strVal(r["url"]),
			RawText: strVal(r["raw_text"]),
			Note:    strVal(r["note"]),
			Author:  strVal(r["author"]),
			Title:   strVal(r["title"]),
			Summary: strVal(r["summary"]),
			Area:    strVal(r["area"]),
			Kind:    strVal(r["kind"]),
			Tags:    parseStringList(r["tags"]),
			Media:   parseMediaList(r["media"]),
			Status:  first(strVal(r["status"]), "pending"),
			At:      strVal(r["at"]),
		})
	}
	return object{
		"at":        now(),
		"can_write": m.ctxBin() != "",
		"items":     items,
	}, nil
}

func (m *mac) capturesHandler(w http.ResponseWriter, r *http.Request) {
	if !m.hasCapturesTable() {
		fail(w, 404, "captures extension not enabled on this machine")
		return
	}
	data, err := m.capturesPayload(r.Context())
	result(w, data, err)
}

func (m *mac) captureMediaHandler(w http.ResponseWriter, r *http.Request) {
	id := strings.TrimSpace(r.URL.Query().Get("id"))
	file := strings.TrimSpace(r.URL.Query().Get("file"))
	if !validCaptureID.MatchString(id) || !validMediaFile.MatchString(file) || strings.Contains(file, "..") {
		fail(w, 400, "invalid media reference")
		return
	}
	path := filepath.Join(m.captureMediaDir(), id, file)
	info, err := os.Stat(path)
	if err != nil || info.IsDir() {
		fail(w, 404, "media not found")
		return
	}
	w.Header().Set("Cache-Control", "private, max-age=86400")
	http.ServeFile(w, r, path)
}

func (m *mac) captureAddHandler(w http.ResponseWriter, r *http.Request) {
	bin := m.ctxBin()
	if bin == "" {
		fail(w, 503, "ctx command not found on host")
		return
	}
	var urlStr, textStr, noteStr, areaStr, tmpImage string
	ct := strings.ToLower(r.Header.Get("Content-Type"))
	if strings.HasPrefix(ct, "multipart/form-data") {
		r.Body = http.MaxBytesReader(w, r.Body, 20<<20)
		if err := r.ParseMultipartForm(20 << 20); err != nil {
			fail(w, 400, "invalid multipart upload: "+err.Error())
			return
		}
		urlStr = strings.TrimSpace(r.FormValue("url"))
		textStr = strings.TrimSpace(r.FormValue("text"))
		noteStr = strings.TrimSpace(r.FormValue("note"))
		areaStr = strings.TrimSpace(r.FormValue("area"))
		if f, hdr, err := r.FormFile("file"); err == nil {
			defer f.Close()
			ext := strings.ToLower(filepath.Ext(hdr.Filename))
			if ext == "" || len(ext) > 8 {
				ext = ".jpg"
			}
			tmp, err := os.CreateTemp("", "herdr-cap-*"+ext)
			if err != nil {
				fail(w, 500, err.Error())
				return
			}
			tmpImage = tmp.Name()
			defer os.Remove(tmpImage)
			if _, err := io.Copy(tmp, f); err != nil {
				tmp.Close()
				fail(w, 500, err.Error())
				return
			}
			tmp.Close()
		}
	} else {
		raw, ok := body(w, r)
		if !ok {
			return
		}
		var in struct {
			URL  string `json:"url"`
			Text string `json:"text"`
			Note string `json:"note"`
			Area string `json:"area"`
		}
		if json.Unmarshal(raw, &in) != nil {
			fail(w, 400, "bad json")
			return
		}
		urlStr = strings.TrimSpace(in.URL)
		textStr = strings.TrimSpace(in.Text)
		noteStr = strings.TrimSpace(in.Note)
		areaStr = strings.TrimSpace(in.Area)
	}

	if urlStr == "" && textStr == "" && noteStr == "" && tmpImage == "" {
		fail(w, 400, "empty capture")
		return
	}

	args := []string{"capture", "add", "--async", "--json"}
	if urlStr != "" {
		args = append(args, "--url", urlStr)
	}
	if noteStr != "" {
		args = append(args, "--note", noteStr)
	}
	if areaStr != "" {
		args = append(args, "--area", areaStr)
	}
	if tmpImage != "" {
		args = append(args, "--image", tmpImage)
	}
	if textStr != "" {
		args = append(args, "--", textStr)
	}

	out, err := command(r.Context(), 15, bin, args...)
	if err != nil {
		fail(w, 502, err.Error())
		return
	}
	var created object
	if json.Unmarshal(out, &created) != nil {
		created = object{"raw": strings.TrimSpace(string(out))}
	}
	m.hub.publish("", true)
	reply(w, 200, object{"ok": true, "capture": created})
}

func (m *mac) captureActionHandler(w http.ResponseWriter, r *http.Request) {
	bin := m.ctxBin()
	if bin == "" {
		fail(w, 503, "ctx command not found on host")
		return
	}
	raw, ok := body(w, r)
	if !ok {
		return
	}
	var in struct {
		ID     string `json:"id"`
		Action string `json:"action"`
		Area   string `json:"area"`
	}
	if json.Unmarshal(raw, &in) != nil {
		fail(w, 400, "bad json")
		return
	}
	in.ID = strings.TrimSpace(in.ID)
	if !validCaptureID.MatchString(in.ID) {
		fail(w, 400, "invalid capture id")
		return
	}
	var args []string
	switch in.Action {
	case "archive":
		args = []string{"capture", "archive", in.ID}
	case "unarchive":
		args = []string{"capture", "unarchive", in.ID}
	case "enrich":
		args = []string{"capture", "enrich", in.ID}
	case "area":
		if strings.TrimSpace(in.Area) == "" {
			fail(w, 400, "empty area")
			return
		}
		args = []string{"capture", "set", in.ID, "--area", strings.TrimSpace(in.Area)}
	default:
		fail(w, 400, "invalid capture action")
		return
	}
	timeout := 15
	if in.Action == "enrich" {
		timeout = 55
	}
	if _, err := command(r.Context(), timeout, bin, args...); err != nil {
		fail(w, 502, err.Error())
		return
	}
	m.hub.publish("", true)
	data, err := m.capturesPayload(r.Context())
	result(w, data, err)
}
