package integration

// Contract tests against a real bindings proxy: opngw-agent's test-only RPC server
// (scripts/bindings-rpc-test-server.sh there) in front of a real storage node and database
// node. Set OPNGW_SDK_TEST_RPC_URL (e.g. http://127.0.0.1:7787); skipped otherwise. The
// server's bindings: files (bucket), archive (a bucket with versioning, ADR-0107), cache (SQLite), gone (SQLite without a database), db
// (PostgreSQL), payments (a service binding to an echo server), down (a service binding
// without a target), config (a KV namespace), jobs and jobs-dlq (queues; nothing pushes to
// consumers there), checkout (a workflow binding to a stand-in of the control plane, whose
// status answers carry the params and events as the output); in some setups also mail (an email
// binding) and vectors (a vector index: 3 dimensions, cosine, a metadata index on genre).

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"os"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

func rpcURL(t *testing.T) string {
	t.Helper()
	u := os.Getenv("OPNGW_SDK_TEST_RPC_URL")
	if u == "" {
		t.Skip("OPNGW_SDK_TEST_RPC_URL is not set")
	}
	return u
}

// contractEnv discovers the server's bindings; extra adds bindings the server does not have.
func contractEnv(t *testing.T, extra map[string]opngw.BindingConfig) *opngw.Env {
	t.Helper()
	env, err := opngw.New(opngw.Options{
		URL:       rpcURL(t),
		Bindings:  extra,
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := env.Discover(context.Background()); err != nil {
		t.Fatal(err)
	}
	return env
}

var run = fmt.Sprintf("go-%d", time.Now().UnixNano())

func codeOf(err error) string {
	var e *opngw.Error
	if errors.As(err, &e) {
		return e.Code
	}
	return ""
}

func TestContractDiscoveryAndCalls(t *testing.T) {
	env := contractEnv(t, nil)
	// mail (an email binding), vectors (a vector index), images, browser (headless browsers),
	// stream and media are there in some setups only.
	names := slices.DeleteFunc(env.Names(), func(n string) bool {
		return n == "mail" || n == "vectors" || n == "images" || n == "browser" || n == "stream" || n == "media"
	})
	if !slices.Equal(names, []string{"archive", "cache", "checkout", "config", "db", "down", "files", "gone", "jobs", "jobs-dlq", "payments"}) {
		t.Fatalf("names = %v", names)
	}
	u := rpcURL(t)
	for _, c := range []struct {
		method, path, code string
		status             int
	}{
		{"GET", "/v1/nope", "unknown_call", 404},
		{"POST", "/v1/bindings", "method_not_allowed", 405},
		{"PATCH", "/v1/buckets/files/objects/x", "method_not_allowed", 405},
		{"GET", "/v1/sqlite/cache/query", "method_not_allowed", 405},
		{"HEAD", "/v1/buckets/nope/objects/x", "binding_not_found", 404},
		{"HEAD", "/v1/buckets/files/objects/" + run + "-missing", "object_not_found", 404},
	} {
		req, _ := http.NewRequest(c.method, u+c.path, nil)
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if res.StatusCode != c.status || res.Header.Get("x-opngw-error") != c.code {
			t.Errorf("%s %s = %d %q, want %d %q", c.method, c.path, res.StatusCode, res.Header.Get("x-opngw-error"), c.status, c.code)
		}
	}
}

func TestContractSQLite(t *testing.T) {
	ctx := context.Background()
	env := contractEnv(t, map[string]opngw.BindingConfig{"nope": {Kind: opngw.KindSQLite}})
	db, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	table := "t_" + strings.ReplaceAll(run, "-", "_")
	if _, err := db.Exec(ctx, "CREATE TABLE "+table+" (id INTEGER PRIMARY KEY, big INTEGER, flag INTEGER, data BLOB, r REAL)"); err != nil {
		t.Fatal(err)
	}
	defer db.Exec(ctx, "DROP TABLE "+table) //nolint:errcheck
	meta, err := db.Prepare("INSERT INTO "+table+" (id, big, flag, data, r) VALUES (?, ?, ?, ?, ?)").
		Bind(int64(math.MaxInt64), int64(math.MinInt64), true, []byte{0, 255}, 3.0).Run(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if meta.Changes != 1 || meta.LastRowID != math.MaxInt64 {
		t.Fatalf("meta = %+v", meta)
	}
	row, err := db.Prepare("SELECT id, big, flag, data, r, typeof(r) FROM " + table).First(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var id, big, flag int64
	var data []byte
	var r float64
	var typ string
	if err := row.Scan(&id, &big, &flag, &data, &r, &typ); err != nil {
		t.Fatal(err)
	}
	if id != math.MaxInt64 || big != math.MinInt64 || flag != 1 || !bytes.Equal(data, []byte{0, 255}) || r != 3 || typ != "real" {
		t.Fatalf("row = %d %d %d %v %v %s", id, big, flag, data, r, typ)
	}
	if row.Values[0] != "9223372036854775807" {
		t.Fatalf("a big integer arrives as a string: %#v", row.Values[0])
	}
	_, err = db.Prepare("SELECT * FROM missing_table").All(ctx)
	if !errors.Is(err, opngw.ErrSQLite) || codeOf(err) != "sql" {
		t.Fatalf("sql error = %v", err)
	}
	_, err = db.Batch(ctx, db.Prepare("INSERT INTO "+table+" (id) VALUES (1)"), db.Prepare("INSERT INTO nowhere VALUES (1)"))
	if !errors.Is(err, opngw.ErrSQLite) {
		t.Fatalf("batch = %v", err)
	}
	n, err := db.Prepare("SELECT count(*) AS n FROM " + table).First(ctx)
	if err != nil || n.Get("n") != int64(1) {
		t.Fatalf("batch was not one transaction: %v %v", n, err)
	}
	// Sessions (opngw ADR-0125): servers before read replicas send no bookmark; when one comes,
	// it has the bookmark's form.
	session := db.WithSession(opngw.FirstPrimary)
	n, err = session.Prepare("SELECT count(*) AS n FROM " + table).First(ctx)
	if err != nil || n.Get("n") != int64(1) {
		t.Fatalf("session read: %v %v", n, err)
	}
	if b := session.Bookmark(); b != "" && !regexp.MustCompile(`^[0-9a-f]{16}-[0-9a-f]{16}$`).MatchString(b) {
		t.Fatalf("bookmark %q", b)
	}
	nope, _ := env.SQLite("nope")
	if _, err := nope.Prepare("SELECT 1").All(ctx); !errors.Is(err, opngw.ErrBindingNotFound) {
		t.Fatalf("missing binding = %v", err)
	}
	gone, _ := env.SQLite("gone")
	if _, err := gone.Prepare("SELECT 1").All(ctx); !errors.Is(err, opngw.ErrUnavailable) {
		t.Fatalf("gone = %v", err)
	}
	wrongEnv := contractEnv(t, map[string]opngw.BindingConfig{"files": {Kind: opngw.KindSQLite}})
	wrong, _ := wrongEnv.SQLite("files")
	if _, err := wrong.Prepare("SELECT 1").All(ctx); !errors.Is(err, opngw.ErrWrongKind) {
		t.Fatalf("wrong kind = %v", err)
	}
}

func TestContractBucket(t *testing.T) {
	ctx := context.Background()
	env := contractEnv(t, map[string]opngw.BindingConfig{"nobucket": {Kind: opngw.KindBucket}})
	files, err := env.Bucket("files")
	if err != nil {
		t.Fatal(err)
	}
	key := func(k string) string { return run + "/" + k }
	meta := opngw.HTTPMetadata{
		ContentType:        "text/plain; charset=utf-8",
		ContentLanguage:    "de",
		ContentDisposition: `attachment; filename="a.txt"`,
		CacheControl:       "max-age=60",
	}
	put, err := files.Put(ctx, key("a.txt"), strings.NewReader("hello world"), &opngw.PutOptions{
		HTTPMetadata:   meta,
		CustomMetadata: map[string]string{"Owner": "ada", "trace-id": "1 2 3"},
	})
	if err != nil {
		t.Fatal(err)
	}
	if put.Size != 11 || put.Key != key("a.txt") {
		t.Fatalf("put = %+v", put)
	}
	got, err := files.Get(ctx, key("a.txt"), nil)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(got.Body)
	got.Body.Close()
	if string(body) != "hello world" || got.ETag != put.ETag || got.HTTPMetadata != meta ||
		got.CustomMetadata["owner"] != "ada" || got.CustomMetadata["trace-id"] != "1 2 3" || time.Since(got.Uploaded) > 10*time.Minute {
		t.Fatalf("get = %+v %q", got, body)
	}
	head, err := files.Head(ctx, key("a.txt"))
	if err != nil || head.Size != 11 || head.HTTPMetadata != meta {
		t.Fatalf("head = %+v %v", head, err)
	}
	part, err := files.Get(ctx, key("a.txt"), &opngw.GetOptions{Range: &opngw.Range{Offset: 6}})
	if err != nil {
		t.Fatal(err)
	}
	body, _ = io.ReadAll(part.Body)
	part.Body.Close()
	if string(body) != "world" || part.Size != 11 || part.Range == nil || *part.Range != (opngw.ObjectRange{Offset: 6, Length: 5}) {
		t.Fatalf("range = %+v %q", part, body)
	}
	_, err = files.Get(ctx, key("a.txt"), &opngw.GetOptions{Range: &opngw.Range{Offset: 50, Length: 2}})
	var e *opngw.Error
	if !errors.Is(err, opngw.ErrRangeNotSatisfiable) || !errors.As(err, &e) || e.Size != 11 || e.Status != 416 {
		t.Fatalf("416 = %v", err)
	}

	// Conditions.
	if _, err := files.Get(ctx, key("a.txt"), &opngw.GetOptions{IfMatch: "nope"}); !errors.Is(err, opngw.ErrPreconditionFailed) {
		t.Fatalf("if-match = %v", err)
	}
	if _, err := files.Get(ctx, key("a.txt"), &opngw.GetOptions{IfNoneMatch: put.ETag}); !errors.Is(err, opngw.ErrNotModified) {
		t.Fatalf("if-none-match = %v", err)
	}
	ok, err := files.Get(ctx, key("a.txt"), &opngw.GetOptions{IfMatch: put.HTTPETag, IfNoneMatch: "old"})
	if err != nil {
		t.Fatalf("conditions that hold = %v", err)
	}
	ok.Body.Close()

	// Upload dates (to the second) and conditional uploads.
	at := head.Uploaded
	for _, c := range []struct {
		opts opngw.GetOptions
		want error
	}{
		{opngw.GetOptions{UploadedBefore: at}, nil},
		{opngw.GetOptions{UploadedBefore: at.Add(-time.Second)}, opngw.ErrPreconditionFailed},
		{opngw.GetOptions{UploadedAfter: at.Add(-time.Second)}, nil},
		{opngw.GetOptions{UploadedAfter: at}, opngw.ErrNotModified},
	} {
		got, err := files.Get(ctx, key("a.txt"), &c.opts)
		if c.want == nil && err == nil {
			got.Body.Close()
			continue
		}
		if !errors.Is(err, c.want) {
			t.Fatalf("%+v: %v, want %v", c.opts, err, c.want)
		}
	}
	for _, opts := range []opngw.PutOptions{
		{IfNoneMatch: "*"},
		{IfMatch: "other"},
		{IfNoneMatch: put.ETag},
		{UploadedBefore: at.Add(-time.Second)},
		{UploadedAfter: at},
	} {
		if _, err := files.Put(ctx, key("a.txt"), strings.NewReader("v2"), &opts); !errors.Is(err, opngw.ErrPreconditionFailed) {
			t.Fatalf("put %+v: %v", opts, err)
		}
	}
	if _, err := files.Put(ctx, key("none"), strings.NewReader("x"), &opngw.PutOptions{IfMatch: "*"}); !errors.Is(err, opngw.ErrPreconditionFailed) {
		t.Fatalf("if-match * without an object: %v", err)
	}
	cond, err := files.Put(ctx, key("cond"), strings.NewReader("v1"), &opngw.PutOptions{IfNoneMatch: "*"})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := files.Put(ctx, key("cond"), io.LimitReader(repeat(1), 9<<20), &opngw.PutOptions{IfMatch: "stale"}); !errors.Is(err, opngw.ErrPreconditionFailed) {
		t.Fatalf("streamed put with a stale etag: %v", err)
	}
	if big, err := files.Put(ctx, key("cond"), io.LimitReader(repeat(1), 9<<20), &opngw.PutOptions{IfMatch: cond.ETag}); err != nil || !strings.HasSuffix(big.ETag, "-2") {
		t.Fatalf("streamed conditional put: %+v %v", big, err)
	}

	// Metadata limits: the proxy refuses what TypeScript refuses before sending.
	big := map[string]string{"a": strings.Repeat("x", 1024), "b": strings.Repeat("y", 1022)}
	if _, err := files.Put(ctx, key("m1"), strings.NewReader("x"), &opngw.PutOptions{CustomMetadata: big}); err != nil {
		t.Fatalf("2 KiB of metadata = %v", err)
	}
	big["b"] += "y"
	if _, err := files.Put(ctx, key("m2"), strings.NewReader("x"), &opngw.PutOptions{CustomMetadata: big}); !errors.Is(err, opngw.ErrTooLarge) {
		t.Fatalf("more than 2 KiB = %v", err)
	}
	if _, err := files.Put(ctx, key("m3"), strings.NewReader("x"), &opngw.PutOptions{CustomMetadata: map[string]string{"a": "ü"}}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("non-ASCII metadata = %v", err)
	}

	// Keys.
	keys := []string{"ü/ß €.txt", "a b+c%20d?e#f&g=h", "a/./b", "x/../y", "../up", "trail/", "a//b", "(1)!*'~", strings.Repeat("k", 1024-len(run)-1)}
	for _, k := range keys {
		if _, err := files.Put(ctx, key(k), strings.NewReader(k), nil); err != nil {
			t.Fatalf("put %q: %v", k, err)
		}
		got, err := files.Get(ctx, key(k), nil)
		if err != nil {
			t.Fatalf("get %q: %v", k, err)
		}
		body, _ := io.ReadAll(got.Body)
		got.Body.Close()
		if string(body) != k {
			t.Fatalf("get %q = %q", k, body)
		}
	}
	var listed []string
	for o, err := range files.All(ctx, &opngw.ListOptions{Prefix: run + "/", Limit: 3}) {
		if err != nil {
			t.Fatal(err)
		}
		listed = append(listed, o.Key)
	}
	for _, k := range keys {
		if !slices.Contains(listed, key(k)) {
			t.Errorf("%q is not listed: %v", k, listed)
		}
	}
	if _, err := files.Put(ctx, key(strings.Repeat("k", 1024)), strings.NewReader("x"), nil); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("a long key = %v", err)
	}

	// Folders, a streamed body in parts, delete.
	for _, k := range []string{"dir/one", "dir/sub/two"} {
		if _, err := files.Put(ctx, key(k), strings.NewReader(k), nil); err != nil {
			t.Fatal(err)
		}
	}
	page, err := files.List(ctx, &opngw.ListOptions{Prefix: key("dir/"), Delimiter: "/"})
	if err != nil || len(page.Objects) != 1 || page.Objects[0].Key != key("dir/one") ||
		!slices.Equal(page.DelimitedPrefixes, []string{key("dir/sub/")}) || page.Truncated || page.Cursor != "" {
		t.Fatalf("list = %+v %v", page, err)
	}
	stream, err := files.Put(ctx, key("big.bin"), io.LimitReader(repeat(9), 9<<20), nil)
	if err != nil || stream.Size != 9<<20 || !strings.HasSuffix(stream.ETag, "-2") {
		t.Fatalf("streamed put = %+v %v", stream, err)
	}
	if err := files.Delete(ctx, key("dir/one"), key("never")); err != nil {
		t.Fatal(err)
	}
	if _, err := files.Get(ctx, key("dir/one"), nil); !errors.Is(err, opngw.ErrObjectNotFound) || codeOf(err) != "object_not_found" {
		t.Fatalf("get deleted = %v", err)
	}
	if _, err := files.Head(ctx, key("dir/one")); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("head deleted = %v", err)
	}

	// A binding the environment does not have.
	missing, _ := env.Bucket("nobucket")
	if _, err := missing.Get(ctx, "x", nil); !errors.Is(err, opngw.ErrBindingNotFound) {
		t.Fatalf("get = %v", err)
	}
	if _, err := missing.Head(ctx, "x"); !errors.Is(err, opngw.ErrBindingNotFound) {
		t.Fatalf("head = %v", err)
	}
	if _, err := missing.Put(ctx, "x", strings.NewReader("y"), nil); !errors.Is(err, opngw.ErrBindingNotFound) {
		t.Fatalf("put = %v", err)
	}
	if err := missing.Delete(ctx, "x"); !errors.Is(err, opngw.ErrBindingNotFound) {
		t.Fatalf("delete = %v", err)
	}
	if _, err := missing.List(ctx, nil); !errors.Is(err, opngw.ErrBindingNotFound) {
		t.Fatalf("list = %v", err)
	}
}

// Versions of a bucket with versioning (opngw ADR-0107): ids on put and head, reads, deletes
// and markers by version id, and the listing by key with a cursor.
func TestContractBucketVersions(t *testing.T) {
	ctx := context.Background()
	env := contractEnv(t, nil)
	archive, err := env.Bucket("archive")
	if err != nil {
		t.Fatal(err)
	}
	key := run + "/versions/doc"
	v1, err := archive.Put(ctx, key, strings.NewReader("one"), nil)
	if err != nil {
		t.Fatal(err)
	}
	v2, err := archive.Put(ctx, key, strings.NewReader("two"), nil)
	if err != nil {
		t.Fatal(err)
	}
	if v1.VersionID == "" || v2.VersionID == "" || v1.VersionID == v2.VersionID {
		t.Fatalf("version ids %q %q", v1.VersionID, v2.VersionID)
	}
	head, err := archive.Head(ctx, key)
	if err != nil || head.VersionID != v2.VersionID {
		t.Fatalf("head %+v %v", head, err)
	}
	old, err := archive.Get(ctx, key, &opngw.GetOptions{VersionID: v1.VersionID})
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(old.Body)
	old.Body.Close()
	if string(body) != "one" || old.VersionID != v1.VersionID {
		t.Fatalf("old version %q %q", body, old.VersionID)
	}
	if _, err := archive.HeadVersion(ctx, key, "no-such-version"); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("unknown version: %v", err)
	}
	if _, err := archive.Put(ctx, run+"/versions/other", strings.NewReader("x"), nil); err != nil {
		t.Fatal(err)
	}
	if err := archive.Delete(ctx, key); err != nil {
		t.Fatal(err)
	}
	if _, err := archive.Head(ctx, key); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("after delete: %v", err)
	}
	page, err := archive.ListVersions(ctx, &opngw.ListVersionsOptions{Prefix: run + "/versions/", Limit: 1})
	if err != nil {
		t.Fatal(err)
	}
	if !page.Truncated || page.Cursor == "" || len(page.Versions) != 3 || !page.Versions[0].DeleteMarker ||
		!page.Versions[0].Latest || page.Versions[1].VersionID != v2.VersionID || page.Versions[2].VersionID != v1.VersionID {
		t.Fatalf("first page %+v", page)
	}
	marker := page.Versions[0].VersionID
	if _, err := archive.HeadVersion(ctx, key, marker); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("head of a delete marker: %v", err)
	}
	next, err := archive.ListVersions(ctx, &opngw.ListVersionsOptions{Prefix: run + "/versions/", Cursor: page.Cursor})
	if err != nil || next.Truncated || len(next.Versions) != 1 || next.Versions[0].Key != run+"/versions/other" {
		t.Fatalf("second page %+v %v", next, err)
	}
	if err := archive.DeleteVersion(ctx, key, marker); err != nil {
		t.Fatal(err)
	}
	if head, err := archive.Head(ctx, key); err != nil || head.VersionID != v2.VersionID {
		t.Fatalf("after removing the marker %+v %v", head, err)
	}
	if err := archive.DeleteVersion(ctx, key, v1.VersionID); err != nil {
		t.Fatal(err)
	}
	if _, err := archive.Get(ctx, key, &opngw.GetOptions{VersionID: v1.VersionID}); !errors.Is(err, opngw.ErrObjectNotFound) {
		t.Fatalf("removed version: %v", err)
	}
	// An unversioned bucket: no version ids, the listing has "null".
	files, _ := env.Bucket("files")
	plain, err := files.Put(ctx, run+"/plain", strings.NewReader("p"), nil)
	if err != nil || plain.VersionID != "" {
		t.Fatalf("unversioned put %+v %v", plain, err)
	}
	listed, err := files.ListVersions(ctx, &opngw.ListVersionsOptions{Prefix: run + "/plain"})
	if err != nil || len(listed.Versions) != 1 || listed.Versions[0].VersionID != "null" {
		t.Fatalf("unversioned listing %+v %v", listed, err)
	}
}

