package strata

import (
	"context"
	"errors"
	"reflect"
	"testing"
)

type article struct {
	ID    int32
	Title string
	Body  *string
}

type articleInsert struct {
	ID    Opt[int32]
	Title string
	Body  Opt[*string]
}

type articleUpdate struct {
	ID    Opt[int32]
	Title Opt[string]
	Body  Opt[*string]
}

// The table of opngw-strata's test/search.test.ts, as strata generate go writes it.
var specArticles = Define[article, articleInsert, articleUpdate, int32](
	"articles", "",
	[]ColumnDef{
		{Name: "id", Kind: KindInteger, NotNull: true, PrimaryKey: 1, Identity: true},
		{Name: "title", Kind: KindText, NotNull: true},
		{Name: "body", Kind: KindText},
	},
	func(r *article) []any { return []any{&r.ID, &r.Title, &r.Body} },
	func(v *articleInsert) []any { return []any{v.ID, v.Title, v.Body} },
	func(v *articleUpdate) []any { return []any{v.ID, v.Title, v.Body} },
	func(k int32) []any { return []any{k} },
)

var (
	articleID     = NewCol[int32](specArticles.Def(), 0)
	articleTitle  = NewCol[string](specArticles.Def(), 1)
	articleBody   = NewCol[string](specArticles.Def(), 2)
	articleSearch = NewSearch(specArticles.Def(), SearchDef{Column: "search", Config: "english", Source: []int{1, 2}, Weights: "AB"})
	// A plain tsvector column (PostgreSQL only).
	notePlain = NewSearch(specNotes.Def(), SearchDef{Column: "fts", Config: "simple"})
)

// The same vectors as opngw-strata's test/search.test.ts.
func TestWebsearchToFTS5(t *testing.T) {
	for _, c := range [][2]string{
		{"cat", `"cat"`},
		{"cat dog", `("cat" AND "dog")`},
		{`"brown fox" jumps`, `("brown fox" AND "jumps")`},
		{"cat or dog", `("cat") OR ("dog")`},
		{"cat OR dog fox", `("cat") OR (("dog" AND "fox"))`},
		{"cat -dog", `"cat" NOT "dog"`},
		{`-"lazy dog" fox`, `"fox" NOT "lazy dog"`},
		{"-dog", ""},
		{"or", ""},
		{"cat or", `"cat"`},
		{"+ - !", ""},
		{`say "hi`, `("say" AND "hi")`},
		{`a"b`, `("a" AND "b")`},
		{"NEAR(a b) col:x*", `("NEAR(a" AND "b)" AND "col:x*")`},
	} {
		if got := WebsearchToFTS5(c[0]); got != c[1] {
			t.Errorf("%q: %q, want %q", c[0], got, c[1])
		}
	}
}

type hit struct {
	ID      int32
	Rank    float64
	Snippet string
}

func hitFields(r *hit) []Field {
	return []Field{
		articleID.Into(&r.ID),
		articleSearch.Rank("cat -dog").Into(&r.Rank),
		articleSearch.Headline(articleBody, "cat").Into(&r.Snippet),
	}
}

