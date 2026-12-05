package opngw

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"testing"
)

// fakeVectorize answers the vectorize calls of the bindings RPC with canned answers.
type fakeVectorize struct {
	mu       sync.Mutex
	requests []recorded
}

func (f *fakeVectorize) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	f.mu.Lock()
	f.requests = append(f.requests, recorded{Method: r.Method, RawPath: r.URL.EscapedPath(), Header: r.Header.Clone(), Body: body})
	f.mu.Unlock()
	switch r.URL.Path {
	case "/v1/vectorize/docs/insert", "/v1/vectorize/docs/upsert":
		writeJSON(w, 200, map[string]any{"mutationId": "7", "count": 1, "ids": []string{"a"}})
	case "/v1/vectorize/docs/delete_by_ids":
		writeJSON(w, 200, map[string]any{"mutationId": "8", "count": 0, "ids": []string{}})
	case "/v1/vectorize/docs/query":
		writeJSON(w, 200, map[string]any{"count": 2, "matches": []any{
			map[string]any{"id": "a", "score": 0.99, "values": []float64{1, 0.10000000149011612, 0}, "namespace": "n", "metadata": map[string]any{"genre": "doc", "year": 2001}},
			map[string]any{"id": "b", "score": nil},
		}})
	case "/v1/vectorize/docs/get_by_ids":
		writeJSON(w, 200, map[string]any{"vectors": []any{
			map[string]any{"id": "b", "values": []float64{0, 1, 0}},
			map[string]any{"id": "a", "values": []float64{1, 0, 0}, "namespace": "n", "metadata": map[string]any{"genre": "doc"}},
		}})
	case "/v1/vectorize/docs":
		writeJSON(w, 200, map[string]any{"dimensions": 3, "metric": "cosine", "vectorCount": 2, "processedUpToDatetime": 1764928800000, "processedUpToMutation": 8})
	case "/v1/vectorize/broken/query":
		fail(w, r, 400, "invalid", "the index has 3 dimensions, the query vector 2")
	case "/v1/vectorize/broken/insert":
		fail(w, r, 413, "too_large", "at most 1000 vectors per call")
	case "/v1/vectorize/broken":
		fail(w, r, 502, "unavailable", "the store does not answer")
	default:
		fail(w, r, 404, "unknown_call", "no such call")
	}
}

func (f *fakeVectorize) seen() []recorded {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]recorded(nil), f.requests...)
}

