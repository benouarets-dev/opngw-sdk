package opngw

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/big"
	"net/http"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"
)

func sqliteEnv(t *testing.T) (*fakeProxy, *SQLite) {
	t.Helper()
	f, srv := newFake(t)
	f.bind("cache", "sqlite")
	env, err := New(Options{LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS_URL": srv.URL,
		"OPNGW_BINDINGS":     `{"cache": {"kind": "sqlite"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	db, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	return f, db
}

func okResult(columns []string, rows [][]any, meta map[string]any) map[string]any {
	if rows == nil {
		rows = [][]any{}
	}
	if meta == nil {
		meta = map[string]any{"changes": 0, "last_row_id": 0, "duration_ms": 0.5}
	}
	return map[string]any{"columns": columns, "rows": rows, "meta": meta}
}

func TestSQLiteSingleStatementBodyAndParams(t *testing.T) {
	f, db := sqliteEnv(t)
	f.sqlite = func(string, map[string]any, http.Header) (int, any) {
		return 200, map[string]any{"results": []any{okResult(nil, nil, map[string]any{"changes": 1, "last_row_id": 7, "duration_ms": 1.25})}}
	}
	type myInt int32
	when := time.Date(2026, 12, 4, 10, 0, 0, 5, time.FixedZone("CET", 3600))
	meta, err := db.Prepare("insert into t values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").Bind(
		nil, true, false, int64(math.MaxInt64), int64(math.MinInt64), uint32(7), 3.0, 0.5,
		"text", []byte{0, 1, 2}, sql.NullString{}, myInt(-3), json.Number("9007199254740993"), when,
	).Run(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if meta.Changes != 1 || meta.LastRowID != 7 || meta.Duration != 1250*time.Microsecond {
		t.Fatalf("meta = %+v", meta)
	}
	got := string(f.last().Body)
	want := `{"sql":"insert into t values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)","params":[null,1,0,9223372036854775807,-9223372036854775808,7,3.0,0.5,"text",{"blob":"AAEC"},null,-3,9007199254740993,"2026-12-04T09:00:00.000000005Z"]}`
	if got != want {
		t.Fatalf("body\n got %s\nwant %s", got, want)
	}
	if ct := f.last().Header.Get("content-type"); ct != "application/json" {
		t.Fatalf("content-type %q", ct)
	}
	if p := f.last().RawPath; p != "/v1/sqlite/cache/query" {
		t.Fatalf("path %q", p)
	}
}

func TestSQLiteEmptyParamsAreAnArray(t *testing.T) {
	f, db := sqliteEnv(t)
	f.sqlite = func(string, map[string]any, http.Header) (int, any) {
		return 200, map[string]any{"results": []any{okResult(nil, nil, nil)}}
	}
	if _, err := db.Prepare("select 1").Run(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := string(f.last().Body); got != `{"sql":"select 1","params":[]}` {
		t.Fatalf("body %s", got)
	}
}

func TestSQLiteRefusesUnbindableValues(t *testing.T) {
	_, db := sqliteEnv(t)
	for _, v := range []any{math.NaN(), math.Inf(1), uint64(math.MaxUint64), new(big.Int).Lsh(big.NewInt(1), 70), struct{}{}, json.Number("x")} {
		_, err := db.Prepare("select ?").Bind(v).All(context.Background())
		if !errors.Is(err, ErrInvalid) {
			t.Fatalf("%v: err = %v", v, err)
		}
	}
}

func TestSQLiteResultsDecodeExactly(t *testing.T) {
	f, db := sqliteEnv(t)
	f.sqlite = func(string, map[string]any, http.Header) (int, any) {
		return 200, map[string]any{"results": []any{okResult(
			[]string{"id", "big", "neg", "ratio", "name", "data", "flag", "nothing"},
			[][]any{
				{1, "9007199254740993", "-9223372036854775808", 2.5, "Ada", map[string]any{"blob": "AAEC"}, true, nil},
				{2, 9007199254740991, 0, 1e300, "Bob", map[string]any{"blob": ""}, false, nil},
			},
			map[string]any{"changes": 0, "last_row_id": "9223372036854775807", "duration_ms": 0},
		)}}
	}
	res, err := db.Prepare("select …").All(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if res.Meta.LastRowID != math.MaxInt64 {
		t.Fatalf("last_row_id %d", res.Meta.LastRowID)
	}
	first := res.Rows[0]
	wantValues := []any{int64(1), "9007199254740993", "-9223372036854775808", 2.5, "Ada", []byte{0, 1, 2}, int64(1), nil}
	if !reflect.DeepEqual(first.Values, wantValues) {
		t.Fatalf("values %#v", first.Values)
	}
	var (
		id    int
		big   int64
		neg   int64
		ratio float64
		name  string
		data  []byte
		flag  bool
		none  *string
	)
	if err := first.Scan(&id, &big, &neg, &ratio, &name, &data, &flag, &none); err != nil {
		t.Fatal(err)
	}
	if id != 1 || big != 9007199254740993 || neg != math.MinInt64 || ratio != 2.5 || name != "Ada" ||
		string(data) != "\x00\x01\x02" || !flag || none != nil {
		t.Fatalf("scanned %v %v %v %v %v %v %v %v", id, big, neg, ratio, name, data, flag, none)
	}
	second := res.Rows[1]
	if second.Get("big") != int64(9007199254740991) || second.Get("flag") != int64(0) || second.Get("ratio") != 1e300 {
		t.Fatalf("second %#v", second.Values)
	}
	if b, ok := second.Get("data").([]byte); !ok || len(b) != 0 {
		t.Fatalf("empty blob %#v", second.Get("data"))
	}
	maps := res.Maps()
	if maps[1]["name"] != "Bob" || len(maps) != 2 {
		t.Fatalf("maps %v", maps)
	}

	var small int8
	var ns sql.NullString
	var anyValue any
	var pid *int64
	if err := (&Row{Columns: []string{"a", "b", "c", "d"}, Values: []any{int64(5), nil, []byte("x"), int64(9)}}).Scan(&small, &ns, &anyValue, &pid); err != nil {
		t.Fatal(err)
	}
	if small != 5 || ns.Valid || string(anyValue.([]byte)) != "x" || *pid != 9 {
		t.Fatalf("scanned %v %v %v %v", small, ns, anyValue, pid)
	}
	if err := (&Row{Columns: []string{"a"}, Values: []any{int64(300)}}).Scan(&small); err == nil {
		t.Fatal("overflow not detected")
	}
	if err := (&Row{Columns: []string{"a"}, Values: []any{nil}}).Scan(&small); err == nil || !strings.Contains(err.Error(), "NULL") {
		t.Fatalf("NULL into int8: %v", err)
	}
	var ts time.Time
	if err := (&Row{Columns: []string{"a"}, Values: []any{"2026-12-04 10:00:00"}}).Scan(&ts); err != nil || ts.Hour() != 10 {
		t.Fatalf("time %v %v", ts, err)
	}
}

func TestSQLiteFirst(t *testing.T) {
	f, db := sqliteEnv(t)
	rows := [][]any{}
	f.sqlite = func(string, map[string]any, http.Header) (int, any) {
		return 200, map[string]any{"results": []any{okResult([]string{"n"}, rows, nil)}}
	}
	if _, err := db.Prepare("select n").First(context.Background()); !errors.Is(err, ErrNoRows) {
		t.Fatalf("err = %v", err)
	}
	rows = [][]any{{4}, {5}}
	row, err := db.Prepare("select n").First(context.Background())
	if err != nil || row.Get("n") != int64(4) {
		t.Fatalf("row %v err %v", row, err)
	}
}

func TestSQLiteBatchIsOneRequest(t *testing.T) {
	f, db := sqliteEnv(t)
	f.sqlite = func(_ string, body map[string]any, _ http.Header) (int, any) {
		batch := body["batch"].([]any)
		results := make([]any, len(batch))
		for i := range batch {
			results[i] = okResult([]string{"i"}, [][]any{{i}}, map[string]any{"changes": i, "last_row_id": 0, "duration_ms": 1})
		}
		return 200, map[string]any{"results": results}
	}
	results, err := db.Batch(context.Background(),
		db.Prepare("insert into t values (?)").Bind(1),
		db.Prepare("insert into t values (?)").Bind("two"),
		db.Prepare("select i from t"),
	)
	if err != nil {
		t.Fatal(err)
	}
	if len(results) != 3 || results[2].Rows[0].Get("i") != int64(2) || results[1].Meta.Changes != 1 {
		t.Fatalf("results %+v", results)
	}
	want := `{"batch":[{"sql":"insert into t values (?)","params":[1]},{"sql":"insert into t values (?)","params":["two"]},{"sql":"select i from t","params":[]}]}`
	if got := string(f.last().Body); got != want {
		t.Fatalf("body\n got %s\nwant %s", got, want)
	}
	if r, err := db.Batch(context.Background()); err != nil || r != nil {
		t.Fatalf("empty batch %v %v", r, err)
	}
}

func TestSQLiteExecSplitsIntoOneBatch(t *testing.T) {
	f, db := sqliteEnv(t)
	f.sqlite = func(_ string, body map[string]any, _ http.Header) (int, any) {
		n := 1
		if b, ok := body["batch"].([]any); ok {
			n = len(b)
		}
		results := make([]any, n)
		for i := range results {
			results[i] = okResult(nil, nil, map[string]any{"changes": 0, "last_row_id": 0, "duration_ms": 2})
		}
		return 200, map[string]any{"results": results}
	}
	res, err := db.Exec(context.Background(), "create table a (x text default ';'); -- c;\ninsert into a values ('x;y'); /* ; */ ;")
	if err != nil {
		t.Fatal(err)
	}
	if res.Count != 2 || res.Duration != 4*time.Millisecond {
		t.Fatalf("res %+v", res)
	}
	want := `{"batch":[{"sql":"create table a (x text default ';')","params":[]},{"sql":"-- c;\ninsert into a values ('x;y')","params":[]}]}`
	if got := string(f.last().Body); got != want {
		t.Fatalf("body\n got %s\nwant %s", got, want)
	}
}

func TestSQLiteErrors(t *testing.T) {
	f, db := sqliteEnv(t)
	cases := []struct {
		status int
		code   string
		kind   error
	}{
		{400, "sql", ErrSQLite},
		{403, "denied", ErrSQLite},
		{507, "full", ErrSQLite},
		{400, "invalid", ErrInvalid},
		{413, "too_large", ErrTooLarge},
		{502, "unavailable", ErrUnavailable},
		{504, "timeout", ErrTimeout},
		{408, "timeout", ErrTimeout},
	}
	for _, c := range cases {
		f.sqlite = func(string, map[string]any, http.Header) (int, any) {
			return c.status, map[string]any{"error": map[string]any{"code": c.code, "message": "no such table: x"}}
		}
		_, err := db.Prepare("select * from x").All(context.Background())
		if !errors.Is(err, c.kind) {
			t.Fatalf("%s: err = %v", c.code, err)
		}
		var e *Error
		if !errors.As(err, &e) || e.Code != c.code || e.Status != c.status || e.Binding != "cache" || e.Message != "no such table: x" {
			t.Fatalf("%s: %#v", c.code, e)
		}
	}
}

func TestSQLiteBindingErrorsFromTheProxy(t *testing.T) {
	f, srv := newFake(t)
	f.bind("files", "bucket")
	env, err := New(Options{URL: srv.URL, Bindings: map[string]BindingConfig{
		"gone":  {Kind: KindSQLite},
		"files": {Kind: KindSQLite}, // the configuration disagrees with the proxy
	}})
	if err != nil {
		t.Fatal(err)
	}
	gone, _ := env.SQLite("gone")
	if _, err := gone.Prepare("select 1").All(context.Background()); !errors.Is(err, ErrBindingNotFound) || errors.Is(err, ErrSQLite) {
		t.Fatalf("gone: %v", err)
	}
	files, _ := env.SQLite("files")
	_, err = files.Prepare("select 1").All(context.Background())
	var e *Error
	if !errors.Is(err, ErrWrongKind) || !errors.As(err, &e) || e.Status != 409 {
		t.Fatalf("files: %v", err)
	}
}

func TestSQLiteNetworkAndContextErrors(t *testing.T) {
	f, db := sqliteEnv(t)
	block := make(chan struct{})
	f.sqlite = func(string, map[string]any, http.Header) (int, any) {
		<-block
		return 200, map[string]any{"results": []any{okResult(nil, nil, nil)}}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	_, err := db.Prepare("select 1").All(ctx)
	close(block)
	if !errors.Is(err, ErrTimeout) || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("deadline: %v", err)
	}

	env, _ := New(Options{URL: "http://127.0.0.1:1", Bindings: map[string]BindingConfig{"cache": {Kind: KindSQLite}}})
	down, _ := env.SQLite("cache")
	if _, err := down.Prepare("select 1").All(context.Background()); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("down: %v", err)
	}
}

func TestSQLiteDirectQueryAPI(t *testing.T) {
	f, srv := newFake(t)
	f.bind("cache", "sqlite")
	var auth string
	f.sqlite = func(_ string, _ map[string]any, h http.Header) (int, any) {
		auth = h.Get("authorization")
		return 200, map[string]any{"results": []any{okResult([]string{"one"}, [][]any{{1}}, nil)}}
	}
	env, err := New(Options{LookupEnv: lookupFrom(map[string]string{
		"OPNGW_BINDINGS": `{"cache": {"kind": "sqlite", "queryUrl": "` + srv.URL + `/v1/sqlite/cache/query", "token": "s3cret"}}`,
	})})
	if err != nil {
		t.Fatal(err)
	}
	db, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Prepare("select 1 as one").First(context.Background()); err != nil {
		t.Fatal(err)
	}
	if auth != "Bearer s3cret" {
		t.Fatalf("authorization %q", auth)
	}
}

func TestSplitStatements(t *testing.T) {
	cases := map[string][]string{
		"":                                       nil,
		" ; ;-- only a comment\n":                nil,
		"select 1; select 2":                     {"select 1", "select 2"},
		`select 'a;b', "c;d", [e;f], ` + "`g;h`": {`select 'a;b', "c;d", [e;f], ` + "`g;h`"},
		"select 'it''s; fine'; select 3":         {"select 'it''s; fine'", "select 3"},
		"do $$ begin; end $$; select 4":          {"do $$ begin; end $$", "select 4"},
		"do $x$ a;b $x$":                         {"do $x$ a;b $x$"},
		"/* a; */ select 5 /* b; */":             {"/* a; */ select 5 /* b; */"},
		"select 'unterminated;":                  {"select 'unterminated;"},
		"select 'ü'; select 'ß'":                 {"select 'ü'", "select 'ß'"},
	}
	for in, want := range cases {
		if got := splitStatements(in); !reflect.DeepEqual(got, want) {
			t.Errorf("%q: got %q, want %q", in, got, want)
		}
	}
}

func TestSQLiteSessionHeaderAndBookmarks(t *testing.T) {
	f, db := sqliteEnv(t)
	var headers []string
	answers := []string{"0000000000000009-0000000000000000", "0000000000000001-0000000000000005", "0000000000000001-0000000000000003", ""}
	primary := true
	f.sqlite = func(_ string, _ map[string]any, h http.Header) (int, any) {
		headers = append(headers, strings.Join(h.Values("x-opngw-session"), ","))
		meta := map[string]any{"changes": 0, "last_row_id": 0, "duration_ms": 1, "served_by_primary": primary}
		answer := map[string]any{"results": []any{okResult(nil, nil, meta)}}
		if b := answers[0]; b != "" {
			answer["bookmark"] = b
		}
		answers = answers[1:]
		primary = !primary
		return 200, answer
	}
	ctx := context.Background()
	// Outside a session: no header, the bookmark is ignored.
	meta, err := db.Prepare("select 1").Run(ctx)
	if err != nil || meta.ServedByPrimary == nil || !*meta.ServedByPrimary {
		t.Fatalf("meta %+v %v", meta, err)
	}
	s := db.WithSession("")
	if s.Bookmark() != "" {
		t.Fatalf("bookmark before a query %q", s.Bookmark())
	}
	// A smaller bookmark does not move the session back; an answer without one keeps it.
	meta, err = s.Prepare("select ?").Bind(1).Run(ctx)
	if err != nil || meta.ServedByPrimary == nil || *meta.ServedByPrimary {
		t.Fatalf("meta %+v %v", meta, err)
	}
	if _, err := s.Batch(ctx, s.Prepare("select 2")); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Prepare("select 3").All(ctx); err != nil {
		t.Fatal(err)
	}
	if s.Bookmark() != "0000000000000001-0000000000000005" {
		t.Fatalf("bookmark %q", s.Bookmark())
	}
	want := []string{"", FirstUnconstrained, "0000000000000001-0000000000000005", "0000000000000001-0000000000000005"}
	if !reflect.DeepEqual(headers, want) {
		t.Fatalf("headers\n got %q\nwant %q", headers, want)
	}
	if db.WithSession(FirstPrimary).initial != FirstPrimary {
		t.Fatal("first-primary")
	}
}

func TestSQLiteSessionFromBookmarkAndOldServers(t *testing.T) {
	f, db := sqliteEnv(t)
	var headers []string
	f.sqlite = func(_ string, _ map[string]any, h http.Header) (int, any) {
		headers = append(headers, h.Get("x-opngw-session"))
		return 200, map[string]any{"results": []any{okResult(nil, nil, nil)}}
	}
	ctx := context.Background()
	s := db.WithSession("00000000000000aa-0000000000000001")
	for i := 0; i < 2; i++ {
		meta, err := s.Prepare("select 1").Run(ctx)
		if err != nil || meta.ServedByPrimary != nil {
			t.Fatalf("meta %+v %v", meta, err)
		}
	}
	if s.Bookmark() != "" || !reflect.DeepEqual(headers, []string{"00000000000000aa-0000000000000001", "00000000000000aa-0000000000000001"}) {
		t.Fatalf("bookmark %q headers %q", s.Bookmark(), headers)
	}
	if _, err := s.Batch(ctx, db.Prepare("select 1")); err != nil {
		t.Fatal(err)
	}
}

func TestSQLiteSessionIsSafeForConcurrentUse(t *testing.T) {
	f, db := sqliteEnv(t)
	var mu sync.Mutex
	n := 0
	f.sqlite = func(string, map[string]any, http.Header) (int, any) {
		mu.Lock()
		n++
		b := fmt.Sprintf("0000000000000000-%016x", n)
		mu.Unlock()
		return 200, map[string]any{"results": []any{okResult(nil, nil, nil)}, "bookmark": b}
	}
	s := db.WithSession(FirstPrimary)
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, _ = s.Prepare("select 1").Run(context.Background())
		}()
	}
	wg.Wait()
	if s.Bookmark() != "0000000000000000-0000000000000014" {
		t.Fatalf("bookmark %q", s.Bookmark())
	}
}
