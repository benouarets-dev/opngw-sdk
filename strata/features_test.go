package strata

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"regexp"
	"strings"
	"testing"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// Labels of notes, many-to-many through noteLabels; both scoped to the tenant.
type label struct {
	ID    int64
	OrgID string
	Name  string
}

type labelInsert struct {
	ID    Opt[int64]
	OrgID Opt[string]
	Name  string
}

type labelUpdate struct {
	ID    Opt[int64]
	OrgID Opt[string]
	Name  Opt[string]
}

var specLabels = Define[label, labelInsert, labelUpdate, int64](
	"labels", "",
	[]ColumnDef{
		{Name: "id", Kind: KindBigint, NotNull: true, PrimaryKey: 1, Identity: true},
		{Name: "org_id", Kind: KindText, NotNull: true, Tenant: "app.tenant_id"},
		{Name: "name", Kind: KindText, NotNull: true},
	},
	func(r *label) []any { return []any{&r.ID, &r.OrgID, &r.Name} },
	func(v *labelInsert) []any { return []any{v.ID, v.OrgID, v.Name} },
	func(v *labelUpdate) []any { return []any{v.ID, v.OrgID, v.Name} },
	func(k int64) []any { return []any{k} },
)

var specNoteLabels = Define[struct{}, struct{}, struct{}, NoKey](
	"note_labels", "",
	[]ColumnDef{
		{Name: "note_id", Kind: KindBigint, NotNull: true},
		{Name: "label_id", Kind: KindBigint, NotNull: true},
		{Name: "org_id", Kind: KindText, NotNull: true, Tenant: "app.tenant_id"},
	},
	func(*struct{}) []any { return nil },
	func(*struct{}) []any { return nil },
	func(*struct{}) []any { return nil },
	nil,
)

var (
	labelName   = NewCol[string](specLabels.Def(), 2)
	labelsOnID  = NewTarget[label, labelUpdate](specLabels.Def(), 0)
	noteLabelRe = NewMany(
		RelThrough("labels", specNotes.Def(), 0, specNoteLabels.Def(), 0, 1, specLabels.Def(), 0),
		specLabels,
		func(n *noteWithLabels) *[]label { return &n.Labels },
	)
)

type noteWithLabels struct {
	note
	Labels []label
}

func TestUpsertStatements(t *testing.T) {
	ctx := context.Background()
	db, f := fakeDB(Postgres)
	labels := specLabels.On(db)
	_, err := labels.Upsert(ctx, labelInsert{OrgID: Some("o"), Name: "n"}, labelsOnID.DoUpdate(noteTitle))
	wantInvalid(t, err)
	f.rows = [][]any{{int64(1), "o", "n"}}
	scoped := *db
	scoped.tenant = &tenantScope{id: "o"} // WithTenant on PostgreSQL needs a real transaction
	_, err = specLabels.On(&scoped).Upsert(ctx, labelInsert{ID: Some(int64(1)), Name: "n"}, labelsOnID.DoUpdate().Where(labelName.Ne("keep")))
	if err != nil {
		t.Fatal(err)
	}
	q, args := f.last()
	want := `INSERT INTO "labels" ("id", "org_id", "name") VALUES ($1, $2, $3) ON CONFLICT ("id") DO UPDATE SET "org_id" = excluded."org_id", "name" = excluded."name" WHERE ("labels"."name" <> $4 AND "labels"."org_id" = $5) RETURNING "id", "org_id", "name"`
	if q != want || !reflect.DeepEqual(args, []any{int64(1), "o", "n", "keep", "o"}) {
		t.Fatalf("upsert:\n%s\n%v", q, args)
	}
	f.rows = nil
	_, err = labels.Upsert(ctx, labelInsert{OrgID: Some("o"), Name: "n"}, labelsOnID.DoNothing())
	if !errors.Is(err, ErrConflict) {
		t.Fatalf("do nothing: %v", err)
	}
	if q, _ = f.last(); !strings.Contains(q, `ON CONFLICT ("id") DO NOTHING RETURNING`) {
		t.Fatalf("do nothing: %s", q)
	}
	_, err = specNotes.On(db).Upsert(ctx, noteInsert{Title: "x", OrgID: Some("o")}, NewTarget[note, noteUpdate](specLabels.Def(), 0).DoNothing())
	wantInvalid(t, err)
}

func wantInvalid(t *testing.T, err error) {
	t.Helper()
	if !errors.Is(err, ErrInvalid) {
		t.Fatalf("err = %v, want ErrInvalid", err)
	}
}

