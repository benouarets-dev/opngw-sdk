package strata

import "fmt"

// Dialect is the SQL dialect of a database.
type Dialect string

// The dialects of Strata.
const (
	SQLite   Dialect = "sqlite"
	Postgres Dialect = "postgres"
)

// Kind is the Strata column type of a column (text, integer, timestamp, …).
type Kind string

// The column types of Strata, as the TypeScript schema names them.
const (
	KindText      Kind = "text"
	KindVarchar   Kind = "varchar"
	KindEnum      Kind = "enum"
	KindPgEnum    Kind = "pgEnum"
	KindInteger   Kind = "integer"
	KindBigint    Kind = "bigint"
	KindReal      Kind = "real"
	KindBoolean   Kind = "boolean"
	KindTimestamp Kind = "timestamp"
	KindJSON      Kind = "json"
	KindJSONB     Kind = "jsonb"
	KindUUID      Kind = "uuid"
	KindBlob      Kind = "blob"
	KindVector    Kind = "vector"
)

// ColumnDef describes a column for the runtime. Generated code fills it in.
type ColumnDef struct {
	// Name is the column's SQL name.
	Name string
	Kind Kind
	// Array: a PostgreSQL array of Kind.
	Array   bool
	NotNull bool
	// PrimaryKey is the column's position in the primary key, from 1; 0 when it is not part of
	// it.
	PrimaryKey int
	Identity   bool
	// Default: the database has a default for the column.
	Default bool
	// DefaultRandom: uuid().defaultRandom(); on SQLite the runtime fills in a random UUID.
	DefaultRandom bool
	// Generate is the portable generator of defaultGenerator(name): an insert that leaves the
	// column unset gets a generated value, as on Strata's TypeScript side.
	Generate Generator
	// Tenant is the PostgreSQL setting that carries the tenant when this is the table's tenant
	// column, "" otherwise.
	Tenant string
}

// TableDef describes a table for the runtime.
type TableDef struct {
	Name string
	// Dialect is set for tables of one dialect only (pgTable, sqliteTable).
	Dialect Dialect
	Columns []ColumnDef
	pk      []int
	tenant  int
}

// PrimaryKey returns the indexes of the primary key columns in key order.
func (t *TableDef) PrimaryKey() []int { return append([]int(nil), t.pk...) }

// TenantColumn returns the index of the tenant column, -1 when the table has none.
func (t *TableDef) TenantColumn() int { return t.tenant }

// NoKey is the key type of tables without a primary key; Get, Update and Delete fail on them
// with [ErrNoPrimaryKey].
type NoKey struct{}

// Spec is a table as generated code declares it: the definition plus the functions that map
// the row, insert, update and key types to column values.
type Spec[R, I, U, K any] struct {
	def    *TableDef
	fields func(*R) []any
	insert func(*I) []any
	update func(*U) []any
	key    func(K) []any
}

// Define declares a table for generated code. fields returns pointers to the fields of a row,
// insert and update the values of an insert or update (plain values or [Opt]), key the values
// of a primary key; all in column order (key in key order). key is nil without a primary key.
func Define[R, I, U, K any](name string, dialect Dialect, columns []ColumnDef,
	fields func(*R) []any, insert func(*I) []any, update func(*U) []any, key func(K) []any,
) *Spec[R, I, U, K] {
	def := &TableDef{Name: name, Dialect: dialect, Columns: columns, tenant: -1}
	positions := map[int]int{}
	for i, c := range columns {
		if c.PrimaryKey > 0 {
			positions[c.PrimaryKey] = i
		}
		if c.Tenant != "" {
			if def.tenant >= 0 {
				panic(fmt.Sprintf("strata: table %s has two tenant columns", name))
			}
			def.tenant = i
		}
	}
	for p := 1; p <= len(positions); p++ {
		i, ok := positions[p]
		if !ok {
			panic(fmt.Sprintf("strata: table %s: primary key positions are not 1…%d", name, len(positions)))
		}
		def.pk = append(def.pk, i)
	}
	if (len(def.pk) > 0) != (key != nil) {
		panic(fmt.Sprintf("strata: table %s: a key function goes with a primary key", name))
	}
	return &Spec[R, I, U, K]{def: def, fields: fields, insert: insert, update: update, key: key}
}

// Def returns the table's definition.
func (s *Spec[R, I, U, K]) Def() *TableDef { return s.def }

// On binds the table to a database.
func (s *Spec[R, I, U, K]) On(db *DB) Table[R, I, U, K] {
	return Table[R, I, U, K]{spec: s, db: db}
}

// Opt is an optional value of an insert or update: unset, the column is left out (an insert
// gets the database default or NULL, an update keeps the value). Nullable columns have pointer
// types, so Opt[*T] with a nil Value writes NULL.
type Opt[T any] struct {
	Value T
	Set   bool
}

