package opngw

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

// streamRequest is one call the fake proxy saw.
type streamRequest struct {
	method, uri, contentType string
	body                     []byte
}

// fakeStream answers stream and media calls and records them.
type fakeStream struct {
	mu   sync.Mutex
	seen []streamRequest
	// answer, when set, answers every call.
	answer func(w http.ResponseWriter, r *http.Request)
}

func (f *fakeStream) last() streamRequest {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.seen[len(f.seen)-1]
}

func (f *fakeStream) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	f.mu.Lock()
	f.seen = append(f.seen, streamRequest{r.Method, r.URL.RequestURI(), r.Header.Get("content-type"), body})
	answer := f.answer
	f.mu.Unlock()
	if answer != nil {
		answer(w, r)
		return
	}
	p := r.URL.Path
	video := map[string]any{"id": "v1", "status": map[string]any{"state": "ready"}, "watermark": map[string]any{"id": "w1"}}
	switch {
	case strings.HasSuffix(p, "/token"):
		writeJSON(w, 200, map[string]any{"token": "tok"})
	case strings.HasSuffix(p, "/downloads"):
		writeJSON(w, 200, map[string]any{"default": map[string]any{"status": "ready", "url": "u", "percentComplete": 100}})
	case strings.HasSuffix(p, "/vtt"):
		w.Header().Set("content-type", "text/vtt")
		_, _ = w.Write([]byte("WEBVTT\n"))
	case strings.HasSuffix(p, "/captions"):
		writeJSON(w, 200, []any{map[string]any{"language": "de", "label": "de", "status": "ready"}})
	case strings.Contains(p, "/captions/"):
		writeJSON(w, 200, map[string]any{"language": "de", "label": "de", "status": "ready"})
	case strings.HasSuffix(p, "/watermarks") && r.Method == http.MethodGet:
		writeJSON(w, 200, []any{map[string]any{"id": "w1"}})
	case strings.Contains(p, "/watermarks"):
		writeJSON(w, 200, map[string]any{"id": "w1", "name": "logo"})
	case strings.HasSuffix(p, "/direct_upload"):
		writeJSON(w, 200, map[string]any{"uploadURL": "https://up", "id": "v2", "watermark": nil, "scheduledDeletion": nil})
	case strings.HasSuffix(p, "/videos"):
		writeJSON(w, 200, []any{video})
	case strings.HasPrefix(p, "/v1/media/"):
		w.Header().Set("content-type", "image/jpeg")
		_, _ = w.Write([]byte("JPEG"))
	case r.Method == http.MethodDelete:
		writeJSON(w, 200, map[string]any{})
	default:
		writeJSON(w, 200, video)
	}
}

