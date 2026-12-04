package opngw

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// fakeServiceProxy answers /v1/service/{name}/… like the bindings proxy: payments echoes what
// reached it, down has no ready target (503 unavailable), files is a bucket (409 wrong_kind).
func fakeServiceProxy(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fail := func(status int, code string) {
			w.Header().Set(errorHeader, code)
			w.Header().Set("content-type", "application/json")
			w.WriteHeader(status)
			_, _ = io.WriteString(w, `{"error":{"code":"`+code+`","message":"`+code+`"}}`)
		}
		rest, ok := strings.CutPrefix(r.URL.EscapedPath(), "/v1/service/")
		if !ok {
			fail(404, "unknown_call")
			return
		}
		name, path, _ := strings.Cut(rest, "/")
		switch name {
		case "down":
			fail(503, "unavailable")
			return
		case "files":
			fail(409, "wrong_kind")
			return
		case "payments":
		default:
			fail(404, "binding_not_found")
			return
		}
		body, _ := io.ReadAll(r.Body)
		if path == "status/418" {
			w.WriteHeader(418)
			return
		}
		if path == "redirect" {
			http.Redirect(w, r, "/elsewhere", http.StatusFound)
			return
		}
		w.Header().Set("x-echo", "1")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"method": r.Method, "path": "/" + path, "query": r.URL.RawQuery,
			"type": r.Header.Get("content-type"), "body": string(body), "length": r.ContentLength,
		})
	}))
	t.Cleanup(srv.Close)
	return srv
}

func serviceEnv(t *testing.T, base string) *Env {
	t.Helper()
	env, err := New(Options{
		URL: base,
		Bindings: map[string]BindingConfig{
			"payments": {Kind: KindService}, "down": {Kind: KindService},
			"files": {Kind: KindService}, "cache": {Kind: KindSQLite},
		},
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	return env
}

func TestServiceDoPassesTheRequestOn(t *testing.T) {
	srv := fakeServiceProxy(t)
	env := serviceEnv(t, srv.URL)
	payments, err := env.Service("payments")
	if err != nil {
		t.Fatal(err)
	}
	req, _ := http.NewRequest("POST", "http://payments/charges/a%2Fb?currency=EUR", strings.NewReader("7 EUR"))
	req.Header.Set("content-type", "text/plain")
	res, err := payments.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	var echo map[string]any
	if err := json.NewDecoder(res.Body).Decode(&echo); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"method": "POST", "path": "/charges/a%2Fb", "query": "currency=EUR", "type": "text/plain", "body": "7 EUR", "length": float64(5)}
	for k, v := range want {
		if echo[k] != v {
			t.Errorf("%s = %v, want %v", k, echo[k], v)
		}
	}
	// The target's statuses and redirects come back as they are.
	for path, status := range map[string]int{"/status/418": 418, "/redirect": 302} {
		req, _ := http.NewRequest("GET", "http://payments"+path, nil)
		res, err := payments.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if res.StatusCode != status {
			t.Errorf("%s: status %d, want %d", path, res.StatusCode, status)
		}
	}
	// Any client through the RoundTripper.
	res, err = (&http.Client{Transport: payments}).Get("http://ignored.example/")
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.Header.Get("x-echo") != "1" {
		t.Errorf("round tripper did not reach the target")
	}
}

func TestServiceFailuresOfTheBinding(t *testing.T) {
	srv := fakeServiceProxy(t)
	env := serviceEnv(t, srv.URL)
	for name, kind := range map[string]error{"down": ErrUnavailable, "files": ErrWrongKind} {
		s, err := env.Service(name)
		if err != nil {
			t.Fatal(err)
		}
		req, _ := http.NewRequest("GET", "http://x/", nil)
		_, err = s.Do(req)
		if !errors.Is(err, kind) {
			t.Errorf("%s: err = %v, want %v", name, err, kind)
		}
	}
	if _, err := env.Service("cache"); !errors.Is(err, ErrWrongKind) {
		t.Errorf("cache: %v", err)
	}
	if _, err := env.Service("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Errorf("nope: %v", err)
	}
	unreachable := serviceEnv(t, "http://127.0.0.1:1")
	s, _ := unreachable.Service("payments")
	req, _ := http.NewRequest("GET", "http://payments/", nil)
	if _, err := s.Do(req); !errors.Is(err, ErrUnavailable) {
		t.Errorf("unreachable: %v", err)
	}
}

func TestServiceLocalTarget(t *testing.T) {
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, r.Method+" "+r.URL.RequestURI())
	}))
	defer target.Close()
	env, err := New(Options{
		Bindings:  map[string]BindingConfig{"payments": {Kind: KindService, Target: target.URL + "/api/"}},
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	s, err := env.Service("payments")
	if err != nil {
		t.Fatal(err)
	}
	res, err := s.Client().Get("http://payments/orders?id=3")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	body, _ := io.ReadAll(res.Body)
	if string(body) != "GET /api/orders?id=3" {
		t.Errorf("body = %q", body)
	}
	if _, err := ParseBindings(`{"p":{"kind":"service","target":"http://localhost:8081"}}`); err != nil {
		t.Error(err)
	}
}
