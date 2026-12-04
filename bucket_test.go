package opngw

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
)

func bucketEnv(t *testing.T) (*fakeProxy, *Bucket) {
	t.Helper()
	f, srv := newFake(t)
	f.bind("files", "bucket")
	f.bind("cache", "sqlite")
	env, err := New(Options{URL: srv.URL, LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS": `{"files": {"kind": "bucket"}, "gone": {"kind": "bucket"}, "cache": {"kind": "bucket"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	b, err := env.Bucket("files")
	if err != nil {
		t.Fatal(err)
	}
	return f, b
}

func readAll(t *testing.T, o *Object) string {
	t.Helper()
	defer o.Body.Close()
	data, err := io.ReadAll(o.Body)
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func TestBucketPutGetHeadWithMetadata(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	put, err := b.Put(ctx, "receipts/2026/a b.txt", strings.NewReader("hello, world"), &PutOptions{
		HTTPMetadata:   HTTPMetadata{ContentType: "text/plain", CacheControl: "max-age=60", ContentLanguage: "en"},
		CustomMetadata: map[string]string{"Owner": "ada", "trace-id": "42"},
	})
	if err != nil {
		t.Fatal(err)
	}
	if put.Key != "receipts/2026/a b.txt" || put.Size != 12 || put.ETag == "" || put.HTTPETag != `"`+put.ETag+`"` {
		t.Fatalf("put %+v", put)
	}
	if !reflect.DeepEqual(put.CustomMetadata, map[string]string{"owner": "ada", "trace-id": "42"}) {
		t.Fatalf("put metadata %v", put.CustomMetadata)
	}
	last := f.last()
	if last.RawPath != "/v1/buckets/files/objects/receipts/2026/a%20b.txt" {
		t.Fatalf("path %s", last.RawPath)
	}
	if f.buckets["files"].lastPut.length != 12 || f.buckets["files"].lastPut.chunked {
		t.Fatalf("a known length was not sent: %+v", f.buckets["files"].lastPut)
	}

	got, err := b.Get(ctx, "receipts/2026/a b.txt", nil)
	if err != nil {
		t.Fatal(err)
	}
	if body := readAll(t, got); body != "hello, world" {
		t.Fatalf("body %q", body)
	}
	if got.Size != 12 || got.ETag != put.ETag || got.Range != nil ||
		got.HTTPMetadata != (HTTPMetadata{ContentType: "text/plain", CacheControl: "max-age=60", ContentLanguage: "en"}) ||
		!reflect.DeepEqual(got.CustomMetadata, map[string]string{"owner": "ada", "trace-id": "42"}) ||
		!got.Uploaded.Equal(time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)) {
		t.Fatalf("get %+v", got)
	}

	head, err := b.Head(ctx, "receipts/2026/a b.txt")
	if err != nil {
		t.Fatal(err)
	}
	if head.Body != nil || head.Size != 12 || head.ETag != put.ETag || head.CustomMetadata["owner"] != "ada" {
		t.Fatalf("head %+v", head)
	}
}

func TestBucketKeysAreEncodedPerSegment(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	for key, path := range map[string]string{
		"ü/%2F/x?y#z":  "/v1/buckets/files/objects/%C3%BC/%252F/x%3Fy%23z",
		"a//b/./c":     "/v1/buckets/files/objects/a//b/./c",
		"plus+and&=;:": "/v1/buckets/files/objects/plus%2Band%26%3D%3B%3A",
		"~tilde_-.":    "/v1/buckets/files/objects/~tilde_-.",
	} {
		if _, err := b.Put(ctx, key, strings.NewReader(key), nil); err != nil {
			t.Fatalf("%s: %v", key, err)
		}
		if p := f.last().RawPath; p != path {
			t.Fatalf("%s: path %s, want %s", key, p, path)
		}
		got, err := b.Get(ctx, key, nil)
		if err != nil {
			t.Fatalf("%s: %v", key, err)
		}
		if body := readAll(t, got); body != key {
			t.Fatalf("%s: body %q", key, body)
		}
	}
	for _, key := range []string{"", strings.Repeat("k", 1025)} {
		if _, err := b.Get(ctx, key, nil); !errors.Is(err, ErrInvalid) {
			t.Fatalf("key of %d bytes: %v", len(key), err)
		}
	}
}

func TestBucketStreamsUnknownLengthChunked(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	big := bytes.Repeat([]byte("0123456789abcdef"), 64<<10) // 1 MiB
	r := io.MultiReader(bytes.NewReader(big[:1000]), bytes.NewReader(big[1000:]))
	put, err := b.Put(ctx, "big.bin", r, nil)
	if err != nil {
		t.Fatal(err)
	}
	if put.Size != int64(len(big)) || !f.buckets["files"].lastPut.chunked {
		t.Fatalf("put %+v, last %+v", put, f.buckets["files"].lastPut)
	}
	// With Size the same reader goes out with a content-length.
	if _, err := b.Put(ctx, "sized.bin", io.MultiReader(bytes.NewReader(big)), &PutOptions{Size: int64(len(big))}); err != nil {
		t.Fatal(err)
	}
	if last := f.buckets["files"].lastPut; last.chunked || last.length != int64(len(big)) {
		t.Fatalf("sized put %+v", last)
	}
	// An empty object.
	empty, err := b.Put(ctx, "empty", nil, nil)
	if err != nil || empty.Size != 0 {
		t.Fatalf("empty %+v %v", empty, err)
	}
	got, err := b.Get(ctx, "empty", nil)
	if err != nil || readAll(t, got) != "" || got.Size != 0 {
		t.Fatalf("empty get %+v %v", got, err)
	}
}

func TestBucketRanges(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	if _, err := b.Put(ctx, "r", strings.NewReader("0123456789"), nil); err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		r      Range
		header string
		body   string
		offset int64
	}{
		{Range{Offset: 2, Length: 3}, "bytes=2-4", "234", 2},
		{Range{Offset: 7}, "bytes=7-", "789", 7},
		{Range{Suffix: 4}, "bytes=-4", "6789", 6},
		{Range{Offset: 8, Length: 100}, "bytes=8-107", "89", 8},
	}
	for _, c := range cases {
		got, err := b.Get(ctx, "r", &GetOptions{Range: &c.r})
		if err != nil {
			t.Fatalf("%+v: %v", c.r, err)
		}
		if h := f.last().Header.Get("Range"); h != c.header {
			t.Fatalf("%+v: header %s", c.r, h)
		}
		if body := readAll(t, got); body != c.body || got.Size != 10 || got.Range == nil ||
			got.Range.Offset != c.offset || got.Range.Length != int64(len(c.body)) {
			t.Fatalf("%+v: body %q, object %+v, range %+v", c.r, body, got, got.Range)
		}
	}
	_, err := b.Get(ctx, "r", &GetOptions{Range: &Range{Offset: 10}})
	var e *Error
	if !errors.Is(err, ErrRangeNotSatisfiable) || !errors.As(err, &e) || e.Status != 416 || e.Size != 10 {
		t.Fatalf("416: %v %#v", err, e)
	}
	for _, r := range []Range{{Offset: -1}, {Suffix: 2, Offset: 1}, {Length: -2}} {
		if _, err := b.Get(ctx, "r", &GetOptions{Range: &r}); !errors.Is(err, ErrInvalid) {
			t.Fatalf("%+v: %v", r, err)
		}
	}
}

func TestBucketConditionalGet(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	put, err := b.Put(ctx, "c", strings.NewReader("v1"), nil)
	if err != nil {
		t.Fatal(err)
	}
	got, err := b.Get(ctx, "c", &GetOptions{IfMatch: put.ETag})
	if err != nil || readAll(t, got) != "v1" {
		t.Fatalf("if-match: %v", err)
	}
	if h := f.last().Header.Get("If-Match"); h != put.HTTPETag {
		t.Fatalf("if-match header %s", h)
	}
	_, err = b.Get(ctx, "c", &GetOptions{IfMatch: `"other"`})
	var e *Error
	if !errors.Is(err, ErrPreconditionFailed) || !errors.As(err, &e) || e.Status != 412 || e.Code != "precondition_failed" {
		t.Fatalf("412: %v", err)
	}
	_, err = b.Get(ctx, "c", &GetOptions{IfNoneMatch: put.HTTPETag})
	if !errors.Is(err, ErrNotModified) || !errors.As(err, &e) || e.Status != 304 {
		t.Fatalf("304: %v", err)
	}
	got, err = b.Get(ctx, "c", &GetOptions{IfNoneMatch: "stale"})
	if err != nil || readAll(t, got) != "v1" {
		t.Fatalf("if-none-match stale: %v", err)
	}
}

func TestBucketDateConditionsAndConditionalPut(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	put, err := b.Put(ctx, "d", strings.NewReader("v1"), nil)
	if err != nil {
		t.Fatal(err)
	}
	at := time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC) // the fake's upload time
	got, err := b.Get(ctx, "d", &GetOptions{UploadedBefore: at.Add(500 * time.Millisecond), UploadedAfter: at.Add(-time.Second)})
	if err != nil || readAll(t, got) != "v1" {
		t.Fatalf("conditions that hold: %v", err)
	}
	h := f.last().Header
	if h.Get("If-Unmodified-Since") != "Thu, 03 Dec 2026 10:00:00 GMT" || h.Get("If-Modified-Since") != "Thu, 03 Dec 2026 09:59:59 GMT" {
		t.Fatalf("date headers: %v", h)
	}
	if _, err := b.Get(ctx, "d", &GetOptions{UploadedBefore: at.Add(-time.Second)}); !errors.Is(err, ErrPreconditionFailed) {
		t.Fatalf("uploaded before: %v", err)
	}
	if _, err := b.Get(ctx, "d", &GetOptions{UploadedAfter: at}); !errors.Is(err, ErrNotModified) {
		t.Fatalf("uploaded after: %v", err)
	}
	// Uploads.
	fails := []PutOptions{
		{IfNoneMatch: "*"},
		{IfMatch: "other"},
		{IfNoneMatch: put.ETag},
		{UploadedBefore: at.Add(-time.Second)},
		{UploadedAfter: at},
	}
	for _, opts := range fails {
		_, err := b.Put(ctx, "d", strings.NewReader("v2"), &opts)
		var e *Error
		if !errors.Is(err, ErrPreconditionFailed) || !errors.As(err, &e) || e.Status != 412 {
			t.Fatalf("%+v: %v", opts, err)
		}
	}
	if _, err := b.Put(ctx, "new", strings.NewReader("x"), &PutOptions{IfMatch: "*"}); !errors.Is(err, ErrPreconditionFailed) {
		t.Fatalf("if-match * without an object: %v", err)
	}
	if _, err := b.Put(ctx, "new", strings.NewReader("x"), &PutOptions{IfNoneMatch: "*"}); err != nil {
		t.Fatalf("if-none-match * without an object: %v", err)
	}
	if _, err := b.Put(ctx, "d", strings.NewReader("v2"), &PutOptions{IfMatch: put.ETag, UploadedAfter: at.Add(-time.Hour)}); err != nil {
		t.Fatalf("conditions that hold: %v", err)
	}
	if h := f.last().Header; h.Get("If-Match") != put.HTTPETag || h.Get("If-Modified-Since") != "Thu, 03 Dec 2026 09:00:00 GMT" {
		t.Fatalf("put headers: %v", h)
	}
	got, _ = b.Get(ctx, "d", nil)
	if readAll(t, got) != "v2" {
		t.Fatal("not replaced")
	}
}