func TestContractPostgresAccessor(t *testing.T) {
	ctx := context.Background()
	env := contractEnv(t, nil)
	db, err := env.Postgres("db")
	if err != nil {
		t.Fatal(err)
	}
	app, err := db.Info(ctx, opngw.RoleApp)
	if err != nil {
		t.Fatal(err)
	}
	want := opngw.ConnInfo{
		ConnectionString: "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable",
		Host:             "db", Port: 5432, Database: "shop", User: "shop_app", Password: "app p@ss/word",
	}
	if app != want {
		t.Fatalf("app = %+v", app)
	}
	owner, err := db.Info(ctx, opngw.RoleOwner)
	if err != nil || owner.User != "shop_owner" || owner.Password != "owner-secret" {
		t.Fatalf("owner = %+v %v", owner, err)
	}
	parsed, err := opngw.ParseConnectionString(owner.ConnectionString)
	if err != nil || parsed.User != "shop_owner" || parsed.Password != "owner-secret" {
		t.Fatalf("owner connection string = %q %v", owner.ConnectionString, err)
	}
	// The proxy's own connection string reads back to its values (escaped userinfo).
	res, err := http.Get(rpcURL(t) + "/v1/postgres/db?role=app")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	var answer struct {
		ConnectionString string `json:"connection_string"`
	}
	if err := json.NewDecoder(res.Body).Decode(&answer); err != nil {
		t.Fatal(err)
	}
	proxy, err := opngw.ParseConnectionString(answer.ConnectionString)
	if err != nil || proxy.User != "shop_app" || proxy.Password != "app p@ss/word" || proxy.Database != "shop" {
		t.Fatalf("the proxy's connection string %q reads back as %+v (%v)", answer.ConnectionString, proxy, err)
	}
}

