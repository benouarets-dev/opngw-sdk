package dev_test

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/dev"
)

func start(t *testing.T, opts dev.Options) (*dev.Runtime, *opngw.Env) {
	t.Helper()
	if opts.Clock == nil {
		opts.Clock = dev.NewClock(time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC))
	}
	r, err := dev.Start(opts)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = r.Close() })
	env, err := r.Env()
	if err != nil {
		t.Fatal(err)
	}
	return r, env
}

func TestSQLiteHasD1Semantics(t *testing.T) {
	ctx := context.Background()
	_, env := start(t, dev.Options{Dir: t.TempDir(), Bindings: map[string]dev.Binding{"db": {Kind: opngw.KindSQLite}}})
	db, _ := env.SQLite("db")
	if _, err := db.Exec(ctx, "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB); INSERT INTO t (id, name) VALUES (9007199254740993, 'big')"); err != nil {
		t.Fatal(err)
	}
	meta, err := db.Prepare("INSERT INTO t (name, data) VALUES (?, ?)").Bind("x", []byte{1, 2}).Run(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if meta.LastRowID != 9007199254740994 || meta.Changes != 1 {
		t.Fatalf("meta %+v", meta)
	}
	row, err := db.Prepare("SELECT id, name, data FROM t WHERE name = ?").Bind("x").First(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var id int64
	var name string
	var data []byte
	if err := row.Scan(&id, &name, &data); err != nil || id != 9007199254740994 || name != "x" || !bytes.Equal(data, []byte{1, 2}) {
		t.Fatalf("row %v %q %v %v", id, name, data, err)
	}
	// A batch is one transaction.
	_, err = db.Batch(ctx, db.Prepare("INSERT INTO t (name) VALUES ('a')"), db.Prepare("INSERT INTO nope VALUES (1)"))
	if !errors.Is(err, opngw.ErrSQLite) {
		t.Fatalf("batch error %v", err)
	}
	n, _ := db.Prepare("SELECT count(*) FROM t").First(ctx)
	var count int
	_ = n.Scan(&count)
	if count != 2 {
		t.Fatalf("count %d after a failed batch", count)
	}
}

func TestBucketVersionsConditionsRanges(t *testing.T) {
	ctx := context.Background()
	_, env := start(t, dev.Options{Bindings: map[string]dev.Binding{
		"files":   {Kind: opngw.KindBucket},
		"archive": {Kind: opngw.KindBucket, Versioning: true},
	}})
	files, _ := env.Bucket("files")
	put, err := files.Put(ctx, "a/b.txt", strings.NewReader("hello world"), &opngw.PutOptions{
		HTTPMetadata: opngw.HTTPMetadata{ContentType: "text/plain"}, CustomMetadata: map[string]string{"owner": "ada"},
	})
	if err != nil || put.VersionID != "" {
		t.Fatalf("put %+v %v", put, err)
	}
	got, err := files.Get(ctx, "a/b.txt", &opngw.GetOptions{Range: &opngw.Range{Offset: 6, Length: 5}})
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(got.Body)
	got.Body.Close()
	if string(body) != "world" || got.Size != 11 || got.CustomMetadata["owner"] != "ada" || got.HTTPMetadata.ContentType != "text/plain" {
		t.Fatalf("got %q %+v", body, got)
	}
	if _, err := files.Get(ctx, "a/b.txt", &opngw.GetOptions{IfNoneMatch: put.ETag}); !errors.Is(err, opngw.ErrNotModified) {
		t.Fatalf("if-none-match: %v", err)
	}
	if _, err := files.Put(ctx, "a/b.txt", strings.NewReader("x"), &opngw.PutOptions{IfMatch: "nope"}); !errors.Is(err, opngw.ErrPreconditionFailed) {
		t.Fatalf("conditional put: %v", err)
	}
	if _, err := files.Get(ctx, "a/b.txt", &opngw.GetOptions{Range: &opngw.Range{Offset: 50}}); !errors.Is(err, opngw.ErrRangeNotSatisfiable) {
		t.Fatalf("range: %v", err)
	}
	list, err := files.List(ctx, &opngw.ListOptions{Delimiter: "/"})
	if err != nil || len(list.DelimitedPrefixes) != 1 || list.DelimitedPrefixes[0] != "a/" {
		t.Fatalf("list %+v %v", list, err)
	}

	archive, _ := env.Bucket("archive")
	v1, _ := archive.Put(ctx, "doc", strings.NewReader("one"), nil)
	v2, _ := archive.Put(ctx, "doc", strings.NewReader("two"), nil)
	if v1.VersionID == "" || v2.VersionID == "" || v1.VersionID == v2.VersionID {
		t.Fatalf("versions %q %q", v1.VersionID, v2.VersionID)
	}
	old, err := archive.Get(ctx, "doc", &opngw.GetOptions{VersionID: v1.VersionID})
	if err != nil {
		t.Fatal(err)
	}
	body, _ = io.ReadAll(old.Body)
	old.Body.Close()
	if string(body) != "one" || old.VersionID != v1.VersionID {
		t.Fatalf("old version %q %q", body, old.VersionID)
	}
	head, _ := archive.Head(ctx, "doc")
	if head.VersionID != v2.VersionID {
		t.Fatalf("head version %q", head.VersionID)
	}
	_, _ = archive.Put(ctx, "other", strings.NewReader("x"), nil)
	if err := archive.Delete(ctx, "doc"); err != nil {
		t.Fatal(err)
	}
	if _, err := archive.Head(ctx, "doc"); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("after delete: %v", err)
	}
	page, err := archive.ListVersions(ctx, &opngw.ListVersionsOptions{Limit: 1})
	if err != nil || !page.Truncated || page.Cursor != "doc" || len(page.Versions) != 3 || !page.Versions[0].DeleteMarker || !page.Versions[0].Latest {
		t.Fatalf("versions page %+v %v", page, err)
	}
	marker := page.Versions[0].VersionID
	if _, err := archive.HeadVersion(ctx, "doc", marker); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("head of a marker: %v", err)
	}
	next, _ := archive.ListVersions(ctx, &opngw.ListVersionsOptions{Cursor: page.Cursor})
	if len(next.Versions) != 1 || next.Versions[0].Key != "other" || next.Truncated {
		t.Fatalf("second page %+v", next)
	}
	// Removing the marker brings the newest version back.
	if err := archive.DeleteVersion(ctx, "doc", marker); err != nil {
		t.Fatal(err)
	}
	head, err = archive.Head(ctx, "doc")
	if err != nil || head.VersionID != v2.VersionID {
		t.Fatalf("after removing the marker: %+v %v", head, err)
	}
}