func vectorizeEnv(t *testing.T) (*Env, *fakeVectorize) {
	t.Helper()
	f := &fakeVectorize{}
	srv := httptest.NewServer(f)
	t.Cleanup(srv.Close)
	env, err := New(Options{
		LookupEnv: func(name string) (string, bool) {
			switch name {
			case "OPNGW_BINDINGS_URL":
				return srv.URL, true
			case "OPNGW_BINDINGS":
				return `{"docs":{"kind":"vectorize","dimensions":3,"metric":"cosine"},"broken":{"kind":"vectorize","dimensions":null,"metric":"euclidean"},"cache":{"kind":"sqlite"}}`, true
			}
			return "", false
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	return env, f
}

func TestVectorizeAccessor(t *testing.T) {
	env, _ := vectorizeEnv(t)
	if kind, _ := env.Kind("docs"); kind != KindVectorize {
		t.Fatalf("kind = %q", kind)
	}
	if _, err := env.Vectorize("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.Vectorize("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("missing: %v", err)
	}
	a, _ := env.Vectorize("docs")
	b, _ := env.Vectorize("docs")
	if a != b || a.Name() != "docs" {
		t.Fatal("the binding is not cached")
	}
}

func TestVectorizeWrites(t *testing.T) {
	env, f := vectorizeEnv(t)
	index, _ := env.Vectorize("docs")
	ctx := context.Background()
	m, err := index.Upsert(ctx, []Vector{
		{ID: "a", Values: []float32{1, 0.1, 0}, Namespace: "n", Metadata: map[string]any{"genre": "doc", "html": "<b>"}},
		{ID: "b", Values: []float32{0, 1, 0}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(m, VectorMutation{MutationID: "7", Count: 1, IDs: []string{"a"}}) {
		t.Fatalf("mutation = %+v", m)
	}
	req := f.seen()[0]
	if req.Method != http.MethodPost || req.RawPath != "/v1/vectorize/docs/upsert" || req.Header.Get("Content-Type") != "application/json" {
		t.Fatalf("request = %+v", req)
	}
	if !strings.Contains(string(req.Body), `"<b>"`) {
		t.Fatalf("HTML is escaped: %s", req.Body)
	}
	var body map[string]any
	_ = json.Unmarshal(req.Body, &body)
	want := map[string]any{"vectors": []any{
		map[string]any{"id": "a", "values": []any{1.0, 0.1, 0.0}, "namespace": "n", "metadata": map[string]any{"genre": "doc", "html": "<b>"}},
		map[string]any{"id": "b", "values": []any{0.0, 1.0, 0.0}},
	}}
	if !reflect.DeepEqual(body, want) {
		t.Fatalf("body = %v", body)
	}
	if _, err := index.Insert(ctx, []Vector{{ID: "a", Values: []float32{1, 2, 3}}}); err != nil || f.seen()[1].RawPath != "/v1/vectorize/docs/insert" {
		t.Fatalf("insert: %v", err)
	}
	m, err = index.DeleteByIDs(ctx, nil)
	if err != nil || m.MutationID != "8" || m.Count != 0 || m.IDs == nil {
		t.Fatalf("delete = %+v, %v", m, err)
	}
	if string(f.seen()[2].Body) != `{"ids":[]}` {
		t.Fatalf("delete body = %s", f.seen()[2].Body)
	}
}

func TestVectorizeLimits(t *testing.T) {
	env, f := vectorizeEnv(t)
	index, _ := env.Vectorize("docs")
	ctx := context.Background()
	long := strings.Repeat("x", 65)
	big := map[string]any{"text": strings.Repeat("x", 10<<10)}
	many := make([]Vector, 1001)
	for i := range many {
		many[i] = Vector{ID: "v", Values: []float32{1}}
	}
	ids := make([]string, 1001)
	for i := range ids {
		ids[i] = "v"
	}
	for _, c := range []struct {
		name string
		err  error
		kind error
	}{
		{"empty id", func() error { _, err := index.Insert(ctx, []Vector{{Values: []float32{1}}}); return err }(), ErrInvalid},
		{"long id", func() error { _, err := index.Insert(ctx, []Vector{{ID: long, Values: []float32{1}}}); return err }(), ErrInvalid},
		{"no values", func() error { _, err := index.Insert(ctx, []Vector{{ID: "a"}}); return err }(), ErrInvalid},
		{"too many values", func() error {
			_, err := index.Insert(ctx, []Vector{{ID: "a", Values: make([]float32, 1537)}})
			return err
		}(), ErrInvalid},
		{"NaN", func() error {
			_, err := index.Upsert(ctx, []Vector{{ID: "a", Values: []float32{float32(math.NaN())}}})
			return err
		}(), ErrInvalid},
		{"infinity", func() error {
			_, err := index.Query(ctx, []float32{float32(math.Inf(1))}, VectorQuery{})
			return err
		}(), ErrInvalid},
		{"long namespace", func() error {
			_, err := index.Upsert(ctx, []Vector{{ID: "a", Values: []float32{1}, Namespace: long}})
			return err
		}(), ErrInvalid},
		{"big metadata", func() error {
			_, err := index.Upsert(ctx, []Vector{{ID: "a", Values: []float32{1}, Metadata: big}})
			return err
		}(), ErrInvalid},
		{"batch", func() error { _, err := index.Upsert(ctx, many); return err }(), ErrTooLarge},
		{"ids", func() error { _, err := index.GetByIDs(ctx, ids); return err }(), ErrTooLarge},
		{"empty id in ids", func() error { _, err := index.DeleteByIDs(ctx, []string{""}); return err }(), ErrInvalid},
		{"topK 0 is the default, -1 is not", func() error { _, err := index.Query(ctx, []float32{1}, VectorQuery{TopK: -1}); return err }(), ErrInvalid},
		{"topK 101", func() error { _, err := index.Query(ctx, []float32{1}, VectorQuery{TopK: 101}); return err }(), ErrInvalid},
		{"topK 51 with values", func() error {
			_, err := index.Query(ctx, []float32{1}, VectorQuery{TopK: 51, ReturnValues: true})
			return err
		}(), ErrInvalid},
		{"topK 51 with all metadata", func() error {
			_, err := index.QueryByID(ctx, "a", VectorQuery{TopK: 51, ReturnMetadata: "all"})
			return err
		}(), ErrInvalid},
		{"returnMetadata", func() error {
			_, err := index.Query(ctx, []float32{1}, VectorQuery{ReturnMetadata: "some"})
			return err
		}(), ErrInvalid},
		{"queryById id", func() error { _, err := index.QueryByID(ctx, "", VectorQuery{}); return err }(), ErrInvalid},
		{"query namespace", func() error { _, err := index.Query(ctx, []float32{1}, VectorQuery{Namespace: long}); return err }(), ErrInvalid},
	} {
		if !errors.Is(c.err, c.kind) {
			t.Errorf("%s: %v", c.name, c.err)
		}
	}
	if n := len(f.seen()); n != 0 {
		t.Fatalf("%d calls sent", n)
	}
	// topK 51 without values or all metadata, and indexed metadata, are fine.
	if _, err := index.Query(ctx, []float32{1}, VectorQuery{TopK: 51, ReturnMetadata: "indexed"}); err != nil {
		t.Fatal(err)
	}
}

func TestVectorizeQuery(t *testing.T) {
	env, f := vectorizeEnv(t)
	index, _ := env.Vectorize("docs")
	ctx := context.Background()
	found, err := index.Query(ctx, []float32{1, 0, 0}, VectorQuery{
		TopK: 2, Namespace: "n", ReturnValues: true, ReturnMetadata: "all",
		Filter: map[string]any{"genre": "doc", "year": map[string]any{"$gte": 2000}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if found.Count != 2 || len(found.Matches) != 2 {
		t.Fatalf("found = %+v", found)
	}
	a := found.Matches[0]
	if a.ID != "a" || a.Score != 0.99 || !reflect.DeepEqual(a.Values, []float32{1, 0.1, 0}) || a.Namespace != "n" ||
		!reflect.DeepEqual(a.Metadata, map[string]any{"genre": "doc", "year": 2001.0}) {
		t.Fatalf("match = %+v", a)
	}
	if b := found.Matches[1]; b.ID != "b" || !math.IsNaN(b.Score) || b.Values != nil || b.Metadata != nil || b.Namespace != "" {
		t.Fatalf("match = %+v", b)
	}
	var body map[string]any
	_ = json.Unmarshal(f.seen()[0].Body, &body)
	want := map[string]any{
		"vector": []any{1.0, 0.0, 0.0}, "topK": 2.0, "namespace": "n", "returnValues": true, "returnMetadata": "all",
		"filter": map[string]any{"genre": "doc", "year": map[string]any{"$gte": 2000.0}},
	}
	if !reflect.DeepEqual(body, want) {
		t.Fatalf("body = %v", body)
	}
	if _, err := index.QueryByID(ctx, "a", VectorQuery{}); err != nil {
		t.Fatal(err)
	}
	if got := string(f.seen()[1].Body); got != `{"id":"a"}` {
		t.Fatalf("queryById body = %s", got)
	}
}

func TestVectorizeGetDescribe(t *testing.T) {
	env, f := vectorizeEnv(t)
	index, _ := env.Vectorize("docs")
	ctx := context.Background()
	vectors, err := index.GetByIDs(ctx, []string{"b", "a", "c"})
	if err != nil {
		t.Fatal(err)
	}
	want := []Vector{
		{ID: "b", Values: []float32{0, 1, 0}},
		{ID: "a", Values: []float32{1, 0, 0}, Namespace: "n", Metadata: map[string]any{"genre": "doc"}},
	}
	if !reflect.DeepEqual(vectors, want) {
		t.Fatalf("vectors = %+v", vectors)
	}
	if got := string(f.seen()[0].Body); got != `{"ids":["b","a","c"]}` {
		t.Fatalf("body = %s", got)
	}
	info, err := index.Describe(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if info != (VectorIndexInfo{Dimensions: 3, Metric: VectorCosine, VectorCount: 2, ProcessedUpToDatetime: 1764928800000, ProcessedUpToMutation: 8}) {
		t.Fatalf("info = %+v", info)
	}
	if req := f.seen()[1]; req.Method != http.MethodGet || req.RawPath != "/v1/vectorize/docs" {
		t.Fatalf("describe request = %+v", req)
	}
}

func TestVectorizeErrors(t *testing.T) {
	env, _ := vectorizeEnv(t)
	index, _ := env.Vectorize("broken")
	ctx := context.Background()
	_, err := index.Query(ctx, []float32{1, 2}, VectorQuery{})
	var e *Error
	if !errors.Is(err, ErrInvalid) || !errors.As(err, &e) || e.Status != 400 || e.Binding != "broken" || !strings.Contains(e.Message, "dimensions") {
		t.Fatalf("query: %v", err)
	}
	if _, err := index.Insert(ctx, []Vector{{ID: "a", Values: []float32{1}}}); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("insert: %v", err)
	}
	if _, err := index.Describe(ctx); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("describe: %v", err)
	}
}
