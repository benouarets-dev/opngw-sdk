package strata

import (
	"context"
	"fmt"
)

// Query is the FROM clause of Select: a table and the tables joined to it.
//
//	rows, err := strata.Select(ctx,
//		strata.From(q.Customers).LeftJoinRel(db.CustomersRel.Orders),
//		func(r *Line) []strata.Field {
//			return []strata.Field{db.Customers.Name.Into(&r.Customer), db.Orders.Total.IntoPtr(&r.Total)}
//		},
//		strata.Where(db.Customers.Active.Eq(true)), strata.OrderBy(db.Customers.Name.Asc()))
type Query struct {
	db    *DB
	base  *TableDef
	joins []joinClause
	err   error
}

type joinClause struct {
	left bool
	def  *TableDef
	on   []Cond
}

// Source is a table of generated code bound to a database (q.Customers).
type Source interface {
	Def() *TableDef
	database() *DB
}

// From starts a query on a table; the query runs on the table's database (inside WithTenant:
// scoped to the tenant).
func From(t Source) *Query {
	return &Query{db: t.database(), base: t.Def()}
}

func (q *Query) tables() []*TableDef {
	out := []*TableDef{q.base}
	for _, j := range q.joins {
		out = append(out, j.def)
	}
	return out
}

func (q *Query) has(def *TableDef) bool {
	for _, d := range q.tables() {
		if d == def {
			return true
		}
	}
	return false
}

func (q *Query) add(left bool, def *TableDef, on []Cond) *Query {
	if q.err != nil {
		return q
	}
	if def == nil {
		q.err = invalidf("an empty table in a join")
		return q
	}
	if q.has(def) {
		q.err = invalidf("table %s is in the query twice (self-joins are not supported)", def.Name)
		return q
	}
	if len(on) == 0 {
		q.err = invalidf("a join of %s needs a condition", def.Name)
		return q
	}
	q.joins = append(q.joins, joinClause{left: left, def: def, on: on})
	return q
}

// Join adds INNER JOIN table ON conditions (e.g. db.Orders.CustomerID.EqCol(db.Customers.ID)).
func (q *Query) Join(t interface{ Def() *TableDef }, on ...Cond) *Query {
	return q.add(false, t.Def(), on)
}

// LeftJoin adds LEFT JOIN table ON conditions; its columns may be NULL (select them with
// IntoPtr).
func (q *Query) LeftJoin(t interface{ Def() *TableDef }, on ...Cond) *Query {
	return q.add(true, t.Def(), on)
}

// JoinRel joins the target of a relation whose source is already in the query (many-to-many:
// the join table, then the target).
func (q *Query) JoinRel(r Related) *Query { return q.joinRel(false, r) }

// LeftJoinRel is JoinRel with LEFT JOINs.
func (q *Query) LeftJoinRel(r Related) *Query { return q.joinRel(true, r) }

func (q *Query) joinRel(left bool, r Related) *Query {
	if q.err != nil {
		return q
	}
	d := r.Def()
	if !q.has(d.Source) {
		q.err = invalidf("relation %s.%s: %s is not in the query", d.Source.Name, d.Name, d.Source.Name)
		return q
	}
	if d.Through != nil {
		q.add(left, d.Through, []Cond{columnsEqual(d.Through, d.ThroughSource, d.Source, d.SourceColumn)})
		return q.add(left, d.Target, []Cond{columnsEqual(d.Target, d.TargetColumn, d.Through, d.ThroughTarget)})
	}
	return q.add(left, d.Target, []Cond{columnsEqual(d.Target, d.TargetColumn, d.Source, d.SourceColumn)})
}

// Select runs the query and returns a row of R per result row: fields says which column goes
// into which field of R (Col.Into, Col.IntoPtr), so the types are checked by the compiler.
// Options: Where and OrderBy on any table of the query, Limit, Offset. Inside WithTenant every
// table with a tenant column is scoped: the first in WHERE, joined ones in their ON condition.
func Select[R any](ctx context.Context, q *Query, fields func(r *R) []Field, opts ...Option) ([]R, error) {
	if q.err != nil {
		return nil, q.err
	}
	o := collect(opts)
	if err := noWith(o, "Select"); err != nil {
		return nil, err
	}
	b := &builder{dialect: q.db.dialect, table: q.base, qualify: true}
	for _, j := range q.joins {
		b.joined = append(b.joined, j.def)
	}
	for _, def := range q.tables() {
		if err := checkDialect(def, q.db); err != nil {
			return nil, err
		}
	}
	var probe R
	selected := fields(&probe)
	if len(selected) == 0 {
		return nil, invalidf("Select needs at least one field")
	}
	b.sql.WriteString("SELECT ")
	for i, f := range selected {
		if i > 0 {
			b.sql.WriteString(", ")
		}
		if f.expr != nil {
			if f.def == nil || !b.has(f.def) {
				return nil, invalidf("an expression over a table that is not in the query")
			}
			if err := f.expr(b); err != nil {
				return nil, err
			}
		} else if err := b.selected(f.def, f.index); err != nil {
			return nil, err
		}
	}
	b.sql.WriteString(" FROM ")
	b.quote(q.base.Name)
	for _, j := range q.joins {
		if j.left {
			b.sql.WriteString(" LEFT JOIN ")
		} else {
			b.sql.WriteString(" INNER JOIN ")
		}
		b.quote(j.def.Name)
		b.sql.WriteString(" ON ")
		if err := And(append(append([]Cond(nil), j.on...), tenantCondOf(j.def, q.db)...)...).render(b); err != nil {
			return nil, err
		}
	}
	if err := b.where(append(append([]Cond(nil), o.where...), tenantCondOf(q.base, q.db)...)); err != nil {
		return nil, err
	}
	if err := b.orderBy(o.order); err != nil {
		return nil, err
	}
	if err := b.limits(o.limit, o.offset); err != nil {
		return nil, err
	}
	var out []R
	err := q.db.conn.query(ctx, b.sql.String(), b.args, func(scan func(dest ...any) error) error {
		var r R
		fs := fields(&r)
		if len(fs) != len(selected) {
			return invalidf("fields returned %d fields, then %d", len(selected), len(fs))
		}
		dest := make([]any, len(fs))
		for i, f := range fs {
			if f.expr != nil {
				dest[i] = &exprScanner{dest: f.dest}
			} else {
				dest[i] = &scanner{dialect: q.db.dialect, column: &f.def.Columns[f.index], dest: f.dest}
			}
		}
		if err := scan(dest...); err != nil {
			return fmt.Errorf("strata: %w", err)
		}
		out = append(out, r)
		return nil
	})
	return out, err
}
