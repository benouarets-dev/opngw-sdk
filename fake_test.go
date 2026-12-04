package opngw

import (
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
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

// fakeBucket is an in-memory bucket behind the fake proxy, with the object semantics of RPC v1.
type fakeBucket struct {
	mu      sync.Mutex
	objects map[string]*fakeObject
	lastPut struct {
		chunked bool
		length  int64
	}
}

type fakeObject struct {
	data     []byte
	etag     string
	modified time.Time
	header   http.Header // content-type, cache-control, …, x-opngw-meta-*
}

func newFakeBucket() *fakeBucket { return &fakeBucket{objects: map[string]*fakeObject{}} }

func (b *fakeBucket) serve(w http.ResponseWriter, r *http.Request, rest string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if rest == "objects" {
		if r.Method != http.MethodGet {
			fail(w, r, 405, "method_not_allowed", "GET")
			return
		}
		b.list(w, r)
		return
	}
	raw, ok := strings.CutPrefix(rest, "objects/")
	if !ok {
		fail(w, r, 404, "unknown_call", "unknown call")
		return
	}
	key, err := url.PathUnescape(raw)
	if err != nil || key == "" || len(key) > 1024 {
		fail(w, r, 400, "invalid", "a key has 1 to 1024 bytes")
		return
	}
	switch r.Method {
	case http.MethodGet, http.MethodHead:
		b.get(w, r, key)
	case http.MethodPut:
		data, err := io.ReadAll(r.Body)
		if err != nil {
			fail(w, r, 400, "invalid", "the body broke off")
			return
		}
		if status := conditions(r, b.objects[key], true); status != 0 {
			fail(w, r, 412, "precondition_failed", "a condition of the upload does not hold")
			return
		}
		b.lastPut.chunked = len(r.TransferEncoding) > 0 && r.TransferEncoding[0] == "chunked"
		b.lastPut.length = r.ContentLength
		header := http.Header{}
		for name, values := range r.Header {
			switch name {
			case "Content-Type", "Content-Language", "Content-Disposition", "Content-Encoding", "Cache-Control":
				header[name] = values
			default:
				if strings.HasPrefix(name, "X-Opngw-Meta-") {
					header[name] = values
				}
			}
		}
		sum := md5.Sum(data)
		o := &fakeObject{data: data, etag: hex.EncodeToString(sum[:]), modified: time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC), header: header}
		b.objects[key] = o
		writeJSON(w, 200, map[string]any{"key": key, "size": len(data), "etag": o.etag})
	case http.MethodDelete:
		delete(b.objects, key)
		w.WriteHeader(204)
	default:
		fail(w, r, 405, "method_not_allowed", "GET, HEAD, PUT, DELETE")
	}
}

// conditions evaluates a request's conditions against o (nil: no object) like the proxy: 0 when
// they hold, else 412 (or 304 for if-none-match / if-modified-since on a read). Dates to the
// second; a date condition needs an object; each date yields to its entity tag condition.
func conditions(r *http.Request, o *fakeObject, write bool) int {
	listed := func(list string) bool {
		for _, c := range strings.Split(list, ",") {
			c = strings.Trim(strings.TrimPrefix(strings.TrimSpace(c), "W/"), `"`)
			if c == "*" || (o != nil && c == o.etag) {
				return o != nil
			}
		}
		return false
	}
	date := func(name string) (time.Time, bool) {
		t, err := http.ParseTime(r.Header.Get(name))
		return t, err == nil
	}
	modified := func() time.Time { return o.modified.Truncate(time.Second) }
	if m := r.Header.Get("If-Match"); m != "" {
		if !listed(m) {
			return 412
		}
	} else if t, ok := date("If-Unmodified-Since"); ok && (o == nil || modified().After(t)) {
		return 412
	}
	notModified := 304
	if write {
		notModified = 412
	}
	if m := r.Header.Get("If-None-Match"); m != "" {
		if listed(m) {
			return notModified
		}
	} else if t, ok := date("If-Modified-Since"); ok && (o == nil || !modified().After(t)) {
		return notModified
	}
	return 0
}

func (b *fakeBucket) get(w http.ResponseWriter, r *http.Request, key string) {
	o, ok := b.objects[key]
	if !ok {
		fail(w, r, 404, "object_not_found", "no such object")
		return
	}
	quoted := `"` + o.etag + `"`
	status := conditions(r, o, false)
	if status == 412 {
		fail(w, r, 412, "precondition_failed", "a condition does not hold")
		return
	}
	h := w.Header()
	for name, values := range o.header {
		h[name] = values
	}
	h.Set("ETag", quoted)
	h.Set("Last-Modified", o.modified.Format(http.TimeFormat))
	if status == 304 {
		w.WriteHeader(304)
		return
	}
	size := int64(len(o.data))
	first, last, status := int64(0), size-1, 200
	if spec, ok := strings.CutPrefix(r.Header.Get("Range"), "bytes="); ok {
		from, to, _ := strings.Cut(spec, "-")
		switch {
		case from == "":
			n, _ := strconv.ParseInt(to, 10, 64)
			first = max(size-n, 0)
		default:
			first, _ = strconv.ParseInt(from, 10, 64)
			if to != "" {
				last, _ = strconv.ParseInt(to, 10, 64)
				last = min(last, size-1)
			}
		}
		if first >= size {
			h.Del("ETag")
			h.Set("Content-Range", fmt.Sprintf("bytes */%d", size))
			fail(w, r, 416, "range_not_satisfiable", "the range is outside the object")
			return
		}
		h.Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", first, last, size))
		status = 206
	}
	h.Set("Content-Length", strconv.FormatInt(last-first+1, 10))
	w.WriteHeader(status)
	if r.Method == http.MethodGet {
		_, _ = w.Write(o.data[first : last+1])
	}
}

func (b *fakeBucket) list(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	prefix, delimiter, cursor := q.Get("prefix"), q.Get("delimiter"), q.Get("cursor")
	limit := 1000
	if l := q.Get("limit"); l != "" {
		n, err := strconv.Atoi(l)
		if err != nil || n < 1 || n > 1000 {
			fail(w, r, 400, "invalid", "limit is 1 to 1000")
			return
		}
		limit = n
	}
	keys := make([]string, 0, len(b.objects))
	for k := range b.objects {
		if strings.HasPrefix(k, prefix) && k > cursor {
			keys = append(keys, k)
		}
	}
	sort.Strings(keys)
	objects := []any{}
	prefixes := []string{}
	seen := map[string]bool{}
	var next any
	count := 0
	for _, k := range keys {
		if count == limit {
			next = keys[count-1]
			break
		}
		if delimiter != "" {
			if i := strings.Index(k[len(prefix):], delimiter); i >= 0 {
				p := k[:len(prefix)+i+len(delimiter)]
				if !seen[p] {
					seen[p] = true
					prefixes = append(prefixes, p)
				}
				continue
			}
		}
		o := b.objects[k]
		objects = append(objects, map[string]any{"key": k, "size": len(o.data), "etag": o.etag, "uploaded": o.modified.Format("2006-01-02T15:04:05.000Z")})
		count++
	}
	writeJSON(w, 200, map[string]any{"objects": objects, "prefixes": prefixes, "truncated": next != nil, "cursor": next})
}