// Some returns a set Opt.
func Some[T any](v T) Opt[T] { return Opt[T]{Value: v, Set: true} }

// Null returns a set Opt that writes NULL into a nullable column.
func Null[T any]() Opt[*T] { return Opt[*T]{Set: true} }

func (o Opt[T]) get() (any, bool) { return o.Value, o.Set }

type optional interface{ get() (any, bool) }

// Col is a typed column for conditions and ordering. T is the column's Go type without the
// pointer of nullable columns.
type Col[T any] struct {
	def   *TableDef
	index int
}

// NewCol returns the typed column at index of the table. Generated code calls it.
func NewCol[T any](def *TableDef, index int) Col[T] {
	if index < 0 || index >= len(def.Columns) {
		panic(fmt.Sprintf("strata: table %s has no column %d", def.Name, index))
	}
	return Col[T]{def: def, index: index}
}

// Name returns the column's SQL name.
func (c Col[T]) Name() string { return c.def.Columns[c.index].Name }

// Table returns the definition of the column's table.
func (c Col[T]) Table() *TableDef { return c.def }

// Eq is column = v.
func (c Col[T]) Eq(v T) Cond { return compare(c.def, c.index, "=", v) }

// Ne is column <> v.
func (c Col[T]) Ne(v T) Cond { return compare(c.def, c.index, "<>", v) }

// Lt is column < v.
func (c Col[T]) Lt(v T) Cond { return compare(c.def, c.index, "<", v) }

// Le is column <= v.
func (c Col[T]) Le(v T) Cond { return compare(c.def, c.index, "<=", v) }

// Gt is column > v.
func (c Col[T]) Gt(v T) Cond { return compare(c.def, c.index, ">", v) }

// Ge is column >= v.
func (c Col[T]) Ge(v T) Cond { return compare(c.def, c.index, ">=", v) }

// Like is column LIKE pattern (case-sensitive on PostgreSQL, ASCII case-insensitive on
// SQLite).
func (c Col[T]) Like(pattern string) Cond {
	return Cond{render: func(b *builder) error {
		if err := b.column(c.def, c.index); err != nil {
			return err
		}
		b.sql.WriteString(" LIKE ")
		b.param(pattern)
		return nil
	}}
}

// In is column IN (values); with no values it matches no row.
func (c Col[T]) In(values ...T) Cond { return in(c.def, c.index, false, values) }

// NotIn is column NOT IN (values); with no values it matches every row.
func (c Col[T]) NotIn(values ...T) Cond { return in(c.def, c.index, true, values) }

// IsNull is column IS NULL.
func (c Col[T]) IsNull() Cond { return isNull(c.def, c.index, true) }

// IsNotNull is column IS NOT NULL.
func (c Col[T]) IsNotNull() Cond { return isNull(c.def, c.index, false) }

// EqCol is column = other, a column of the same type (join conditions).
func (c Col[T]) EqCol(other Col[T]) Cond {
	return Cond{render: func(b *builder) error {
		if other.def == nil {
			return invalidf("an empty column")
		}
		if err := b.column(c.def, c.index); err != nil {
			return err
		}
		b.sql.WriteString(" = ")
		return b.column(other.def, other.index)
	}}
}

// Into selects the column into dst (Select). NULL fails: use IntoPtr for nullable columns and
// the columns of a LEFT JOIN.
func (c Col[T]) Into(dst *T) Field { return Field{def: c.def, index: c.index, dest: dst} }

// IntoPtr selects the column into dst, nil for NULL (Select).
func (c Col[T]) IntoPtr(dst **T) Field { return Field{def: c.def, index: c.index, dest: dst} }

func (c Col[T]) column() (*TableDef, int) { return c.def, c.index }

// Column is a typed column of any type ([Col]), for lists of columns such as DoUpdate's.
type Column interface {
	Name() string
	Table() *TableDef
	column() (*TableDef, int)
}

// Field is a column or an expression selected into a destination: [Col.Into], [Col.IntoPtr],
// [Expr.Into].
type Field struct {
	def   *TableDef
	index int
	dest  any
	// expr writes an expression over def instead of the column (Search.Rank, Search.Headline).
	expr func(b *builder) error
}

// Asc orders by the column, ascending.
func (c Col[T]) Asc() Order { return Order{def: c.def, index: c.index} }

// Desc orders by the column, descending.
func (c Col[T]) Desc() Order { return Order{def: c.def, index: c.index, desc: true} }

// Order is one term of ORDER BY: a column or an expression ([Expr.Desc]).
type Order struct {
	def   *TableDef
	index int
	desc  bool
	expr  func(b *builder) error
}
