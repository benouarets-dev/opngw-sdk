package objects

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

const uniqueKey = "app1-production-C"

var constructed atomic.Int32

type Counter struct {
	state *State
	env   *opngw.Env
}

func NewCounter(state *State, env *opngw.Env) DurableObject {
	constructed.Add(1)
	return &Counter{state: state, env: env}
}

func (c *Counter) Increment(ctx context.Context, by int) (int, error) {
	var n int
	if _, err := c.state.Storage().Get("count", &n); err != nil {
		return 0, err
	}
	n += by
	return n, c.state.Storage().Put("count", n)
}

func (c *Counter) Echo(args ...any) []any { return args }

func (c *Counter) Fail() error { return &opngw.ObjectError{Name: "RangeError", Message: "nope"} }

func (c *Counter) Panic() { panic("boom") }

func (c *Counter) Name() string { return c.state.ID().Name() }

func (c *Counter) Call(ctx context.Context, other string) (any, error) {
	ns, err := c.env.DurableObject("counters")
	if err != nil {
		return nil, err
	}
	res, err := ns.GetByName(other).Call(ctx, "increment", 1)
	if err != nil {
		return nil, err
	}
	var v any
	return v, res.Decode(&v)
}

func (c *Counter) SetAlarm(ms int64) error {
	return c.state.Storage().SetAlarm(time.UnixMilli(ms))
}

func (c *Counter) Fetch(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("upgrade") == "websocket" {
		ws, err := c.state.AcceptWebSocket(w, r, "room", "a")
		if err != nil {
			http.Error(w, err.Error(), 500)
			return
		}
		_ = ws.SerializeAttachment(r.Context(), map[string]any{"user": "ann"})
		w.WriteHeader(299) // ignored after the accept
		return
	}
	var headers []string
	for k := range r.Header {
		headers = append(headers, strings.ToLower(k))
	}
	body, _ := io.ReadAll(r.Body)
	w.Header().Set("content-type", "application/json")
	_ = c.state.Storage().SetAlarm(time.UnixMilli(1800000000000))
	w.WriteHeader(201)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"url": r.URL.String(), "method": r.Method, "authorization": r.Header.Get("authorization"),
		"headers": headers, "body": string(body),
	})
}

var alarms atomic.Int32

func (c *Counter) Alarm(ctx context.Context, info AlarmInfo) error {
	alarms.Add(1)
	if info.RetryCount == 9 {
		return errors.New("alarm failed")
	}
	return nil
}

func (c *Counter) WebSocketMessage(ctx context.Context, ws *WebSocket, message any) error {
	var att map[string]any
	if err := ws.DeserializeAttachment(&att); err != nil {
		return err
	}
	text, _ := message.(string)
	return ws.Send(ctx, text+" from "+att["user"].(string)+" "+strings.Join(ws.Tags(), ","))
}

func (c *Counter) WebSocketClose(ctx context.Context, ws *WebSocket, code int, reason string, wasClean bool) error {
	return ws.Close(ctx, code, reason)
}

// Slow blocks its first event until its setup failed.
type Slow struct{}

var slowFails atomic.Bool

func NewSlow(state *State, env *opngw.Env) DurableObject {
	_ = state.BlockConcurrencyWhile(context.Background(), func(context.Context) error {
		if slowFails.Load() {
			return errors.New("setup failed")
		}
		return nil
	})
	return &Slow{}
}

func (s *Slow) Ping() string { return "pong" }

// proxy is a fake bindings proxy that records the class host's callbacks and client calls.
type proxy struct {
	mu    sync.Mutex
	calls []string
	host  http.Handler
}

func (p *proxy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	p.mu.Lock()
	p.calls = append(p.calls, r.Method+" "+r.URL.RequestURI()+" "+r.Header.Get("content-type")+" "+r.Header.Get("x-opngw-object-chain")+" "+string(body))
	p.mu.Unlock()
	switch {
	case strings.Contains(r.URL.Path, "/rpc/"):
		// Route the call to the class host as the proxy does.
		parts := strings.Split(r.URL.Path, "/")
		req := httptest.NewRequest("POST", "/.opngw/v1/objects/Counter/"+parts[4]+"/rpc/"+parts[6], strings.NewReader(string(body)))
		req.Header.Set("authorization", "Bearer token")
		req.Header.Set("x-opngw-object-namespace", uniqueKey)
		req.Header.Set("x-opngw-object-name", r.Header.Get("x-opngw-object-name"))
		rec := httptest.NewRecorder()
		p.host.ServeHTTP(rec, req)
		w.WriteHeader(rec.Code)
		_, _ = w.Write(rec.Body.Bytes())
	case strings.HasSuffix(r.URL.Path, "/websockets"):
		_ = json.NewEncoder(w).Encode(map[string]any{"websockets": []any{map[string]any{"id": "ws2", "tags": []string{"room"}, "attachment": map[string]any{"$opngw": "bytes", "v": "AQ=="}}}})
	case strings.HasSuffix(r.URL.Path, "/auto-response-timestamp"):
		_, _ = io.WriteString(w, `{"time": 1800000000000}`)
	default:
		w.WriteHeader(204)
	}
}