func TestRelationAndJoinStatements(t *testing.T) {
	ctx := context.Background()
	db, f := fakeDB(SQLite)
	err := db.WithTenant(ctx, "o", func(db *DB) error {
		f.rows = [][]any{{int64(7), "o", "red", int64(2)}}
		load := noteLabelRe.load
		rows, keys, err := load(ctx, db, collect([]Option{OrderBy(labelName.Asc()), Limit(2)}), []any{int64(1), int64(2)})
		if err != nil {
			return err
		}
		if len(rows) != 1 || rows[0].Name != "red" || keys[0] != "2" {
			t.Fatalf("loaded %+v %v", rows, keys)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	q, args := f.last()
	want := `SELECT "__strata_c0", "__strata_c1", "__strata_c2", "__strata_parent" FROM (SELECT "labels"."id" AS "__strata_c0", "labels"."org_id" AS "__strata_c1", "labels"."name" AS "__strata_c2", "note_labels"."note_id" AS "__strata_parent", ROW_NUMBER() OVER (PARTITION BY "note_labels"."note_id" ORDER BY "labels"."name" ASC) AS "__strata_rn" FROM "labels" INNER JOIN "note_labels" ON ("note_labels"."label_id" = "labels"."id" AND "note_labels"."org_id" = ?) WHERE ("labels"."org_id" = ? AND "note_labels"."note_id" IN (?, ?))) AS "__strata_sub" WHERE "__strata_rn" > 0 AND "__strata_rn" <= 2 ORDER BY "__strata_rn"`
	if q != want || !reflect.DeepEqual(args, []any{"o", "o", int64(1), int64(2)}) {
		t.Fatalf("relation:\n%s\n%v", q, args)
	}

	type row struct {
		Title string
		Label *string
	}
	f.rows = [][]any{{"t", nil}}
	err = db.WithTenant(ctx, "o", func(db *DB) error {
		rows, err := Select(ctx, From(specNotes.On(db)).LeftJoinRel(noteLabelRe), func(r *row) []Field {
			return []Field{noteTitle.Into(&r.Title), labelName.IntoPtr(&r.Label)}
		}, Where(noteDone.Eq(true)), OrderBy(labelName.Asc()), Limit(5))
		if err != nil || len(rows) != 1 || rows[0].Title != "t" || rows[0].Label != nil {
			t.Fatalf("select = %+v %v", rows, err)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	q, _ = f.last()
	want = `SELECT "notes"."title", "labels"."name" FROM "notes" LEFT JOIN "note_labels" ON ("note_labels"."note_id" = "notes"."id" AND "note_labels"."org_id" = ?) LEFT JOIN "labels" ON ("labels"."id" = "note_labels"."label_id" AND "labels"."org_id" = ?) WHERE ("notes"."done" = ? AND "notes"."org_id" = ?) ORDER BY "labels"."name" ASC LIMIT 5`
	if q != want {
		t.Fatalf("select:\n%s", q)
	}
	_, err = Select(ctx, From(specNotes.On(db)).Join(specNotes.On(db), noteID.EqCol(noteID)), func(r *row) []Field { return nil })
	wantInvalid(t, err)
}

func TestGenerators(t *testing.T) {
	at := time.UnixMilli(1469918176385)
	if id := ULID(at); !strings.HasPrefix(id, "01ARYZ6S41") || len(id) != 26 {
		t.Fatalf("ulid = %s", id)
	}
	if !regexp.MustCompile(`^017f22e2-79b0-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`).MatchString(UUIDv7(time.UnixMilli(0x017f22e279b0))) {
		t.Fatal("uuidv7")
	}
	if !regexp.MustCompile(`^[A-Za-z0-9_-]{21}$`).MatchString(NanoID()) {
		t.Fatal("nanoid")
	}
	if _, err := Generator("bogus").Generate(); !errors.Is(err, ErrInvalid) {
		t.Fatal(err)
	}
}

func TestBatchOnTheBinding(t *testing.T) {
	var got []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got, _ = io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"results":[`+
			`{"columns":["id","org_id","title","done","due","tags","payload"],"rows":[[1,"o","t",0,null,null,null]],"meta":{"changes":1,"last_row_id":1,"duration_ms":0}},`+
			`{"columns":[],"rows":[],"meta":{"changes":0,"last_row_id":1,"duration_ms":0}},`+
			`{"columns":["count(*)"],"rows":[[1]],"meta":{"changes":0,"last_row_id":1,"duration_ms":0}}]}`)
	}))
	defer server.Close()
	env, err := opngw.New(opngw.Options{
		Bindings:  map[string]opngw.BindingConfig{"cache": {Kind: opngw.KindSQLite, QueryURL: server.URL, Token: "t"}},
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	binding, _ := env.SQLite("cache")
	db := NewSQLite(binding)
	b := db.Batch()
	notes := specNotes.On(db).In(b)
	ins := notes.Insert(noteInsert{OrgID: Some("o"), Title: "t"})
	del := notes.Delete(5)
	n := notes.Count()
	if err := b.Run(context.Background()); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(got), `"batch":[`) || strings.Count(string(got), `"sql"`) != 3 {
		t.Fatalf("sent %s", got)
	}
	if r, err := ins.Get(); err != nil || r.Title != "t" {
		t.Fatalf("insert = %+v %v", r, err)
	}
	if _, err := del.Get(); !errors.Is(err, ErrNotFound) {
		t.Fatalf("delete = %v", err)
	}
	if c, err := n.Get(); err != nil || c != 1 {
		t.Fatalf("count = %d %v", c, err)
	}
	other := specNotes.On(&DB{dialect: SQLite, conn: &fake{}})
	b = db.Batch()
	other.In(b).Count()
	wantInvalid(t, b.Run(context.Background()))
}
