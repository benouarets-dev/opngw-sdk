package dev_test

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"reflect"
	"strings"
	"testing"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
)

// vectorFixture is the same small index in every dev runtime's tests.
var vectorFixture = []opngw.Vector{
	{ID: "a", Values: []float32{1, 0, 0}, Namespace: "x", Metadata: map[string]any{"genre": "doc", "year": 1999, "tags": []any{"t1", "t2"}, "nested": map[string]any{"k": "v"}, "flag": true}},
	{ID: "b", Values: []float32{0.9, 0.1, 0}, Metadata: map[string]any{"genre": "news", "year": 2005, "score": nil}},
	{ID: "c", Values: []float32{0, 1, 0}, Namespace: "y", Metadata: map[string]any{"genre": "Doc", "year": "2001"}},
	{ID: "d", Values: []float32{0, 0, 1}},
	{ID: "e", Values: []float32{-1, 0, 0}, Metadata: map[string]any{"genre": "doc", "year": 2010.5}},
}

func vectorIndex(t *testing.T, b dev.Binding) (*dev.Runtime, *opngw.VectorizeIndex) {
	t.Helper()
	b.Kind = opngw.KindVectorize
	r, env := start(t, dev.Options{Bindings: map[string]dev.Binding{"vectors": b}})
	index, err := env.Vectorize("vectors")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := index.Upsert(context.Background(), vectorFixture); err != nil {
		t.Fatal(err)
	}
	return r, index
}

func ids(m opngw.VectorMatches) string {
	out := make([]string, len(m.Matches))
	for i, v := range m.Matches {
		out[i] = v.ID
	}
	return strings.Join(out, ",")
}

func TestVectorizeScoresPerMetric(t *testing.T) {
	ctx := context.Background()
	b := float64(float32(0.9)) / math.Sqrt(float64(float32(0.9))*float64(float32(0.9))+float64(float32(0.1))*float64(float32(0.1)))
	for _, c := range []struct {
		metric string
		order  string
		scores []float64
	}{
		{"cosine", "a,b,c,d,e", []float64{1, b, 0, 0, -1}},
		{"euclidean", "a,b,c,d,e", []float64{0, math.Hypot(float64(float32(0.1)), float64(float32(0.1))), math.Sqrt2, math.Sqrt2, 2}},
		{"dot-product", "a,b,c,d,e", []float64{-1, -float64(float32(0.9)), 0, 0, 1}},
	} {
		_, index := vectorIndex(t, dev.Binding{Metric: c.metric})
		found, err := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 10})
		if err != nil {
			t.Fatal(err)
		}
		if ids(found) != c.order || found.Count != 5 {
			t.Fatalf("%s: order %s", c.metric, ids(found))
		}
		for i, m := range found.Matches {
			if math.Abs(m.Score-c.scores[i]) > 1e-6 {
				t.Errorf("%s: %s scores %v, want %v", c.metric, m.ID, m.Score, c.scores[i])
			}
			if m.Values != nil || m.Metadata != nil {
				t.Errorf("%s: values or metadata without asking", c.metric)
			}
		}
		info, err := index.Describe(ctx)
		if err != nil || info.Metric != c.metric || info.Dimensions != 3 || info.VectorCount != 5 || info.ProcessedUpToMutation != 1 {
			t.Fatalf("describe = %+v, %v", info, err)
		}
	}
}