func (p *proxy) log() []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]string(nil), p.calls...)
}

type host struct {
	t     *testing.T
	dir   string
	reg   *Registry
	h     http.Handler
	proxy *proxy
}

func newHost(t *testing.T) *host {
	t.Helper()
	dir := t.TempDir()
	t.Setenv("OPNGW_OBJECTS_DIR", dir)
	t.Setenv("OPNGW_COMPONENT", "api")
	p := &proxy{}
	srv := httptest.NewServer(p)
	t.Cleanup(srv.Close)
	env, err := opngw.New(opngw.Options{URL: srv.URL, LookupEnv: func(k string) (string, bool) {
		if k == "OPNGW_BINDINGS" {
			return `{"counters": {"kind": "durable_object", "class_name": "Counter", "component": "api", "runtime": "container", "unique_key": "` + uniqueKey + `"},
			         "slow": {"kind": "durable_object", "class_name": "Slow", "component": "api", "runtime": "container", "unique_key": "app1-production-S"}}`, true
		}
		return "", false
	}})
	if err != nil {
		t.Fatal(err)
	}
	reg := New(env).Register("Counter", NewCounter).Register("Slow", NewSlow)
	t.Cleanup(func() { _ = reg.Close() })
	h := &opngw.Invocations{Objects: reg, Token: "token", Next: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(299) })}
	p.host = h
	return &host{t: t, dir: dir, reg: reg, h: h, proxy: p}
}

func (h *host) do(method, path string, body string, headers ...string) *httptest.ResponseRecorder {
	h.t.Helper()
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	req.Header.Set("authorization", "Bearer token")
	for i := 0; i+1 < len(headers); i += 2 {
		req.Header.Set(headers[i], headers[i+1])
	}
	rec := httptest.NewRecorder()
	h.h.ServeHTTP(rec, req)
	return rec
}

func lobby(t *testing.T) string {
	env, _ := opngw.New(opngw.Options{URL: "http://x", LookupEnv: func(k string) (string, bool) {
		if k == "OPNGW_BINDINGS" {
			return `{"c": {"kind": "durable_object", "unique_key": "` + uniqueKey + `"}}`, true
		}
		return "", false
	}})
	ns, err := env.DurableObject("c")
	if err != nil {
		t.Fatal(err)
	}
	return ns.IDFromName("lobby").String()
}

func TestRegistryAndErrors(t *testing.T) {
	h := newHost(t)
	rec := h.do("GET", "/.opngw/v1/objects", "")
	var reg struct {
		SDK     map[string]string `json:"sdk"`
		Classes []string          `json:"classes"`
	}
	if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &reg) != nil || reg.SDK["language"] != "go" || reg.SDK["version"] == "" || !reflect.DeepEqual(reg.Classes, []string{"Counter", "Slow"}) {
		t.Fatalf("registry %d %s", rec.Code, rec.Body)
	}
	id := lobby(t)
	if rec := h.do("POST", "/.opngw/v1/objects/Nope/"+id+"/rpc/x", `{"args":[]}`); rec.Code != 404 || !strings.Contains(rec.Body.String(), "class_not_found") {
		t.Fatalf("unknown class %d %s", rec.Code, rec.Body)
	}
	if rec := h.do("POST", "/.opngw/v1/objects/Counter/ABC/rpc/x", `{"args":[]}`); rec.Code != 400 || !strings.Contains(rec.Body.String(), "invalid") {
		t.Fatalf("bad id %d %s", rec.Code, rec.Body)
	}
	req := httptest.NewRequest("GET", "/.opngw/v1/objects", nil)
	req.Header.Set("authorization", "Bearer wrong")
	out := httptest.NewRecorder()
	h.h.ServeHTTP(out, req)
	if out.Code != 299 {
		t.Fatalf("without the token the path is the application's: %d", out.Code)
	}
}