func TestKVExpiresOnTheRuntimeClock(t *testing.T) {
	ctx := context.Background()
	r, env := start(t, dev.Options{Bindings: map[string]dev.Binding{"cache": {Kind: opngw.KindKV}}})
	kv, _ := env.KV("cache")
	if err := kv.Put(ctx, "k", []byte("v"), &opngw.KVPutOptions{ExpirationTTL: time.Minute, Metadata: map[string]int{"n": 1}}); err != nil {
		t.Fatal(err)
	}
	if err := kv.Put(ctx, "short", []byte("v"), &opngw.KVPutOptions{ExpirationTTL: time.Second}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("a TTL under 60 s: %v", err)
	}
	v, err := kv.Get(ctx, "k", nil)
	if err != nil || string(v.Value) != "v" || string(v.Metadata) != `{"n":1}` {
		t.Fatalf("get %+v %v", v, err)
	}
	r.Clock().Advance(61 * time.Second)
	if _, err := kv.Get(ctx, "k", nil); !errors.Is(err, opngw.ErrKeyNotFound) {
		t.Fatalf("after expiry: %v", err)
	}
	list, _ := kv.List(ctx, nil)
	if len(list.Keys) != 0 {
		t.Fatalf("expired keys listed: %+v", list)
	}
}

func TestQueueConsumerRetriesAndDeadLetter(t *testing.T) {
	ctx := context.Background()
	var mu sync.Mutex
	seen := map[string]int{}
	retries := 1
	inv := &opngw.Invocations{Queue: func(ctx context.Context, batch *opngw.MessageBatch) error {
		mu.Lock()
		defer mu.Unlock()
		for _, m := range batch.Messages {
			seen[m.Text()]++
			if m.Text() == "bad" {
				m.Retry(0)
			}
		}
		return nil
	}}
	r, env := start(t, dev.Options{Invocations: inv, Bindings: map[string]dev.Binding{
		"jobs":     {Kind: opngw.KindQueue, Consumer: &dev.Consumer{BatchSize: 5, Retries: &retries, RetryDelay: 30 * time.Second, DeadLetter: "jobs-dlq"}},
		"jobs-dlq": {Kind: opngw.KindQueue},
	}})
	jobs, _ := env.Queue("jobs")
	for _, text := range []string{"good", "bad"} {
		if _, err := jobs.Send(ctx, text, &opngw.SendOptions{ContentType: opngw.ContentText}); err != nil {
			t.Fatal(err)
		}
	}
	if err := r.Drain(ctx, 0); err != nil {
		t.Fatal(err)
	}
	if seen["good"] != 1 || seen["bad"] != 2 {
		t.Fatalf("deliveries %v", seen)
	}
	dlq, _ := env.Queue("jobs-dlq")
	dead, err := dlq.Pull(ctx, nil)
	if err != nil || len(dead) != 1 || dead[0].Text() != "bad" {
		t.Fatalf("dead letters %+v %v", dead, err)
	}
}

