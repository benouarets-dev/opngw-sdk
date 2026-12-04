package opngw

import (
	"bufio"
	"context"
	"errors"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

const objectBindings = `{"counters": {"kind": "durable_object", "class_name": "Counter", "component": "api", "runtime": "container", "unique_key": "app1-production-C"}, "old": {"kind": "durable_object", "class_name": "Room"}, "cache": {"kind": "kv"}}`

func objectEnv(t *testing.T, url string) *Env {
	t.Helper()
	env, err := New(Options{URL: url, LookupEnv: lookupFrom(map[string]string{"OPNGW_BINDINGS": objectBindings})})
	if err != nil {
		t.Fatal(err)
	}
	return env
}

func TestObjectIDsMatchWorkerd(t *testing.T) {
	ns, err := objectEnv(t, "http://opngw-bindings").DurableObject("counters")
	if err != nil {
		t.Fatal(err)
	}
	if ns.UniqueKey() != "app1-production-C" || ns.Runtime() != "container" || ns.ClassName() != "Counter" || ns.Component() != "api" || ns.Name() != "counters" {
		t.Fatalf("namespace %#v", ns)
	}
	for name, want := range map[string]string{
		"lobby": "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db",
		"":      "aed86df77dd95849edc8b86303119dcb3f9114ab4c2114945a7ad55c25e1184f",
	} {
		id := ns.IDFromName(name)
		if id.String() != want || id.Name() != name {
			t.Fatalf("idFromName(%q) = %s", name, id)
		}
		back, err := ns.IDFromString(strings.ToUpper(want))
		if err != nil || back.String() != want || back.Name() != "" || !back.Equals(id) {
			t.Fatalf("idFromString: %v %v", back, err)
		}
	}
	unique := ns.NewUniqueID()
	if len(unique.String()) != 64 || unique.Equals(ns.NewUniqueID()) {
		t.Fatalf("unique %s", unique)
	}
	if _, err := ns.IDFromString(unique.String()); err != nil {
		t.Fatal(err)
	}
	bad := "00" + unique.String()[2:]
	if bad == unique.String() {
		bad = "11" + unique.String()[2:]
	}
	for _, s := range []string{bad, "xyz", unique.String()[:62]} {
		if _, err := ns.IDFromString(s); !errors.Is(err, ErrInvalid) {
			t.Fatalf("%s: %v", s, err)
		}
	}
	if _, err := objectEnv(t, "http://x").DurableObject("old"); !errors.Is(err, ErrConfiguration) {
		t.Fatalf("no unique key: %v", err)
	}
	if _, err := objectEnv(t, "http://x").DurableObject("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := objectEnv(t, "http://x").DurableObject("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("missing: %v", err)
	}
}

func TestParseBindingsReadsDurableObjects(t *testing.T) {
	got, err := ParseBindings(objectBindings)
	if err != nil {
		t.Fatal(err)
	}
	want := BindingConfig{Kind: KindDurableObject, ClassName: "Counter", Component: "api", Runtime: "container", UniqueKey: "app1-production-C"}
	if !reflect.DeepEqual(got["counters"], want) {
		t.Fatalf("parsed %#v", got["counters"])
	}
}

func TestValueCodecRoundTrips(t *testing.T) {
	big1, _ := new(big.Int).SetString("123456789012345678901234567890", 10)
	when := time.UnixMilli(1800000000123).UTC()
	cases := []struct {
		in   any
		wire string
	}{
		{nil, `null`},
		{true, `true`},
		{42, `42`},
		{int64(1) << 60, `{"$opngw":"bigint","v":"1152921504606846976"}`},
		{big1, `{"$opngw":"bigint","v":"123456789012345678901234567890"}`},
		{1.5, `1.5`},
		{"hé", `"hé"`},
		{[]byte{1, 2, 255}, `{"$opngw":"bytes","v":"AQL/"}`},
		{when, `{"$opngw":"date","v":1800000000123}`},
		{Undefined{}, `{"$opngw":"undefined"}`},
		{Map{{Key: 1.0, Value: "a"}}, `{"$opngw":"map","v":[[1,"a"]]}`},
		{Set{"a", 2.0}, `{"$opngw":"set","v":["a",2]}`},
		{&ObjectError{Name: "RangeError", Message: "no"}, `{"$opngw":"error","name":"RangeError","message":"no"}`},
		{map[string]any{"$opngw": "x", "a": []any{1.0}}, `{"$opngw":"object","v":{"$opngw":"x","a":[1]}}`},
	}
	for _, c := range cases {
		data, err := EncodeValue(c.in)
		if err != nil || string(data) != c.wire {
			t.Fatalf("encode %#v = %s %v, want %s", c.in, data, err, c.wire)
		}
		var back any
		if err := DecodeValue(data, &back); err != nil {
			t.Fatal(err)
		}
		want := c.in
		switch x := c.in.(type) {
		case int:
			want = float64(x)
		case int64:
			want = new(big.Int).SetInt64(x)
		}
		if !reflect.DeepEqual(back, want) {
			t.Fatalf("decode %s = %#v, want %#v", data, back, want)
		}
	}
	if data, err := EncodeValue(errors.New("boom")); err != nil || string(data) != `{"$opngw":"error","name":"Error","message":"boom"}` {
		t.Fatalf("error %s %v", data, err)
	}
	type payload struct {
		N    int64     `json:"n"`
		B    []byte    `json:"b"`
		When time.Time `json:"when"`
		M    map[string]int
	}
	var p payload
	wire := `{"n":{"$opngw":"bigint","v":"9007199254740993"},"b":{"$opngw":"bytes","v":"AQI="},"when":{"$opngw":"date","v":1800000000123},"M":{"$opngw":"map","v":[["x",1]]}}`
	if err := DecodeValue([]byte(wire), &p); err != nil {
		t.Fatal(err)
	}
	if p.N != 9007199254740993 || string(p.B) != "\x01\x02" || !p.When.Equal(when) || p.M["x"] != 1 {
		t.Fatalf("typed %#v", p)
	}
	if _, err := EncodeValue(func() {}); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("func: %v", err)
	}
	if data, err := EncodeValue(struct {
		A int `json:"a"`
	}{3}); err != nil || string(data) != `{"a":3}` {
		t.Fatalf("struct %s %v", data, err)
	}
}