func TestRPCAndStorageFile(t *testing.T) {
	h := newHost(t)
	id := lobby(t)
	path := "/.opngw/v1/objects/Counter/" + id + "/rpc/"
	for i, want := range []string{`{"result":2}`, `{"result":4}`} {
		rec := h.do("POST", path+"increment", `{"args":[2]}`, "x-opngw-object-namespace", uniqueKey, "x-opngw-object-name", "lobby")
		if rec.Code != 200 || strings.TrimSpace(rec.Body.String()) != want || rec.Header().Get("x-opngw-alarm") != "none" {
			t.Fatalf("call %d: %d %s %v", i, rec.Code, rec.Body, rec.Header())
		}
	}
	rec := h.do("POST", path+"echo", `{"args":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}`, "x-opngw-object-namespace", uniqueKey)
	if strings.TrimSpace(rec.Body.String()) != `{"result":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}` {
		t.Fatalf("echo %s", rec.Body)
	}
	rec = h.do("POST", path+"name", `{"args":[]}`, "x-opngw-object-namespace", uniqueKey, "x-opngw-object-name", "lobby")
	if strings.TrimSpace(rec.Body.String()) != `{"result":"lobby"}` {
		t.Fatalf("name %s", rec.Body)
	}
	for method, want := range map[string]string{
		"fail":    `{"exception":{"message":"nope","name":"RangeError"}}`,
		"panic":   `{"exception":{"message":"panic: boom","name":"Error"}}`,
		"missing": `{"exception":{"message":"The RPC receiver does not implement the method \"missing\".","name":"TypeError"}}`,
		"fetch":   `{"exception":{"message":"The RPC receiver does not implement the method \"fetch\".","name":"TypeError"}}`,
	} {
		rec := h.do("POST", path+method, `{"args":[]}`, "x-opngw-object-namespace", uniqueKey)
		if rec.Code != 200 || strings.TrimSpace(rec.Body.String()) != want {
			t.Fatalf("%s: %d %s", method, rec.Code, rec.Body)
		}
	}
	db, err := sql.Open("sqlite", filepath.Join(h.dir, uniqueKey, id+".sqlite"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var value []byte
	var mode string
	if err := db.QueryRow(`SELECT value FROM _cf_KV WHERE key = 'count'`).Scan(&value); err != nil || string(value) != "4" {
		t.Fatalf("stored %q %v", value, err)
	}
	if err := db.QueryRow(`PRAGMA journal_mode`).Scan(&mode); err != nil || mode != "wal" {
		t.Fatalf("journal %s %v", mode, err)
	}
}

func TestChainOnCallsFromEvents(t *testing.T) {
	h := newHost(t)
	rec := h.do("POST", "/.opngw/v1/objects/Counter/"+lobby(t)+"/rpc/call", `{"args":["other"]}`, "x-opngw-object-namespace", uniqueKey, "x-opngw-object-chain", uniqueKey+"/"+lobby(t))
	if strings.TrimSpace(rec.Body.String()) != `{"result":1}` {
		t.Fatalf("call %s", rec.Body)
	}
	log := h.proxy.log()
	if len(log) != 1 || !strings.HasPrefix(log[0], "POST /v1/objects/counters/") || !strings.Contains(log[0], " "+uniqueKey+"/"+lobby(t)+" ") {
		t.Fatalf("proxy saw %q", log)
	}
}

func TestFetchEvent(t *testing.T) {
	h := newHost(t)
	rec := h.do("PUT", "/.opngw/v1/objects/Counter/"+lobby(t)+"/fetch", "hello",
		"x-opngw-object-namespace", uniqueKey, "x-opngw-object-url", "https://counters/x?y=1",
		"x-opngw-object-authorization", "Bearer user", "x-opngw-object-chain", "a/b", "x-custom", "1")
	var got struct {
		URL, Method, Authorization, Body string
		Headers                          []string
	}
	if rec.Code != 201 || json.Unmarshal(rec.Body.Bytes(), &got) != nil {
		t.Fatalf("fetch %d %s", rec.Code, rec.Body)
	}
	if got.URL != "https://counters/x?y=1" || got.Method != "PUT" || got.Authorization != "Bearer user" || got.Body != "hello" {
		t.Fatalf("request %#v", got)
	}
	for _, name := range got.Headers {
		if strings.HasPrefix(name, "x-opngw-") {
			t.Fatalf("header %s reached the object", name)
		}
	}
	if rec.Header().Get("x-opngw-alarm") != "1800000000000" || rec.Header().Get("content-type") != "application/json" {
		t.Fatalf("answer headers %v", rec.Header())
	}
}

func TestStorageAPI(t *testing.T) {
	h := newHost(t)
	s, err := h.reg.openStorage(uniqueKey, lobby(t), "lobby")
	if err != nil {
		t.Fatal(err)
	}
	defer s.close()
	when := time.UnixMilli(1800000000123).UTC()
	if err := s.PutMany(map[string]any{"a": 1, "b": "two", "c": []byte{3}, "d": when, "pre:1": true, "pre:2": nil}); err != nil {
		t.Fatal(err)
	}
	var b string
	if ok, err := s.Get("b", &b); !ok || err != nil || b != "two" {
		t.Fatalf("get %v %v %q", ok, err, b)
	}
	if ok, _ := s.Get("zz", &b); ok {
		t.Fatal("missing key found")
	}
	many, err := s.GetMany([]string{"a", "c", "d", "zz"})
	if err != nil || !reflect.DeepEqual(many, map[string]any{"a": 1.0, "c": []byte{3}, "d": when}) {
		t.Fatalf("many %#v %v", many, err)
	}
	keys := func(opts ListOptions) string {
		entries, err := s.List(opts)
		if err != nil {
			t.Fatal(err)
		}
		var out []string
		for _, e := range entries {
			out = append(out, e.Key)
		}
		return strings.Join(out, ",")
	}
	for want, opts := range map[string]ListOptions{
		"a,b,c,d,pre:1,pre:2": {},
		"pre:1,pre:2":         {Prefix: "pre:"},
		"b,c":                 {Start: "b", End: "d"},
		"c,d":                 {StartAfter: "b", Limit: 2},
		"pre:2,pre:1,d":       {Reverse: true, Limit: 3},
	} {
		if got := keys(opts); got != want {
			t.Fatalf("list %+v = %s, want %s", opts, got, want)
		}
	}
	if ok, err := s.Delete("a"); !ok || err != nil {
		t.Fatalf("delete %v %v", ok, err)
	}
	if ok, _ := s.Delete("a"); ok {
		t.Fatal("deleted twice")
	}
	if n, err := s.DeleteMany([]string{"b", "c", "zz"}); n != 2 || err != nil {
		t.Fatalf("delete many %d %v", n, err)
	}
	if err := s.Put(strings.Repeat("k", 2049), 1); !errors.Is(err, opngw.ErrTooLarge) {
		t.Fatalf("long key %v", err)
	}
	if err := s.Put("f", func() {}); !errors.Is(err, opngw.ErrUnsupported) {
		t.Fatalf("func %v", err)
	}

	q := s.SQL()
	if _, err := q.Exec(`CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB, score REAL)`); err != nil {
		t.Fatal(err)
	}
	c, err := q.Exec(`INSERT INTO t (name, data, score) VALUES (?, ?, ?), (?, ?, ?)`, "x", []byte{1}, 1.5, "y", nil, 2)
	if err != nil || c.RowsWritten() != 2 {
		t.Fatalf("insert %v %v", c, err)
	}
	c, err = q.Exec(`SELECT id, name, data, score FROM t ORDER BY id -- comment; with a semicolon`)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(c.ColumnNames(), []string{"id", "name", "data", "score"}) || c.RowsRead() != 2 || c.RowsWritten() != 0 {
		t.Fatalf("cursor %v %d %d", c.ColumnNames(), c.RowsRead(), c.RowsWritten())
	}
	first, _ := c.Next()
	if !reflect.DeepEqual(first, map[string]any{"id": int64(1), "name": "x", "data": []byte{1}, "score": 1.5}) {
		t.Fatalf("first %#v", first)
	}
	if rest := c.Raw(); !reflect.DeepEqual(rest, [][]any{{int64(2), "y", nil, 2.0}}) {
		t.Fatalf("raw %#v", rest)
	}
	if c, _ := q.Exec(`SELECT count(*) AS n FROM t`); c != nil {
		if row, err := c.One(); err != nil || row["n"] != int64(2) {
			t.Fatalf("one %v %v", row, err)
		}
	}
	if c, _ := q.Exec(`SELECT * FROM t`); c != nil {
		if _, err := c.One(); err == nil {
			t.Fatal("one of two rows")
		}
	}
	for _, bad := range []string{`SELECT * FROM _cf_KV`, `select * from "_CF_kv"`, `SELECT 1; SELECT 2`, "DELETE FROM [_cf_KV]"} {
		if _, err := q.Exec(bad); err == nil {
			t.Fatalf("%s was run", bad)
		}
	}
	if _, err := q.Exec(`SELECT '_cf_KV; x' AS a;`); err != nil {
		t.Fatalf("string literal: %v", err)
	}
	if size, err := q.DatabaseSize(); err != nil || size <= 0 {
		t.Fatalf("size %d %v", size, err)
	}
	err = s.Transaction(func() error {
		if _, err := q.Exec(`INSERT INTO t (name) VALUES ('z')`); err != nil {
			return err
		}
		_ = s.Put("tx", 1)
		return errors.New("roll back")
	})
	if err == nil {
		t.Fatal("transaction error lost")
	}
	if c, _ := q.Exec(`SELECT count(*) AS n FROM t`); c != nil {
		if row, _ := c.One(); row["n"] != int64(2) {
			t.Fatalf("rolled back rows %v", row)
		}
	}
	if ok, _ := s.Get("tx", new(any)); ok {
		t.Fatal("rolled back key")
	}
	if err := s.Transaction(func() error { return s.Put("tx", 2) }); err != nil {
		t.Fatal(err)
	}
	if ok, _ := s.Get("tx", new(any)); !ok {
		t.Fatal("committed key")
	}

	if a, err := s.GetAlarm(); a != nil || err != nil {
		t.Fatalf("alarm %v %v", a, err)
	}
	if err := s.SetAlarm(time.UnixMilli(1800000000000)); err != nil {
		t.Fatal(err)
	}
	var ns int64
	var name string
	if err := s.meta.QueryRow(`SELECT scheduled_time, actor_name FROM _cf_ALARM WHERE actor_id = ?`, lobby(t)).Scan(&ns, &name); err != nil || ns != 1800000000000000000 || name != "lobby" {
		t.Fatalf("alarm row %d %q %v", ns, name, err)
	}
	if a, _ := s.GetAlarm(); a == nil || a.UnixMilli() != 1800000000000 {
		t.Fatalf("alarm %v", a)
	}
	if err := s.DeleteAll(); err != nil {
		t.Fatal(err)
	}
	if entries, _ := s.List(ListOptions{}); len(entries) != 0 {
		t.Fatalf("after deleteAll %v", entries)
	}
	if _, err := q.Exec(`SELECT * FROM t`); err == nil {
		t.Fatal("table t survived deleteAll")
	}
	if a, _ := s.GetAlarm(); a == nil {
		t.Fatal("deleteAll removed the alarm")
	}
	if err := s.DeleteAlarm(); err != nil || s.Sync() != nil {
		t.Fatal(err)
	}
}

func TestAlarms(t *testing.T) {
	h := newHost(t)
	id := lobby(t)
	rpc := "/.opngw/v1/objects/Counter/" + id + "/rpc/setAlarm"
	rec := h.do("POST", rpc, `{"args":[1800000000000]}`, "x-opngw-object-namespace", uniqueKey, "x-opngw-object-name", "lobby")
	if rec.Header().Get("x-opngw-alarm") != "1800000000000" {
		t.Fatalf("alarm header %v %s", rec.Header(), rec.Body)
	}
	rec = h.do("GET", "/.opngw/v1/objects/alarms", "")
	if strings.TrimSpace(rec.Body.String()) != `{"alarms":[{"id":"`+id+`","name":"lobby","namespace":"`+uniqueKey+`","time":1800000000000}]}` {
		t.Fatalf("alarms %s", rec.Body)
	}
	before := alarms.Load()
	rec = h.do("POST", "/.opngw/v1/objects/Counter/"+id+"/alarm", `{"retry_count": 9, "is_retry": true}`, "x-opngw-object-namespace", uniqueKey)
	if rec.Code != 500 || !strings.Contains(rec.Body.String(), "alarm failed") || rec.Header().Get("x-opngw-alarm") != "1800000000000" {
		t.Fatalf("failing alarm %d %s %v", rec.Code, rec.Body, rec.Header())
	}
	rec = h.do("POST", "/.opngw/v1/objects/Counter/"+id+"/alarm", `{"retry_count": 0, "is_retry": false}`, "x-opngw-object-namespace", uniqueKey)
	if rec.Code != 204 || rec.Header().Get("x-opngw-alarm") != "none" || alarms.Load() != before+2 {
		t.Fatalf("alarm %d %s %v", rec.Code, rec.Body, rec.Header())
	}
	rec = h.do("GET", "/.opngw/v1/objects/alarms", "")
	if strings.TrimSpace(rec.Body.String()) != `{"alarms":[]}` {
		t.Fatalf("alarms after %s", rec.Body)
	}
}

func TestWebSockets(t *testing.T) {
	h := newHost(t)
	id := lobby(t)
	base := "/.opngw/v1/objects/Counter/" + id
	rec := h.do("GET", base+"/fetch", "", "x-opngw-object-namespace", uniqueKey, "upgrade", "websocket",
		"sec-websocket-key", "k", "x-opngw-websocket-id", "0123456789abcdef0123456789abcdef", "x-opngw-object-url", "http://counters/ws")
	if rec.Code != 200 || rec.Header().Get("x-opngw-websocket-accept") != `{"attachment":{"user":"ann"},"tags":["room","a"]}` {
		t.Fatalf("accept %d %v %s", rec.Code, rec.Header(), rec.Body)
	}
	if len(h.proxy.log()) != 0 {
		t.Fatalf("calls during the accept %v", h.proxy.log())
	}
	rec = h.do("POST", base+"/websocket/message", `{"websocket": {"id": "ws1", "tags": ["room"], "attachment": {"user": "bob"}}, "message": "hi"}`, "x-opngw-object-namespace", uniqueKey)
	if rec.Code != 204 {
		t.Fatalf("message %d %s", rec.Code, rec.Body)
	}
	rec = h.do("POST", base+"/websocket/close", `{"websocket": {"id": "ws1", "tags": [], "attachment": null}, "code": 1000, "reason": "bye", "was_clean": true}`, "x-opngw-object-namespace", uniqueKey)
	if rec.Code != 204 {
		t.Fatalf("close %d %s", rec.Code, rec.Body)
	}
	log := h.proxy.log()
	want := []string{
		"POST /v1/objects/counters/" + id + "/websockets/ws1/send text/plain; charset=utf-8  hi from bob room",
		"POST /v1/objects/counters/" + id + "/websockets/ws1/close application/json  {\"code\":1000,\"reason\":\"bye\"}",
	}
	if !reflect.DeepEqual(log, want) {
		t.Fatalf("callbacks\n%q\nwant\n%q", log, want)
	}

	// The handle's calls on the State.
	inst, err := h.reg.acquire(eventOf{class: "Counter", ctor: NewCounter, uniqueKey: uniqueKey, id: id, binding: mustNS(t, h)})
	if err != nil {
		t.Fatal(err)
	}
	defer inst.release()
	sockets, err := inst.state.GetWebSockets(context.Background(), "room")
	if err != nil || len(sockets) != 1 || sockets[0].ID() != "ws2" {
		t.Fatalf("sockets %v %v", sockets, err)
	}
	var att []byte
	if err := sockets[0].DeserializeAttachment(&att); err != nil || string(att) != "\x01" {
		t.Fatalf("attachment %q %v", att, err)
	}
	if err := sockets[0].SerializeAttachment(context.Background(), 7); err != nil {
		t.Fatal(err)
	}
	if err := sockets[0].Send(context.Background(), []byte{9}); err != nil {
		t.Fatal(err)
	}
	if err := inst.state.SetWebSocketAutoResponse(context.Background(), &WebSocketRequestResponsePair{Request: "ping", Response: "pong"}); err != nil {
		t.Fatal(err)
	}
	if err := inst.state.SetWebSocketAutoResponse(context.Background(), nil); err != nil {
		t.Fatal(err)
	}
	ts, err := inst.state.GetWebSocketAutoResponseTimestamp(context.Background(), sockets[0])
	if err != nil || ts == nil || ts.UnixMilli() != 1800000000000 {
		t.Fatalf("timestamp %v %v", ts, err)
	}
	log = h.proxy.log()[2:]
	want = []string{
		"GET /v1/objects/counters/" + id + "/websockets?tag=room   ",
		"PUT /v1/objects/counters/" + id + "/websockets/ws2/attachment application/json  7",
		"POST /v1/objects/counters/" + id + "/websockets/ws2/send application/octet-stream  \t",
		"PUT /v1/objects/counters/" + id + "/auto-response application/json  {\"request\":\"ping\",\"response\":\"pong\"}",
		"DELETE /v1/objects/counters/" + id + "/auto-response   ",
		"GET /v1/objects/counters/" + id + "/websockets/ws2/auto-response-timestamp   ",
	}
	if !reflect.DeepEqual(log, want) {
		t.Fatalf("callbacks\n%q\nwant\n%q", log, want)
	}
}

func mustNS(t *testing.T, h *host) *opngw.DurableObjectNamespace {
	ns, err := h.reg.env.DurableObject("counters")
	if err != nil {
		t.Fatal(err)
	}
	return ns
}

func TestEviction(t *testing.T) {
	old := evictAfter
	evictAfter = 50 * time.Millisecond
	defer func() { evictAfter = old }()
	h := newHost(t)
	id := lobby(t)
	start := constructed.Load()
	call := func() {
		rec := h.do("POST", "/.opngw/v1/objects/Counter/"+id+"/rpc/increment", `{"args":[1]}`, "x-opngw-object-namespace", uniqueKey)
		if rec.Code != 200 {
			t.Fatalf("call %d %s", rec.Code, rec.Body)
		}
	}
	call()
	call()
	if constructed.Load() != start+1 {
		t.Fatalf("constructed %d times", constructed.Load()-start)
	}
	time.Sleep(200 * time.Millisecond)
	h.reg.mu.Lock()
	live := len(h.reg.live)
	h.reg.mu.Unlock()
	if live != 0 {
		t.Fatalf("%d live instances after eviction", live)
	}
	call()
	if constructed.Load() != start+2 {
		t.Fatalf("not constructed again: %d", constructed.Load()-start)
	}
	rec := h.do("POST", "/.opngw/v1/objects/Counter/"+id+"/rpc/increment", `{"args":[0]}`, "x-opngw-object-namespace", uniqueKey)
	if strings.TrimSpace(rec.Body.String()) != `{"result":3}` {
		t.Fatalf("state after eviction %s", rec.Body)
	}
}

func TestBlockConcurrencyWhileFailureResets(t *testing.T) {
	h := newHost(t)
	id := lobby(t)
	path := "/.opngw/v1/objects/Slow/" + id + "/rpc/ping"
	slowFails.Store(true)
	rec := h.do("POST", path, `{"args":[]}`, "x-opngw-object-namespace", "app1-production-S")
	if rec.Code != 500 || !strings.Contains(rec.Body.String(), "setup failed") {
		t.Fatalf("first event %d %s", rec.Code, rec.Body)
	}
	slowFails.Store(false)
	rec = h.do("POST", path, `{"args":[]}`, "x-opngw-object-namespace", "app1-production-S")
	if rec.Code != 200 || strings.TrimSpace(rec.Body.String()) != `{"result":"pong"}` {
		t.Fatalf("after the reset %d %s", rec.Code, rec.Body)
	}
	if _, err := os.Stat(filepath.Join(h.dir, "app1-production-S", id+".sqlite")); err != nil {
		t.Fatal(err)
	}
}

func TestBlockConcurrencyWhileHoldsEvents(t *testing.T) {
	h := newHost(t)
	id := lobby(t)
	inst, err := h.reg.acquire(eventOf{class: "Counter", ctor: NewCounter, uniqueKey: uniqueKey, id: id})
	if err != nil {
		t.Fatal(err)
	}
	release := make(chan struct{})
	started := make(chan struct{})
	done := make(chan error)
	go func() {
		done <- inst.state.BlockConcurrencyWhile(context.Background(), func(context.Context) error {
			close(started)
			<-release
			return nil
		})
	}()
	<-started
	answered := make(chan int)
	go func() {
		rec := h.do("POST", "/.opngw/v1/objects/Counter/"+id+"/rpc/increment", `{"args":[1]}`, "x-opngw-object-namespace", uniqueKey)
		answered <- rec.Code
	}()
	select {
	case <-answered:
		t.Fatal("an event ran while blockConcurrencyWhile held the object")
	case <-time.After(100 * time.Millisecond):
	}
	close(release)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if code := <-answered; code != 200 {
		t.Fatalf("held event %d", code)
	}
	inst.release()
}
