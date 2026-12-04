package opngw

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// kvQueueServer answers the KV and queue calls the tests make and records the requests.
func kvQueueServer(t *testing.T, answer func(w http.ResponseWriter, r *http.Request, body []byte)) (*Env, *[]recorded) {
	t.Helper()
	var seen []recorded
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		seen = append(seen, recorded{Method: r.Method, RawPath: r.URL.EscapedPath(), Query: r.URL.Query(), Header: r.Header.Clone(), Body: body})
		answer(w, r, body)
	}))
	t.Cleanup(srv.Close)
	env, err := New(Options{
		URL: srv.URL,
		Bindings: map[string]BindingConfig{
			"config": {Kind: KindKV},
			"jobs":   {Kind: KindQueue},
			"cache":  {Kind: KindSQLite},
		},
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	return env, &seen
}

func TestKVCalls(t *testing.T) {
	ctx := context.Background()
	env, seen := kvQueueServer(t, func(w http.ResponseWriter, r *http.Request, _ []byte) {
		switch {
		case r.Method == http.MethodGet && strings.HasSuffix(r.URL.Path, "/missing"):
			w.Header().Set("x-opngw-error", "key_not_found")
			w.WriteHeader(404)
			_, _ = io.WriteString(w, `{"error":{"code":"key_not_found","message":"no such key"}}`)
		case r.Method == http.MethodGet && strings.HasSuffix(r.URL.Path, "/keys"):
			_, _ = io.WriteString(w, `{"keys":[{"name":"a","expiration":1900000000,"metadata":{"x":1}}],"list_complete":false,"cursor":"YQ"}`)
		case r.Method == http.MethodGet:
			w.Header().Set("x-opngw-kv-metadata", "%7B%22plan%22%3A%22pro%C3%A9%22%7D")
			w.Header().Set("x-opngw-kv-expiration", "1900000000")
			_, _ = io.WriteString(w, "value")
		case r.Method == http.MethodPut && strings.Contains(r.URL.Path, "full"):
			w.WriteHeader(507)
			_, _ = io.WriteString(w, `{"error":{"code":"full","message":"full"}}`)
		default:
			w.WriteHeader(204)
		}
	})
	config, err := env.KV("config")
	if err != nil {
		t.Fatal(err)
	}
	v, err := config.Get(ctx, "user/1 ä", &KVGetOptions{CacheTTL: time.Minute})
	if err != nil {
		t.Fatal(err)
	}
	if string(v.Value) != "value" || string(v.Metadata) != `{"plan":"proé"}` || v.Expiration.Unix() != 1900000000 {
		t.Fatalf("value = %+v", v)
	}
	many, err := config.GetMany(ctx, []string{"a", "missing"}, nil)
	if err != nil || len(many) != 2 || many["missing"] != nil || string(many["a"].Value) != "value" {
		t.Fatalf("GetMany = %+v, %v", many, err)
	}
	if _, err := config.GetMany(ctx, make([]string, 101), nil); !errors.Is(err, ErrInvalid) {
		t.Fatalf("GetMany(101) = %v", err)
	}
	if got := (*seen)[0]; got.RawPath != "/v1/kv/config/values/user%2F1%20%C3%A4" || got.Query.Get("cache_ttl") != "60" {
		t.Fatalf("request = %+v", got)
	}
	if _, err := config.Get(ctx, "missing", nil); !errors.Is(err, ErrKeyNotFound) {
		t.Fatalf("missing: %v", err)
	}
	if _, err := config.Get(ctx, "k", &KVGetOptions{CacheTTL: time.Second}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("short cache: %v", err)
	}
	if err := config.Put(ctx, "k", []byte{0, 255}, &KVPutOptions{ExpirationTTL: time.Hour, Metadata: map[string]int{"v": 2}}); err != nil {
		t.Fatal(err)
	}
	put := (*seen)[len(*seen)-1]
	if put.Method != "PUT" || put.Query.Get("expiration_ttl") != "3600" || put.Header.Get("x-opngw-kv-metadata") != "%7B%22v%22:2%7D" || string(put.Body) != "\x00\xff" {
		t.Fatalf("put = %+v", put)
	}
	if err := config.Put(ctx, "full", []byte("v"), nil); !errors.Is(err, ErrFull) {
		t.Fatalf("full: %v", err)
	}
	if err := config.Put(ctx, "k", make([]byte, KVMaxValue+1), nil); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("too large: %v", err)
	}
	if err := config.Put(ctx, strings.Repeat("k", 513), nil, nil); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("long key: %v", err)
	}
	if err := config.Delete(ctx, "k"); err != nil {
		t.Fatal(err)
	}
	list, err := config.List(ctx, &KVListOptions{Prefix: "a", Limit: 1})
	if err != nil {
		t.Fatal(err)
	}
	if list.Complete || list.Cursor != "YQ" || len(list.Keys) != 1 || list.Keys[0].Name != "a" || string(list.Keys[0].Metadata) != `{"x":1}` {
		t.Fatalf("list = %+v", list)
	}
	if _, err := env.KV("cache"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("kind: %v", err)
	}
}