func TestBucketNotFoundObjectVersusBinding(t *testing.T) {
	_, b := bucketEnv(t)
	ctx := context.Background()
	_, err := b.Get(ctx, "missing", nil)
	if !errors.Is(err, ErrObjectNotFound) || errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("get missing object: %v", err)
	}
	_, err = b.Head(ctx, "missing")
	var e *Error
	if !errors.Is(err, ErrObjectNotFound) || !errors.As(err, &e) || e.Code != "object_not_found" || e.Status != 404 {
		t.Fatalf("head missing object: %v", err)
	}

	gone, err := b.env.Bucket("gone")
	if err != nil {
		t.Fatal(err)
	}
	for name, call := range map[string]func() error{
		"get":    func() error { _, err := gone.Get(ctx, "k", nil); return err },
		"head":   func() error { _, err := gone.Head(ctx, "k"); return err },
		"put":    func() error { _, err := gone.Put(ctx, "k", strings.NewReader("x"), nil); return err },
		"delete": func() error { return gone.Delete(ctx, "k") },
		"list":   func() error { _, err := gone.List(ctx, nil); return err },
	} {
		if err := call(); !errors.Is(err, ErrBindingNotFound) || errors.Is(err, ErrObjectNotFound) {
			t.Fatalf("%s on a missing binding: %v", name, err)
		}
	}
	wrong, _ := b.env.Bucket("cache")
	if _, err := wrong.Head(ctx, "k"); !errors.Is(err, ErrWrongKind) {
		t.Fatalf("head on a SQLite binding: %v", err)
	}
}

