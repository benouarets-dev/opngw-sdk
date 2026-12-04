package strata

import (
	"context"
	"fmt"
	"reflect"
)

// RelationDef describes a relation of the schema (relations() in TypeScript) for the runtime:
// the source table's column matches the target table's column, directly or, for many-to-many,
// through a join table (Through, whose ThroughSource holds source keys and ThroughTarget target
// keys). Generated code builds them with [Rel] and [RelThrough].
type RelationDef struct {
	Name          string
	Source        *TableDef
	SourceColumn  int
	Target        *TableDef
	TargetColumn  int
	Through       *TableDef
	ThroughSource int
	ThroughTarget int
}

// Rel describes a relation whose target holds (or is referenced by) a key of the source.
func Rel(name string, source *TableDef, sourceColumn int, target *TableDef, targetColumn int) *RelationDef {
	return &RelationDef{Name: name, Source: source, SourceColumn: sourceColumn, Target: target, TargetColumn: targetColumn}
}

// RelThrough describes a many-to-many relation over a join table.
func RelThrough(name string, source *TableDef, sourceColumn int, through *TableDef, throughSource, throughTarget int, target *TableDef, targetColumn int) *RelationDef {
	return &RelationDef{
		Name: name, Source: source, SourceColumn: sourceColumn, Target: target, TargetColumn: targetColumn,
		Through: through, ThroughSource: throughSource, ThroughTarget: throughTarget,
	}
}

// Related is a relation ([Many], [One]) for joins (Query.JoinRel, Query.LeftJoinRel).
type Related interface {
	Def() *RelationDef
}

// Many is a to-many relation from rows P to rows C (generated code: <Table>Rel.<Name>).
type Many[P, C any] struct {
	def  *RelationDef
	load func(ctx context.Context, db *DB, o options, keys []any) ([]C, []string, error)
	set  func(*P) *[]C
}

// One is a to-one relation from rows P to a row C (generated code: <Table>Rel.<Name>).
type One[P, C any] struct {
	def  *RelationDef
	load func(ctx context.Context, db *DB, o options, keys []any) ([]C, []string, error)
	set  func(*P) **C
}

// NewMany declares a to-many relation for generated code: set returns the field of a parent row
// that receives the related rows.
func NewMany[P, C, I, U, K any](def *RelationDef, target *Spec[C, I, U, K], set func(*P) *[]C) Many[P, C] {
	return Many[P, C]{def: def, set: set, load: loader(def, target)}
}

// NewOne declares a to-one relation for generated code.
func NewOne[P, C, I, U, K any](def *RelationDef, target *Spec[C, I, U, K], set func(*P) **C) One[P, C] {
	return One[P, C]{def: def, set: set, load: loader(def, target)}
}

// Def returns the relation's definition.
func (m Many[P, C]) Def() *RelationDef { return m.def }

// Def returns the relation's definition.
func (r One[P, C]) Def() *RelationDef { return r.def }

// With loads the related rows of every row a query returns (Get, First, List, Page): one more
// query per relation and level (keys in chunks), no N+1. The options apply to the related rows:
// Where, OrderBy, With for the next level, and Limit and Offset per parent row.
func (m Many[P, C]) With(opts ...Option) Option {
	return withOption(m.def, collect(opts), m.load, func(p *P, found []C) {
		if found == nil {
			found = []C{}
		}
		*m.set(p) = found
	})
}

// With loads the related row of every row a query returns (nil when there is none). The
// options apply to the related rows: Where, With for the next level.
func (r One[P, C]) With(opts ...Option) Option {
	return withOption(r.def, collect(opts), r.load, func(p *P, found []C) {
		if len(found) == 0 {
			*r.set(p) = nil
			return
		}
		c := found[0]
		*r.set(p) = &c
	})
}

type loadFunc[C any] func(ctx context.Context, db *DB, o options, keys []any) ([]C, []string, error)

type withLoader struct {
	def *RelationDef
	// attach loads the related rows of parents ([]*P) whose source keys are keys.
	attach func(ctx context.Context, db *DB, parents any, keys []any) error
}