func TestVectorizeFilters(t *testing.T) {
	ctx := context.Background()
	_, index := vectorIndex(t, dev.Binding{Dimensions: 3})
	for _, c := range []struct {
		filter string
		want   string
	}{
		{`{"genre": "doc"}`, "a,e"},
		{`{"genre": {"$eq": "doc"}}`, "a,e"},
		{`{"genre": {"$ne": "doc"}}`, "b,c,d"},
		{`{"genre": {"$in": ["doc", "news"]}}`, "a,b,e"},
		{`{"genre": {"$nin": ["doc", "news"]}}`, "c,d"},
		{`{"genre": {"$in": []}}`, ""},
		{`{"genre": {"$nin": []}}`, "a,b,c,d,e"},
		{`{"genre": {"$in": ["news", null]}}`, "b,d"},
		{`{"genre": {"$nin": ["news", null]}}`, "a,c,e"},
		{`{"genre": null}`, "d"},
		{`{"genre": {"$ne": null}}`, "a,b,c,e"},
		{`{"score": null}`, "a,b,c,d,e"},
		{`{"score": {"$ne": null}}`, ""},
		{`{"year": {"$gte": 2000}}`, "b,e"},
		{`{"year": {"$gte": "2000"}}`, "c"},
		{`{"year": {"$gt": 1999, "$lt": 2010}}`, "b"},
		{`{"year": {"$lte": 1999}}`, "a"},
		{`{"year": 1999.0}`, "a"},
		{`{"year": 1999, "genre": "doc"}`, "a"},
		{`{"nested.k": "v"}`, "a"},
		{`{"nested.k": {"$ne": "v"}}`, "b,c,d,e"},
		{`{"tags.0": "t1"}`, "a"},
		{`{"tags.-1": "t2"}`, "a"},
		{`{"flag": true}`, "a"},
		{`{"flag": 1}`, ""},
		{`{"genre": {"$lt": "doc"}}`, "c"},
	} {
		var filter map[string]any
		if err := json.Unmarshal([]byte(c.filter), &filter); err != nil {
			t.Fatal(err)
		}
		found, err := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 10, Filter: filter})
		if err != nil {
			t.Fatalf("%s: %v", c.filter, err)
		}
		// Order by id for the comparison: the scores are tested elsewhere.
		got := strings.Split(ids(found), ",")
		sortStrings(got)
		if strings.Join(got, ",") != c.want {
			t.Errorf("%s: %s, want %s", c.filter, strings.Join(got, ","), c.want)
		}
	}
	for _, filter := range []string{
		`{}`,
		`{"genre": {}}`,
		`{"genre": {"$eq": "a", "$ne": "b"}}`,
		`{"genre": {"$in": ["a"], "$gt": "b"}}`,
		`{"year": {"$gt": 1, "$gte": 2}}`,
		`{"year": {"$lt": 1, "$lte": 2}}`,
		`{"genre": {"$foo": 1}}`,
		`{"genre": {"plain": 1}}`,
		`{"$genre": 1}`,
		`{"a..b": 1}`,
		`{"a|b": 1}`,
		`{"genre": {"$in": "doc"}}`,
		`{"genre": {"$in": [["doc"]]}}`,
		`{"genre": {"$lt": true}}`,
		`{"genre": ["doc"]}`,
		`{"genre": {"$eq": {"a": 1}}}`,
		fmt.Sprintf(`{"genre": %q}`, strings.Repeat("x", 2048)),
	} {
		var f map[string]any
		if err := json.Unmarshal([]byte(filter), &f); err != nil {
			t.Fatal(err)
		}
		if _, err := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{Filter: f}); !errors.Is(err, opngw.ErrInvalid) {
			t.Errorf("%s: %v", filter, err)
		}
	}
}

func sortStrings(s []string) {
	for i := 1; i < len(s); i++ {
		for j := i; j > 0 && s[j] < s[j-1]; j-- {
			s[j], s[j-1] = s[j-1], s[j]
		}
	}
}

