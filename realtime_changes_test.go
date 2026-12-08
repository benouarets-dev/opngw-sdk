package opngw

// Runs the shared vectors of testdata/realtime-changes (see its README) against RealtimeClient
// with a fake socket, a fake scheduler and a fixed clock.

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"
)

type rtVector struct {
	Name   string `json:"name"`
	Client struct {
		URL         string    `json:"url"`
		APIKey      string    `json:"api_key"`
		Vsn         string    `json:"vsn"`
		AccessToken *string   `json:"access_token"`
		TokenSource []*string `json:"token_source"`
		NowMS       int64     `json:"now_ms"`
	} `json:"client"`
	Channels []struct {
		Name     string           `json:"name"`
		Database string           `json:"database"`
		After    string           `json:"after"`
		Bindings []map[string]any `json:"bindings"`
	} `json:"channels"`
	Steps []map[string]any `json:"steps"`
}

type rtIn struct {
	text   string
	closed bool
	code   int
	reason string
}

type rtFakeSocket struct {
	h      *rtHarness
	url    string
	ready  chan error
	in     chan rtIn
	opened bool
}

func (s *rtFakeSocket) Read(ctx context.Context) (string, error) {
	select {
	case m := <-s.in:
		if m.closed {
			return "", &realtimeClosed{code: m.code, reason: m.reason}
		}
		return m.text, nil
	case <-ctx.Done():
		return "", ctx.Err()
	}
}

func (s *rtFakeSocket) Write(_ context.Context, text string) error {
	s.h.mu.Lock()
	defer s.h.mu.Unlock()
	s.h.sent = append(s.h.sent, text)
	return nil
}

func (s *rtFakeSocket) Close(code int, _ string) error {
	s.h.mu.Lock()
	defer s.h.mu.Unlock()
	s.h.closes = append(s.h.closes, code)
	return nil
}

type rtTimer struct {
	delay time.Duration
	fn    func()
}

type rtHarness struct {
	t        *testing.T
	mu       sync.Mutex
	sent     []string
	closes   []int
	connects []*rtFakeSocket
	outputs  []any
	timers   map[string]*rtTimer
	tokens   []*string
}

func (h *rtHarness) output(o map[string]any) {
	// Through JSON, so numbers and omitted fields compare as the vectors write them.
	data, err := json.Marshal(o)
	if err != nil {
		h.t.Errorf("output: %v", err)
		return
	}
	var v any
	_ = json.Unmarshal(data, &v)
	h.mu.Lock()
	h.outputs = append(h.outputs, v)
	h.mu.Unlock()
}

