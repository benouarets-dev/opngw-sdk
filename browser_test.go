package opngw

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
)

// fakeBrowser answers the browser calls of the bindings RPC with canned answers.
func fakeBrowser(t *testing.T) (*Env, string) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		p := r.URL.EscapedPath()
		switch {
		case r.Method == "POST" && p == "/v1/browser/web/v1/devtools/browser":
			writeJSON(w, 200, map[string]any{"sessionId": "s-" + r.URL.Query().Get("keep_alive")})
		case r.Method == "GET" && p == "/v1/browser/web/v1/devtools/browser/s1":
			writeJSON(w, 200, map[string]any{"sessionId": "s1", "startTime": 1000, "connectionId": "c1", "connectionStartTime": 1100})
		case r.Method == "GET" && p == "/v1/browser/web/v1/devtools/browser/gone":
			fail(w, r, 404, "session_not_found", "no such session")
		case p == "/v1/browser/web/v1/devtools/browser/s1/live_view":
			q := r.URL.Query()
			u := "https://console.example/browser/live/tok?mode=" + q.Get("mode") + "&target_id=" + q.Get("target_id") + "&expires_in_ms=" + q.Get("expires_in_ms")
			writeJSON(w, 200, map[string]any{"liveViewUrl": u, "devtoolsFrontendUrl": u, "expiresAt": 5})
		case r.Method == "DELETE" && p == "/v1/browser/web/v1/devtools/browser/s1":
			writeJSON(w, 200, map[string]any{"status": "closing"})
		case p == "/v1/browser/web/v1/sessions":
			writeJSON(w, 200, map[string]any{"sessions": []any{map[string]any{"sessionId": "s1", "startTime": 1000}}})
		case p == "/v1/browser/web/v1/history":
			writeJSON(w, 200, map[string]any{"history": []any{map[string]any{"sessionId": "s0", "startTime": 1, "endTime": 2, "closeReason": 2, "closeReasonText": "BrowserIdle"}}})
		case p == "/v1/browser/web/v1/limits":
			writeJSON(w, 200, map[string]any{"activeSessions": []any{map[string]any{"id": "s1"}}, "maxConcurrentSessions": 2, "allowedBrowserAcquisitions": 1, "timeUntilNextAllowedBrowserAcquisition": 1500})
		case p == "/v1/browser/busy/v1/devtools/browser":
			fail(w, r, 429, "too_many_sessions", "maxConcurrentSessions reached")
		case p == "/v1/browser/web/quick/content":
			var in map[string]any
			_ = json.Unmarshal(body, &in)
			writeJSON(w, 200, map[string]any{"success": true, "result": "<p>" + in["url"].(string) + "</p>", "errors": []any{}})
		case p == "/v1/browser/web/quick/links":
			writeJSON(w, 200, map[string]any{"success": true, "result": []string{"https://a.example/"}})
		case p == "/v1/browser/web/quick/scrape":
			writeJSON(w, 200, map[string]any{"success": true, "result": []any{map[string]any{"selector": "h1", "results": []any{map[string]any{
				"text": "Hi", "html": "Hi", "attributes": []any{map[string]any{"name": "id", "value": "t"}}, "height": 10, "width": 20, "top": 1, "left": 2}}}}})
		case p == "/v1/browser/web/quick/screenshot":
			w.Header().Set("Content-Type", "image/png")
			w.Header().Set("X-Browser-Ms-Used", "42")
			_, _ = w.Write([]byte("\x89PNG"))
		case p == "/v1/browser/web/quick/json":
			w.Header().Set("Retry-After", "3")
			writeJSON(w, 429, map[string]any{"success": false, "errors": []any{map[string]any{"code": 2001, "message": "Rate limit exceeded"}}})
		default:
			fail(w, r, 404, "unknown_call", "no such call")
		}
	}))
	t.Cleanup(srv.Close)
	env, err := New(Options{LookupEnv: func(name string) (string, bool) {
		switch name {
		case "OPNGW_BINDINGS_URL":
			return srv.URL, true
		case "OPNGW_BINDINGS":
			return `{"web":{"kind":"browser"},"busy":{"kind":"browser"},"cache":{"kind":"sqlite"}}`, true
		}
		return "", false
	}})
	if err != nil {
		t.Fatal(err)
	}
	return env, srv.URL
}

