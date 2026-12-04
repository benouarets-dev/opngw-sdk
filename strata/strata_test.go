package strata

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// A table as generated code declares it (opngw-sdk/integration/testschema has the real
// output of Strata; this package cannot import it).
type note struct {
	ID      int64
	OrgID   string
	Title   string
	Done    bool
	Due     *time.Time
	Tags    []string
	Payload json.RawMessage
}

type noteInsert struct {
	ID      Opt[int64]
	OrgID   Opt[string]
	Title   string
	Done    Opt[bool]
	Due     Opt[*time.Time]
	Tags    Opt[[]string]
	Payload Opt[json.RawMessage]
}

type noteUpdate struct {
	ID      Opt[int64]
	OrgID   Opt[string]
	Title   Opt[string]
	Done    Opt[bool]
	Due     Opt[*time.Time]
	Tags    Opt[[]string]
	Payload Opt[json.RawMessage]
}

var specNotes = Define[note, noteInsert, noteUpdate, int64](
	"notes", "",
	[]ColumnDef{
		{Name: "id", Kind: KindBigint, NotNull: true, PrimaryKey: 1, Identity: true},
		{Name: "org_id", Kind: KindText, NotNull: true, Tenant: "app.tenant_id"},
		{Name: "title", Kind: KindText, NotNull: true},
		{Name: "done", Kind: KindBoolean, NotNull: true, Default: true},
		{Name: "due", Kind: KindTimestamp},
		{Name: "tags", Kind: KindText, Array: true},
		{Name: "payload", Kind: KindJSON},
	},
	func(r *note) []any {
		return []any{&r.ID, &r.OrgID, &r.Title, &r.Done, &r.Due, &r.Tags, &r.Payload}
	},
	func(v *noteInsert) []any {
		return []any{v.ID, v.OrgID, v.Title, v.Done, v.Due, v.Tags, v.Payload}
	},
	func(v *noteUpdate) []any {
		return []any{v.ID, v.OrgID, v.Title, v.Done, v.Due, v.Tags, v.Payload}
	},
	func(k int64) []any {
		return []any{k}
	},
)

var (
	noteID    = NewCol[int64](specNotes.Def(), 0)
	noteTitle = NewCol[string](specNotes.Def(), 2)
	noteDone  = NewCol[bool](specNotes.Def(), 3)
	noteDue   = NewCol[time.Time](specNotes.Def(), 4)
)

// fake records statements and answers queries with canned rows.
type fake struct {
	statements []string
	args       [][]any
	rows       [][]any
	changes    int64
}

func (f *fake) query(_ context.Context, q string, args []any, each func(scan func(dest ...any) error) error) error {
	f.statements = append(f.statements, q)
	f.args = append(f.args, args)
	for _, row := range f.rows {
		err := each(func(dest ...any) error {
			for i, d := range dest {
				switch x := d.(type) {
				case interface{ Scan(any) error }:
					if err := x.Scan(row[i]); err != nil {
						return err
					}
				case *int64:
					*x = row[i].(int64)
				}
			}
			return nil
		})
		if err != nil {
			return err
		}
	}
	return nil
}

func (f *fake) exec(_ context.Context, q string, args []any) (int64, error) {
	f.statements = append(f.statements, q)
	f.args = append(f.args, args)
	return f.changes, nil
}

func fakeDB(d Dialect) (*DB, *fake) {
	f := &fake{}
	return &DB{dialect: d, conn: f}, f
}

func (f *fake) last() (string, []any) {
	return f.statements[len(f.statements)-1], f.args[len(f.args)-1]
}

