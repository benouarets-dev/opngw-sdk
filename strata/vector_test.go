package strata

import (
	"context"
	"errors"
	"reflect"
	"testing"
)

type item struct {
	ID        int32
	Title     string
	Embedding []float32
}

type itemInsert struct {
	ID        Opt[int32]
	Title     string
	Embedding Opt[[]float32]
}

type itemUpdate struct {
	ID        Opt[int32]
	Title     Opt[string]
	Embedding Opt[[]float32]
}

// The table of opngw-strata's test/vector.test.ts, as strata generate go writes it.
var specItems = Define[item, itemInsert, itemUpdate, int32](
	"docs", Postgres,
	[]ColumnDef{
		{Name: "id", Kind: KindInteger, NotNull: true, PrimaryKey: 1, Identity: true},
		{Name: "title", Kind: KindText, NotNull: true},
		{Name: "embedding", Kind: KindVector},
	},
	func(r *item) []any { return []any{&r.ID, &r.Title, &r.Embedding} },
	func(v *itemInsert) []any { return []any{v.ID, v.Title, v.Embedding} },
	func(v *itemUpdate) []any { return []any{v.ID, v.Title, v.Embedding} },
	func(k int32) []any { return []any{k} },
)

var (
	itemID        = NewCol[int32](specItems.Def(), 0)
	itemTitle     = NewCol[string](specItems.Def(), 1)
	itemEmbedding = NewCol[[]float32](specItems.Def(), 2)
	itemCosineIdx = NewVectorIndex(specItems.Def(), VectorIndexDef{Name: "docs_embedding_idx", Column: 2, Method: "hnsw", Ops: "vector_cosine_ops", With: []IndexParam{{Name: "m", Value: "16"}}})
)

type neighbour struct {
	ID       int32
	Distance float64
}

// The SQL of the TypeScript runtime for the same queries (test/vector.test.ts; asc() spelled out).
func TestVectorDistances(t *testing.T) {
	ctx := context.Background()
	db, f := fakeDB(Postgres)
	query := []float32{1, 0, 0}
	f.rows = [][]any{{int64(7), 0.25}}
	rows, err := Select(ctx, From(specItems.On(db)), func(r *neighbour) []Field {
		return []Field{itemID.Into(&r.ID), CosineDistance(itemEmbedding, query).Into(&r.Distance)}
	}, Where(itemEmbedding.IsNotNull()), OrderBy(CosineDistance(itemEmbedding, query).Asc()), Limit(5))
	if err != nil {
		t.Fatal(err)
	}
	q, args := f.last()
	if q != `SELECT "docs"."id", ("docs"."embedding" <=> $1::vector) FROM "docs" WHERE "docs"."embedding" IS NOT NULL ORDER BY ("docs"."embedding" <=> $2::vector) ASC LIMIT 5` ||
		!reflect.DeepEqual(args, []any{"[1,0,0]", "[1,0,0]"}) {
		t.Fatalf("select:\n%s\n%#v", q, args)
	}
	if !reflect.DeepEqual(rows, []neighbour{{7, 0.25}}) {
		t.Fatalf("rows: %#v", rows)
	}
	f.rows = nil

	v := []float32{0.5, -1, 2.25}
	for _, c := range []struct {
		order Order
		want  string
	}{
		{L2Distance(itemEmbedding, v).Asc(), `("embedding" <-> $1::vector) ASC`},
		{CosineDistance(itemEmbedding, v).Asc(), `("embedding" <=> $1::vector) ASC`},
		{InnerProduct(itemEmbedding, v).Asc(), `("embedding" <#> $1::vector) ASC`},
		{L1Distance(itemEmbedding, v).Desc(), `("embedding" <+> $1::vector) DESC`},
		{itemCosineIdx.Distance(v).Asc(), `("embedding" <=> $1::vector) ASC`},
	} {
		if _, err := specItems.On(db).List(ctx, OrderBy(c.order), Limit(3)); err != nil {
			t.Fatal(err)
		}
		q, args := f.last()
		want := `SELECT "id", "title", "embedding"::text FROM "docs" ORDER BY ` + c.want + ` LIMIT 3`
		if q != want || !reflect.DeepEqual(args, []any{"[0.5,-1,2.25]"}) {
			t.Errorf("list:\n%s\nwant\n%s\n%#v", q, want, args)
		}
	}

	// Errors.
	sdb, _ := fakeDB(SQLite)
	if _, err := specItems.On(sdb).List(ctx, OrderBy(L2Distance(itemEmbedding, v).Asc())); !errors.Is(err, ErrUnsupported) {
		t.Fatalf("on SQLite: %v", err)
	}
	if _, err := specItems.On(db).List(ctx, OrderBy(L2Distance(itemEmbedding, nil).Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("empty vector: %v", err)
	}
	if _, err := specItems.On(db).List(ctx, OrderBy(L2Distance(Col[[]float32](itemTitle), v).Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("a text column: %v", err)
	}
	if _, err := specNotes.On(db).List(ctx, OrderBy(L2Distance(itemEmbedding, v).Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("another table: %v", err)
	}
	if _, err := specItems.On(db).Page(ctx, "", 10, OrderBy(L2Distance(itemEmbedding, v).Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("page by distance: %v", err)
	}
	odd := NewVectorIndex(specItems.Def(), VectorIndexDef{Name: "odd", Column: 2, Method: "hnsw", Ops: "vector_bit_ops"})
	if _, err := specItems.On(db).List(ctx, OrderBy(odd.Distance(v).Asc())); !errors.Is(err, ErrInvalid) {
		t.Fatalf("unknown operator class: %v", err)
	}
}

func TestVectorIndex(t *testing.T) {
	x := itemCosineIdx
	if x.Name() != "docs_embedding_idx" || x.Table() != specItems.Def() || x.Column() != "embedding" ||
		x.Method() != "hnsw" || x.Ops() != "vector_cosine_ops" || x.Metric() != MetricCosine ||
		!reflect.DeepEqual(x.With(), []IndexParam{{Name: "m", Value: "16"}}) {
		t.Fatalf("index: %+v", x)
	}
	for ops, metric := range map[string]VectorMetric{
		"vector_l2_ops": MetricL2, "vector_ip_ops": MetricInnerProduct, "vector_l1_ops": MetricL1, "vector_bit_ops": "",
	} {
		if got := NewVectorIndex(specItems.Def(), VectorIndexDef{Name: "i", Column: 2, Method: "ivfflat", Ops: ops}).Metric(); got != metric {
			t.Errorf("%s: %q", ops, got)
		}
	}
	for name, d := range map[string]VectorIndexDef{
		"column": {Name: "i", Column: 3, Method: "hnsw", Ops: "vector_l2_ops"},
		"kind":   {Name: "i", Column: 1, Method: "hnsw", Ops: "vector_l2_ops"},
		"method": {Name: "i", Column: 2, Method: "btree", Ops: "vector_l2_ops"},
		"ops":    {Name: "i", Column: 2, Method: "hnsw", Ops: "vector_l2_ops; drop"},
		"with":   {Name: "i", Column: 2, Method: "hnsw", Ops: "vector_l2_ops", With: []IndexParam{{Name: "m =", Value: "1"}}},
	} {
		func() {
			defer func() {
				if recover() == nil {
					t.Errorf("%s: no panic", name)
				}
			}()
			NewVectorIndex(specItems.Def(), d)
		}()
	}
}
