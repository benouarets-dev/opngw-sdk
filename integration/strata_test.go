package integration

// The Go code Strata generates (testschema, a copy of opngw-strata's golden file
// test/golden/go/strata_gen.go) against real databases:
//
//   - SQLite through database/sql (modernc.org/sqlite): always;
//   - SQLite through the SDK's SQLite binding and a real database node: TestContractStrata,
//     with OPNGW_SDK_TEST_RPC_URL (opngw-agent's test server, see contract_test.go);
//   - PostgreSQL through the SDK's PostgreSQL binding and pgx, as a role without superuser
//     rights so the row-level security of Strata's migrations applies: with
//     OPNGW_SDK_TEST_PG_URL.
//
// The tables come from testschema/testdata/{sqlite,postgres}.sql, the migrations Strata
// generates for the same schema.

import (
	"bytes"
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	_ "github.com/jackc/pgx/v5/stdlib"
	_ "modernc.org/sqlite"

	opngw "github.com/benouarets-dev/opngw-sdk"
	"github.com/benouarets-dev/opngw-sdk/integration/testschema"
	"github.com/benouarets-dev/opngw-sdk/strata"
)

// statements reads a migration Strata generated: statements separated by -- strata:break.
func statements(t *testing.T, name string) []string {
	t.Helper()
	text, err := os.ReadFile(filepath.Join("testschema", "testdata", name))
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	for _, part := range strings.Split(string(text), "\n-- strata:break\n") {
		part = strings.TrimSuffix(strings.TrimSpace(part), ";")
		if part != "" {
			out = append(out, part)
		}
	}
	return out
}

func apply(t *testing.T, ctx context.Context, db *strata.DB, file string) {
	t.Helper()
	for _, s := range statements(t, file) {
		if _, err := db.Exec(ctx, s); err != nil {
			t.Fatalf("%s: %v", s, err)
		}
	}
}

func ptr[T any](v T) *T { return &v }

