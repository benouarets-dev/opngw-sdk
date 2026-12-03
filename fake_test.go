package opngw

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
)

// fakeProxy is an in-process bindings proxy that speaks RPC v1 (ADR-0083) as the tests need it.
type fakeProxy struct {
	mu       sync.Mutex
	bindings map[string]map[string]any // name → entry of GET /v1/bindings
	// sqlite answers a SQLite call: the decoded body in, status and JSON answer out.
	sqlite   func(name string, body map[string]any, header http.Header) (int, any)
	requests []recorded
	buckets  map[string]*fakeBucket
	// postgres answers GET /v1/postgres/{name}?role=.
	postgres func(name, role string) (int, any)
}

type recorded struct {
	Method  string
	RawPath string
	Query   url.Values
	Header  http.Header
	Body    []byte
}

func newFake(t *testing.T) (*fakeProxy, *httptest.Server) {
	t.Helper()
	f := &fakeProxy{bindings: map[string]map[string]any{}, buckets: map[string]*fakeBucket{}}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	return f, srv
}

func (f *fakeProxy) bind(name, kind string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.bindings[name] = map[string]any{"kind": kind}
	if kind == "bucket" {
		f.buckets[name] = newFakeBucket()
	}
}

func (f *fakeProxy) last() recorded {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.requests[len(f.requests)-1]
}

func fail(w http.ResponseWriter, r *http.Request, status int, code, message string) {
	w.Header().Set(errorHeader, code)
	if r.Method == http.MethodHead {
		w.WriteHeader(status)
		return
	}
	writeJSON(w, status, map[string]any{"error": map[string]any{"code": code, "message": message}})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("content-type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (f *fakeProxy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var body []byte
	if r.Method != http.MethodPut {
		body, _ = io.ReadAll(r.Body)
	}
	f.mu.Lock()
	f.requests = append(f.requests, recorded{r.Method, r.URL.EscapedPath(), r.URL.Query(), r.Header.Clone(), body})
	f.mu.Unlock()

	rest, ok := strings.CutPrefix(r.URL.EscapedPath(), "/v1/")
	if !ok {
		fail(w, r, 404, "unknown_call", "unknown call")
		return
	}
	if rest == "bindings" {
		f.mu.Lock()
		listing := map[string]any{"version": 1, "bindings": f.bindings}
		f.mu.Unlock()
		writeJSON(w, 200, listing)
		return
	}
	kind, rest, _ := strings.Cut(rest, "/")
	name, rest, hasRest := strings.Cut(rest, "/")
	want := map[string]string{"sqlite": "sqlite", "buckets": "bucket", "postgres": "postgres"}[kind]
	if want == "" {
		fail(w, r, 404, "unknown_call", "unknown call")
		return
	}
	f.mu.Lock()
	entry, found := f.bindings[name]
	f.mu.Unlock()
	if !found {
		fail(w, r, 404, "binding_not_found", "no binding "+name)
		return
	}
	if entry["kind"] != want {
		fail(w, r, 409, "wrong_kind", name+" is a "+entry["kind"].(string)+" binding")
		return
	}
	switch want {
	case "sqlite":
		if rest != "query" || r.Method != http.MethodPost {
			fail(w, r, 404, "unknown_call", "unknown call")
			return
		}
		var decoded map[string]any
		if err := json.Unmarshal(body, &decoded); err != nil {
			fail(w, r, 400, "invalid", "the body is not JSON")
			return
		}
		status, answer := f.sqlite(name, decoded, r.Header)
		if status != 200 {
			if m, ok := answer.(map[string]any); ok {
				if e, ok := m["error"].(map[string]any); ok {
					w.Header().Set(errorHeader, e["code"].(string))
				}
			}
		}
		writeJSON(w, status, answer)
	case "postgres":
		if hasRest {
			fail(w, r, 404, "unknown_call", "unknown call")
			return
		}
		role := r.URL.Query().Get("role")
		if role == "" {
			role = "app"
		}
		status, answer := f.postgres(name, role)
		writeJSON(w, status, answer)
	default:
		f.mu.Lock()
		b := f.buckets[name]
		f.mu.Unlock()
		b.serve(w, r, rest)
	}
}

func lookupFrom(vars map[string]string) func(string) (string, bool) {
	return func(k string) (string, bool) {
		v, ok := vars[k]
		return v, ok
	}
}

// fakeBucket is filled in by the bucket tests.
type fakeBucket struct{}

func newFakeBucket() *fakeBucket { return &fakeBucket{} }

func (b *fakeBucket) serve(w http.ResponseWriter, r *http.Request, rest string) {
	fail(w, r, 404, "unknown_call", "unknown call")
}