func TestStatements(t *testing.T) {
	ctx := context.Background()
	db, f := fakeDB(Postgres)
	notes := specNotes.On(db)
	cols := `"id", "org_id", "title", "done", "due", "tags"::text, "payload"`

	_, _ = notes.List(ctx, Where(noteTitle.Like("a%"), Or(noteDone.Eq(true), noteDue.IsNull())), OrderBy(noteDue.Desc(), noteID.Asc()), Limit(10), Offset(20))
	q, args := f.last()
	if q != `SELECT `+cols+` FROM "notes" WHERE ("title" LIKE $1 AND ("done" = $2 OR "due" IS NULL)) ORDER BY "due" DESC, "id" ASC LIMIT 10 OFFSET 20` ||
		!reflect.DeepEqual(args, []any{"a%", true}) {
		t.Fatalf("list: %s %v", q, args)
	}

	f.rows = [][]any{{int64(1), "org", "t", true, nil, "{a,b}", []byte(`{}`)}}
	if _, err := notes.Insert(ctx, noteInsert{OrgID: Some("org"), Title: "t", Tags: Some([]string{"a", "b"})}); err != nil {
		t.Fatal(err)
	}
	q, args = f.last()
	if q != `INSERT INTO "notes" ("org_id", "title", "tags") VALUES ($1, $2, $3) RETURNING `+cols ||
		!reflect.DeepEqual(args, []any{"org", "t", `{"a","b"}`}) {
		t.Fatalf("insert: %s %v", q, args)
	}

	if _, err := notes.Update(ctx, 1, noteUpdate{Title: Some("u"), Due: Null[time.Time]()}); err != nil {
		t.Fatal(err)
	}
	q, args = f.last()
	if q != `UPDATE "notes" SET "title" = $1, "due" = $2 WHERE "id" = $3 RETURNING `+cols || !reflect.DeepEqual(args, []any{"u", nil, int64(1)}) {
		t.Fatalf("update: %s %v", q, args)
	}

	f.changes = 1
	if err := notes.Delete(ctx, 1); err != nil {
		t.Fatal(err)
	}
	if q, _ = f.last(); q != `DELETE FROM "notes" WHERE "id" = $1` {
		t.Fatalf("delete: %s", q)
	}

	_, _ = notes.Count(ctx, Where(noteDone.In(true, false), noteTitle.NotIn()))
	if q, _ = f.last(); q != `SELECT count(*) FROM "notes" WHERE ("done" IN ($1, $2) AND 1 = 1)` {
		t.Fatalf("count: %s", q)
	}

	// SQLite: ? placeholders, booleans as 0/1, timestamps as ISO 8601 text.
	sdb, sf := fakeDB(SQLite)
	due := time.Date(2026, 12, 4, 10, 0, 0, 123_456_789, time.FixedZone("CET", 3600))
	_, _ = specNotes.On(sdb).List(ctx, Where(noteDone.Eq(true), noteDue.Lt(due)), Offset(5))
	q, args = sf.last()
	if q != `SELECT "id", "org_id", "title", "done", "due", "tags", "payload" FROM "notes" WHERE ("done" = ? AND "due" < ?) LIMIT -1 OFFSET 5` ||
		!reflect.DeepEqual(args, []any{int64(1), "2026-12-04T09:00:00.123Z"}) {
		t.Fatalf("sqlite list: %s %#v", q, args)
	}
	if _, err := specNotes.On(sdb).Insert(ctx, noteInsert{OrgID: Some("o"), Title: "t", Tags: Some([]string{"x"})}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("an array on SQLite: %v", err)
	}
}

