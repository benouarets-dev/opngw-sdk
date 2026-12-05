package integration

// pgvector through the Go code Strata generates (testschema): typed distances in Select and
// ORDER BY, and the vector indexes of the schema serving them (opngw ADR-0126 §3). With
// OPNGW_SDK_TEST_PG_URL; the run's schema (m31_strata_go_…) is dropped afterwards.

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"math"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/benouarets-dev/opngw-sdk/integration/testschema"
	"github.com/benouarets-dev/opngw-sdk/strata"
)

func TestStrataPgvector(t *testing.T) {
	server := devServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	suffix := make([]byte, 6)
	_, _ = rand.Read(suffix)
	schema := "m31_strata_go_" + hex.EncodeToString(suffix)

	admin, err := sql.Open("pgx", server.ConnectionString)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	if _, err := admin.ExecContext(ctx, `CREATE SCHEMA "`+schema+`"`); err != nil {
		t.Fatal(err)
	}
	defer func() {
		if _, err := admin.ExecContext(context.Background(), `DROP SCHEMA IF EXISTS "`+schema+`" CASCADE`); err != nil {
			t.Errorf("drop schema: %v", err)
		}
	}()

	// Sequential scans off, so a query the index can serve uses it even on a few rows.
	conn := openPostgres(t, ctx, server, "-c search_path="+schema+",public -c enable_seqscan=off")
	defer conn.Close()
	db := strata.NewSQL(conn, strata.Postgres)
	for _, s := range statements(t, "postgres.sql") {
		if strings.HasPrefix(s, "CREATE EXTENSION") {
			continue // pgvector lives in public on the dev server
		}
		if _, err := db.Exec(ctx, s); err != nil {
			t.Fatalf("%s: %v", s, err)
		}
	}

	q := testschema.New(db)
	d := testschema.Documents
	ids := map[string]int32{}
	for name, v := range map[string][]float32{
		"x": {1, 0, 0}, "near-x": {0.9, 0.1, 0}, "y": {0, 2, 0}, "z": {0, 0, 3}, "none": nil,
	} {
		in := testschema.DocumentInsert{Tags: []string{name}, Mood: testschema.MoodHappy}
		if v != nil {
			in.Embedding = strata.Some(v)
		}
		ids[name] = must(q.Documents.Insert(ctx, in))(t).ID
	}

	t.Run("nearest neighbours with typed distances", func(t *testing.T) {
		type hit struct {
			ID       int32
			Distance float64
		}
		query := []float32{1, 0, 0}
		hits := must(strata.Select(ctx, strata.From(q.Documents), func(r *hit) []strata.Field {
			return []strata.Field{d.ID.Into(&r.ID), strata.CosineDistance(d.Embedding, query).Into(&r.Distance)}
		}, strata.Where(d.Embedding.IsNotNull()), strata.OrderBy(strata.CosineDistance(d.Embedding, query).Asc()), strata.Limit(3)))(t)
		if len(hits) != 3 || hits[0] != (hit{ids["x"], 0}) || hits[1].ID != ids["near-x"] ||
			math.Abs(hits[1].Distance-(1-0.9/math.Sqrt(0.82))) > 1e-6 || hits[2].Distance != 1 {
			t.Fatalf("hits: %+v (ids %v)", hits, ids)
		}

		type product struct {
			ID    int32
			Inner float64
		}
		// The negative inner product: ascending is the largest inner product first.
		products := must(strata.Select(ctx, strata.From(q.Documents), func(r *product) []strata.Field {
			return []strata.Field{d.ID.Into(&r.ID), strata.InnerProduct(d.Embedding, []float32{0, 1, 1}).Into(&r.Inner)}
		}, strata.Where(d.Embedding.IsNotNull()), strata.OrderBy(strata.InnerProduct(d.Embedding, []float32{0, 1, 1}).Asc())))(t)
		var order []int32
		for _, p := range products {
			order = append(order, p.ID)
		}
		if !slices.Equal(order, []int32{ids["z"], ids["y"], ids["near-x"], ids["x"]}) || products[0].Inner != -3 {
			t.Fatalf("inner products: %+v", products)
		}

		var l1, l2 float64
		must(strata.Select(ctx, strata.From(q.Documents), func(r *struct{}) []strata.Field {
			return []strata.Field{strata.L1Distance(d.Embedding, []float32{0, 0, 0}).Into(&l1), strata.L2Distance(d.Embedding, []float32{0, 0, 0}).Into(&l2)}
		}, strata.Where(d.ID.Eq(ids["z"]))))(t)
		if l1 != 3 || l2 != 3 {
			t.Fatalf("l1 %v, l2 %v", l1, l2)
		}
	})

	t.Run("the schema's vector indexes serve their metric's ORDER BY", func(t *testing.T) {
		for _, x := range []strata.VectorIndex{testschema.DocumentsIndexEmbeddingIdx, testschema.DocumentsIndexEmbeddingL2Idx} {
			err := db.Transaction(ctx, func(tx *strata.DB) error {
				rows := must(testschema.New(tx).Documents.List(ctx, strata.OrderBy(x.Distance([]float32{1, 0, 0}).Asc()), strata.Limit(2)))(t)
				if len(rows) != 2 || rows[0].ID != ids["x"] || rows[1].ID != ids["near-x"] {
					t.Errorf("%s: %+v", x.Name(), rows)
				}
				// The scans of this transaction, before the statistics are flushed.
				var scans int64
				err := tx.Query(ctx, "SELECT pg_stat_get_xact_numscans(to_regclass(quote_ident($1) || '.' || quote_ident($2)))",
					[]any{schema, x.Name()}, func(scan func(...any) error) error { return scan(&scans) })
				if err != nil {
					return err
				}
				if scans == 0 {
					t.Errorf("%s (%s, %s) was not used", x.Name(), x.Method(), x.Metric())
				}
				return nil
			})
			if err != nil {
				t.Fatal(err)
			}
		}
	})
}