// objectProxy records calls to /v1/objects/… and answers them.
type objectProxy struct {
	mu       sync.Mutex
	requests []recorded
	answer   func(w http.ResponseWriter, r *http.Request, body []byte)
}

func (p *objectProxy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	p.mu.Lock()
	p.requests = append(p.requests, recorded{Method: r.Method, RawPath: r.URL.EscapedPath(), Query: r.URL.Query(), Header: r.Header.Clone(), Body: body})
	p.mu.Unlock()
	p.answer(w, r, body)
}

func (p *objectProxy) last() recorded {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.requests[len(p.requests)-1]
}

func TestDurableObjectClientCalls(t *testing.T) {
	p := &objectProxy{answer: func(w http.ResponseWriter, r *http.Request, body []byte) {
		switch {
		case strings.HasSuffix(r.URL.Path, "/rpc/increment"):
			writeJSON(w, 200, map[string]any{"result": map[string]any{"$opngw": "bigint", "v": "9007199254740993"}})
		case strings.HasSuffix(r.URL.Path, "/rpc/fail"):
			writeJSON(w, 200, map[string]any{"exception": map[string]any{"name": "RangeError", "message": "too far"}})
		case strings.HasSuffix(r.URL.Path, "/rpc/nothing"):
			writeJSON(w, 200, map[string]any{})
		case strings.HasSuffix(r.URL.Path, "/rpc/busy"):
			fail(w, r, 503, "overloaded", "the object has too many waiting events")
		case strings.Contains(r.URL.Path, "/fetch/"):
			w.Header().Set(errorHeader, "teapot") // not a proxy failure: the object's answer
			w.WriteHeader(418)
			_, _ = io.WriteString(w, "object says hi")
		}
	}}
	srv := httptest.NewServer(p)
	defer srv.Close()
	ns, err := objectEnv(t, srv.URL).DurableObject("counters")
	if err != nil {
		t.Fatal(err)
	}
	stub := ns.GetByName("lö bby/1")
	ctx := WithObjectChain(context.Background(), "uk/abc")
	res, err := stub.Call(ctx, "increment", 1, []byte("x"))
	if err != nil {
		t.Fatal(err)
	}
	var n int64
	if err := res.Decode(&n); err != nil || n != 9007199254740993 {
		t.Fatalf("result %d %v", n, err)
	}
	if string(res.Raw()) != `{"$opngw":"bigint","v":"9007199254740993"}` {
		t.Fatalf("raw %s", res.Raw())
	}
	got := p.last()
	if got.Method != "POST" || got.RawPath != "/v1/objects/counters/"+stub.ID().String()+"/rpc/increment" {
		t.Fatalf("request %s %s", got.Method, got.RawPath)
	}
	if string(got.Body) != `{"args":[1,{"$opngw":"bytes","v":"eA=="}]}` {
		t.Fatalf("body %s", got.Body)
	}
	if got.Header.Get("x-opngw-object-name") != "l%C3%B6%20bby%2F1" || got.Header.Get("x-opngw-object-chain") != "uk/abc" {
		t.Fatalf("headers %v", got.Header)
	}

	_, err = stub.Call(context.Background(), "fail")
	var oe *ObjectError
	if !errors.As(err, &oe) || oe.Name != "RangeError" || oe.Message != "too far" || err.Error() != "RangeError: too far" {
		t.Fatalf("exception %v", err)
	}
	if p.last().Header.Get("x-opngw-object-chain") != "" {
		t.Fatal("chain outside an event")
	}
	res, err = stub.Call(context.Background(), "nothing")
	var v any
	if err != nil || res.Decode(&v) != nil || v != (Undefined{}) {
		t.Fatalf("nothing %v %v", v, err)
	}
	if _, err := stub.Call(context.Background(), "busy"); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("overloaded %v", err)
	}
	if _, err := stub.Call(context.Background(), "x", make(chan int)); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("chan %v", err)
	}

	unique := ns.Get(ns.NewUniqueID())
	req, _ := http.NewRequestWithContext(ctx, "PUT", "http://counters/a%2Fb/c?x=1", strings.NewReader("body"))
	req.Header.Set("authorization", "Bearer user")
	fres, err := unique.Fetch(req)
	if err != nil {
		t.Fatal(err)
	}
	data, _ := io.ReadAll(fres.Body)
	fres.Body.Close()
	if fres.StatusCode != 418 || string(data) != "object says hi" {
		t.Fatalf("fetch %d %s", fres.StatusCode, data)
	}
	got = p.last()
	if got.Method != "PUT" || got.RawPath != "/v1/objects/counters/"+unique.ID().String()+"/fetch/a%2Fb/c" || got.Query.Get("x") != "1" || string(got.Body) != "body" {
		t.Fatalf("fetch request %#v", got)
	}
	if got.Header.Get("authorization") != "Bearer user" || got.Header.Get("x-opngw-object-name") != "" || got.Header.Get("x-opngw-object-chain") != "uk/abc" || got.Header.Get("x-opngw-object-url") != "http://counters/a%2Fb/c?x=1" {
		t.Fatalf("fetch headers %v", got.Header)
	}
}