func (h *rtHarness) dial(ctx context.Context, u string) (RealtimeSocket, error) {
	s := &rtFakeSocket{h: h, url: u, ready: make(chan error, 1), in: make(chan rtIn, 64)}
	h.mu.Lock()
	h.connects = append(h.connects, s)
	h.mu.Unlock()
	select {
	case err := <-s.ready:
		if err != nil {
			return nil, err
		}
		return s, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (h *rtHarness) schedule(kind string, d time.Duration, f func()) func() {
	h.mu.Lock()
	defer h.mu.Unlock()
	t := &rtTimer{delay: d, fn: f}
	h.timers[kind] = t
	return func() {
		h.mu.Lock()
		defer h.mu.Unlock()
		if h.timers[kind] == t {
			delete(h.timers, kind)
		}
	}
}

func (h *rtHarness) until(what string, ready func() bool) {
	h.t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		h.mu.Lock()
		ok := ready()
		h.mu.Unlock()
		if ok {
			return
		}
		if time.Now().After(deadline) {
			h.t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(time.Millisecond)
	}
}

func rtSettle(c *RealtimeClient) {
	for range 3 {
		time.Sleep(5 * time.Millisecond)
		c.sync()
	}
}

func rtDecode(t *testing.T, text, vsn string) any {
	t.Helper()
	var v any
	if err := json.Unmarshal([]byte(text), &v); err != nil {
		t.Fatalf("not JSON: %s", text)
	}
	if vsn == "1.0.0" {
		o, ok := v.(map[string]any)
		if !ok || len(o) != 5 {
			t.Fatalf("vsn 1.0.0 frames are objects of five: %s", text)
		}
		return o
	}
	a, ok := v.([]any)
	if !ok || len(a) != 5 {
		t.Fatalf("vsn 2.0.0 frames are arrays of five: %s", text)
	}
	return map[string]any{"join_ref": a[0], "ref": a[1], "topic": a[2], "event": a[3], "payload": a[4]}
}

func rtEncode(frame map[string]any, vsn string) string {
	var v any = frame
	if vsn != "1.0.0" {
		v = []any{frame["join_ref"], frame["ref"], frame["topic"], frame["event"], frame["payload"]}
	}
	data, _ := json.Marshal(v)
	return string(data)
}

// rtMatches: every field expected names is equal; change compares exactly.
func rtMatches(actual, expected any, path string) error {
	e, ok := expected.(map[string]any)
	if !ok {
		if !reflect.DeepEqual(actual, expected) {
			return fmt.Errorf("%s: got %v, want %v", path, actual, expected)
		}
		return nil
	}
	a, ok := actual.(map[string]any)
	if !ok {
		return fmt.Errorf("%s: got %v, want an object", path, actual)
	}
	for k, v := range e {
		if k == "change" {
			if !reflect.DeepEqual(a[k], v) {
				return fmt.Errorf("%s.%s: got %v, want %v", path, k, a[k], v)
			}
			continue
		}
		if err := rtMatches(a[k], v, path+"."+k); err != nil {
			return err
		}
	}
	return nil
}

func runRealtimeVector(t *testing.T, v rtVector) {
	h := &rtHarness{t: t, timers: map[string]*rtTimer{}, tokens: v.Client.TokenSource}
	opts := RealtimeClientOptions{
		Vsn:  v.Client.Vsn,
		Dial: h.dial,
		OnError: func(e *RealtimeChangesError) {
			var code any
			if e.Code != 0 {
				code = e.Code
			}
			h.output(map[string]any{"type": "error", "kind": e.Kind, "code": code, "fatal": e.Fatal})
		},
	}
	if v.Client.AccessToken != nil {
		opts.AccessToken = *v.Client.AccessToken
	}
	if v.Client.TokenSource != nil {
		opts.GetAccessToken = func(context.Context) (string, error) {
			h.output(map[string]any{"type": "token_request"})
			h.mu.Lock()
			defer h.mu.Unlock()
			if len(h.tokens) == 0 || h.tokens[0] == nil {
				if len(h.tokens) > 0 {
					h.tokens = h.tokens[1:]
				}
				return "", nil
			}
			token := *h.tokens[0]
			h.tokens = h.tokens[1:]
			return token, nil
		}
	}
	client := NewRealtimeClient(v.Client.URL, v.Client.APIKey, opts)
	client.schedule = h.schedule
	client.now = func() time.Time { return time.UnixMilli(v.Client.NowMS) }
	channels := map[string]*RealtimeChannel{}
	for _, c := range v.Channels {
		name := c.Name
		ch := client.Channel(name, RealtimeChannelOptions{Database: c.Database, After: c.After})
		for i, b := range c.Bindings {
			text := func(k string) string { s, _ := b[k].(string); return s }
			ch.OnPostgresChanges(PostgresChangesFilter{Event: text("event"), Schema: text("schema"), Table: text("table"), Filter: text("filter")},
				func(change DatabaseChange) {
					h.output(map[string]any{"type": "change", "channel": name, "binding": i, "change": change})
				})
		}
		ch.OnSystem(func(n RealtimeSystemNotice) {
			h.output(map[string]any{"type": "system", "channel": name, "payload": n.Payload})
		})
		channels[name] = ch
	}
	var socket *rtFakeSocket
	idle := func(where string) {
		t.Helper()
		rtSettle(client)
		h.mu.Lock()
		defer h.mu.Unlock()
		if len(h.sent) > 0 || len(h.outputs) > 0 || len(h.connects) > 0 || len(h.closes) > 0 {
			t.Fatalf("%s: not idle: sent %v, outputs %v, connects %d, closes %v", where, h.sent, h.outputs, len(h.connects), h.closes)
		}
	}
	str := func(step map[string]any, k string) string { s, _ := step[k].(string); return s }

	for n, step := range v.Steps {
		op := str(step, "op")
		at := fmt.Sprintf("%s step %d (%s)", v.Name, n, op)
		switch op {
		case "subscribe":
			name := str(step, "channel")
			channels[name].Subscribe(func(status RealtimeChannelStatus, err *RealtimeChangesError) {
				o := map[string]any{"type": "status", "channel": name, "status": string(status)}
				if err != nil {
					o["error"] = map[string]any{"kind": err.Kind, "message": err.Message}
				}
				h.output(o)
			})
		case "unsubscribe":
			channels[str(step, "channel")].Unsubscribe()
		case "set_auth":
			client.SetAuth(str(step, "token"))
		case "disconnect":
			client.Disconnect()
		case "expect_connect":
			h.until(at+": a connect", func() bool { return len(h.connects) > 0 })
			h.mu.Lock()
			socket, h.connects = h.connects[0], h.connects[1:]
			h.mu.Unlock()
			if socket.url != str(step, "url") {
				t.Fatalf("%s: url %s, want %s", at, socket.url, str(step, "url"))
			}
		case "open":
			socket.opened = true
			socket.ready <- nil
		case "close":
			code := int(step["code"].(float64))
			if socket.opened {
				socket.in <- rtIn{closed: true, code: code, reason: str(step, "reason")}
			} else {
				socket.ready <- errors.New("connection refused")
			}
		case "expect_closed":
			h.until(at+": a close", func() bool { return len(h.closes) > 0 })
			h.mu.Lock()
			code := h.closes[0]
			h.closes = h.closes[1:]
			h.mu.Unlock()
			if float64(code) != step["code"].(float64) {
				t.Fatalf("%s: closed with %d, want %v", at, code, step["code"])
			}
		case "expect_send":
			h.until(at+": a frame", func() bool { return len(h.sent) > 0 })
			h.mu.Lock()
			text := h.sent[0]
			h.sent = h.sent[1:]
			h.mu.Unlock()
			if got := rtDecode(t, text, v.Client.Vsn); !reflect.DeepEqual(got, step["frame"]) {
				t.Fatalf("%s: sent %s, want %v", at, text, step["frame"])
			}
		case "receive":
			text, ok := step["text"].(string)
			if !ok {
				text = rtEncode(step["frame"].(map[string]any), v.Client.Vsn)
			}
			socket.in <- rtIn{text: text}
		case "expect":
			h.until(at+": an output", func() bool { return len(h.outputs) > 0 })
			h.mu.Lock()
			got := h.outputs[0]
			h.outputs = h.outputs[1:]
			h.mu.Unlock()
			if err := rtMatches(got, step["output"], at); err != nil {
				t.Fatal(err)
			}
		case "expect_cursor":
			rtSettle(client)
			want, _ := step["cursor"].(string)
			if got := channels[str(step, "channel")].Cursor(); got != want {
				t.Fatalf("%s: cursor %q, want %q", at, got, want)
			}
		case "expect_timer":
			kind := str(step, "timer")
			h.until(at+": timer "+kind, func() bool { return h.timers[kind] != nil })
			h.mu.Lock()
			d := h.timers[kind].delay
			h.mu.Unlock()
			if want := time.Duration(step["delay_ms"].(float64)) * time.Millisecond; d != want {
				t.Fatalf("%s: delay %v, want %v", at, d, want)
			}
		case "expect_no_timer":
			rtSettle(client)
			h.mu.Lock()
			pending := h.timers[str(step, "timer")] != nil
			h.mu.Unlock()
			if pending {
				t.Fatalf("%s: timer pending", at)
			}
		case "fire":
			kind := str(step, "timer")
			h.until(at+": timer "+kind, func() bool { return h.timers[kind] != nil })
			h.mu.Lock()
			timer := h.timers[kind]
			delete(h.timers, kind)
			h.mu.Unlock()
			timer.fn()
		case "expect_idle":
			idle(at)
		default:
			t.Fatalf("%s: unknown op", at)
		}
	}
	idle(v.Name + ": end")
	client.Disconnect()
}

func TestRealtimeChangesVectors(t *testing.T) {
	dir := filepath.Join("testdata", "realtime-changes")
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var files []string
	for _, e := range entries {
		if strings.HasSuffix(e.Name(), ".json") && e.Name() != "changes-token.json" {
			files = append(files, e.Name())
		}
	}
	sort.Strings(files)
	if len(files) < 10 {
		t.Fatalf("only %d vectors", len(files))
	}
	for _, f := range files {
		t.Run(f, func(t *testing.T) {
			data, err := os.ReadFile(filepath.Join(dir, f))
			if err != nil {
				t.Fatal(err)
			}
			var v rtVector
			if err := json.Unmarshal(data, &v); err != nil {
				t.Fatal(err)
			}
			runRealtimeVector(t, v)
		})
	}
}

func TestRealtimeClientEndpoint(t *testing.T) {
	if got := NewRealtimeClient("wss://h/realtime/v1/", "rtpk_1", RealtimeClientOptions{}).Endpoint(); got != "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=2.0.0" {
		t.Fatal(got)
	}
	if got := NewRealtimeClient("wss://h/realtime/v1/websocket", "rtpk_1", RealtimeClientOptions{Vsn: "1.0.0"}).Endpoint(); got != "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=1.0.0" {
		t.Fatal(got)
	}
}

func TestCreateChangesTokenVectors(t *testing.T) {
	data, err := os.ReadFile(filepath.Join("testdata", "realtime-changes", "changes-token.json"))
	if err != nil {
		t.Fatal(err)
	}
	var v struct {
		Binding string `json:"binding"`
		Cases   []struct {
			Input struct {
				Claims map[string]any `json:"claims"`
				TTL    int            `json:"ttl"`
			} `json:"input"`
			Request  map[string]any `json:"request"`
			Response struct {
				Status  int               `json:"status"`
				Headers map[string]string `json:"headers"`
				Body    any               `json:"body"`
			} `json:"response"`
			Result map[string]any `json:"result"`
			Error  *struct {
				Code   string `json:"code"`
				Status int    `json:"status"`
			} `json:"error"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatal(err)
	}
	for n, c := range v.Cases {
		t.Run(fmt.Sprint(n), func(t *testing.T) {
			var seen map[string]any
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				body, _ := io.ReadAll(r.Body)
				var parsed any
				_ = json.Unmarshal(body, &parsed)
				seen = map[string]any{"method": r.Method, "path": r.URL.EscapedPath(), "body": parsed}
				for k, val := range c.Response.Headers {
					w.Header().Set(k, val)
				}
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(c.Response.Status)
				_ = json.NewEncoder(w).Encode(c.Response.Body)
			}))
			defer srv.Close()
			env, err := New(Options{LookupEnv: func(name string) (string, bool) {
				switch name {
				case "OPNGW_BINDINGS_URL":
					return srv.URL, true
				case "OPNGW_BINDINGS":
					return `{"` + v.Binding + `":{"kind":"realtime"}}`, true
				}
				return "", false
			}})
			if err != nil {
				t.Fatal(err)
			}
			rtc, err := env.Realtime(v.Binding)
			if err != nil {
				t.Fatal(err)
			}
			tok, err := rtc.CreateChangesToken(context.Background(), c.Input.Claims, c.Input.TTL)
			if c.Error != nil {
				var e *Error
				if !errors.As(err, &e) || e.Code != c.Error.Code || e.Status != c.Error.Status {
					t.Fatalf("error %v, want %s %d", err, c.Error.Code, c.Error.Status)
				}
			} else {
				if err != nil {
					t.Fatal(err)
				}
				got := map[string]any{"token": tok.Token, "expires_at": tok.ExpiresAt, "public_key": tok.PublicKey}
				if !reflect.DeepEqual(got, c.Result) {
					t.Fatalf("result %v, want %v", got, c.Result)
				}
			}
			if !reflect.DeepEqual(seen, c.Request) {
				t.Fatalf("request %v, want %v", seen, c.Request)
			}
		})
	}
}