type repeat byte

func (r repeat) Read(p []byte) (int, error) {
	for i := range p {
		p[i] = byte(r)
	}
	return len(p), nil
}

func TestContractService(t *testing.T) {
	env := contractEnv(t, nil)
	payments, err := env.Service("payments")
	if err != nil {
		t.Fatal(err)
	}
	req, _ := http.NewRequest("POST", "http://payments/charges/7?currency=EUR", strings.NewReader("7 EUR"))
	req.Header.Set("content-type", "text/plain")
	req.Header.Set("x-opngw-caller", "forged/production")
	res, err := payments.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var echo map[string]any
	if err := json.NewDecoder(res.Body).Decode(&echo); err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.StatusCode != 200 || res.Header.Get("x-echo") != "1" {
		t.Fatalf("status %d, x-echo %q", res.StatusCode, res.Header.Get("x-echo"))
	}
	want := map[string]any{"method": "POST", "path": "/charges/7", "query": "currency=EUR",
		"host": "api", "caller": "a/production", "content_type": "text/plain", "body": "7 EUR"}
	for k, v := range want {
		if echo[k] != v {
			t.Errorf("%s = %v, want %v", k, echo[k], v)
		}
	}
	// The target's status, unchanged; a streamed body of unknown length (3 MiB).
	res, err = payments.Client().Get("http://payments/status/418")
	if err != nil {
		t.Fatal(err)
	}
	res.Body.Close()
	if res.StatusCode != 418 {
		t.Errorf("status %d, want 418", res.StatusCode)
	}
	req, _ = http.NewRequest("PUT", "http://payments/upload", io.LimitReader(repeat('a'), 3<<20))
	res, err = payments.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	echo = map[string]any{}
	_ = json.NewDecoder(res.Body).Decode(&echo)
	res.Body.Close()
	if echo["size"] != float64(3<<20) {
		t.Errorf("size = %v", echo["size"])
	}
	down, err := env.Service("down")
	if err != nil {
		t.Fatal(err)
	}
	req, _ = http.NewRequest("GET", "http://down/", nil)
	if _, err := down.Do(req); !errors.Is(err, opngw.ErrUnavailable) {
		t.Errorf("down: %v", err)
	}
	if _, err := env.Service("files"); !errors.Is(err, opngw.ErrWrongKind) {
		t.Errorf("files: %v", err)
	}
}

