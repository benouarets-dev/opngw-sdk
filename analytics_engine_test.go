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
	"time"
)

type analyticsServer struct {
	mu       sync.Mutex
	paths    []string
	requests [][]map[string]any
	status   int
	gate     chan struct{} // the first request waits until it is closed
}

func newAnalyticsEnv(t *testing.T, s *analyticsServer) *Env {
	t.Helper()
	first := true
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		var body struct {
			DataPoints []map[string]any `json:"data_points"`
		}
		_ = json.Unmarshal(data, &body)
		s.mu.Lock()
		s.paths = append(s.paths, r.Method+" "+r.URL.EscapedPath())
		s.requests = append(s.requests, body.DataPoints)
		wait := first && s.gate != nil
		first = false
		status := s.status
		s.mu.Unlock()
		if wait {
			<-s.gate
		}
		if status != 0 {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(status)
			_, _ = w.Write([]byte(`{"error":{"code":"unavailable","message":"down"}}`))
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(srv.Close)
	env, err := New(Options{LookupEnv: func(name string) (string, bool) {
		switch name {
		case "OPNGW_BINDINGS_URL":
			return srv.URL, true
		case "OPNGW_BINDINGS":
			return `{"events":{"kind":"analytics_engine","dataset":"ev"},"db":{"kind":"sqlite"}}`, true
		}
		return "", false
	}})
	if err != nil {
		t.Fatal(err)
	}
	return env
}

func TestAnalyticsEngineChecksPointsWithCloudflaresMessages(t *testing.T) {
	env := newAnalyticsEnv(t, &analyticsServer{})
	ds, err := env.AnalyticsEngine("events")
	if err != nil {
		t.Fatal(err)
	}
	many := func(n int, v any) []any {
		out := make([]any, n)
		for i := range out {
			out[i] = v
		}
		return out
	}
	cases := []struct {
		point DataPoint
		want  string
	}{
		{DataPoint{Blobs: many(21, "x")}, "writeDataPoint(): Maximum of 20 blobs supported."},
		{DataPoint{Blobs: []any{strings.Repeat("x", 8000), []byte(strings.Repeat("y", 8001))}}, "writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes)."},
		{DataPoint{Doubles: make([]float64, 21)}, "writeDataPoint(): Maximum of 20 doubles supported."},
		{DataPoint{Indexes: []any{"a", "b"}}, "writeDataPoint(): Maximum of 1 indexes supported."},
		{DataPoint{Indexes: []any{strings.Repeat("é", 49)}}, "writeDataPoint(): Size of indexes[0] exceeds 96 bytes)."},
		{DataPoint{Doubles: []float64{math.NaN()}}, "writeDataPoint(): doubles are finite numbers"},
		{DataPoint{Doubles: []float64{math.Inf(1)}}, "writeDataPoint(): doubles are finite numbers"},
		{DataPoint{Blobs: []any{1}}, "writeDataPoint(): a blob is a string, bytes or null"},
		{DataPoint{Indexes: []any{true}}, "writeDataPoint(): an index is a string, bytes or null"},
	}
	for _, c := range cases {
		err := ds.WriteDataPoint(c.point)
		var e *Error
		if !errors.Is(err, ErrInvalid) || !errors.As(err, &e) || e.Message != c.want {
			t.Fatalf("%+v: %v, want %q", c.point, err, c.want)
		}
	}
	// At the limits: accepted.
	if err := ds.WriteDataPoint(DataPoint{Blobs: many(20, strings.Repeat("x", 800)), Doubles: make([]float64, 20), Indexes: []any{strings.Repeat("x", 96)}}); err != nil {
		t.Fatal(err)
	}
	if err := ds.Flush(context.Background()); err != nil {
		t.Fatal(err)
	}
}

func TestAnalyticsEngineBatchesAndFlushes(t *testing.T) {
	s := &analyticsServer{gate: make(chan struct{})}
	env := newAnalyticsEnv(t, s)
	ds, _ := env.AnalyticsEngine("events")
	if again, _ := env.AnalyticsEngine("events"); again != ds {
		t.Fatal("the dataset is not kept")
	}
	if err := ds.WriteDataPoint(DataPoint{Blobs: []any{"a", nil, []byte("hi")}, Doubles: []float64{1, 2.5}, Indexes: []any{"k"}}); err != nil {
		t.Fatal(err)
	}
	// The first send waits at the server; points written meanwhile go together, 250 at most.
	for {
		s.mu.Lock()
		n := len(s.requests)
		s.mu.Unlock()
		if n > 0 {
			break
		}
		time.Sleep(time.Millisecond)
	}
	for i := 0; i < 300; i++ {
		if err := ds.WriteDataPoint(DataPoint{Doubles: []float64{float64(i)}}); err != nil {
			t.Fatal(err)
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Millisecond)
	defer cancel()
	if err := ds.Flush(ctx); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("flush while blocked: %v", err)
	}
	close(s.gate)
	if err := ds.Flush(context.Background()); err != nil {
		t.Fatal(err)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	sizes := []int{}
	for _, r := range s.requests {
		sizes = append(sizes, len(r))
	}
	if !reflect.DeepEqual(sizes, []int{1, 250, 50}) {
		t.Fatalf("batches %v", sizes)
	}
	if s.paths[0] != "POST /v1/analytics_engine/events/write" {
		t.Fatalf("path %s", s.paths[0])
	}
	want := map[string]any{
		"blobs":   []any{"a", nil, map[string]any{"base64": "aGk="}},
		"doubles": []any{1.0, 2.5},
		"indexes": []any{"k"},
	}
	if !reflect.DeepEqual(s.requests[0][0], want) {
		t.Fatalf("point %#v", s.requests[0][0])
	}
	if _, ok := s.requests[1][0]["blobs"]; ok {
		t.Fatal("absent fields are sent")
	}
}

func TestAnalyticsEngineLogsFailedSends(t *testing.T) {
	env := newAnalyticsEnv(t, &analyticsServer{status: 503})
	ds, _ := env.AnalyticsEngine("events")
	if err := ds.WriteDataPoint(DataPoint{}); err != nil {
		t.Fatal(err)
	}
	if err := ds.Flush(context.Background()); err != nil {
		t.Fatal(err)
	}
	if _, err := env.AnalyticsEngine("db"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}
	if _, err := env.AnalyticsEngine("nope"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("not found: %v", err)
	}
	if c, _ := ParseBindings(`{"e":{"kind":"analytics_engine","dataset":"ev"}}`); c["e"].Dataset != "ev" || c["e"].Kind != KindAnalyticsEngine {
		t.Fatalf("parsed %+v", c)
	}
}