func withOption[P, C any](def *RelationDef, o options, load loadFunc[C], set func(p *P, found []C)) Option {
	w := withLoader{def: def, attach: func(ctx context.Context, db *DB, parents any, keys []any) error {
		ps, ok := parents.([]*P)
		if !ok {
			return invalidf("relation %s.%s on rows of another type", def.Source.Name, def.Name)
		}
		var wanted []any
		seen := map[string]bool{}
		for _, k := range keys {
			if k == nil || seen[keyText(k)] {
				continue
			}
			seen[keyText(k)] = true
			wanted = append(wanted, k)
		}
		groups := map[string][]C{}
		if len(wanted) > 0 {
			rows, rowKeys, err := load(ctx, db, o, wanted)
			if err != nil {
				return err
			}
			for i := range rows {
				groups[rowKeys[i]] = append(groups[rowKeys[i]], rows[i])
			}
		}
		for i, p := range ps {
			if keys[i] == nil {
				set(p, nil)
				continue
			}
			set(p, groups[keyText(keys[i])])
		}
		return nil
	}}
	return func(o *options) { o.with = append(o.with, w) }
}

// loadWith runs With loaders on rows of a table.
func loadWith[R, I, U, K any](ctx context.Context, db *DB, spec *Spec[R, I, U, K], rows []R, with []withLoader) error {
	parents := make([]*R, len(rows))
	for i := range rows {
		parents[i] = &rows[i]
	}
	for _, w := range with {
		if w.def.Source != spec.def {
			return invalidf("relation %s.%s in a query on %s", w.def.Source.Name, w.def.Name, spec.def.Name)
		}
		keys := make([]any, len(parents))
		for i, p := range parents {
			keys[i] = fieldValue(spec.fields(p)[w.def.SourceColumn])
		}
		if err := w.attach(ctx, db, parents, keys); err != nil {
			return err
		}
	}
	return nil
}

// fieldValue is the value a field pointer points to, nil for NULL.
func fieldValue(ptr any) any {
	v := reflect.ValueOf(ptr).Elem()
	for v.Kind() == reflect.Pointer {
		if v.IsNil() {
			return nil
		}
		v = v.Elem()
	}
	return v.Interface()
}

// keyText makes values of the two sides of a relation comparable (int32 and int64 alike).
func keyText(v any) string { return fmt.Sprint(v) }

// relationChunk is how many keys one query of a relation takes: the SQLite query API allows
// 100 parameters per statement (ADR-0064), as in Strata's TypeScript runtime.
const relationChunk = 90

// loader returns the function that loads the target rows of a relation for source keys, with
// each row's source key as text.
func loader[C, I, U, K any](def *RelationDef, target *Spec[C, I, U, K]) loadFunc[C] {
	return func(ctx context.Context, db *DB, o options, keys []any) ([]C, []string, error) {
		t := Table[C, I, U, K]{spec: target, db: db}
		var rows []C
		var rowKeys []string
		for start := 0; start < len(keys); start += relationChunk {
			chunk := keys[start:min(start+relationChunk, len(keys))]
			b, err := t.relatedQuery(def, o, chunk)
			if err != nil {
				return nil, nil, err
			}
			err = db.conn.query(ctx, b.sql.String(), b.args, func(scan func(dest ...any) error) error {
				r, dest := t.scanRow()
				var key string
				if def.Through != nil {
					holder := keyHolder(def.Through.Columns[def.ThroughSource].Kind)
					dest = append(dest, &scanner{dialect: db.dialect, column: &def.Through.Columns[def.ThroughSource], dest: holder})
					if err := scan(dest...); err != nil {
						return fmt.Errorf("strata: %s: %w", target.def.Name, err)
					}
					key = keyText(reflect.ValueOf(holder).Elem().Interface())
				} else {
					if err := scan(dest...); err != nil {
						return fmt.Errorf("strata: %s: %w", target.def.Name, err)
					}
					key = keyText(fieldValue(target.fields(r)[def.TargetColumn]))
				}
				rows = append(rows, *r)
				rowKeys = append(rowKeys, key)
				return nil
			})
			if err != nil {
				return nil, nil, err
			}
		}
		if len(o.with) > 0 && len(rows) > 0 {
			if err := loadWith(ctx, db, target, rows, o.with); err != nil {
				return nil, nil, err
			}
		}
		return rows, rowKeys, nil
	}
}