func TestVectorizeQueryOptions(t *testing.T) {
	ctx := context.Background()
	long := strings.Repeat("a", 63) + "é"
	_, index := vectorIndex(t, dev.Binding{MetadataIndexes: map[string]string{"genre": "string", "nested.k": "string", "long": "string", "missing": "number"}})
	if _, err := index.Upsert(ctx, []opngw.Vector{{ID: "f", Values: []float32{0, 1, 1}, Metadata: map[string]any{"genre": "x", "long": long, "other": 1}}}); err != nil {
		t.Fatal(err)
	}
	found, err := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 2, Namespace: "y", ReturnValues: true, ReturnMetadata: "all"})
	if err != nil {
		t.Fatal(err)
	}
	if ids(found) != "c" || found.Matches[0].Namespace != "y" || !reflect.DeepEqual(found.Matches[0].Values, []float32{0, 1, 0}) ||
		!reflect.DeepEqual(found.Matches[0].Metadata, map[string]any{"genre": "Doc", "year": "2001"}) {
		t.Fatalf("namespace y: %+v", found)
	}
	found, err = index.Query(ctx, []float32{0, 1, 1}, opngw.VectorQuery{TopK: 1, ReturnMetadata: "indexed"})
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(found.Matches[0].Metadata, map[string]any{"genre": "x", "long": strings.Repeat("a", 63)}) {
		t.Fatalf("indexed: %+v", found.Matches[0].Metadata)
	}
	found, _ = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 1, ReturnMetadata: "indexed"})
	if !reflect.DeepEqual(found.Matches[0].Metadata, map[string]any{"genre": "doc", "nested": map[string]any{"k": "v"}}) {
		t.Fatalf("indexed: %+v", found.Matches[0].Metadata)
	}
	found, _ = index.Query(ctx, []float32{0, 0, 1}, opngw.VectorQuery{TopK: 1, ReturnMetadata: "all"})
	if ids(found) != "d" || found.Matches[0].Metadata != nil {
		t.Fatalf("no metadata: %+v", found)
	}
	found, err = index.QueryByID(ctx, "c", opngw.VectorQuery{TopK: 2})
	if err != nil || ids(found) != "c,f" || math.Abs(found.Matches[0].Score-1) > 1e-6 {
		t.Fatalf("queryById: %+v, %v", found, err)
	}
	if found, err = index.QueryByID(ctx, "zz", opngw.VectorQuery{}); err != nil || found.Count != 0 || len(found.Matches) != 0 {
		t.Fatalf("unknown id: %+v, %v", found, err)
	}
	if found, _ = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{}); found.Count != 5 {
		t.Fatalf("default topK: %d", found.Count)
	}
	if _, err := index.Query(ctx, []float32{1, 0}, opngw.VectorQuery{}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("dimensions: %v", err)
	}
}

func TestVectorizeWritesAndReads(t *testing.T) {
	ctx := context.Background()
	r, index := vectorIndex(t, dev.Binding{})
	m, err := index.Insert(ctx, []opngw.Vector{{ID: "a", Values: []float32{0, 0, 1}}, {ID: "g", Values: []float32{1, 1, 0}}, {ID: "g", Values: []float32{0, 1, 1}}})
	if err != nil || m.MutationID != "2" || m.Count != 1 || !reflect.DeepEqual(m.IDs, []string{"g"}) {
		t.Fatalf("insert = %+v, %v", m, err)
	}
	m, err = index.Upsert(ctx, []opngw.Vector{{ID: "a", Values: []float32{0, 0, 2}}, {ID: "h", Values: []float32{1, 1, 0}}, {ID: "h", Values: []float32{0, 1, 2}}})
	if err != nil || m.MutationID != "3" || !reflect.DeepEqual(m.IDs, []string{"a", "h"}) {
		t.Fatalf("upsert = %+v, %v", m, err)
	}
	got, err := index.GetByIDs(ctx, []string{"h", "zz", "a", "g", "h"})
	if err != nil {
		t.Fatal(err)
	}
	want := []opngw.Vector{{ID: "h", Values: []float32{0, 1, 2}}, {ID: "a", Values: []float32{0, 0, 2}}, {ID: "g", Values: []float32{1, 1, 0}}}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("get = %+v", got)
	}
	got, _ = index.GetByIDs(ctx, []string{"c"})
	if len(got) != 1 || got[0].Namespace != "y" || !reflect.DeepEqual(got[0].Metadata, map[string]any{"genre": "Doc", "year": "2001"}) {
		t.Fatalf("get c = %+v", got)
	}
	m, err = index.DeleteByIDs(ctx, []string{"zz", "h", "g", "h"})
	if err != nil || m.MutationID != "4" || !reflect.DeepEqual(m.IDs, []string{"h", "g"}) || m.Count != 2 {
		t.Fatalf("delete = %+v, %v", m, err)
	}
	info, _ := index.Describe(ctx)
	if info.VectorCount != 5 || info.ProcessedUpToMutation != 4 || info.ProcessedUpToDatetime != r.Clock().Now().UnixMilli() {
		t.Fatalf("describe = %+v", info)
	}
	if _, err := index.Upsert(ctx, []opngw.Vector{{ID: "x", Values: []float32{1, 2}}}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("dimensions: %v", err)
	}
	if _, err := index.Upsert(ctx, []opngw.Vector{{ID: "x", Values: []float32{1, 2, 3}}, {ID: "y", Values: []float32{1, 2, 3, 4}}}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("mixed dimensions: %v", err)
	}
}