func TestDurableObjectStubPassesUpgrades(t *testing.T) {
	// The proxy answers 101 and echoes what it reads, upper-cased.
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("upgrade") != "websocket" {
			http.Error(w, "no upgrade", 400)
			return
		}
		conn, rw, _ := w.(http.Hijacker).Hijack()
		defer conn.Close()
		_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n")
		_ = rw.Flush()
		line, _ := rw.ReadString('\n')
		_, _ = rw.WriteString(strings.ToUpper(line))
		_ = rw.Flush()
	}))
	defer proxy.Close()
	ns, err := objectEnv(t, proxy.URL).DurableObject("counters")
	if err != nil {
		t.Fatal(err)
	}
	app := httptest.NewServer(ns.GetByName("room"))
	defer app.Close()
	conn, err := net.Dial("tcp", strings.TrimPrefix(app.URL, "http://"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = io.WriteString(conn, "GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: k\r\nSec-WebSocket-Version: 13\r\n\r\n")
	r := bufio.NewReader(conn)
	res, err := http.ReadResponse(r, nil)
	if err != nil || res.StatusCode != 101 {
		t.Fatalf("upgrade %v %v", res, err)
	}
	_, _ = io.WriteString(conn, "hello\n")
	line, _ := r.ReadString('\n')
	if line != "HELLO\n" {
		t.Fatalf("echo %q", line)
	}
}

func TestInvocationsRouteObjects(t *testing.T) {
	t.Setenv(TokenVariable, "secret")
	var hits []string
	h := &Invocations{
		Objects: objectHostFunc(func(w http.ResponseWriter, r *http.Request) { hits = append(hits, r.URL.Path) }),
		Next:    http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(299) }),
	}
	for _, c := range []struct {
		path, token string
		status      int
	}{
		{"/.opngw/v1/objects", "Bearer secret", 200},
		{"/.opngw/v1/objects/Counter/x/fetch", "Bearer secret", 200},
		{"/.opngw/v1/objects/Counter/x/fetch", "Bearer wrong", 299},
		{"/.opngw/v1/objectsX", "Bearer secret", 299},
	} {
		req := httptest.NewRequest("GET", c.path, nil)
		req.Header.Set("authorization", c.token)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if rec.Code != c.status {
			t.Fatalf("%s %s: %d", c.path, c.token, rec.Code)
		}
	}
	if !reflect.DeepEqual(hits, []string{"/.opngw/v1/objects", "/.opngw/v1/objects/Counter/x/fetch"}) {
		t.Fatalf("hits %v", hits)
	}
	t.Setenv("OPNGW_OBJECT_HOST", "1")
	if !IsObjectHost() {
		t.Fatal("object host")
	}
}

type objectHostFunc func(http.ResponseWriter, *http.Request)

func (f objectHostFunc) ServeObject(w http.ResponseWriter, r *http.Request) { f(w, r) }