func TestBrowserSessions(t *testing.T) {
	ctx := context.Background()
	env, base := fakeBrowser(t)
	if _, err := env.Browser("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.Browser("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("missing: %v", err)
	}
	b, err := env.Browser("web")
	if err != nil {
		t.Fatal(err)
	}
	if id, err := b.Acquire(ctx, 30*time.Second); err != nil || id != "s-30000" {
		t.Fatalf("acquire: %q %v", id, err)
	}
	if _, err := b.Acquire(ctx, time.Second); !errors.Is(err, ErrInvalid) {
		t.Fatalf("keep_alive: %v", err)
	}
	if s, err := b.GetSession(ctx, "s1"); err != nil || s == nil || s.ConnectionID != "c1" || s.StartTime != 1000 {
		t.Fatalf("get: %+v %v", s, err)
	}
	if s, err := b.GetSession(ctx, "gone"); err != nil || s != nil {
		t.Fatalf("get gone: %+v %v", s, err)
	}
	if st, err := b.CloseSession(ctx, "s1"); err != nil || st != "closing" {
		t.Fatalf("close: %q %v", st, err)
	}
	if ss, err := b.Sessions(ctx); err != nil || len(ss) != 1 || ss[0].SessionID != "s1" {
		t.Fatalf("sessions: %+v %v", ss, err)
	}
	if h, err := b.History(ctx); err != nil || len(h) != 1 || h[0].CloseReasonText != "BrowserIdle" || h[0].EndTime != 2 {
		t.Fatalf("history: %+v %v", h, err)
	}
	l, err := b.Limits(ctx)
	if err != nil || !reflect.DeepEqual(l.ActiveSessions, []string{"s1"}) || l.MaxConcurrentSessions != 2 || l.TimeUntilNextAllowedBrowserAcquisition != 1500*time.Millisecond {
		t.Fatalf("limits: %+v %v", l, err)
	}
	ws, err := b.WebSocketURL("s 1")
	if want := "ws://" + strings.TrimPrefix(base, "http://") + "/v1/browser/web/v1/devtools/browser/s%201"; err != nil || ws != want {
		t.Fatalf("ws: %q %v", ws, err)
	}
	lv, err := b.LiveViewURL(ctx, "s1", LiveViewOptions{TargetID: "T1", Mode: "interactive", ExpiresIn: time.Minute})
	if err != nil || lv.LiveViewURL != "https://console.example/browser/live/tok?mode=interactive&target_id=T1&expires_in_ms=60000" || lv.ExpiresAt != 5 {
		t.Fatalf("live view: %+v %v", lv, err)
	}
	if _, err := b.LiveViewURL(ctx, "s1", LiveViewOptions{Mode: "drive"}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("live view mode: %v", err)
	}
	busy, _ := env.Browser("busy")
	_, err = busy.Acquire(ctx, 0)
	var e *Error
	if !errors.Is(err, ErrRateLimited) || !errors.As(err, &e) || e.Code != "too_many_sessions" || e.Status != 429 {
		t.Fatalf("busy: %v", err)
	}
}

func TestBrowserQuickActions(t *testing.T) {
	ctx := context.Background()
	env, _ := fakeBrowser(t)
	b, _ := env.Browser("web")
	if html, err := b.Content(ctx, map[string]any{"url": "https://example.com"}); err != nil || html != "<p>https://example.com</p>" {
		t.Fatalf("content: %q %v", html, err)
	}
	if links, err := b.Links(ctx, map[string]any{"url": "x"}); err != nil || !reflect.DeepEqual(links, []string{"https://a.example/"}) {
		t.Fatalf("links: %v %v", links, err)
	}
	sc, err := b.Scrape(ctx, map[string]any{"url": "x", "elements": []any{map[string]any{"selector": "h1"}}})
	if err != nil || len(sc) != 1 || sc[0].Selector != "h1" || sc[0].Results[0].Attributes[0].Value != "t" || sc[0].Results[0].Width != 20 {
		t.Fatalf("scrape: %+v %v", sc, err)
	}
	if png, err := b.Screenshot(ctx, map[string]any{"url": "x"}); err != nil || string(png) != "\x89PNG" {
		t.Fatalf("screenshot: %q %v", png, err)
	}
	res, err := b.QuickAction(ctx, "screenshot", map[string]any{"url": "x"})
	if err != nil || res.Status != 200 || res.Header.Get("X-Browser-Ms-Used") != "42" {
		t.Fatalf("raw: %+v %v", res, err)
	}
	_, err = b.JSON(ctx, map[string]any{"url": "x", "prompt": "p"})
	var e *Error
	if !errors.As(err, &e) || e.Code != "2001" || e.Status != 429 || e.Message != "Rate limit exceeded" || !errors.Is(err, ErrRateLimited) || e.RetryAfter != 3*time.Second {
		t.Fatalf("json: %v", err)
	}
	if _, err := b.Markdown(ctx, map[string]any{"url": "x"}); !errors.As(err, &e) || e.Code != "unknown_call" {
		t.Fatalf("markdown: %v", err)
	}
}