func TestVectorizeDimensions(t *testing.T) {
	ctx := context.Background()
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{
		"open":  {Kind: opngw.KindVectorize},
		"fixed": {Kind: opngw.KindVectorize, Dimensions: 4, Metric: "euclidean"},
	}})
	open, _ := env.Vectorize("open")
	if found, err := open.Query(ctx, []float32{1, 2}, opngw.VectorQuery{}); err != nil || found.Count != 0 {
		t.Fatalf("empty index: %+v, %v", found, err)
	}
	if got, err := open.GetByIDs(ctx, []string{"a"}); err != nil || len(got) != 0 {
		t.Fatalf("get: %v, %v", got, err)
	}
	if info, _ := open.Describe(ctx); info != (opngw.VectorIndexInfo{Metric: "cosine"}) {
		t.Fatalf("describe = %+v", info)
	}
	if m, err := open.DeleteByIDs(ctx, []string{"a"}); err != nil || m.MutationID != "1" || m.Count != 0 {
		t.Fatalf("delete = %+v, %v", m, err)
	}
	if m, err := open.Upsert(ctx, nil); err != nil || m.MutationID != "2" {
		t.Fatalf("empty upsert = %+v, %v", m, err)
	}
	if _, err := open.Upsert(ctx, []opngw.Vector{{ID: "a", Values: []float32{1, 2}}}); err != nil {
		t.Fatal(err)
	}
	if info, _ := open.Describe(ctx); info.Dimensions != 2 {
		t.Fatalf("dimensions = %d", info.Dimensions)
	}
	fixed, _ := env.Vectorize("fixed")
	if info, _ := fixed.Describe(ctx); info.Dimensions != 4 || info.Metric != "euclidean" {
		t.Fatalf("describe = %+v", info)
	}
	if _, err := fixed.Query(ctx, []float32{1, 2, 3}, opngw.VectorQuery{}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("query: %v", err)
	}
	if _, err := fixed.Insert(ctx, []opngw.Vector{{ID: "a", Values: []float32{1, 2, 3}}}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("insert: %v", err)
	}
	for _, b := range []dev.Binding{
		{Kind: opngw.KindVectorize, Metric: "manhattan"},
		{Kind: opngw.KindVectorize, Dimensions: 1537},
		{Kind: opngw.KindVectorize, MetadataIndexes: map[string]string{"genre": "date"}},
	} {
		if _, err := dev.Start(dev.Options{Bindings: map[string]dev.Binding{"v": b}}); err == nil {
			t.Fatalf("%+v starts", b)
		}
	}
}

func TestVectorizePersists(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	bindings := map[string]dev.Binding{"vectors": {Kind: opngw.KindVectorize, Metric: "dot-product"}}
	r, env := start(t, dev.Options{Dir: dir, Bindings: bindings})
	index, _ := env.Vectorize("vectors")
	if _, err := index.Upsert(ctx, vectorFixture); err != nil {
		t.Fatal(err)
	}
	if strings.Count(r.BindingsJSON(), `"vectors":{"dimensions":null,"kind":"vectorize","metric":"dot-product"}`) != 1 {
		t.Fatalf("bindings = %s", r.BindingsJSON())
	}
	_ = r.Close()
	_, env = start(t, dev.Options{Dir: dir, Bindings: bindings})
	index, _ = env.Vectorize("vectors")
	info, err := index.Describe(ctx)
	if err != nil || info.VectorCount != 5 || info.Dimensions != 3 || info.ProcessedUpToMutation != 1 {
		t.Fatalf("describe = %+v, %v", info, err)
	}
	found, _ := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 1, ReturnMetadata: "all"})
	if ids(found) != "a" || found.Matches[0].Metadata["year"] != 1999.0 {
		t.Fatalf("query = %+v", found)
	}
	// The manifest cannot change the dimensions of an index that has some.
	_, env = start(t, dev.Options{Dir: dir, Bindings: map[string]dev.Binding{"vectors": {Kind: opngw.KindVectorize, Dimensions: 5}}})
	index, _ = env.Vectorize("vectors")
	if _, err := index.Describe(ctx); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("changed dimensions: %v", err)
	}
}