func keyHolder(kind Kind) any {
	switch kind {
	case KindInteger, KindBigint:
		return new(int64)
	case KindReal:
		return new(float64)
	case KindBoolean:
		return new(bool)
	}
	return new(string)
}

// relatedQuery selects the rows of the relation's target for a chunk of source keys:
//
//	SELECT target.* [, through.source] FROM target [JOIN through ON …]
//	WHERE <tenant> AND <where> AND key IN (…) ORDER BY …
//
// With Limit or Offset the rows are numbered per parent (ROW_NUMBER() OVER (PARTITION BY key))
// and a window of each parent's rows is kept, as Strata's TypeScript runtime does.
func (t Table[C, I, U, K]) relatedQuery(def *RelationDef, o options, keys []any) (*builder, error) {
	b, err := t.start()
	if err != nil {
		return nil, err
	}
	target := def.Target
	keyDef, keyIndex := target, def.TargetColumn
	if def.Through != nil {
		if err := checkDialect(def.Through, t.db); err != nil {
			return nil, err
		}
		b.joined = []*TableDef{def.Through}
		b.qualify = true
		keyDef, keyIndex = def.Through, def.ThroughSource
	}
	window := o.limit > 0 || o.offset > 0
	if o.limit < 0 || o.offset < 0 {
		return nil, invalidf("a negative limit or offset")
	}
	b.sql.WriteString("SELECT ")
	if window {
		for i := range target.Columns {
			if i > 0 {
				b.sql.WriteString(", ")
			}
			fmt.Fprintf(&b.sql, `"__strata_c%d"`, i)
		}
		if def.Through != nil {
			b.sql.WriteString(`, "__strata_parent"`)
		}
		b.sql.WriteString(` FROM (SELECT `)
	}
	for i := range target.Columns {
		if i > 0 {
			b.sql.WriteString(", ")
		}
		if err := b.selected(target, i); err != nil {
			return nil, err
		}
		if window {
			fmt.Fprintf(&b.sql, ` AS "__strata_c%d"`, i)
		}
	}
	if def.Through != nil {
		b.sql.WriteString(", ")
		if err := b.column(keyDef, keyIndex); err != nil {
			return nil, err
		}
		b.sql.WriteString(` AS "__strata_parent"`)
	}
	if window {
		b.sql.WriteString(", ROW_NUMBER() OVER (PARTITION BY ")
		if err := b.column(keyDef, keyIndex); err != nil {
			return nil, err
		}
		if err := b.orderBy(o.order); err != nil {
			return nil, err
		}
		b.sql.WriteString(`) AS "__strata_rn"`)
	}
	b.sql.WriteString(" FROM ")
	b.quote(target.Name)
	if def.Through != nil {
		b.sql.WriteString(" INNER JOIN ")
		b.quote(def.Through.Name)
		b.sql.WriteString(" ON ")
		on := append([]Cond{columnsEqual(def.Through, def.ThroughTarget, target, def.TargetColumn)}, tenantCondOf(def.Through, t.db)...)
		if err := And(on...).render(b); err != nil {
			return nil, err
		}
	}
	conds := append(append([]Cond(nil), o.where...), t.tenantCond()...)
	conds = append(conds, in(keyDef, keyIndex, false, keys))
	if err := b.where(conds); err != nil {
		return nil, err
	}
	if !window {
		return b, b.orderBy(o.order)
	}
	fmt.Fprintf(&b.sql, `) AS "__strata_sub" WHERE "__strata_rn" > %d`, o.offset)
	if o.limit > 0 {
		fmt.Fprintf(&b.sql, ` AND "__strata_rn" <= %d`, o.offset+o.limit)
	}
	b.sql.WriteString(` ORDER BY "__strata_rn"`)
	return b, nil
}

// columnsEqual is a.column = b.column.
func columnsEqual(a *TableDef, ai int, other *TableDef, bi int) Cond {
	return Cond{render: func(b *builder) error {
		if err := b.column(a, ai); err != nil {
			return err
		}
		b.sql.WriteString(" = ")
		return b.column(other, bi)
	}}
}