func TestQueueCalls(t *testing.T) {
	ctx := context.Background()
	env, seen := kvQueueServer(t, func(w http.ResponseWriter, r *http.Request, _ []byte) {
		switch {
		case strings.HasSuffix(r.URL.Path, "/messages"):
			_, _ = io.WriteString(w, `{"ids":["1","2","3"]}`)
		case strings.HasSuffix(r.URL.Path, "/pull"):
			_, _ = io.WriteString(w, `{"messages":[{"id":"m","lease_id":"l.m","timestamp":1700000000000,"attempts":2,"content_type":"bytes","body":"AAE="}]}`)
		default:
			_, _ = io.WriteString(w, `{"acked":1,"retried":1}`)
		}
	})
	jobs, err := env.Queue("jobs")
	if err != nil {
		t.Fatal(err)
	}
	if id, err := jobs.Send(ctx, map[string]int{"order": 7}, nil); err != nil || id != "1" {
		t.Fatalf("send = %q %v", id, err)
	}
	if _, err := jobs.SendBatch(ctx, []QueueMessage{
		{Body: "text", ContentType: ContentText},
		{Body: []byte{1, 2}, Delay: 5 * time.Second},
	}); err != nil {
		t.Fatal(err)
	}
	var sent struct {
		Messages []map[string]any `json:"messages"`
	}
	_ = json.Unmarshal((*seen)[1].Body, &sent)
	if len(sent.Messages) != 2 || sent.Messages[0]["content_type"] != "text" || sent.Messages[1]["body"] != "AQI=" || sent.Messages[1]["delay_seconds"] != float64(5) {
		t.Fatalf("sent = %+v", sent)
	}
	if _, err := jobs.Send(ctx, strings.Repeat("x", 140_000), &SendOptions{ContentType: ContentText}); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("too large: %v", err)
	}
	if _, err := jobs.Send(ctx, 1, &SendOptions{Delay: 13 * time.Hour}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("delay: %v", err)
	}
	messages, err := jobs.Pull(ctx, &PullOptions{BatchSize: 5, VisibilityTimeout: time.Second})
	if err != nil {
		t.Fatal(err)
	}
	if len(messages) != 1 || string(messages[0].Bytes()) != "\x00\x01" || messages[0].Attempts != 2 || messages[0].LeaseID != "l.m" {
		t.Fatalf("pulled = %+v", messages)
	}
	acked, retried, err := jobs.Ack(ctx, []string{"l.m"}, []Retry{{LeaseID: "l.n", Delay: 3 * time.Second}})
	if err != nil || acked != 1 || retried != 1 {
		t.Fatalf("ack = %d %d %v", acked, retried, err)
	}
	if body := string((*seen)[len(*seen)-1].Body); body != `{"acks":["l.m"],"retries":[{"lease_id":"l.n","delay_seconds":3}]}` {
		t.Fatalf("ack body = %s", body)
	}
}

func TestQueueConsumer(t *testing.T) {
	batch := `{"version":1,"queue":"jobs","messages":[` +
		`{"id":"a","timestamp":1,"attempts":1,"content_type":"json","body":{"n":1}},` +
		`{"id":"b","timestamp":2,"attempts":3,"content_type":"text","body":"later"},` +
		`{"id":"c","timestamp":3,"attempts":1,"content_type":"bytes","body":"AAE="}]}`
	serve := func(handler func(context.Context, *MessageBatch) error, token string) (int, string) {
		h := &Invocations{Token: "t0ken", Queue: handler}
		req := httptest.NewRequest(http.MethodPost, QueuePath, strings.NewReader(batch))
		req.Header.Set("authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec.Code, strings.TrimSpace(rec.Body.String())
	}
	code, body := serve(func(_ context.Context, b *MessageBatch) error {
		var n struct{ N int }
		if err := b.Messages[0].Decode(&n); err != nil || n.N != 1 || b.Queue != "jobs" {
			t.Errorf("first = %v %v", n, err)
		}
		if b.Messages[1].Text() != "later" || string(b.Messages[2].Bytes()) != "\x00\x01" {
			t.Errorf("bodies")
		}
		b.Messages[1].Retry(30 * time.Second)
		return nil
	}, "t0ken")
	if code != 200 || body != `{"ack":["a","c"],"retry":[{"id":"b","delay_seconds":30}]}` {
		t.Fatalf("answer = %d %s", code, body)
	}
	_, body = serve(func(_ context.Context, b *MessageBatch) error {
		b.Messages[0].Ack()
		b.RetryAll(0)
		return errors.New("down")
	}, "t0ken")
	if body != `{"ack":["a"],"retry":[{"id":"b"},{"id":"c"}],"error":"down"}` {
		t.Fatalf("failed answer = %s", body)
	}
	if code, _ := serve(nil, "t0ken"); code != 501 {
		t.Fatalf("no handler = %d", code)
	}
	if code, _ := serve(func(context.Context, *MessageBatch) error { return nil }, "nope"); code != 401 {
		t.Fatalf("token = %d", code)
	}
}