func TestSearchStatements(t *testing.T) {
	ctx := context.Background()

	// The SQL of the TypeScript runtime for the same query (test/search.test.ts).
	sdb, sf := fakeDB(SQLite)
	sf.rows = [][]any{{int64(1), 2.5, "a <b>cat</b>"}}
	hits, err := Select(ctx, From(specArticles.On(sdb)), hitFields,
		Where(articleSearch.Match("cat -dog")), OrderBy(articleSearch.Rank("cat").Desc()))
	if err != nil {
		t.Fatal(err)
	}
	q, args := sf.last()
	want := `SELECT "articles"."id", coalesce((SELECT -bm25("articles_search_fts", 1, 0.4) FROM "articles_search_fts" WHERE "articles_search_fts" MATCH ? AND "articles_search_fts"."rowid" = "articles"."id"), 0), coalesce((SELECT snippet("articles_search_fts", 1, ?, ?, ?, 35) FROM "articles_search_fts" WHERE "articles_search_fts" MATCH ? AND "articles_search_fts"."rowid" = "articles"."id"), "articles"."body") FROM "articles" WHERE "articles"."id" IN (SELECT "articles_search_fts"."rowid" FROM "articles_search_fts" WHERE "articles_search_fts" MATCH ?) ORDER BY coalesce((SELECT -bm25("articles_search_fts", 1, 0.4) FROM "articles_search_fts" WHERE "articles_search_fts" MATCH ? AND "articles_search_fts"."rowid" = "articles"."id"), 0) DESC`
	if q != want || !reflect.DeepEqual(args, []any{`"cat" NOT "dog"`, "<b>", "</b>", "…", `"cat"`, `"cat" NOT "dog"`, `"cat"`}) {
		t.Fatalf("sqlite select:\n%s\n%#v", q, args)
	}
	if !reflect.DeepEqual(hits, []hit{{1, 2.5, "a <b>cat</b>"}}) {
		t.Fatalf("hits: %#v", hits)
	}

	// No term left: nothing matches, rank 0, the headline is the text.
	_, _ = Select(ctx, From(specArticles.On(sdb)), func(r *hit) []Field {
		return []Field{articleID.Into(&r.ID), articleSearch.Rank("-x").Into(&r.Rank), articleSearch.Headline(articleTitle, "!").Into(&r.Snippet)}
	}, Where(articleSearch.Match("or")))
	if q, _ = sf.last(); q != `SELECT "articles"."id", 0, "articles"."title" FROM "articles" WHERE 1 = 0` {
		t.Fatalf("empty query: %s", q)
	}

	// PostgreSQL: the tsvector column, websearch_to_tsquery, ts_rank, ts_headline.
	pdb, pf := fakeDB(Postgres)
	_, _ = specArticles.On(pdb).List(ctx, Where(articleSearch.Match("cat")), OrderBy(articleSearch.Rank("cat").Desc()), Limit(5))
	q, args = pf.last()
	if q != `SELECT "id", "title", "body" FROM "articles" WHERE "search" @@ websearch_to_tsquery('english'::regconfig, $1) ORDER BY ts_rank("search", websearch_to_tsquery('english'::regconfig, $2)) DESC LIMIT 5` ||
		!reflect.DeepEqual(args, []any{"cat", "cat"}) {
		t.Fatalf("postgres list: %s %#v", q, args)
	}
	_, _ = Select(ctx, From(specArticles.On(pdb)), func(r *hit) []Field {
		return []Field{articleSearch.Headline(articleBody, "fox", HeadlineOptions{Start: "[", Stop: "]", MaxWords: 10}).Into(&r.Snippet)}
	})
	q, args = pf.last()
	if q != `SELECT ts_headline('english'::regconfig, "articles"."body", websearch_to_tsquery('english'::regconfig, $1), $2) FROM "articles"` ||
		!reflect.DeepEqual(args, []any{"fox", `StartSel="[", StopSel="]", MaxWords=10, MinWords=5`}) {
		t.Fatalf("postgres headline: %s %#v", q, args)
	}
	_, _ = specNotes.On(pdb).Count(ctx, Where(notePlain.Match("x")))
	if q, _ = pf.last(); q != `SELECT count(*) FROM "notes" WHERE "fts" @@ websearch_to_tsquery('simple'::regconfig, $1)` {
		t.Fatalf("plain tsvector: %s", q)
	}

	// Errors.
	if _, err := specArticles.On(pdb).Page(ctx, "", 10, OrderBy(articleSearch.Rank("x").Desc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("page by rank: %v", err)
	}
	if _, err := specNotes.On(sdb).List(ctx, Where(notePlain.Match("x"))); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("plain tsvector on SQLite: %v", err)
	}
	if _, err := specNotes.On(sdb).List(ctx, Where(articleSearch.Match("x"))); !errors.Is(err, ErrInvalid) {
		t.Fatalf("search column of another table: %v", err)
	}
	if _, err := specArticles.On(sdb).List(ctx, OrderBy(articleSearch.Headline(articleID, "x").Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("headline of a column that is no source: %v", err)
	}
	if _, err := specArticles.On(sdb).List(ctx, OrderBy(articleSearch.Headline(articleBody, "x", HeadlineOptions{MaxWords: 100}).Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("headline of 100 words: %v", err)
	}
}

func TestNewSearchPanics(t *testing.T) {
	for name, d := range map[string]SearchDef{
		"config":  {Column: "s", Config: "english; drop", Source: []int{1}},
		"source":  {Column: "s", Config: "simple", Source: []int{7}},
		"kind":    {Column: "s", Config: "simple", Source: []int{0}},
		"weights": {Column: "s", Config: "simple", Source: []int{1, 2}, Weights: "A"},
	} {
		func() {
			defer func() {
				if recover() == nil {
					t.Errorf("%s: no panic", name)
				}
			}()
			NewSearch(specArticles.Def(), d)
		}()
	}
}
