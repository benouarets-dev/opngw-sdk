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
	"net/netip"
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
	applyExcept(t, ctx, db, file, "")
}

// applyExcept applies a migration without the statements that mention skip (when not "").
func applyExcept(t *testing.T, ctx context.Context, db *strata.DB, file, skip string) {
	t.Helper()
	for _, s := range statements(t, file) {
		if skip != "" && strings.Contains(s, skip) {
			continue
		}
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
	// noFTS: the database refuses FTS5 tables (the opngw SQLite binding before opngw-database's
	// FTS5 support: its database node denied every virtual table), so the search tables were
	// left out.
	noFTS bool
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
			if _, err := db.Exec(ctx, "INSERT INTO customers (name, ref, code, created_at, active, settings) VALUES ('Ts', 'r-ts', 'c-ts', '2026-01-02T03:04:05.678Z', 1, '[1,2]')"); err != nil {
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

	t.Run("many-to-many, joins, upserts and batches inside tenants", func(t *testing.T) {
		tg := testschema.Tags
		var p9 *testschema.Project
		var t9, t10 *testschema.Tag
		err := q.WithTenant(ctx, int64(10), func(q *testschema.Queries) error {
			t10 = must(q.Tags.Insert(ctx, testschema.TagInsert{Name: "red"}))(t)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		err = q.WithTenant(ctx, int64(9), func(q *testschema.Queries) error {
			p9 = must(q.Projects.Insert(ctx, testschema.ProjectInsert{Name: "nine"}))(t)
			before := time.Now().Add(-time.Minute)
			t9 = must(q.Tags.Insert(ctx, testschema.TagInsert{Name: "red"}))(t)
			if len(t9.ID) != 26 || t9.UID[14] != '7' || t9.OrgID != 9 || t9.SeenAt.Before(before) {
				t.Fatalf("generated tag = %+v", t9)
			}
			blue := must(q.Tags.Insert(ctx, testschema.TagInsert{Name: "blue"}))(t)
			b := q.Batch()
			b.ProjectTags.Insert(testschema.ProjectTagInsert{ProjectID: p9.ID, TagID: t9.ID})
			b.ProjectTags.Insert(testschema.ProjectTagInsert{ProjectID: p9.ID, TagID: blue.ID})
			// A row of tenant 9 that points at tenant 10's tag: it must not leak.
			b.ProjectTags.Insert(testschema.ProjectTagInsert{ProjectID: p9.ID, TagID: t10.ID})
			n := b.ProjectTags.Count()
			if err := b.Run(ctx); err != nil {
				t.Fatal(err)
			}
			if must(n.Get())(t) != 3 {
				t.Fatalf("project tags = %d", must(n.Get())(t))
			}

			rows := must(q.Projects.List(ctx, strata.Where(testschema.Projects.ID.Eq(p9.ID)),
				testschema.ProjectsRel.Tags.With(strata.OrderBy(tg.Name.Asc()), testschema.TagsRel.Projects.With())))(t)
			if len(rows) != 1 {
				t.Fatalf("projects = %+v", rows)
			}
			tags := rows[0].With.Tags
			if len(tags) != 2 || tags[0].Name != "blue" || tags[1].Name != "red" || len(tags[1].With.Projects) != 1 || tags[1].With.Projects[0].ID != p9.ID {
				t.Fatalf("tags of p9 = %+v", tags)
			}
			limited := must(q.Projects.Get(ctx, p9.ID, testschema.ProjectsRel.Tags.With(strata.OrderBy(tg.Name.Desc()), strata.Limit(1))))(t)
			if len(limited.With.Tags) != 1 || limited.With.Tags[0].Name != "red" {
				t.Fatalf("limited = %+v", limited.With.Tags)
			}
			type pt struct{ Project, Tag string }
			joined := must(strata.Select(ctx, strata.From(q.Projects).JoinRel(testschema.ProjectsRel.Tags),
				func(r *pt) []strata.Field {
					return []strata.Field{testschema.Projects.Name.Into(&r.Project), tg.Name.Into(&r.Tag)}
				}, strata.OrderBy(tg.Name.Asc())))(t)
			if len(joined) != 2 || joined[0] != (pt{"nine", "blue"}) || joined[1] != (pt{"nine", "red"}) {
				t.Fatalf("joined = %+v", joined)
			}

			// Upserts on (org_id, name): the tenant fills org_id, the conflict is the tenant's row.
			up := must(q.Tags.Upsert(ctx, testschema.TagInsert{Name: "red", Uses: strata.Some[int32](5)},
				testschema.TagsOnOrgIDName.DoUpdate(tg.Uses)))(t)
			if up.ID != t9.ID || up.Uses != 5 {
				t.Fatalf("upserted = %+v", up)
			}
			_, err := q.Tags.Upsert(ctx, testschema.TagInsert{Name: "red", OrgID: strata.Some(int64(10))}, testschema.TagsOnOrgIDName.DoNothing())
			wantErr(t, err, strata.ErrTenant)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		// An upsert that hits another tenant's row by its id never changes it.
		err = q.WithTenant(ctx, int64(9), func(q *testschema.Queries) error {
			_, err := q.Tags.Upsert(ctx, testschema.TagInsert{ID: strata.Some(t10.ID), Name: "stolen"}, testschema.TagsOnID.DoUpdate(tg.Name))
			if f.rls {
				if err == nil || errors.Is(err, strata.ErrConflict) {
					t.Fatalf("row-level security let the upsert through: %v", err)
				}
				return nil
			}
			wantErr(t, err, strata.ErrConflict)
			return nil
		})
		if err != nil && !f.rls {
			t.Fatal(err)
		}
		err = q.WithTenant(ctx, int64(10), func(q *testschema.Queries) error {
			if got := must(q.Tags.Get(ctx, t10.ID))(t); got.Name != "red" {
				t.Fatalf("tenant 10's tag = %+v", got)
			}
			must(q.Tags.DeleteWhere(ctx, strata.All()))(t)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
		err = q.WithTenant(ctx, int64(9), func(q *testschema.Queries) error {
			must(q.Tags.DeleteWhere(ctx, strata.All()))(t)
			must(q.Projects.DeleteWhere(ctx, strata.All()))(t)
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
	})

	t.Run("portable generators and Go types for JSON", func(t *testing.T) {
		home := netip.MustParseAddr("2001:db8::1")
		cu := must(q.Customers.Insert(ctx, testschema.CustomerInsert{
			Name:  "Json",
			Ref:   "r-json",
			Prefs: strata.Some(testschema.Prefs{Theme: "dark", Langs: []string{"de", "en"}}),
			Home:  strata.Some(&home),
		}))(t)
		if len(cu.Code) != 21 || cu.Prefs.Theme != "dark" || !slices.Equal(cu.Prefs.Langs, []string{"de", "en"}) || cu.Home == nil || *cu.Home != home {
			t.Fatalf("customer = %+v", cu)
		}
		got := must(q.Customers.Get(ctx, cu.ID))(t)
		if !equalJSON(t, got, cu) {
			t.Fatalf("get = %+v", got)
		}
		var prefs, homeText string
		err := db.Query(ctx, "SELECT prefs, home FROM customers WHERE id = "+map[strata.Dialect]string{strata.SQLite: "?", strata.Postgres: "$1"}[f.dialect], []any{cu.ID},
			func(scan func(...any) error) error { return scan(&prefs, &homeText) })
		if err != nil || !strings.Contains(prefs, `"theme":"dark"`) || homeText != `"2001:db8::1"` {
			t.Fatalf("stored %q %q (%v)", prefs, homeText, err)
		}
		// The defaults of the column (prefs '{}') and NULL.
		plain := must(q.Customers.Insert(ctx, testschema.CustomerInsert{Name: "Plain", Ref: "r-plain", Code: strata.Some("own")}))(t)
		if plain.Code != "own" || plain.Prefs.Theme != "" || plain.Home != nil {
			t.Fatalf("plain = %+v", plain)
		}
		must(q.Customers.DeleteWhere(ctx, c.Ref.In("r-json", "r-plain")))(t)
	})

	t.Run("relations: With and joins", func(t *testing.T) {
		for line := int32(1); line <= 3; line++ {
			must(q.OrderItems.Insert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: line, Qty: strata.Some(line * 10)}))(t)
		}
		ada := must(q.Customers.First(ctx, strata.Where(c.Name.Eq("Ada"))))(t)
		rows := must(q.Customers.List(ctx, strata.Where(c.ID.In(ada.ID, grace.ID)), strata.OrderBy(c.ID.Asc()),
			testschema.CustomersRel.Items.With(strata.OrderBy(testschema.OrderItems.Line.Desc()), strata.Limit(2),
				testschema.OrderItemsRel.Customer.With())))(t)
		if len(rows) != 2 || rows[0].With == nil || len(rows[0].With.Items) != 0 || rows[0].With.Items == nil {
			t.Fatalf("ada's items = %+v", rows[0].With)
		}
		items := rows[1].With.Items
		if len(items) != 2 || items[0].Line != 3 || items[1].Line != 2 || items[0].With.Customer == nil || items[0].With.Customer.ID != grace.ID {
			t.Fatalf("grace's items = %+v", items)
		}
		one := must(q.OrderItems.Get(ctx, testschema.OrderItemKey{OrderID: grace.ID, Line: 1}, testschema.OrderItemsRel.Customer.With()))(t)
		if one.With.Customer.ID != grace.ID {
			t.Fatalf("item's customer = %+v", one.With.Customer)
		}
		_, err := q.Customers.List(ctx, testschema.OrderItemsRel.Customer.With())
		wantErr(t, err, strata.ErrInvalid)

		type line struct {
			Customer string
			Line     *int32
			Qty      *int32
		}
		joined := must(strata.Select(ctx,
			strata.From(q.Customers).LeftJoinRel(testschema.CustomersRel.Items),
			func(r *line) []strata.Field {
				return []strata.Field{c.Name.Into(&r.Customer), testschema.OrderItems.Line.IntoPtr(&r.Line), testschema.OrderItems.Qty.IntoPtr(&r.Qty)}
			},
			strata.Where(c.ID.In(ada.ID, grace.ID)), strata.OrderBy(c.ID.Asc(), testschema.OrderItems.Line.Asc())))(t)
		if len(joined) != 4 || joined[0].Customer != "Ada" || joined[0].Line != nil || *joined[3].Line != 3 || *joined[3].Qty != 30 {
			t.Fatalf("joined = %+v", joined)
		}
		inner := must(strata.Select(ctx,
			strata.From(q.OrderItems).Join(q.Customers, testschema.OrderItems.OrderID.EqCol(c.ID)),
			func(r *line) []strata.Field {
				return []strata.Field{c.Name.Into(&r.Customer), testschema.OrderItems.Line.IntoPtr(&r.Line)}
			},
			strata.Where(testschema.OrderItems.Qty.Ge(20)), strata.OrderBy(testschema.OrderItems.Line.Asc()), strata.Limit(1)))(t)
		if len(inner) != 1 || inner[0].Customer != "Grace H." || *inner[0].Line != 2 {
			t.Fatalf("inner = %+v", inner)
		}
		_, err = strata.Select(ctx, strata.From(q.Customers), func(r *line) []strata.Field {
			return []strata.Field{testschema.OrderItems.Line.IntoPtr(&r.Line)}
		})
		wantErr(t, err, strata.ErrInvalid)
	})

	t.Run("upserts", func(t *testing.T) {
		key := testschema.OrderItemKey{OrderID: grace.ID, Line: 1}
		on := testschema.OrderItemsOnOrderIDLine
		item := must(q.OrderItems.Upsert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 1, Qty: strata.Some[int32](7), Note: strata.Some(ptr("up"))},
			on.DoUpdate(testschema.OrderItems.Qty)))(t)
		if item.Qty != 7 || item.Note != nil {
			t.Fatalf("upserted = %+v", item)
		}
		item = must(q.OrderItems.Upsert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 1, Qty: strata.Some[int32](8), Note: strata.Some(ptr("all"))}, on.DoUpdate()))(t)
		if item.Qty != 8 || *item.Note != "all" {
			t.Fatalf("upserted = %+v", item)
		}
		item = must(q.OrderItems.Upsert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 1},
			on.DoUpdateSet(testschema.OrderItemUpdate{Note: strata.Null[string]()})))(t)
		if item.Qty != 8 || item.Note != nil {
			t.Fatalf("upserted = %+v", item)
		}
		_, err := q.OrderItems.Upsert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 1}, on.DoNothing())
		wantErr(t, err, strata.ErrConflict)
		_, err = q.OrderItems.Upsert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 1, Qty: strata.Some[int32](1)},
			on.DoUpdate(testschema.OrderItems.Qty).Where(testschema.OrderItems.Qty.Gt(100)))
		wantErr(t, err, strata.ErrConflict)
		fresh := must(q.OrderItems.Upsert(ctx, testschema.OrderItemInsert{OrderID: grace.ID, Line: 9}, on.DoNothing()))(t)
		if fresh.Qty != 1 {
			t.Fatalf("fresh = %+v", fresh)
		}
		if got := must(q.OrderItems.Get(ctx, key))(t); got.Qty != 8 {
			t.Fatalf("after the upserts: %+v", got)
		}
		byEmail := must(q.Customers.Upsert(ctx, testschema.CustomerInsert{Name: "Grace Again", Ref: "r-x", Email: strata.Some(ptr("grace@example.com"))},
			testschema.CustomersOnEmail.DoUpdate(c.Name)))(t)
		if byEmail.ID != grace.ID || byEmail.Name != "Grace Again" || byEmail.Ref != grace.Ref {
			t.Fatalf("by email = %+v", byEmail)
		}
		_, err = q.Customers.Upsert(ctx, testschema.CustomerInsert{Name: "x", Ref: "x"}, testschema.CustomersOnEmail.DoUpdate(testschema.OrderItems.Qty))
		wantErr(t, err, strata.ErrInvalid)
		_, err = q.Customers.Upsert(ctx, testschema.CustomerInsert{Name: "x", Ref: "x", Email: strata.Some(ptr("grace@example.com"))}, testschema.CustomersOnEmail.DoUpdate(c.Email))
		if err != nil {
			t.Fatal(err)
		}
		must(q.Customers.Update(ctx, grace.ID, testschema.CustomerUpdate{Name: strata.Some("Grace H.")}))(t)
		must(q.OrderItems.DeleteWhere(ctx, testschema.OrderItems.Line.Eq(9)))(t)
	})

	t.Run("batch", func(t *testing.T) {
		b := q.Batch()
		first := b.Customers.Insert(testschema.CustomerInsert{Name: "Batch 1", Ref: "r-b1"})
		second := b.Customers.Insert(testschema.CustomerInsert{Name: "Batch 2", Ref: "r-b2"})
		count := b.Customers.Count(strata.Where(c.Ref.In("r-b1", "r-b2")))
		item := b.OrderItems.Upsert(testschema.OrderItemInsert{OrderID: grace.ID, Line: 1, Qty: strata.Some[int32](2)},
			testschema.OrderItemsOnOrderIDLine.DoUpdate(testschema.OrderItems.Qty))
		missing := b.Customers.Delete(999999)
		renamed := b.Customers.UpdateWhere(testschema.CustomerUpdate{Active: strata.Some(false)}, c.Ref.Eq("r-b2"))
		list := b.Customers.List(strata.Where(c.Ref.In("r-b1", "r-b2")), strata.OrderBy(c.Ref.Asc()))
		if _, err := first.Get(); err == nil {
			t.Fatal("a result before Run")
		}
		if err := b.Run(ctx); err != nil {
			t.Fatal(err)
		}
		one, two := must(first.Get())(t), must(second.Get())(t)
		if one.Name != "Batch 1" || two.ID <= one.ID || must(count.Get())(t) != 2 || must(item.Get())(t).Qty != 2 || must(renamed.Get())(t) != 1 {
			t.Fatalf("batch results %+v %+v", one, two)
		}
		_, err := missing.Get()
		wantErr(t, err, strata.ErrNotFound)
		if rows := must(list.Get())(t); len(rows) != 2 || rows[1].Active {
			t.Fatalf("list in the batch = %+v", rows)
		}
		if err := b.Run(ctx); err == nil {
			t.Fatal("a batch ran twice")
		}

		// All or nothing: the duplicate key fails the batch, the insert before it is gone too.
		b = q.Batch()
		lost := b.Customers.Insert(testschema.CustomerInsert{Name: "Lost", Ref: "r-lost"})
		b.OrderItems.Insert(testschema.OrderItemInsert{OrderID: grace.ID, Line: 1})
		if err := b.Run(ctx); err == nil {
			t.Fatal("the batch with a duplicate key ran")
		}
		if _, err := lost.Get(); err == nil {
			t.Fatal("a result of a failed batch")
		}
		if n := must(q.Customers.Count(ctx, strata.Where(c.Ref.Eq("r-lost"))))(t); n != 0 {
			t.Fatalf("the failed batch left %d rows", n)
		}
		b = q.Batch()
		b.Customers.List(testschema.CustomersRel.Items.With())
		wantErr(t, b.Run(ctx), strata.ErrUnsupported)
		must(q.Customers.DeleteWhere(ctx, c.Ref.In("r-b1", "r-b2")))(t)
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

	t.Run("full-text search", func(t *testing.T) {
		if f.noFTS {
			t.Skip("the database refuses FTS5 tables (a database node before opngw-database's FTS5 support)")
		}
		a := testschema.Articles
		var ids []int32
		for _, v := range []testschema.ArticleInsert{
			{Title: "Cats and dogs", Body: strata.Some(ptr("A story about a cat chasing a dog."))},
			{Title: "Quick brown fox", Body: strata.Some(ptr("The quick brown fox jumps over the lazy dog."))},
			{Title: "Gardening", Body: strata.Some(ptr("Cats like to sleep in the garden."))},
		} {
			ids = append(ids, must(q.Articles.Insert(ctx, v))(t).ID)
		}
		matches := func(query string) []int32 {
			t.Helper()
			var out []int32
			for _, r := range must(q.Articles.List(ctx, strata.Where(a.Search.Match(query)), strata.OrderBy(a.ID.Asc())))(t) {
				out = append(out, r.ID)
			}
			return out
		}
		for query, want := range map[string][]int32{
			"cat":           {ids[0], ids[2]},
			"cats":          {ids[0], ids[2]},
			"cat -garden":   {ids[0]},
			"fox or garden": {ids[1], ids[2]},
			`"brown fox"`:   {ids[1]},
			`"fox brown"`:   nil,
			"dog -cat":      {ids[1]},
			"+ ! -":         nil,
		} {
			if got := matches(query); !slices.Equal(got, want) {
				t.Errorf("match %q: %v, want %v", query, got, want)
			}
		}

		type hit struct {
			ID      int32
			Rank    float64
			Snippet string
		}
		hits := must(strata.Select(ctx, strata.From(q.Articles), func(r *hit) []strata.Field {
			return []strata.Field{
				a.ID.Into(&r.ID),
				a.Search.Rank("cat").Into(&r.Rank),
				a.Search.Headline(a.Body, "cat", strata.HeadlineOptions{Start: "[", Stop: "]"}).Into(&r.Snippet),
			}
		}, strata.Where(a.Search.Match("cat")), strata.OrderBy(a.Search.Rank("cat").Desc())))(t)
		if len(hits) != 2 || hits[0].ID != ids[0] || hits[1].ID != ids[2] || hits[0].Rank <= hits[1].Rank ||
			!strings.Contains(hits[0].Snippet, "[cat]") || !strings.Contains(hits[1].Snippet, "[Cats]") {
			t.Fatalf("ranked hits = %+v", hits)
		}

		// Writes keep the search in sync: generated column or FTS5 triggers.
		must(q.Articles.Update(ctx, ids[1], testschema.ArticleUpdate{Title: strata.Some("Owls"), Body: strata.Some(ptr("An owl hoots."))}))(t)
		if got := matches("fox"); got != nil {
			t.Fatalf("after the update, fox: %v", got)
		}
		if got := matches("owl"); !slices.Equal(got, []int32{ids[1]}) {
			t.Fatalf("after the update, owl: %v", got)
		}
		must(struct{}{}, q.Articles.Delete(ctx, ids[1]))(t)
		if got := matches("owl"); got != nil {
			t.Fatalf("after the delete, owl: %v", got)
		}

		// In a batch (on the SQLite binding one request).
		b := q.Batch()
		n := b.Articles.Count(strata.Where(a.Search.Match("cat")))
		if err := b.Run(ctx); err != nil {
			t.Fatal(err)
		}
		if got := must(n.Get())(t); got != 2 {
			t.Fatalf("batch count: %d", got)
		}

		_, err := q.Articles.Page(ctx, "", 10, strata.OrderBy(a.Search.Rank("cat").Desc()))
		wantErr(t, err, strata.ErrInvalid)
		if f.dialect != strata.Postgres {
			_, err := q.Documents.Count(ctx, strata.Where(testschema.Documents.Fts.Match("x")))
			wantErr(t, err, strata.ErrUnsupported)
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

		// A plain tsvector column: no field of the row, written with SQL, searched with Match.
		if n := must(q.Documents.Count(ctx, strata.Where(d.Fts.Match("brace"))))(t); n != 0 {
			t.Fatalf("fts before it is written: %d", n)
		}
		if _, err := db.Exec(ctx, "UPDATE documents SET fts = to_tsvector('simple', 'comma, brace') WHERE id = $1", doc.ID); err != nil {
			t.Fatal(err)
		}
		if n := must(q.Documents.Count(ctx, strata.Where(d.Fts.Match("brace"))))(t); n != 1 {
			t.Fatalf("fts after it is written: %d", n)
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
		for _, table := range []string{"articles_search_fts", "articles", "project_tags", "tags", "order_items", "projects", "events", "customers"} {
			if _, err := db.Exec(ctx, "DROP TABLE IF EXISTS "+table); err != nil {
				t.Fatal(err)
			}
		}
	}
	drop()
	defer drop()
	// Database nodes allow FTS5 as D1 does (opngw ADR-0125's engine release); one that still
	// refuses virtual tables gets no FTS5 table and no triggers that write to it.
	noFTS := false
	if _, err := db.Exec(ctx, "CREATE VIRTUAL TABLE strata_fts_probe USING fts5(body)"); err != nil {
		if !strings.Contains(err.Error(), "not allowed") {
			t.Fatal(err)
		}
		noFTS = true
	} else if _, err := db.Exec(ctx, "DROP TABLE strata_fts_probe"); err != nil {
		t.Fatal(err)
	}
	if noFTS {
		applyExcept(t, ctx, db, "sqlite.sql", "_search_fts")
	} else {
		apply(t, ctx, db, "sqlite.sql")
	}
	exercise(t, ctx, db, flavor{dialect: strata.SQLite, noFTS: noFTS})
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
