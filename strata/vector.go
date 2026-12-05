package strata

import (
	"fmt"
	"regexp"
)

// pgvector, as in Strata's TypeScript runtime (src/operators.ts and src/vector.ts in
// opngw-strata; keep the SQL of both in step): distances are typed expressions for Select fields
// and ORDER BY (ascending is nearest first); vector indexes are the schema's vectorIndex (or an
// hnsw/ivfflat index on a vector column), which strata generate go emits. PostgreSQL only.

// CosineDistance is column <=> v: 1 − cosine similarity. A vector index with the metric
// MetricCosine serves CosineDistance(…).Asc().
func CosineDistance(c Col[[]float32], v []float32) Expr[float64] { return distance(c, "<=>", v) }

// L2Distance is column <-> v, the Euclidean distance (MetricL2).
func L2Distance(c Col[[]float32], v []float32) Expr[float64] { return distance(c, "<->", v) }

// InnerProduct is column <#> v, the negative inner product (MetricInnerProduct): ascending is the
// largest inner product first.
func InnerProduct(c Col[[]float32], v []float32) Expr[float64] { return distance(c, "<#>", v) }

// L1Distance is column <+> v, the taxicab distance (MetricL1; pgvector 0.7 or later).
func L1Distance(c Col[[]float32], v []float32) Expr[float64] { return distance(c, "<+>", v) }

// distance writes (column op $n::vector), v in pgvector's text form. Rows whose column is NULL
// have a NULL distance (0 in Into): filter them with IsNotNull.
func distance(c Col[[]float32], op string, v []float32) Expr[float64] {
	return Expr[float64]{def: c.def, render: func(b *builder) error {
		if b.dialect != Postgres {
			return fmt.Errorf("%w: pgvector distances need PostgreSQL", ErrUnsupported)
		}
		if c.def == nil {
			return invalidf("an empty column")
		}
		if col := &c.def.Columns[c.index]; col.Kind != KindVector || col.Array {
			return invalidf("%s.%s is no vector column", c.def.Name, col.Name)
		}
		if len(v) == 0 {
			return invalidf("a distance to an empty vector")
		}
		b.sql.WriteByte('(')
		if err := b.column(c.def, c.index); err != nil {
			return err
		}
		b.sql.WriteString(" " + op + " ")
		if err := b.valueOf(c.def, c.index, v); err != nil {
			return err
		}
		b.sql.WriteString("::vector)")
		return nil
	}}
}

// VectorMetric is how a vector index measures distance; queries use the matching distance.
type VectorMetric string

// The metrics of pgvector's operator classes for vector columns.
const (
	MetricCosine       VectorMetric = "cosine"       // vector_cosine_ops, CosineDistance
	MetricL2           VectorMetric = "l2"           // vector_l2_ops, L2Distance
	MetricInnerProduct VectorMetric = "innerProduct" // vector_ip_ops, InnerProduct
	MetricL1           VectorMetric = "l1"           // vector_l1_ops, L1Distance (HNSW only)
)

// IndexParam is a storage parameter of an index (WITH (m = 16)).
type IndexParam struct {
	Name  string
	Value string
}

// VectorIndexDef describes a vector index for the runtime. Generated code fills it in.
type VectorIndexDef struct {
	// Name is the index's SQL name.
	Name string
	// Column is the index of the vector column in the table's columns.
	Column int
	// Method is hnsw or ivfflat.
	Method string
	// Ops is the operator class (vector_cosine_ops, vector_l2_ops, vector_ip_ops, vector_l1_ops).
	Ops string
	// With holds the storage parameters the schema sets (m, ef_construction; lists), in order.
	With []IndexParam
}

// VectorIndex is a pgvector index of a table, as the schema declares it.
type VectorIndex struct {
	def   *TableDef
	index VectorIndexDef
}

var sqlWord = regexp.MustCompile(`^[a-z_][a-z0-9_]*$`)

// NewVectorIndex returns the vector index d of a table. It panics on an invalid definition, as
// [Define] does.
func NewVectorIndex(def *TableDef, d VectorIndexDef) VectorIndex {
	fail := func(format string, args ...any) {
		panic(fmt.Sprintf("strata: table %s: vector index %s: ", def.Name, d.Name) + fmt.Sprintf(format, args...))
	}
	if d.Column < 0 || d.Column >= len(def.Columns) {
		fail("no column %d", d.Column)
	}
	if c := def.Columns[d.Column]; c.Kind != KindVector || c.Array {
		fail("%s is no vector column", c.Name)
	}
	if d.Method != "hnsw" && d.Method != "ivfflat" {
		fail("method %q (hnsw, ivfflat)", d.Method)
	}
	if !sqlWord.MatchString(d.Ops) {
		fail("operator class %q", d.Ops)
	}
	for _, p := range d.With {
		if !sqlWord.MatchString(p.Name) {
			fail("storage parameter %q", p.Name)
		}
	}
	d.With = append([]IndexParam(nil), d.With...)
	return VectorIndex{def: def, index: d}
}

// Name returns the index's SQL name.
func (x VectorIndex) Name() string { return x.index.Name }

// Table returns the index's table.
func (x VectorIndex) Table() *TableDef { return x.def }

// Column returns the SQL name of the indexed column.
func (x VectorIndex) Column() string { return x.def.Columns[x.index.Column].Name }

// Method returns hnsw or ivfflat.
func (x VectorIndex) Method() string { return x.index.Method }

// Ops returns the operator class.
func (x VectorIndex) Ops() string { return x.index.Ops }

// With returns the storage parameters the schema sets; pgvector's defaults apply to the others.
func (x VectorIndex) With() []IndexParam { return append([]IndexParam(nil), x.index.With...) }

// Metric returns the metric of the operator class, "" for one Strata does not know.
func (x VectorIndex) Metric() VectorMetric {
	switch x.index.Ops {
	case "vector_cosine_ops":
		return MetricCosine
	case "vector_l2_ops":
		return MetricL2
	case "vector_ip_ops":
		return MetricInnerProduct
	case "vector_l1_ops":
		return MetricL1
	}
	return ""
}

// Distance returns the distance of the index's metric between the column and v, so
// x.Distance(v).Asc() is an ORDER BY the index serves. A metric Strata does not know fails the
// query with ErrInvalid.
func (x VectorIndex) Distance(v []float32) Expr[float64] {
	c := Col[[]float32]{def: x.def, index: x.index.Column}
	switch x.Metric() {
	case MetricCosine:
		return CosineDistance(c, v)
	case MetricL2:
		return L2Distance(c, v)
	case MetricInnerProduct:
		return InnerProduct(c, v)
	case MetricL1:
		return L1Distance(c, v)
	}
	return Expr[float64]{def: x.def, render: func(*builder) error {
		return invalidf("vector index %s: no distance for operator class %s", x.index.Name, x.index.Ops)
	}}
}