func TestBucketDeleteAndList(t *testing.T) {
	f, b := bucketEnv(t)
	ctx := context.Background()
	for _, k := range []string{"a/1", "a/2", "a/sub/3", "a/sub/4", "b/5", "c"} {
		if _, err := b.Put(ctx, k, strings.NewReader(k), nil); err != nil {
			t.Fatal(err)
		}
	}
	page, err := b.List(ctx, &ListOptions{Prefix: "a/", Delimiter: "/"})
	if err != nil {
		t.Fatal(err)
	}
	keys := func(objects []Object) []string {
		out := []string{}
		for _, o := range objects {
			out = append(out, o.Key)
		}
		return out
	}
	if !reflect.DeepEqual(keys(page.Objects), []string{"a/1", "a/2"}) || !reflect.DeepEqual(page.DelimitedPrefixes, []string{"a/sub/"}) || page.Truncated || page.Cursor != "" {
		t.Fatalf("page %+v", page)
	}
	o := page.Objects[0]
	if o.Size != 3 || o.ETag == "" || o.HTTPETag != `"`+o.ETag+`"` || !o.Uploaded.Equal(time.Date(2026, 12, 3, 10, 0, 0, 0, time.UTC)) {
		t.Fatalf("object %+v", o)
	}
	if q := f.last().Query; q.Get("prefix") != "a/" || q.Get("delimiter") != "/" || q.Has("limit") {
		t.Fatalf("query %v", q)
	}

	first, err := b.List(ctx, &ListOptions{Limit: 4})
	if err != nil {
		t.Fatal(err)
	}
	if len(first.Objects) != 4 || !first.Truncated || first.Cursor == "" {
		t.Fatalf("first page %+v", first)
	}
	second, err := b.List(ctx, &ListOptions{Limit: 4, Cursor: first.Cursor})
	if err != nil || !reflect.DeepEqual(keys(second.Objects), []string{"b/5", "c"}) || second.Truncated {
		t.Fatalf("second page %+v %v", second, err)
	}

	var all []string
	for o, err := range b.All(ctx, &ListOptions{Limit: 2}) {
		if err != nil {
			t.Fatal(err)
		}
		all = append(all, o.Key)
	}
	if !reflect.DeepEqual(all, []string{"a/1", "a/2", "a/sub/3", "a/sub/4", "b/5", "c"}) {
		t.Fatalf("all %v", all)
	}
	for _, err := range b.All(ctx, &ListOptions{Limit: 2}) {
		if err != nil {
			t.Fatal(err)
		}
		break // stopping early must not panic
	}

	if _, err := b.List(ctx, &ListOptions{Limit: 1001}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("limit: %v", err)
	}

	if err := b.Delete(ctx, "a/1", "a/2", "never-there"); err != nil {
		t.Fatal(err)
	}
	if _, err := b.Head(ctx, "a/1"); !errors.Is(err, ErrObjectNotFound) {
		t.Fatalf("after delete: %v", err)
	}
	if err := b.Delete(ctx, "x", ""); !errors.Is(err, ErrInvalid) {
		t.Fatalf("empty key: %v", err)
	}
	if _, err := b.Head(ctx, "x"); !errors.Is(err, ErrObjectNotFound) {
		t.Fatal("a batch with an invalid key deleted something")
	}
}