type order struct {
	ID string `json:"id"`
}

func TestWorkflowsCronAndServiceBindings(t *testing.T) {
	ctx := context.Background()
	var fires []string
	inv := &opngw.Invocations{
		Scheduled: func(ctx context.Context, c opngw.ScheduledController) error {
			fires = append(fires, c.Cron+"@"+c.ScheduledTime.Format("15:04"))
			return nil
		},
		Workflows: map[string]opngw.Workflow{"checkout": opngw.WorkflowFunc(func(ctx context.Context, e opngw.WorkflowEvent, step *opngw.Step) (any, error) {
			var o order
			_ = e.Decode(&o)
			charged, err := opngw.Do(step, "charge", func(context.Context) (string, error) { return "charged " + o.ID, nil })
			if err != nil {
				return nil, err
			}
			if err := step.Sleep("cool down", time.Hour); err != nil {
				return nil, err
			}
			ok, err := opngw.WaitForEvent[bool](step, "approval", "approved", 24*time.Hour)
			if err != nil {
				return nil, err
			}
			return map[string]any{"charged": charged, "approved": ok}, nil
		})},
	}
	echo := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, "%s %s %s", r.Method, r.URL.RequestURI(), r.Header.Get("x-opngw-caller"))
	})
	r, env := start(t, dev.Options{Invocations: inv, Crons: []string{"*/15 * * * *"}, Bindings: map[string]dev.Binding{
		"checkout": {Kind: opngw.KindWorkflow},
		"payments": {Kind: opngw.KindService, Handler: echo},
	}})
	wf, _ := env.Workflow("checkout")
	inst, err := wf.Create(ctx, &opngw.WorkflowCreateOptions{ID: "o-1", Params: order{ID: "o-1"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Drain(ctx, 0); err != nil {
		t.Fatal(err)
	}
	status, _ := inst.Status(ctx)
	if status.Status != "waiting" {
		t.Fatalf("status %+v", status)
	}
	if err := inst.SendEvent(ctx, "approved", true); err != nil {
		t.Fatal(err)
	}
	if err := r.Drain(ctx, 0); err != nil {
		t.Fatal(err)
	}
	status, _ = inst.Status(ctx)
	if status.Status != "complete" || string(status.Output) != `{"approved":true,"charged":"charged o-1"}` {
		t.Fatalf("status %+v %s", status, status.Output)
	}
	// The clock moved an hour (the sleep): the first tick noted 10:00, the next fires the
	// quarters of the last five minutes only, as opngw catches up.
	if _, err := r.Tick(ctx); err != nil {
		t.Fatal(err)
	}
	if err := r.Scheduled(ctx, "0 3 * * *"); err != nil {
		t.Fatal(err)
	}
	if len(fires) == 0 || fires[len(fires)-1] != "0 3 * * *@11:00" {
		t.Fatalf("fires %v", fires)
	}
	svc, _ := env.Service("payments")
	req, _ := http.NewRequest("POST", "http://payments/pay?x=1", nil)
	res, err := svc.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	text, _ := io.ReadAll(res.Body)
	res.Body.Close()
	if string(text) != "POST /pay?x=1 dev/local" {
		t.Fatalf("service %q", text)
	}
}

func TestWorkflowEngineRetries(t *testing.T) {
	ctx := context.Background()
	attempts := 0
	limit := 2
	engine := dev.NewWorkflowEngine(opngw.WorkflowFunc(func(ctx context.Context, e opngw.WorkflowEvent, step *opngw.Step) (any, error) {
		return opngw.Do(step, "flaky", func(context.Context) (int, error) {
			attempts++
			if attempts < 3 {
				return 0, errors.New("not yet")
			}
			return attempts, nil
		}, opngw.WithRetries(limit, time.Minute, opngw.BackoffConstant))
	}), dev.WorkflowEngineOptions{})
	start := engine.Clock().Now()
	inst, _ := engine.Create("", nil)
	if err := inst.Run(ctx, dev.RunOptions{}); err != nil {
		t.Fatal(err)
	}
	if inst.Status() != dev.WorkflowComplete || string(inst.Output()) != "3" {
		t.Fatalf("%s %s %s", inst.Status(), inst.Output(), inst.Error())
	}
	if d := engine.Clock().Now().Sub(start); d != 2*time.Minute {
		t.Fatalf("virtual time %v", d)
	}
}

func TestCron(t *testing.T) {
	c, err := dev.ParseCron("0 9 * * 1-5")
	if err != nil {
		t.Fatal(err)
	}
	next, ok := c.Next(time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC)) // a Friday
	if !ok || !next.Equal(time.Date(2026, 12, 7, 9, 0, 0, 0, time.UTC)) {
		t.Fatalf("next %v", next)
	}
	both, _ := dev.ParseCron("0 0 13 * 5")
	if !both.Matches(time.Date(2026, 12, 4, 0, 0, 0, 0, time.UTC)) || !both.Matches(time.Date(2026, 12, 13, 0, 0, 0, 0, time.UTC)) {
		t.Fatal("either day field matches when both are restricted")
	}
	sunday, _ := dev.ParseCron("0 0 * * 7")
	if !sunday.Matches(time.Date(2026, 12, 6, 0, 0, 0, 0, time.UTC)) {
		t.Fatal("7 is Sunday")
	}
	for _, bad := range []string{"* * * *", "60 * * * *", "*/0 * * * *", "MON * * * *"} {
		if _, err := dev.ParseCron(bad); err == nil {
			t.Fatalf("%q parsed", bad)
		}
	}
}

func TestLocalTargetsAndOtherProcesses(t *testing.T) {
	ctx := context.Background()
	// File and Memory entries (the TypeScript SDK's local targets) work once dev is imported.
	file := t.TempDir() + "/app.sqlite"
	env, err := opngw.New(opngw.Options{LookupEnv: func(string) (string, bool) { return "", false }, Bindings: map[string]opngw.BindingConfig{
		"db":    {Kind: opngw.KindSQLite, File: file},
		"files": {Kind: opngw.KindBucket, Memory: true},
		"cache": {Kind: opngw.KindKV, Memory: true},
	}})
	if err != nil {
		t.Fatal(err)
	}
	db, err := env.SQLite("db")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Prepare("CREATE TABLE x (a)").Run(ctx); err != nil {
		t.Fatal(err)
	}
	files, err := env.Bucket("files")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := files.Put(ctx, "k", strings.NewReader("v"), nil); err != nil {
		t.Fatal(err)
	}
	if _, err := env.Postgres("files"); !errors.Is(err, opngw.ErrWrongKind) {
		t.Fatalf("wrong kind: %v", err)
	}

	// Another process (a container) sees the same bindings through Environ.
	r, _ := start(t, dev.Options{Bindings: map[string]dev.Binding{"cache": {Kind: opngw.KindKV}}})
	vars := map[string]string{}
	for _, kv := range r.Environ() {
		k, v, _ := strings.Cut(kv, "=")
		vars[k] = v
	}
	if vars["OPNGW_BINDINGS"] != `{"cache":{"kind":"kv"}}` || vars["OPNGW_INVOCATION_TOKEN"] == "" {
		t.Fatalf("environ %v", vars)
	}
	other, _ := opngw.New(opngw.Options{LookupEnv: func(k string) (string, bool) { v, ok := vars[k]; return v, ok }})
	kv, _ := other.KV("cache")
	if err := kv.Put(ctx, "shared", []byte("yes"), nil); err != nil {
		t.Fatal(err)
	}
	mine, _ := r.Env()
	cache, _ := mine.KV("cache")
	if v, err := cache.Get(ctx, "shared", nil); err != nil || string(v.Value) != "yes" {
		t.Fatalf("shared %v %v", v, err)
	}
	if err := other.Discover(ctx); err != nil {
		t.Fatal(err)
	}
}

func TestSQLiteSessionsAndBookmarks(t *testing.T) {
	ctx := context.Background()
	r, env := start(t, dev.Options{Dir: t.TempDir(), Bindings: map[string]dev.Binding{"db": {Kind: opngw.KindSQLite}}})
	db, _ := env.SQLite("db")
	s := db.WithSession(opngw.FirstPrimary)
	if _, err := s.Prepare("CREATE TABLE t (x)").Run(ctx); err != nil {
		t.Fatal(err)
	}
	first := s.Bookmark()
	meta, err := s.Prepare("INSERT INTO t VALUES (1)").Run(ctx)
	if err != nil || meta.ServedByPrimary == nil || !*meta.ServedByPrimary {
		t.Fatalf("meta %+v %v", meta, err)
	}
	second := s.Bookmark()
	if first != "0000000000000000-0000000000000001" || second <= first {
		t.Fatalf("bookmarks %q %q", first, second)
	}
	next := db.WithSession(second)
	row, err := next.Prepare("SELECT count(*) AS n FROM t").First(ctx)
	if err != nil || row.Get("n") != int64(1) || next.Bookmark() < second {
		t.Fatalf("row %v %v bookmark %q", row, err, next.Bookmark())
	}
	for _, header := range []string{"first-replica", "00000000000000AA-0000000000000001", "1-2"} {
		req, _ := http.NewRequest("POST", r.URL()+"/v1/sqlite/db/query", strings.NewReader(`{"sql":"SELECT 1","params":[]}`))
		req.Header.Set("x-opngw-session", header)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(res.Body)
		res.Body.Close()
		if res.StatusCode != 400 || !strings.Contains(string(body), `"invalid"`) {
			t.Fatalf("%q: %d %s", header, res.StatusCode, body)
		}
	}
}