func TestContractKV(t *testing.T) {
	env := contractEnv(t, nil)
	ctx := context.Background()
	config, err := env.KV("config")
	if err != nil {
		t.Fatal(err)
	}
	k := func(name string) string { return run + "/" + name }
	if _, err := config.Get(ctx, k("nothing"), nil); !errors.Is(err, opngw.ErrKeyNotFound) {
		t.Fatalf("missing: %v", err)
	}
	if err := config.Put(ctx, k("user/1 ä"), []byte{0, 1, 255}, &opngw.KVPutOptions{ExpirationTTL: time.Hour, Metadata: map[string]string{"plan": "proé"}}); err != nil {
		t.Fatal(err)
	}
	v, err := config.Get(ctx, k("user/1 ä"), nil)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(v.Value, []byte{0, 1, 255}) || string(v.Metadata) != `{"plan":"proé"}` || v.Expiration.Before(time.Now()) {
		t.Fatalf("value = %+v", v)
	}
	for _, name := range []string{"user/2", "user/3"} {
		if err := config.Put(ctx, k(name), []byte(name), nil); err != nil {
			t.Fatal(err)
		}
	}
	first, err := config.List(ctx, &opngw.KVListOptions{Prefix: k("user/"), Limit: 2})
	if err != nil {
		t.Fatal(err)
	}
	if first.Complete || len(first.Keys) != 2 || first.Keys[0].Name != k("user/1 ä") || string(first.Keys[0].Metadata) != `{"plan":"proé"}` {
		t.Fatalf("first = %+v", first)
	}
	rest, err := config.List(ctx, &opngw.KVListOptions{Prefix: k("user/"), Cursor: first.Cursor})
	if err != nil {
		t.Fatal(err)
	}
	if !rest.Complete || rest.Cursor != "" || len(rest.Keys) != 1 || rest.Keys[0].Name != k("user/3") {
		t.Fatalf("rest = %+v", rest)
	}
	if err := config.Delete(ctx, k("user/3")); err != nil {
		t.Fatal(err)
	}
	if _, err := config.Get(ctx, k("user/3"), &opngw.KVGetOptions{CacheTTL: 30 * time.Second}); !errors.Is(err, opngw.ErrKeyNotFound) {
		t.Fatalf("deleted: %v", err)
	}
	if err := config.Put(ctx, k("x"), []byte("v"), &opngw.KVPutOptions{ExpirationTTL: 5 * time.Second}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("short ttl: %v", err)
	}
	// An absolute expiration (seconds since the epoch) comes back as written.
	at := time.Unix(time.Now().Add(2*time.Hour).Unix(), 0).UTC()
	if err := config.Put(ctx, k("absolute"), []byte("a"), &opngw.KVPutOptions{Expiration: at}); err != nil {
		t.Fatal(err)
	}
	if v, err := config.Get(ctx, k("absolute"), nil); err != nil || !v.Expiration.Equal(at) {
		t.Fatalf("absolute = %+v, %v", v, err)
	}
	if listed, err := config.List(ctx, &opngw.KVListOptions{Prefix: k("absolute")}); err != nil || len(listed.Keys) != 1 || !listed.Keys[0].Expiration.Equal(at) {
		t.Fatalf("listed = %+v, %v", listed, err)
	}
	if err := config.Put(ctx, k("x"), []byte("v"), &opngw.KVPutOptions{Expiration: time.Now().Add(10 * time.Second)}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("near expiration: %v", err)
	}
	if err := config.Delete(ctx, k("absolute")); err != nil {
		t.Fatal(err)
	}
}