// must(f())(t) is the result of f, or a fatal error.
func must[T any](v T, err error) func(t *testing.T) T {
	return func(t *testing.T) T {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
}

func wantErr(t *testing.T, err, target error) {
	t.Helper()
	if !errors.Is(err, target) {
		t.Fatalf("err = %v, want %v", err, target)
	}
}

// ms is a time as both dialects keep it (SQLite: milliseconds).
func ms(t time.Time) time.Time { return t.UTC().Truncate(time.Millisecond) }

type flavor struct {
	dialect strata.Dialect
	// interactive: the database has interactive transactions (not the SQLite binding).
	interactive bool
	// rls: tenant tables are invisible outside WithTenant (PostgreSQL as an application role).
	rls bool
}

// exercise runs the generated queries on db, whose tables were just created.
func exercise(t *testing.T, ctx context.Context, db *strata.DB, f flavor) {
	q := testschema.New(db)
	c := testschema.Customers

	t.Run("insert with defaults", func(t *testing.T) {
		before := time.Now().Add(-time.Minute)
		ada := must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: "Ada", Ref: "r-ada"}))(t)
		if ada.ID <= 0 || ada.Tier != testschema.CustomerTierFree || !ada.Active || ada.Balance != 0 ||
			ada.Email != nil || ada.DeletedAt != nil || ada.Score != nil || ada.Settings != nil || ada.Avatar != nil {
			t.Fatalf("ada = %+v", ada)
		}
		if ada.CreatedAt.Before(before) || ada.CreatedAt.Location() != time.UTC {
			t.Fatalf("created at %v", ada.CreatedAt)
		}
		got := must(q.Customers.Get(ctx, ada.ID))(t)
		if !equalJSON(t, got, ada) {
			t.Fatalf("get = %+v, insert returned %+v", got, ada)
		}
	})

	big := int64(9007199254740993) // 2^53 + 1: not a float64
	deleted := ms(time.Date(2026, 12, 4, 10, 11, 12, 345_000_000, time.UTC))
	var grace *testschema.Customer
	t.Run("insert every type", func(t *testing.T) {
		grace = must(q.Customers.Insert(ctx, testschema.CustomerInsert{
			Name:      "Grace",
			Ref:       "r-grace",
			Email:     strata.Some(ptr("grace@example.com")),
			Tier:      strata.Some(testschema.CustomerTierEnterprisePlus),
			DeletedAt: strata.Some(&deleted),
			Active:    strata.Some(false),
			Balance:   strata.Some(big),
			Score:     strata.Some(ptr(2.5)),
			Settings:  strata.Some(json.RawMessage(`{"theme":"dark","n":[1,2]}`)),
			Avatar:    strata.Some([]byte{0, 1, 255}),
		}))(t)
		g := grace
		if *g.Email != "grace@example.com" || g.Tier != testschema.CustomerTierEnterprisePlus ||
			!g.DeletedAt.Equal(deleted) || g.Active || g.Balance != big || *g.Score != 2.5 ||
			!bytes.Equal(g.Avatar, []byte{0, 1, 255}) {
			t.Fatalf("grace = %+v", g)
		}
		var settings map[string]any
		if err := json.Unmarshal(g.Settings, &settings); err != nil || settings["theme"] != "dark" {
			t.Fatalf("settings = %s", g.Settings)
		}
	})

	if f.dialect == strata.SQLite {
		t.Run("stored as Strata's TypeScript runtime stores it", func(t *testing.T) {
			var created, deletedText string
			var active, balance int64
			err := db.Query(ctx, "SELECT created_at, deleted_at, active, balance FROM customers WHERE id = ?", []any{grace.ID},
				func(scan func(...any) error) error { return scan(&created, &deletedText, &active, &balance) })
			if err != nil {
				t.Fatal(err)
			}
			iso := regexp.MustCompile(`^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$`)
			if !iso.MatchString(created) || deletedText != "2026-12-04T10:11:12.345Z" || active != 0 || balance != big {
				t.Fatalf("stored %q %q %d %d", created, deletedText, active, balance)
			}
			// A row as the TypeScript side writes it reads back.
			if _, err := db.Exec(ctx, "INSERT INTO customers (name, ref, created_at, active, settings) VALUES ('Ts', 'r-ts', '2026-01-02T03:04:05.678Z', 1, '[1,2]')"); err != nil {
				t.Fatal(err)
			}
			ts := must(q.Customers.First(ctx, strata.Where(c.Ref.Eq("r-ts"))))(t)
			if !ts.CreatedAt.Equal(time.Date(2026, 1, 2, 3, 4, 5, 678_000_000, time.UTC)) || !ts.Active || string(ts.Settings) != "[1,2]" {
				t.Fatalf("ts = %+v", ts)
			}
			must(q.Customers.DeleteWhere(ctx, c.Ref.Eq("r-ts")))(t)
		})
	}

	t.Run("get, first and not found", func(t *testing.T) {
		_, err := q.Customers.Get(ctx, 999999)
		wantErr(t, err, strata.ErrNotFound)
		_, err = q.Customers.First(ctx, strata.Where(c.Name.Eq("Nobody")))
		wantErr(t, err, strata.ErrNotFound)
		g := must(q.Customers.First(ctx, strata.Where(c.Balance.Gt(big-1), c.Balance.Lt(big+1))))(t)
		if g.ID != grace.ID {
			t.Fatalf("first = %+v", g)
		}
	})

	t.Run("list with filters, ordering and limits", func(t *testing.T) {
		names := func(rows []testschema.Customer) []string {
			var out []string
			for _, r := range rows {
				out = append(out, r.Name)
			}
			return out
		}
		check := func(want []string, opts ...strata.Option) {
			t.Helper()
			rows := must(q.Customers.List(ctx, opts...))(t)
			if got := names(rows); !slices.Equal(got, want) {
				t.Fatalf("list = %v, want %v", got, want)
			}
		}
		asc := strata.OrderBy(c.Name.Asc())
		check([]string{"Ada", "Grace"}, asc)
		check([]string{"Grace", "Ada"}, strata.OrderBy(c.Name.Desc()))
		check([]string{"Grace"}, strata.Where(c.Tier.Eq(testschema.CustomerTierEnterprisePlus)))
		check([]string{"Ada"}, strata.Where(c.DeletedAt.IsNull()))
		check([]string{"Grace"}, strata.Where(c.DeletedAt.IsNotNull(), c.Active.Eq(false)))
		check([]string{"Ada", "Grace"}, strata.Where(c.Tier.In(testschema.CustomerTierFree, testschema.CustomerTierEnterprisePlus)), asc)
		check(nil, strata.Where(c.Tier.In()))
		check([]string{"Ada", "Grace"}, strata.Where(c.Tier.NotIn()), asc)
		check([]string{"Grace"}, strata.Where(c.Email.Like("%@example.com")))
		check([]string{"Ada", "Grace"}, strata.Where(strata.Or(c.Name.Eq("Ada"), strata.Not(c.Active.Eq(true)))), asc)
		check([]string{"Ada"}, asc, strata.Limit(1))
		check([]string{"Grace"}, asc, strata.Offset(1))
		check([]string{"Grace"}, strata.Where(c.DeletedAt.Ge(deleted), c.DeletedAt.Le(deleted)))
		if n := must(q.Customers.Count(ctx))(t); n != 2 {
			t.Fatalf("count = %d", n)
		}
		if n := must(q.Customers.Count(ctx, strata.Where(c.Active.Eq(true))))(t); n != 1 {
			t.Fatalf("count active = %d", n)
		}
		_, err := q.Customers.List(ctx, strata.Where(testschema.Projects.Name.Eq("x")))
		wantErr(t, err, strata.ErrInvalid)
	})

	t.Run("update", func(t *testing.T) {
		g := must(q.Customers.Update(ctx, grace.ID, testschema.CustomerUpdate{
			Name:      strata.Some("Grace H."),
			DeletedAt: strata.Null[time.Time](),
			Settings:  strata.Some[json.RawMessage](nil),
		}))(t)
		if g.Name != "Grace H." || g.DeletedAt != nil || g.Settings != nil || g.Balance != big {
			t.Fatalf("updated = %+v", g)
		}
		same := must(q.Customers.Update(ctx, grace.ID, testschema.CustomerUpdate{}))(t)
		if same.Name != "Grace H." {
			t.Fatalf("empty update = %+v", same)
		}
		_, err := q.Customers.Update(ctx, 999999, testschema.CustomerUpdate{Name: strata.Some("x")})
		wantErr(t, err, strata.ErrNotFound)
		n := must(q.Customers.UpdateWhere(ctx, testschema.CustomerUpdate{Active: strata.Some(true)}, c.Active.Eq(false)))(t)
		if n != 1 {
			t.Fatalf("update where = %d", n)
		}
		_, err = q.Customers.UpdateWhere(ctx, testschema.CustomerUpdate{Active: strata.Some(true)})
		wantErr(t, err, strata.ErrInvalid)
	})

	t.Run("cursor pagination", func(t *testing.T) {
		for _, n := range []string{"C", "D", "E", "F", "G"} {
			must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: n, Ref: "r-" + n, Balance: strata.Some(int64(len(n)))}))(t)
		}
		order := strata.OrderBy(c.Balance.Desc(), c.Name.Asc())
		all := must(q.Customers.List(ctx, order, strata.OrderBy(c.ID.Asc())))(t)
		var paged []testschema.Customer
		cursor := ""
		for pages := 0; ; pages++ {
			if pages > 10 {
				t.Fatal("too many pages")
			}
			page := must(q.Customers.Page(ctx, cursor, 2, order))(t)
			paged = append(paged, page.Rows...)
			if page.Next == "" {
				break
			}
			cursor = page.Next
		}
		if len(paged) != 7 || !equalJSON(t, paged, all) {
			t.Fatalf("pages = %d rows, list = %d rows", len(paged), len(all))
		}
		// Rows inserted while paging do not shift the pages.
		first := must(q.Customers.Page(ctx, "", 3, strata.OrderBy(c.CreatedAt.Asc())))(t)
		must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: "A0", Ref: "r-a0", CreatedAt: strata.Some(time.Unix(0, 0))}))(t)
		second := must(q.Customers.Page(ctx, first.Next, 3, strata.OrderBy(c.CreatedAt.Asc())))(t)
		for _, r := range second.Rows {
			if r.Name == "A0" || slices.ContainsFunc(first.Rows, func(x testschema.Customer) bool { return x.ID == r.ID }) {
				t.Fatalf("second page holds %s", r.Name)
			}
		}
		_, err := q.Customers.Page(ctx, first.Next, 3, strata.OrderBy(c.Name.Asc()))
		wantErr(t, err, strata.ErrInvalid)
		_, err = q.Customers.Page(ctx, "", 3, strata.OrderBy(c.DeletedAt.Asc()))
		wantErr(t, err, strata.ErrInvalid)
		must(q.Customers.DeleteWhere(ctx, c.Name.Eq("A0")))(t)
	})

	t.Run("composite keys and tables without a key", func(t *testing.T) {
		ok := testschema.OrderItemKey{OrderID: grace.ID, Line: 1}
		item := must(q.OrderItems.Insert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 1, Note: strata.Some(ptr("gift"))}))(t)
		if item.Qty != 1 || *item.Note != "gift" {
			t.Fatalf("item = %+v", item)
		}
		item = must(q.OrderItems.Update(ctx, ok, testschema.OrderItemUpdate{Qty: strata.Some[int32](3)}))(t)
		if item.Qty != 3 {
			t.Fatalf("item = %+v", item)
		}
		if got := must(q.OrderItems.Get(ctx, ok))(t); got.Qty != 3 {
			t.Fatalf("get = %+v", got)
		}
		if err := q.OrderItems.Delete(ctx, ok); err != nil {
			t.Fatal(err)
		}
		wantErr(t, q.OrderItems.Delete(ctx, ok), strata.ErrNotFound)

		at := ms(time.Now())
		ev := must(q.Events.Insert(ctx, testschema.EventInsert{Name: "boot", At: at}))(t)
		if ev.Name != "boot" || !ev.At.Equal(at) {
			t.Fatalf("event = %+v", ev)
		}
		_, err := q.Events.Get(ctx, strata.NoKey{})
		wantErr(t, err, strata.ErrNoPrimaryKey)
		_, err = q.Events.DeleteWhere(ctx)
		wantErr(t, err, strata.ErrInvalid)
		if n := must(q.Events.DeleteWhere(ctx, strata.All()))(t); n != 1 {
			t.Fatalf("deleted %d events", n)
		}
	})

	t.Run("tenancy", func(t *testing.T) {
		p := testschema.Projects
		_, err := q.Projects.Insert(ctx, testschema.ProjectInsert{Name: "orphan"})
		wantErr(t, err, strata.ErrTenant)
		var p7, p8 *testschema.Project
		err = q.WithTenant(ctx, int64(7), func(q *testschema.Queries) error {
			p7 = must(q.Projects.Insert(ctx, testschema.ProjectInsert{Name: "seven"}))(t)
			_, err := q.Projects.Insert(ctx, testschema.ProjectInsert{Name: "spy", OrgID: strata.Some(int64(8))})
			wantErr(t, err, strata.ErrTenant)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		if p7.OrgID != 7 || len(p7.ID) != 36 {
			t.Fatalf("p7 = %+v", p7)
		}
		err = q.WithTenant(ctx, "8", func(q *testschema.Queries) error {
			p8 = must(q.Projects.Insert(ctx, testschema.ProjectInsert{Name: "eight", APIURL: strata.Some(ptr("https://8.example"))}))(t)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		err = q.WithTenant(ctx, 7, func(q *testschema.Queries) error {
			rows := must(q.Projects.List(ctx))(t)
			if len(rows) != 1 || rows[0].ID != p7.ID {
				t.Fatalf("tenant 7 sees %+v", rows)
			}
			if n := must(q.Projects.Count(ctx))(t); n != 1 {
				t.Fatalf("tenant 7 counts %d", n)
			}
			_, err := q.Projects.Get(ctx, p8.ID)
			wantErr(t, err, strata.ErrNotFound)
			_, err = q.Projects.Update(ctx, p8.ID, testschema.ProjectUpdate{Name: strata.Some("stolen")})
			wantErr(t, err, strata.ErrNotFound)
			wantErr(t, q.Projects.Delete(ctx, p8.ID), strata.ErrNotFound)
			_, err = q.Projects.Update(ctx, p7.ID, testschema.ProjectUpdate{OrgID: strata.Some(int64(8))})
			wantErr(t, err, strata.ErrTenant)
			if n := must(q.Projects.UpdateWhere(ctx, testschema.ProjectUpdate{Name: strata.Some("Seven")}, strata.All()))(t); n != 1 {
				t.Fatalf("tenant 7 updated %d rows", n)
			}
			if f.rls {
				// Row-level security on its own, without the runtime's filter.
				var n int64
				err := q.DB().Query(ctx, "SELECT count(*) FROM projects", nil, func(scan func(...any) error) error { return scan(&n) })
				if err != nil || n != 1 {
					t.Fatalf("row-level security lets tenant 7 see %d projects (%v)", n, err)
				}
			}
			// Tables without a tenant column are not filtered.
			if n := must(q.Customers.Count(ctx))(t); n == 0 {
				t.Fatal("customers are hidden inside WithTenant")
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		outside := must(q.Projects.Count(ctx))(t)
		if (f.rls && outside != 0) || (!f.rls && outside != 2) {
			t.Fatalf("outside WithTenant: %d projects", outside)
		}
		huge := int64(9007199254740993)
		err = q.WithTenant(ctx, huge, func(q *testschema.Queries) error {
			p := must(q.Projects.Insert(ctx, testschema.ProjectInsert{Name: "huge"}))(t)
			got := must(q.Projects.First(ctx, strata.Where(testschema.Projects.Name.Eq("huge"))))(t)
			if p.OrgID != huge || got.OrgID != huge {
				t.Fatalf("huge tenant = %d / %d", p.OrgID, got.OrgID)
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		err = q.WithTenant(ctx, 8, func(q *testschema.Queries) error {
			n := must(q.Projects.DeleteWhere(ctx, p.Name.Ne("")))(t)
			if n != 1 {
				t.Fatalf("tenant 8 deleted %d", n)
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		wantErr(t, q.WithTenant(ctx, nil, func(*testschema.Queries) error { return nil }), strata.ErrInvalid)
	})

	t.Run("transactions", func(t *testing.T) {
		boom := errors.New("boom")
		err := q.Transaction(ctx, func(q *testschema.Queries) error {
			must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: "Rolled back", Ref: "r-rb"}))(t)
			return boom
		})
		if !f.interactive {
			wantErr(t, err, strata.ErrUnsupported)
			return
		}
		wantErr(t, err, boom)
		if _, err := q.Customers.First(ctx, strata.Where(c.Ref.Eq("r-rb"))); !errors.Is(err, strata.ErrNotFound) {
			t.Fatalf("the rolled back row is there: %v", err)
		}
		err = q.Transaction(ctx, func(q *testschema.Queries) error {
			must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: "Kept", Ref: "r-kept"}))(t)
			// A savepoint: its rollback keeps the outer insert.
			inner := q.Transaction(ctx, func(q *testschema.Queries) error {
				must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: "Inner", Ref: "r-inner"}))(t)
				return boom
			})
			wantErr(t, inner, boom)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		if n := must(q.Customers.Count(ctx, strata.Where(c.Ref.In("r-kept", "r-inner"))))(t); n != 1 {
			t.Fatalf("after the savepoint: %d rows", n)
		}
	})

	if f.dialect != strata.Postgres {
		t.Run("PostgreSQL-only tables are refused", func(t *testing.T) {
			_, err := q.Documents.List(ctx)
			wantErr(t, err, strata.ErrUnsupported)
		})
		return
	}

	t.Run("PostgreSQL types", func(t *testing.T) {
		d := testschema.Documents
		at := ms(time.Date(2026, 3, 4, 5, 6, 7, 890_000_000, time.UTC))
		tags := []string{"a", `quote " and \ backslash`, "comma,brace{}", "", "NULL"}
		doc := must(q.Documents.Insert(ctx, testschema.DocumentInsert{
			Tags:      tags,
			Scores:    strata.Some([]int32{1, -2, 2147483647}),
			Embedding: strata.Some([]float32{0.5, 1, -2.25}),
			Mood:      testschema.MoodSoSo,
			Moods:     strata.Some([]testschema.Mood{testschema.MoodHappy, testschema.MoodSad}),
			At:        strata.Some(&at),
		}))(t)
		if len(doc.UID) != 36 || !slices.Equal(doc.Tags, tags) || !slices.Equal(doc.Scores, []int32{1, -2, 2147483647}) ||
			!slices.Equal(doc.Embedding, []float32{0.5, 1, -2.25}) || doc.Mood != testschema.MoodSoSo ||
			!slices.Equal(doc.Moods, []testschema.Mood{testschema.MoodHappy, testschema.MoodSad}) ||
			string(doc.Meta) != "{}" || !doc.At.Equal(at) {
			t.Fatalf("doc = %+v", doc)
		}
		got := must(q.Documents.First(ctx, strata.Where(d.Mood.Eq(testschema.MoodSoSo), d.Tags.Eq(tags))))(t)
		if !equalJSON(t, got, doc) {
			t.Fatalf("first = %+v", got)
		}
		doc = must(q.Documents.Update(ctx, doc.ID, testschema.DocumentUpdate{
			Tags:      strata.Some([]string{}),
			Scores:    strata.Some[[]int32](nil),
			Embedding: strata.Some[[]float32](nil),
			Meta:      strata.Some(json.RawMessage(`{"k": [true, null]}`)),
		}))(t)
		if doc.Tags == nil || len(doc.Tags) != 0 || doc.Scores != nil || doc.Embedding != nil || string(doc.Meta) != `{"k": [true, null]}` {
			t.Fatalf("updated doc = %+v", doc)
		}
	})
}

func equalJSON(t *testing.T, a, b any) bool {
	t.Helper()
	x, err := json.Marshal(a)
	if err != nil {
		t.Fatal(err)
	}
	y, err := json.Marshal(b)
	if err != nil {
		t.Fatal(err)
	}
	return bytes.Equal(x, y)
}

func TestStrataSQLite(t *testing.T) {
	ctx := context.Background()
	sqlDB, err := sql.Open("sqlite", "file:"+filepath.Join(t.TempDir(), "strata.db")+"?_pragma=foreign_keys(1)")
	if err != nil {
		t.Fatal(err)
	}
	defer sqlDB.Close()
	db := strata.NewSQL(sqlDB, strata.SQLite)
	apply(t, ctx, db, "sqlite.sql")
	exercise(t, ctx, db, flavor{dialect: strata.SQLite, interactive: true})
}

// TestContractStrata runs on the SQLite binding of the contract server ("cache", a real
// database node), so through the bindings RPC: big integers as strings, blobs as base64.
func TestContractStrata(t *testing.T) {
	ctx := context.Background()
	env := contractEnv(t, nil)
	binding, err := env.SQLite("cache")
	if err != nil {
		t.Fatal(err)
	}
	db := strata.NewSQLite(binding)
	drop := func() {
		for _, table := range []string{"order_items", "projects", "events", "customers"} {
			if _, err := db.Exec(ctx, "DROP TABLE IF EXISTS "+table); err != nil {
				t.Fatal(err)
			}
		}
	}
	drop()
	defer drop()
	apply(t, ctx, db, "sqlite.sql")
	exercise(t, ctx, db, flavor{dialect: strata.SQLite})
}

func TestStrataPostgres(t *testing.T) {
	server := devServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	suffix := make([]byte, 6)
	_, _ = rand.Read(suffix)
	schema := "strata_go_" + hex.EncodeToString(suffix)
	role := schema + "_app"
	search := "-c search_path=" + schema + ",public"

	admin, err := sql.Open("pgx", server.ConnectionString)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	for _, s := range []string{
		`CREATE SCHEMA "` + schema + `"`,
		`CREATE ROLE "` + role + `" NOLOGIN NOSUPERUSER NOBYPASSRLS`,
	} {
		if _, err := admin.ExecContext(ctx, s); err != nil {
			t.Fatal(err)
		}
	}
	defer func() {
		cleanup := context.Background()
		for _, s := range []string{
			`DROP SCHEMA IF EXISTS "` + schema + `" CASCADE`,
			`DROP OWNED BY "` + role + `"`,
			`DROP ROLE IF EXISTS "` + role + `"`,
		} {
			if _, err := admin.ExecContext(cleanup, s); err != nil {
				t.Errorf("%s: %v", s, err)
			}
		}
	}()

	// The tables as the schema's owner (here a superuser), from Strata's migration.
	owner := openPostgres(t, ctx, server, search)
	defer owner.Close()
	ownerDB := strata.NewSQL(owner, strata.Postgres)
	for _, s := range statements(t, "postgres.sql") {
		if strings.HasPrefix(s, "CREATE EXTENSION") {
			// pgvector lives in public on the dev server; the role may not create extensions.
			continue
		}
		if _, err := ownerDB.Exec(ctx, s); err != nil {
			t.Fatalf("%s: %v", s, err)
		}
	}
	for _, s := range []string{
		`GRANT USAGE ON SCHEMA "` + schema + `" TO "` + role + `"`,
		`GRANT ALL ON ALL TABLES IN SCHEMA "` + schema + `" TO "` + role + `"`,
		`GRANT ALL ON ALL SEQUENCES IN SCHEMA "` + schema + `" TO "` + role + `"`,
	} {
		if _, err := ownerDB.Exec(ctx, s); err != nil {
			t.Fatal(err)
		}
	}

	// The application through the SDK's PostgreSQL binding, as a role without superuser rights,
	// so FORCE ROW LEVEL SECURITY binds it.
	app := openPostgres(t, ctx, server, search+" -c role="+role)
	defer app.Close()
	db := strata.NewSQL(app, strata.Postgres)
	var user string
	if err := db.Query(ctx, "SELECT current_user", nil, func(scan func(...any) error) error { return scan(&user) }); err != nil || user != role {
		t.Fatalf("connected as %q (%v)", user, err)
	}
	exercise(t, ctx, db, flavor{dialect: strata.Postgres, interactive: true, rls: true})
}

// openPostgres opens the dev server through a PostgreSQL binding of the SDK, with startup
// options (search_path, role) in the connection string.
func openPostgres(t *testing.T, ctx context.Context, server opngw.ConnInfo, options string) *sql.DB {
	t.Helper()
	u, err := url.Parse(server.ConnectionString)
	if err != nil {
		t.Fatal(err)
	}
	query := u.Query()
	query.Set("options", options)
	// pgx reads + in a query as a plus sign, not a space.
	u.RawQuery = strings.ReplaceAll(query.Encode(), "+", "%20")
	env, err := opngw.New(opngw.Options{
		Bindings:  map[string]opngw.BindingConfig{"db": {Kind: opngw.KindPostgres, ConnectionString: u.String()}},
		LookupEnv: func(string) (string, bool) { return "", false },
	})
	if err != nil {
		t.Fatal(err)
	}
	p, err := env.Postgres("db")
	if err != nil {
		t.Fatal(err)
	}
	db, err := p.Open(ctx, "pgx", opngw.RoleApp)
	if err != nil {
		t.Fatal(err)
	}
	return db
}