func TestVectorizeRPC(t *testing.T) {
	r, _ := vectorIndex(t, dev.Binding{})
	post := func(call, body string) (int, string, map[string]any) {
		res, err := http.Post(r.URL()+"/v1/vectorize/vectors/"+call, "application/json", strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		data, _ := io.ReadAll(res.Body)
		var out map[string]any
		_ = json.Unmarshal(data, &out)
		return res.StatusCode, res.Header.Get("x-opngw-error"), out
	}
	many := make([]string, 1001)
	for i := range many {
		many[i] = fmt.Sprintf(`{"id":"v%d","values":[1,2,3]}`, i)
	}
	manyIDs := `{"ids":[` + strings.Repeat(`"a",`, 1000) + `"a"]}`
	for _, c := range []struct {
		call, body string
		status     int
		code       string
	}{
		{"upsert", `{"vectors":[` + strings.Join(many, ",") + `]}`, 413, "too_large"},
		{"get_by_ids", manyIDs, 413, "too_large"},
		{"delete_by_ids", manyIDs, 413, "too_large"},
		{"upsert", `{"vectors":[{"id":"a","values":[1,2,3],"extra":1}]}`, 400, "invalid"},
		{"upsert", `{"vectors":[{"id":"a","values":[1,2,3],"metadata":[1]}]}`, 400, "invalid"},
		{"upsert", `{"vectors":[{"id":"a","values":[1,"2",3]}]}`, 400, "invalid"},
		{"upsert", `{"vectors":[{"id":"a","values":[1,2,1e39]}]}`, 400, "invalid"},
		{"upsert", `{"vectors":{}}`, 400, "invalid"},
		{"upsert", `nope`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"topK":51,"returnValues":true}`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"topK":51,"returnMetadata":true}`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"topK":101}`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"topK":0}`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"topK":2.0}`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"id":"a"}`, 400, "invalid"},
		{"query", `{}`, 400, "invalid"},
		{"query", `{"vector":[1,0,0],"other":1}`, 400, "invalid"},
		{"nope", `{}`, 404, "unknown_call"},
	} {
		status, code, _ := post(c.call, c.body)
		if status != c.status || code != c.code {
			t.Errorf("%s %.60s: %d %s, want %d %s", c.call, c.body, status, code, c.status, c.code)
		}
	}
	status, _, out := post("query", `{"vector":[1,0,0],"topK":51,"returnMetadata":"indexed"}`)
	if status != 200 || out["count"] != 5.0 {
		t.Fatalf("query = %d %v", status, out)
	}
	_, _, out = post("query", `{"vector":[1,0,0],"topK":1,"returnMetadata":true,"returnValues":true}`)
	match := out["matches"].([]any)[0].(map[string]any)
	if match["metadata"].(map[string]any)["genre"] != "doc" || len(match["values"].([]any)) != 3 || match["namespace"] != "x" {
		t.Fatalf("match = %v", match)
	}
	res, err := http.Get(r.URL() + "/v1/vectorize/vectors/query")
	if err != nil {
		t.Fatal(err)
	}
	_ = res.Body.Close()
	if res.StatusCode != 405 || res.Header.Get("allow") != "POST" {
		t.Fatalf("GET query = %d", res.StatusCode)
	}
	res, _ = http.Post(r.URL()+"/v1/vectorize/vectors", "application/json", strings.NewReader("{}"))
	_ = res.Body.Close()
	if res.StatusCode != 405 || res.Header.Get("allow") != "GET" {
		t.Fatalf("POST describe = %d", res.StatusCode)
	}
}