func TestContractQueue(t *testing.T) {
	env := contractEnv(t, nil)
	ctx := context.Background()
	jobs, err := env.Queue("jobs")
	if err != nil {
		t.Fatal(err)
	}
	// Leftovers of earlier runs against the same server.
	for {
		left, err := jobs.Pull(ctx, &opngw.PullOptions{BatchSize: 100})
		if err != nil {
			t.Fatal(err)
		}
		if len(left) == 0 {
			break
		}
		ids := make([]string, 0, len(left))
		for _, m := range left {
			ids = append(ids, m.LeaseID)
		}
		if _, _, err := jobs.Ack(ctx, ids, nil); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := jobs.Send(ctx, map[string]string{"run": run}, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := jobs.SendBatch(ctx, []opngw.QueueMessage{
		{Body: "zwei", ContentType: opngw.ContentText},
		{Body: []byte{0, 1}},
		{Body: 4, Delay: time.Hour},
	}); err != nil {
		t.Fatal(err)
	}
	pulled, err := jobs.Pull(ctx, &opngw.PullOptions{BatchSize: 10, VisibilityTimeout: time.Millisecond})
	if err != nil {
		t.Fatal(err)
	}
	if len(pulled) != 3 || pulled[1].Text() != "zwei" || !bytes.Equal(pulled[2].Bytes(), []byte{0, 1}) || pulled[0].Attempts != 1 {
		t.Fatalf("pulled = %+v", pulled)
	}
	var first map[string]string
	if err := pulled[0].Decode(&first); err != nil || first["run"] != run {
		t.Fatalf("first = %v %v", first, err)
	}
	time.Sleep(10 * time.Millisecond)
	again, err := jobs.Pull(ctx, nil)
	if err != nil || len(again) != 3 || again[0].Attempts != 2 {
		t.Fatalf("again = %+v %v", again, err)
	}
	acked, retried, err := jobs.Ack(ctx, []string{again[0].LeaseID, again[1].LeaseID}, []opngw.Retry{{LeaseID: again[2].LeaseID}})
	if err != nil || acked != 2 || retried != 1 {
		t.Fatalf("ack = %d %d %v", acked, retried, err)
	}
	if acked, _, _ := jobs.Ack(ctx, []string{pulled[0].LeaseID}, nil); acked != 0 {
		t.Fatalf("stale lease acked %d", acked)
	}
	last, err := jobs.Pull(ctx, nil)
	if err != nil || len(last) != 1 || last[0].Attempts != 3 {
		t.Fatalf("last = %+v %v", last, err)
	}
	if _, _, err := jobs.Ack(ctx, []string{last[0].LeaseID}, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := jobs.Send(ctx, strings.Repeat("x", 140_000), &opngw.SendOptions{ContentType: opngw.ContentText}); !errors.Is(err, opngw.ErrTooLarge) {
		t.Fatalf("too large: %v", err)
	}
	if _, err := env.Queue("config"); !errors.Is(err, opngw.ErrWrongKind) {
		t.Fatalf("kind: %v", err)
	}
}

func TestContractWorkflow(t *testing.T) {
	env := contractEnv(t, nil)
	ctx := context.Background()
	checkout, err := env.Workflow("checkout")
	if err != nil {
		t.Fatal(err)
	}
	id := run + "-order"
	instance, err := checkout.Create(ctx, &opngw.WorkflowCreateOptions{ID: id, Params: map[string]any{"order": 7, "run": run}})
	if err != nil || instance.ID != id {
		t.Fatalf("create = %+v, %v", instance, err)
	}
	var output struct {
		Params map[string]any    `json:"params"`
		Events []json.RawMessage `json:"events"`
	}
	status, err := instance.Status(ctx)
	if err != nil || status.Status != opngw.InstanceQueued || status.Error != nil {
		t.Fatalf("status = %+v, %v", status, err)
	}
	if err := json.Unmarshal(status.Output, &output); err != nil || output.Params["run"] != run || len(output.Events) != 0 {
		t.Fatalf("output = %s, %v", status.Output, err)
	}
	if _, err := checkout.Create(ctx, &opngw.WorkflowCreateOptions{ID: id}); !errors.Is(err, opngw.ErrInstanceExists) || codeOf(err) != "instance_exists" {
		t.Fatalf("taken: %v", err)
	}
	generated, err := checkout.Create(ctx, nil)
	if err != nil || !opngw.ValidInstanceID(generated.ID) || generated.ID == id {
		t.Fatalf("generated = %+v, %v", generated, err)
	}
	batch, err := checkout.CreateBatch(ctx, []opngw.WorkflowCreateOptions{{ID: id}, {ID: run + "-second"}})
	if err != nil || len(batch) != 2 || batch[0].ID != id || batch[1].ID != run+"-second" {
		t.Fatalf("batch = %+v, %v", batch, err)
	}
	got, err := checkout.Get(ctx, id)
	if err != nil || got.ID != id {
		t.Fatalf("get = %+v, %v", got, err)
	}
	if _, err := checkout.Get(ctx, run+"-nothing"); !errors.Is(err, opngw.ErrInstanceNotFound) {
		t.Fatalf("missing: %v", err)
	}

	if err := instance.SendEvent(ctx, "approved", map[string]string{"by": "ops"}); err != nil {
		t.Fatal(err)
	}
	status, _ = instance.Status(ctx)
	if err := json.Unmarshal(status.Output, &output); err != nil || len(output.Events) != 1 || string(output.Events[0]) != `{"payload":{"by":"ops"},"type":"approved"}` {
		t.Fatalf("events = %s, %v", status.Output, err)
	}
	for _, step := range []struct {
		do   func(context.Context) error
		want string
	}{
		{instance.Pause, opngw.InstancePaused},
		{instance.Resume, opngw.InstanceQueued},
		{instance.Pause, opngw.InstancePaused},
		{instance.Restart, opngw.InstanceQueued},
		{instance.Terminate, opngw.InstanceTerminated},
	} {
		if err := step.do(ctx); err != nil {
			t.Fatal(err)
		}
		if s, err := instance.Status(ctx); err != nil || s.Status != step.want {
			t.Fatalf("status = %+v, %v; want %s", s, err, step.want)
		}
	}
	if err := instance.Pause(ctx); !errors.Is(err, opngw.ErrInstanceFinished) {
		t.Fatalf("pause after the end: %v", err)
	}
	if err := instance.Resume(ctx); !errors.Is(err, opngw.ErrInstanceFinished) {
		t.Fatalf("resume after the end: %v", err)
	}

	// Ids the SDK refuses before sending, as the proxy and the control plane answer them.
	if _, err := checkout.Create(ctx, &opngw.WorkflowCreateOptions{ID: "-" + run}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("bad id: %v", err)
	}
	u := rpcURL(t)
	for _, c := range []struct {
		method, path, body, code string
		status                   int
	}{
		{"POST", "/v1/workflow/checkout/instances", `{"id":"-` + run + `"}`, "invalid", 400},
		{"GET", "/v1/workflow/checkout/instances/-" + run, "", "instance_not_found", 404},
		{"POST", "/v1/workflow/checkout/instances/" + id + "/stop", "{}", "unknown_call", 404},
		{"GET", "/v1/workflow/checkout/instances", "", "method_not_allowed", 405},
		{"POST", "/v1/workflow/config/instances", "{}", "wrong_kind", 409},
		{"POST", "/v1/workflow/nope/instances", "{}", "binding_not_found", 404},
	} {
		req, _ := http.NewRequest(c.method, u+c.path, strings.NewReader(c.body))
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if res.StatusCode != c.status || res.Header.Get("x-opngw-error") != c.code {
			t.Errorf("%s %s = %d %q, want %d %q", c.method, c.path, res.StatusCode, res.Header.Get("x-opngw-error"), c.status, c.code)
		}
	}
	if _, err := env.Workflow("config"); !errors.Is(err, opngw.ErrWrongKind) {
		t.Fatalf("kind: %v", err)
	}
}

// TestContractEmail runs the email calls (ADR-0108) when the test server has an email binding
// named mail.
func TestContractEmail(t *testing.T) {
	env := contractEnv(t, nil)
	ctx := context.Background()
	if _, err := env.Email("config"); !errors.Is(err, opngw.ErrWrongKind) {
		t.Fatalf("kind: %v", err)
	}
	if kind, ok := env.Kind("mail"); !ok || kind != opngw.KindEmail {
		t.Skip("the test server has no email binding mail")
	}
	mail, err := env.Email("mail")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := mail.Status(ctx, "00000000-0000-4000-8000-000000000000"); !errors.Is(err, opngw.ErrMessageNotFound) {
		t.Fatalf("status: %v", err)
	}
	for _, c := range []struct {
		path   string
		status int
		code   string
	}{
		{"/v1/email/config/messages", 409, "wrong_kind"},
		{"/v1/email/nope/messages", 404, "binding_not_found"},
	} {
		res, err := http.Post(rpcURL(t)+c.path, "application/json", strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		_ = res.Body.Close()
		if res.StatusCode != c.status || res.Header.Get("x-opngw-error") != c.code {
			t.Errorf("POST %s = %d %q, want %d %q", c.path, res.StatusCode, res.Header.Get("x-opngw-error"), c.status, c.code)
		}
	}
}

// TestContractVectorize runs the vector index calls (ADR-0126) when the test server has a vector
// index named vectors (3 dimensions, cosine, a metadata index on genre). Every SDK's suite uses
// the same index, so this one touches only ids go-…, filters on lang = go and cleans up.
func TestContractVectorize(t *testing.T) {
	env := contractEnv(t, nil)
	ctx := context.Background()
	if _, err := env.Vectorize("config"); !errors.Is(err, opngw.ErrWrongKind) {
		t.Fatalf("kind: %v", err)
	}
	if kind, ok := env.Kind("vectors"); !ok || kind != opngw.KindVectorize {
		t.Skip("the test server has no vector index vectors")
	}
	index, err := env.Vectorize("vectors")
	if err != nil {
		t.Fatal(err)
	}
	all := []string{"go-1", "go-2", "go-3", "go-4", "go-5"}
	t.Cleanup(func() { _, _ = index.DeleteByIDs(context.Background(), all) })
	mine := map[string]any{"lang": "go"}
	m, err := index.Upsert(ctx, []opngw.Vector{
		{ID: "go-1", Values: []float32{1, 0, 0}, Namespace: "go-a", Metadata: map[string]any{"genre": "doc", "year": 2001, "lang": "go"}},
		{ID: "go-2", Values: []float32{0.9, 0.1, 0}, Metadata: map[string]any{"genre": "news", "year": 2005, "lang": "go"}},
		{ID: "go-3", Values: []float32{0, 1, 0}, Namespace: "go-b", Metadata: map[string]any{"genre": "doc", "year": 1999, "lang": "go"}},
		{ID: "go-4", Values: []float32{0, 0, 1}, Metadata: map[string]any{"lang": "go"}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if m.Count != 4 || !slices.Equal(m.IDs, all[:4]) || m.MutationID == "" {
		t.Fatalf("upsert = %+v", m)
	}
	m2, err := index.Insert(ctx, []opngw.Vector{
		{ID: "go-1", Values: []float32{0, 0, 1}},
		{ID: "go-5", Values: []float32{0.5, 0.5, 0}, Metadata: map[string]any{"lang": "go"}},
	})
	if err != nil || m2.Count != 1 || !slices.Equal(m2.IDs, []string{"go-5"}) || m2.MutationID == m.MutationID {
		t.Fatalf("insert = %+v, %v", m2, err)
	}
	found, err := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 3, Filter: mine})
	if err != nil {
		t.Fatal(err)
	}
	if found.Count != 3 || len(found.Matches) != 3 || found.Matches[0].ID != "go-1" || found.Matches[1].ID != "go-2" ||
		found.Matches[2].ID != "go-5" || math.Abs(found.Matches[0].Score-1) > 1e-5 || found.Matches[0].Score < found.Matches[1].Score {
		t.Fatalf("query = %+v", found)
	}
	if found.Matches[0].Values != nil || found.Matches[0].Metadata != nil || found.Matches[0].Namespace != "go-a" {
		t.Fatalf("query without values or metadata = %+v", found.Matches[0])
	}
	matchIDs := func(found opngw.VectorMatches) []string {
		out := []string{}
		for _, m := range found.Matches {
			out = append(out, m.ID)
		}
		return out
	}
	found, err = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 10, Filter: map[string]any{"lang": "go", "genre": "doc"}})
	if err != nil || !slices.Equal(matchIDs(found), []string{"go-1", "go-3"}) {
		t.Fatalf("filter genre = %v, %v", matchIDs(found), err)
	}
	found, err = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 10, Filter: map[string]any{"lang": "go", "year": map[string]any{"$gte": 2000}}})
	if err != nil || !slices.Equal(matchIDs(found), []string{"go-1", "go-2"}) {
		t.Fatalf("filter year = %v, %v", matchIDs(found), err)
	}
	found, err = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 10, Filter: map[string]any{"lang": "go", "genre": map[string]any{"$ne": "doc"}}})
	// go-4 and go-5 have no genre: a missing key matches $ne.
	if err != nil || !slices.Equal(matchIDs(found), []string{"go-2", "go-5", "go-4"}) {
		t.Fatalf("filter $ne = %v, %v", matchIDs(found), err)
	}
	found, err = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{Namespace: "go-b", ReturnValues: true, ReturnMetadata: "all"})
	if err != nil || len(found.Matches) != 1 || found.Matches[0].ID != "go-3" || !slices.Equal(found.Matches[0].Values, []float32{0, 1, 0}) ||
		found.Matches[0].Metadata["genre"] != "doc" || found.Matches[0].Metadata["year"] != 1999.0 || found.Matches[0].Namespace != "go-b" {
		t.Fatalf("namespace = %+v, %v", found, err)
	}
	found, err = index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{TopK: 1, Filter: mine, ReturnMetadata: "indexed"})
	if err != nil || len(found.Matches) != 1 || found.Matches[0].ID != "go-1" || !reflectEqual(found.Matches[0].Metadata, map[string]any{"genre": "doc"}) {
		t.Fatalf("indexed metadata = %+v, %v", found, err)
	}
	found, err = index.QueryByID(ctx, "go-3", opngw.VectorQuery{TopK: 1, Filter: mine})
	if err != nil || len(found.Matches) != 1 || found.Matches[0].ID != "go-3" || math.Abs(found.Matches[0].Score-1) > 1e-5 {
		t.Fatalf("queryById = %+v, %v", found, err)
	}
	if found, err = index.QueryByID(ctx, "go-missing", opngw.VectorQuery{}); err != nil || found.Count != 0 {
		t.Fatalf("queryById unknown = %+v, %v", found, err)
	}
	got, err := index.GetByIDs(ctx, []string{"go-3", "go-missing", "go-1"})
	if err != nil || len(got) != 2 || got[0].ID != "go-3" || got[1].ID != "go-1" || !slices.Equal(got[1].Values, []float32{1, 0, 0}) ||
		got[1].Namespace != "go-a" || got[1].Metadata["genre"] != "doc" {
		t.Fatalf("getByIds = %+v, %v", got, err)
	}
	m3, err := index.DeleteByIDs(ctx, []string{"go-4", "go-missing"})
	if err != nil || m3.Count != 1 || !slices.Equal(m3.IDs, []string{"go-4"}) {
		t.Fatalf("deleteByIds = %+v, %v", m3, err)
	}
	info, err := index.Describe(ctx)
	if err != nil || info.Dimensions != 3 || info.Metric != opngw.VectorCosine || info.VectorCount < 4 ||
		info.ProcessedUpToMutation < 3 || info.ProcessedUpToDatetime <= 0 {
		t.Fatalf("describe = %+v, %v", info, err)
	}
	if _, err := index.Query(ctx, []float32{1, 0}, opngw.VectorQuery{}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("wrong dimensions: %v", err)
	}
	if _, err := index.Upsert(ctx, []opngw.Vector{{ID: "go-1", Values: []float32{1, 0}}}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("wrong dimensions: %v", err)
	}
	if _, err := index.Query(ctx, []float32{1, 0, 0}, opngw.VectorQuery{Filter: map[string]any{"genre": map[string]any{"$eq": "a", "$ne": "b"}}}); !errors.Is(err, opngw.ErrInvalid) {
		t.Fatalf("invalid filter: %v", err)
	}
	for _, c := range []struct {
		path   string
		status int
		code   string
	}{
		{"/v1/vectorize/config/query", 409, "wrong_kind"},
		{"/v1/vectorize/nope/query", 404, "binding_not_found"},
	} {
		res, err := http.Post(rpcURL(t)+c.path, "application/json", strings.NewReader(`{"vector":[1,0,0]}`))
		if err != nil {
			t.Fatal(err)
		}
		_ = res.Body.Close()
		if res.StatusCode != c.status || res.Header.Get("x-opngw-error") != c.code {
			t.Errorf("POST %s = %d %q, want %d %q", c.path, res.StatusCode, res.Header.Get("x-opngw-error"), c.status, c.code)
		}
	}
}

func reflectEqual(a, b map[string]any) bool {
	x, _ := json.Marshal(a)
	y, _ := json.Marshal(b)
	return bytes.Equal(x, y)
}