func TestBucketRefusesInvalidMetadataNames(t *testing.T) {
	_, b := bucketEnv(t)
	_, err := b.Put(context.Background(), "k", strings.NewReader("x"), &PutOptions{CustomMetadata: map[string]string{"bad name": "x"}})
	if !errors.Is(err, ErrInvalid) {
		t.Fatalf("err = %v", err)
	}
}

func TestBucketAnswersOfAnOlderProxy(t *testing.T) {
	// Before ADR-0083's codes: a bare 404 on HEAD, and not_found for objects and bindings alike.
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodHead {
			w.WriteHeader(404)
			return
		}
		message := "no such object"
		if strings.Contains(r.URL.Path, "/gone/") {
			message = "no binding gone"
		}
		writeJSON(w, 404, map[string]any{"error": map[string]any{"code": "not_found", "message": message}})
	}))
	t.Cleanup(srv.Close)
	env, _ := New(Options{URL: srv.URL, Bindings: map[string]BindingConfig{"files": {Kind: KindBucket}, "gone": {Kind: KindBucket}}})
	ctx := context.Background()
	files, _ := env.Bucket("files")
	if _, err := files.Head(ctx, "k"); !errors.Is(err, ErrObjectNotFound) {
		t.Fatalf("head: %v", err)
	}
	if _, err := files.Get(ctx, "k", nil); !errors.Is(err, ErrObjectNotFound) {
		t.Fatalf("get: %v", err)
	}
	gone, _ := env.Bucket("gone")
	if _, err := gone.Get(ctx, "k", nil); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("get on a missing binding: %v", err)
	}
	if _, err := gone.List(ctx, nil); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("list on a missing binding: %v", err)
	}
	// A 404 on PUT or DELETE is the binding, whatever the message says.
	if _, err := files.Put(ctx, "k", strings.NewReader("x"), nil); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("put: %v", err)
	}
	if err := files.Delete(ctx, "k"); !errors.Is(err, ErrBindingNotFound) {
		t.Fatalf("delete: %v", err)
	}
}