func TestTenancy(t *testing.T) {
	ctx := context.Background()
	db, f := fakeDB(SQLite)
	f.rows = [][]any{{int64(1), "acme", "t", int64(0), nil, nil, nil}}
	if _, err := specNotes.On(db).Insert(ctx, noteInsert{Title: "t"}); !errors.Is(err, ErrTenant) {
		t.Fatalf("insert without a tenant: %v", err)
	}
	err := db.WithTenant(ctx, "acme", func(db *DB) error {
		notes := specNotes.On(db)
		if _, err := notes.Insert(ctx, noteInsert{Title: "t"}); err != nil {
			return err
		}
		if q, args := f.last(); !strings.HasPrefix(q, `INSERT INTO "notes" ("org_id", "title") VALUES (?, ?)`) || args[0] != "acme" {
			t.Fatalf("insert: %s %v", q, args)
		}
		if _, err := notes.Insert(ctx, noteInsert{Title: "t", OrgID: Some("other")}); !errors.Is(err, ErrTenant) {
			t.Fatalf("insert for another tenant: %v", err)
		}
		if _, err := notes.Update(ctx, 1, noteUpdate{OrgID: Some("other")}); !errors.Is(err, ErrTenant) {
			t.Fatalf("move to another tenant: %v", err)
		}
		_, _ = notes.Get(ctx, 1)
		if q, args := f.last(); !strings.HasSuffix(q, `WHERE ("id" = ? AND "org_id" = ?)`) || !reflect.DeepEqual(args, []any{int64(1), "acme"}) {
			t.Fatalf("get: %s %v", q, args)
		}
		_, _ = notes.DeleteWhere(ctx, All())
		if q, _ := f.last(); q != `DELETE FROM "notes" WHERE (1 = 1 AND "org_id" = ?)` {
			t.Fatalf("delete: %s", q)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range []any{nil, "", 1.5} {
		if err := db.WithTenant(ctx, id, func(*DB) error { return nil }); !errors.Is(err, ErrInvalid) {
			t.Fatalf("tenant %v: %v", id, err)
		}
	}
	if err := db.Transaction(ctx, func(*DB) error { return nil }); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("transaction on the binding: %v", err)
	}
}

func TestPage(t *testing.T) {
	ctx := context.Background()
	db, f := fakeDB(Postgres)
	notes := specNotes.On(db)
	due := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	f.rows = [][]any{
		{int64(1), "o", "a", true, due, nil, nil},
		{int64(9007199254740993), "o", "b", true, due, nil, nil},
		{int64(3), "o", "c", true, due, nil, nil},
	}
	page, err := notes.Page(ctx, "", 2, OrderBy(noteTitle.Desc()))
	if err != nil {
		t.Fatal(err)
	}
	if q, _ := f.last(); !strings.HasSuffix(q, `ORDER BY "title" DESC, "id" ASC LIMIT 3`) {
		t.Fatalf("first page: %s", q)
	}
	if len(page.Rows) != 2 || page.Next == "" {
		t.Fatalf("page = %+v", page)
	}
	f.rows = nil
	if _, err := notes.Page(ctx, page.Next, 2, OrderBy(noteTitle.Desc())); err != nil {
		t.Fatal(err)
	}
	q, args := f.last()
	if !strings.Contains(q, `WHERE ("title" < $1 OR ("title" = $2 AND "id" > $3))`) ||
		!reflect.DeepEqual(args, []any{"b", "b", int64(9007199254740993)}) {
		t.Fatalf("second page: %s %v", q, args)
	}
	for _, c := range []struct {
		cursor string
		opts   []Option
	}{
		{page.Next, []Option{OrderBy(noteTitle.Asc())}},
		{"not a cursor", nil},
		{"", []Option{OrderBy(noteDue.Asc())}},
		{"", []Option{Limit(3)}},
	} {
		if _, err := notes.Page(ctx, c.cursor, 2, c.opts...); !errors.Is(err, ErrInvalid) {
			t.Fatalf("page %q: %v", c.cursor, err)
		}
	}
}

func TestValues(t *testing.T) {
	text := &ColumnDef{Name: "t", Kind: KindText, Array: true}
	in := []string{"a", `q"uo\te`, "x,y", "", "NULL", "{}"}
	lit, err := encode(Postgres, text, in)
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	if err := (&scanner{dialect: Postgres, column: text, dest: &out}).Scan(lit); err != nil || !slices.Equal(out, in) {
		t.Fatalf("round trip of %q: %q %v", lit, out, err)
	}
	for src, want := range map[string][]string{
		`{}`:                      {},
		`{a,b}`:                   {"a", "b"},
		`{"a b", c }`:             {"a b", "c"},
		`[0:1]={x,y}`:             {"x", "y"},
		`{"with \"quote\""}`:      {`with "quote"`},
		`{"2026-01-01 10:00:00"}`: {"2026-01-01 10:00:00"},
	} {
		if err := (&scanner{dialect: Postgres, column: text, dest: &out}).Scan(src); err != nil || !slices.Equal(out, want) {
			t.Fatalf("%s = %q %v", src, out, err)
		}
	}
	for _, bad := range []string{`{a,NULL}`, `{{a}}`, `{"a`, `a,b`} {
		if err := (&scanner{dialect: Postgres, column: text, dest: &out}).Scan(bad); err == nil {
			t.Fatalf("%s scanned", bad)
		}
	}

	var small int32
	integer := &ColumnDef{Name: "i", Kind: KindInteger, NotNull: true}
	if err := (&scanner{column: integer, dest: &small}).Scan("2147483648"); err == nil {
		t.Fatal("int32 overflow scanned")
	}
	if err := (&scanner{column: integer, dest: &small}).Scan(nil); err == nil {
		t.Fatal("NULL scanned into a value")
	}
	var big *int64
	if err := (&scanner{column: &ColumnDef{Kind: KindBigint}, dest: &big}).Scan("9007199254740993"); err != nil || *big != 9007199254740993 {
		t.Fatalf("big = %v %v", big, err)
	}
	var vec []float32
	if err := (&scanner{column: &ColumnDef{Kind: KindVector}, dest: &vec}).Scan([]byte("[1,-2.5,3e-2]")); err != nil || !slices.Equal(vec, []float32{1, -2.5, 0.03}) {
		t.Fatalf("vector = %v %v", vec, err)
	}
	if v, _ := encode(Postgres, &ColumnDef{Kind: KindVector}, []float32{1, -2.5}); v != "[1,-2.5]" {
		t.Fatalf("vector = %v", v)
	}
	var b bool
	for src, want := range map[any]bool{int64(1): true, "t": true, "false": false, true: true} {
		if err := (&scanner{column: &ColumnDef{Kind: KindBoolean}, dest: &b}).Scan(src); err != nil || b != want {
			t.Fatalf("bool %v = %v %v", src, b, err)
		}
	}
	var ts time.Time
	for _, src := range []any{"2026-12-04T10:00:00.5Z", "2026-12-04 11:00:00.5+01", "2026-12-04 10:00:00.5", time.Date(2026, 12, 4, 11, 0, 0, 500_000_000, time.FixedZone("", 3600))} {
		if err := (&scanner{column: &ColumnDef{Kind: KindTimestamp}, dest: &ts}).Scan(src); err != nil ||
			!ts.Equal(time.Date(2026, 12, 4, 10, 0, 0, 500_000_000, time.UTC)) || ts.Location() != time.UTC {
			t.Fatalf("timestamp %v = %v %v", src, ts, err)
		}
	}
	type mood string
	var m *mood
	if err := (&scanner{column: &ColumnDef{Kind: KindPgEnum}, dest: &m}).Scan([]byte("happy")); err != nil || *m != "happy" {
		t.Fatalf("enum = %v %v", m, err)
	}
	if _, err := encode(SQLite, &ColumnDef{Kind: KindJSON}, json.RawMessage(`{oops`)); !errors.Is(err, ErrInvalid) {
		t.Fatalf("invalid JSON: %v", err)
	}
	if _, err := encode(SQLite, &ColumnDef{Kind: KindInteger}, "x"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("text for an integer: %v", err)
	}
	if id := randomUUID(); len(id) != 36 || id[14] != '4' {
		t.Fatalf("uuid %s", id)
	}
}

func TestDefinePanics(t *testing.T) {
	for name, columns := range map[string][]ColumnDef{
		"gap in the key":  {{Name: "a", PrimaryKey: 2}},
		"two tenants":     {{Name: "a", Tenant: "x"}, {Name: "b", Tenant: "x"}},
		"key without key": {{Name: "a"}},
	} {
		func() {
			defer func() {
				if recover() == nil {
					t.Errorf("%s: no panic", name)
				}
			}()
			key := func(int64) []any { return nil }
			Define[note, noteInsert, noteUpdate, int64]("t", "", columns, nil, nil, nil, key)
		}()
	}
}

// The SQLite binding of the SDK: parameters and results over the database node's query API.
func TestSQLiteBinding(t *testing.T) {
	var got []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got, _ = io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"results":[{"columns":["id","org_id","title","done","due","tags","payload"],`+
			`"rows":[["9223372036854775807","o","t",1,"2026-12-04T10:00:00.000Z",null,"{\"a\":1}"]],`+
			`"meta":{"changes":1,"last_row_id":1,"duration_ms":0.1}}]}`)
	}))
	defer server.Close()
	env, err := opngw.New(opngw.Options{
		Bindings:  map[string]opngw.BindingConfig{"cache": {Kind: opngw.KindSQLite, QueryURL: server.URL, Token: "t"}},
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	binding, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	db := NewSQLite(binding)
	n, err := specNotes.On(db).Insert(context.Background(), noteInsert{OrgID: Some("o"), Title: "t", Done: Some(true)})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(got), `"params":["o","t",1]`) {
		t.Fatalf("sent %s", got)
	}
	if n.ID != 9223372036854775807 || !n.Done || !n.Due.Equal(time.Date(2026, 12, 4, 10, 0, 0, 0, time.UTC)) || n.Tags != nil || string(n.Payload) != `{"a":1}` {
		t.Fatalf("row = %+v", n)
	}
}