func streamEnv(t *testing.T) (*Env, *fakeStream) {
	t.Helper()
	f := &fakeStream{}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	env, err := New(Options{
		LookupEnv: func(name string) (string, bool) {
			switch name {
			case "OPNGW_BINDINGS_URL":
				return srv.URL, true
			case "OPNGW_BINDINGS":
				return `{"STREAM":{"kind":"stream"},"MEDIA":{"kind":"media"},"cache":{"kind":"sqlite"}}`, true
			}
			return "", false
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	return env, f
}

func jsonBody(t *testing.T, r streamRequest) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(r.body, &m); err != nil {
		t.Fatalf("body %q: %v", r.body, err)
	}
	return m
}

func TestStreamCalls(t *testing.T) {
	ctx := context.Background()
	env, f := streamEnv(t)
	if _, err := env.Stream("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.Stream("missing"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("missing: %v", err)
	}
	s, err := env.Stream("STREAM")
	if err != nil {
		t.Fatal(err)
	}
	if s.Name() != "STREAM" {
		t.Fatal(s.Name())
	}
	const base = "/v1/stream/STREAM/"

	v, err := s.Upload(ctx, "https://example.com/a.mp4", StreamUploadParams{Creator: "me", WatermarkID: "w1"})
	if err != nil || v.ID != "v1" || v.Watermark == nil || v.Watermark.ID != "w1" {
		t.Fatalf("upload = %+v %v", v, err)
	}
	last := f.last()
	if last.method != "POST" || last.uri != base+"upload" || last.contentType != "application/json" {
		t.Fatalf("upload request = %+v", last)
	}
	if b := jsonBody(t, last); b["url"] != "https://example.com/a.mp4" || b["creator"] != "me" || b["watermarkId"] != "w1" || len(b) != 3 {
		t.Fatalf("upload body = %v", b)
	}

	d, err := s.CreateDirectUpload(ctx, StreamDirectUploadParams{MaxDurationSeconds: 60})
	if err != nil || d.UploadURL != "https://up" || d.ID != "v2" {
		t.Fatalf("direct = %+v %v", d, err)
	}
	if b := jsonBody(t, f.last()); b["maxDurationSeconds"] != float64(60) {
		t.Fatalf("direct body = %v", b)
	}
	count := len(f.seen)
	var se *StreamError
	if _, err := s.CreateDirectUpload(ctx, StreamDirectUploadParams{}); !errors.As(err, &se) || se.Name != StreamBadRequestError || se.Code != 10006 || se.StatusCode != 400 || len(f.seen) != count {
		t.Fatalf("direct without max = %v", err)
	}

	if _, err := s.Clip(ctx, "v1", StreamClipParams{StartTimeSeconds: 1, EndTimeSeconds: 5}); err != nil {
		t.Fatal(err)
	}
	if b := jsonBody(t, f.last()); b["id"] != "v1" || b["startTimeSeconds"] != float64(1) || b["endTimeSeconds"] != float64(5) {
		t.Fatalf("clip body = %v", b)
	}

	list, err := s.Videos().List(ctx, StreamListParams{Limit: 2, After: "2026-01-01T00:00:00Z", AfterComp: "gt"})
	if err != nil || len(list) != 1 {
		t.Fatalf("list = %v %v", list, err)
	}
	if u := f.last().uri; u != base+"videos?after=2026-01-01T00%3A00%3A00Z&afterComp=gt&limit=2" {
		t.Fatalf("list uri = %s", u)
	}
	if _, err := s.Videos().List(ctx, StreamListParams{}); err != nil || f.last().uri != base+"videos" {
		t.Fatalf("plain list: %v %s", err, f.last().uri)
	}

	h := s.Video("v 1")
	if h.ID() != "v 1" {
		t.Fatal(h.ID())
	}
	if _, err := h.Details(ctx); err != nil || f.last().uri != base+"videos/v%201" || f.last().method != "GET" {
		t.Fatalf("details: %v %+v", err, f.last())
	}
	yes := true
	if _, err := h.Update(ctx, StreamUpdateParams{RequireSignedURLs: &yes}); err != nil || f.last().method != "POST" {
		t.Fatalf("update: %v", err)
	}
	if err := h.Delete(ctx); err != nil || f.last().method != "DELETE" {
		t.Fatalf("delete: %v", err)
	}
	at := time.Date(2026, 12, 5, 10, 0, 0, 0, time.UTC)
	token, err := h.GenerateToken(ctx, StreamTokenOptions{ExpiresAt: at, Downloadable: &yes})
	if err != nil || token != "tok" {
		t.Fatalf("token = %q %v", token, err)
	}
	if b := jsonBody(t, f.last()); b["expiresAt"] != "2026-12-05T10:00:00Z" || b["downloadable"] != true || len(b) != 2 {
		t.Fatalf("token body = %v", b)
	}

	dl, err := h.Downloads().Generate(ctx, "")
	if err != nil || dl.Default == nil || dl.Default.Status != "ready" {
		t.Fatalf("downloads = %+v %v", dl, err)
	}
	if b := jsonBody(t, f.last()); b["type"] != "default" {
		t.Fatalf("downloads body = %v", b)
	}
	if _, err := h.Downloads().Get(ctx); err != nil || f.last().method != "GET" {
		t.Fatal(err)
	}
	if err := h.Downloads().Delete(ctx, "default"); err != nil || f.last().method != "DELETE" {
		t.Fatal(err)
	}
	if err := h.Downloads().Delete(ctx, "audio"); !errors.As(err, &se) || se.Name != StreamBadRequestError {
		t.Fatalf("audio download: %v", err)
	}

	c, err := h.Captions().Upload(ctx, "de", strings.NewReader("WEBVTT\n"))
	if err != nil || c.Language != "de" {
		t.Fatalf("caption = %+v %v", c, err)
	}
	if l := f.last(); l.method != "PUT" || l.uri != base+"videos/v%201/captions/de" || l.contentType != "text/vtt" || string(l.body) != "WEBVTT\n" {
		t.Fatalf("caption request = %+v", l)
	}
	if cs, err := h.Captions().List(ctx, "de"); err != nil || len(cs) != 1 || f.last().uri != base+"videos/v%201/captions?language=de" {
		t.Fatalf("captions = %v %v %s", cs, err, f.last().uri)
	}
	if vtt, err := h.Captions().Get(ctx, "de"); err != nil || string(vtt) != "WEBVTT\n" || f.last().uri != base+"videos/v%201/captions/de/vtt" {
		t.Fatalf("vtt = %q %v", vtt, err)
	}
	if err := h.Captions().Delete(ctx, "de"); err != nil || f.last().method != "DELETE" {
		t.Fatal(err)
	}
	if _, err := h.Captions().Generate(ctx, "de"); err != nil || f.last().uri != base+"videos/v%201/captions/de/generate" {
		t.Fatal(err)
	}

	opacity := 0.5
	wm, err := s.Watermarks().Generate(ctx, strings.NewReader("PNG"), StreamWatermarkParams{Name: "logo", Opacity: &opacity})
	if err != nil || wm.ID != "w1" {
		t.Fatalf("watermark = %+v %v", wm, err)
	}
	l := f.last()
	_, params, _ := mime.ParseMediaType(l.contentType)
	mr := multipart.NewReader(bytes.NewReader(l.body), params["boundary"])
	parts := map[string]string{}
	for {
		p, err := mr.NextPart()
		if err != nil {
			break
		}
		data, _ := io.ReadAll(p)
		parts[p.FormName()] = string(data)
	}
	if parts["file"] != "PNG" || parts["name"] != "logo" || parts["opacity"] != "0.5" || len(parts) != 3 {
		t.Fatalf("watermark parts = %v", parts)
	}
	count = len(f.seen)
	if _, err := s.Watermarks().Generate(ctx, "https://example.com/logo.png", StreamWatermarkParams{}); !errors.As(err, &se) || se.Name != StreamBadRequestError || len(f.seen) != count {
		t.Fatalf("watermark url: %v", err)
	}
	if ws, err := s.Watermarks().List(ctx); err != nil || len(ws) != 1 {
		t.Fatal(ws, err)
	}
	if _, err := s.Watermarks().Get(ctx, "w1"); err != nil || f.last().uri != base+"watermarks/w1" {
		t.Fatal(err)
	}
	if err := s.Watermarks().Delete(ctx, "w1"); err != nil || f.last().method != "DELETE" {
		t.Fatal(err)
	}
}

func TestStreamErrors(t *testing.T) {
	env, f := streamEnv(t)
	s, _ := env.Stream("STREAM")
	cases := []struct {
		status int
		code   string
		number int
		name   string
		want   int
	}{
		{400, "stream_bad_request", 10006, StreamBadRequestError, 10006},
		{404, "stream_not_found", 10005, StreamNotFoundError, 10005},
		{404, "binding_not_found", 10005, StreamNotFoundError, 10005},
		{404, "unknown_call", 0, StreamNotFoundError, 404},
		{403, "stream_forbidden", 10000, StreamForbiddenError, 10000},
		{403, "denied", 0, StreamForbiddenError, 403},
		{429, "stream_rate_limited", 10011, StreamRateLimitedError, 10011},
		{413, "stream_max_file_size", 10004, StreamMaxFileSizeError, 10004},
		{500, "stream_internal", 10002, StreamInternalError, 10002},
		{502, "", 0, StreamInternalError, 502},
	}
	for _, c := range cases {
		f.answer = func(w http.ResponseWriter, r *http.Request) {
			if c.code == "" {
				w.WriteHeader(c.status)
				return
			}
			w.Header().Set(errorHeader, c.code)
			writeJSON(w, c.status, map[string]any{"error": map[string]any{"code": c.code, "message": "boom", "status": c.number}})
		}
		_, err := s.Video("v").Details(context.Background())
		var se *StreamError
		if !errors.As(err, &se) || se.Name != c.name || se.Code != c.want || se.StatusCode != c.status {
			t.Fatalf("%s: %v (%+v)", c.code, err, se)
		}
	}
}

func TestMediaTransform(t *testing.T) {
	ctx := context.Background()
	env, f := streamEnv(t)
	if _, err := env.Media("STREAM"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	m, err := env.Media("MEDIA")
	if err != nil {
		t.Fatal(err)
	}
	res, err := m.Input(strings.NewReader("MP4")).
		Transform(MediaTransform{Width: 320, Height: 240, Fit: "cover"}).
		Output(ctx, MediaOutput{Mode: "frame", Time: "2s", Format: "jpg"})
	if err != nil {
		t.Fatal(err)
	}
	media, _ := io.ReadAll(res.Media())
	if res.ContentType() != "image/jpeg" || string(res.Bytes()) != "JPEG" || string(media) != "JPEG" {
		t.Fatalf("result = %s %q", res.ContentType(), res.Bytes())
	}
	l := f.last()
	if l.uri != "/v1/media/MEDIA/transform" || l.method != "POST" {
		t.Fatalf("request = %+v", l)
	}
	_, params, _ := mime.ParseMediaType(l.contentType)
	mr := multipart.NewReader(bytes.NewReader(l.body), params["boundary"])
	parts := map[string]string{}
	for {
		p, err := mr.NextPart()
		if err != nil {
			break
		}
		data, _ := io.ReadAll(p)
		parts[p.FormName()] = string(data)
	}
	var options map[string]any
	_ = json.Unmarshal([]byte(parts["options"]), &options)
	want := `{"output":{"format":"jpg","mode":"frame","time":"2s"},"transform":{"fit":"cover","height":240,"width":320}}`
	if got, _ := json.Marshal(options); string(got) != want || parts["input"] != "MP4" {
		t.Fatalf("parts = %s %q", got, parts["input"])
	}

	no := false
	bad := []struct {
		tr  MediaTransform
		out MediaOutput
	}{
		{MediaTransform{Width: 5}, MediaOutput{}},
		{MediaTransform{Height: 2001}, MediaOutput{}},
		{MediaTransform{Fit: "pad"}, MediaOutput{}},
		{MediaTransform{}, MediaOutput{Mode: "gif"}},
		{MediaTransform{}, MediaOutput{Mode: "video", Format: "png"}},
		{MediaTransform{}, MediaOutput{Mode: "frame", Format: "m4a"}},
		{MediaTransform{}, MediaOutput{Mode: "audio", Audio: &no}},
		{MediaTransform{}, MediaOutput{Mode: "spritesheet", ImageCount: 101}},
	}
	count := len(f.seen)
	for _, b := range bad {
		_, err := m.Input(strings.NewReader("x")).Transform(b.tr).Output(ctx, b.out)
		var me *MediaError
		if !errors.As(err, &me) || me.Code != 9401 {
			t.Fatalf("%+v: %v", b, err)
		}
	}
	if len(f.seen) != count {
		t.Fatal("a refused output called the proxy")
	}
	big := io.LimitReader(zeros{}, mediaMaxInput+1)
	var me *MediaError
	if _, err := m.Input(big).Output(ctx, MediaOutput{}); !errors.As(err, &me) || me.Code != 9402 {
		t.Fatalf("big: %v", err)
	}
	in := m.Input(strings.NewReader("x"))
	if _, err := in.Output(ctx, MediaOutput{Mode: "audio", Format: "m4a"}); err != nil {
		t.Fatal(err)
	}
	if _, err := in.Output(ctx, MediaOutput{}); !errors.As(err, &me) || me.Code != 9401 {
		t.Fatalf("second use: %v", err)
	}

	f.answer = func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set(errorHeader, "media_9523")
		writeJSON(w, 422, map[string]any{"error": map[string]any{"code": "media_9523", "message": "the job failed", "status": 9523}})
	}
	if _, err := m.Input(strings.NewReader("x")).Output(ctx, MediaOutput{}); !errors.As(err, &me) || me.Code != 9523 || me.Message != "the job failed" || me.Status != 422 {
		t.Fatalf("media_9523: %v", err)
	}
	f.answer = func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set(errorHeader, "binding_not_found")
		writeJSON(w, 404, map[string]any{"error": map[string]any{"code": "binding_not_found", "message": "no"}})
	}
	if _, err := m.Input(strings.NewReader("x")).Output(ctx, MediaOutput{}); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("binding_not_found: %v", err)
	}
}

type zeros struct{}

func (zeros) Read(p []byte) (int, error) {
	clear(p)
	return len(p), nil
}
