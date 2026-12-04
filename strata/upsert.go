package strata

import (
	"context"
	"fmt"
)

// Target is a conflict target of a table for upserts: its primary key or the columns of a
// unique constraint or index. Generated code declares one per key (<Table>On<Columns>).
type Target[R, U any] struct {
	def     *TableDef
	columns []int
}

// NewTarget declares a conflict target for generated code.
func NewTarget[R, U any](def *TableDef, columns ...int) Target[R, U] {
	for _, c := range columns {
		if c < 0 || c >= len(def.Columns) {
			panic(fmt.Sprintf("strata: table %s has no column %d", def.Name, c))
		}
	}
	return Target[R, U]{def: def, columns: columns}
}

// Conflict is what an upsert does on a conflict: built from a Target with DoNothing, DoUpdate
// or DoUpdateSet, optionally with Where.
type Conflict[R, U any] struct {
	target  Target[R, U]
	nothing bool
	columns []Column
	set     *U
	where   []Cond
}

// DoNothing keeps the existing row: ON CONFLICT (…) DO NOTHING. Upsert then returns
// ErrConflict.
func (t Target[R, U]) DoNothing() Conflict[R, U] {
	return Conflict[R, U]{target: t, nothing: true}
}

// DoUpdate writes the insert's values of the columns into the existing row (excluded.column).
// Without columns it writes every column the insert sets, except the target's.
func (t Target[R, U]) DoUpdate(columns ...Column) Conflict[R, U] {
	return Conflict[R, U]{target: t, columns: columns}
}

// DoUpdateSet writes the set fields of u into the existing row.
func (t Target[R, U]) DoUpdateSet(u U) Conflict[R, U] {
	return Conflict[R, U]{target: t, set: &u}
}

// Where updates the existing row only when the conditions hold (on its values); otherwise it
// is kept and Upsert returns ErrConflict.
func (c Conflict[R, U]) Where(conds ...Cond) Conflict[R, U] {
	c.where = append(append([]Cond(nil), c.where...), conds...)
	return c
}

func (t Table[R, I, U, K]) prepUpsert(v I, c Conflict[R, U]) (*stmt, func() (*R, error), error) {
	def := t.spec.def
	if c.target.def != def {
		if c.target.def == nil {
			return nil, nil, invalidf("an empty conflict target")
		}
		return nil, nil, invalidf("a conflict target of %s in an upsert into %s", c.target.def.Name, def.Name)
	}
	b, inserted, err := t.insertInto(&v)
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString(" ON CONFLICT (")
	for n, i := range c.target.columns {
		if n > 0 {
			b.sql.WriteString(", ")
		}
		b.quote(def.Columns[i].Name)
	}
	b.sql.WriteByte(')')
	if c.nothing {
		b.sql.WriteString(" DO NOTHING")
	} else {
		b.sql.WriteString(" DO UPDATE SET ")
		if err := t.conflictSet(b, c, inserted); err != nil {
			return nil, nil, err
		}
		b.qualify = true
		if err := b.where(append(append([]Cond(nil), c.where...), t.tenantCond()...)); err != nil {
			return nil, nil, err
		}
		b.qualify = false
	}
	b.sql.WriteString(" RETURNING ")
	b.selectList()
	s, rows := t.rowsStmt(b)
	return s, func() (*R, error) {
		out, _ := rows()
		if len(out) == 0 {
			return nil, fmt.Errorf("%w in %s", ErrConflict, def.Name)
		}
		return &out[0], nil
	}, nil
}

// conflictSet writes the assignments of DO UPDATE SET.
func (t Table[R, I, U, K]) conflictSet(b *builder, c Conflict[R, U], inserted []int) error {
	def := t.spec.def
	if c.set != nil {
		columns, values, err := t.setValues(c.set)
		if err != nil {
			return err
		}
		if len(columns) == 0 {
			return invalidf("DoUpdateSet on %s sets no field", def.Name)
		}
		for n, i := range columns {
			if n > 0 {
				b.sql.WriteString(", ")
			}
			b.quote(def.Columns[i].Name)
			b.sql.WriteString(" = ")
			if err := b.value(i, values[n]); err != nil {
				return err
			}
		}
		return nil
	}
	var columns []int
	if len(c.columns) > 0 {
		for _, col := range c.columns {
			if col == nil {
				return invalidf("an empty column")
			}
			d, i := col.column()
			if d != def {
				return invalidf("column %s.%s in an upsert into %s", d.Name, d.Columns[i].Name, def.Name)
			}
			columns = append(columns, i)
		}
	} else {
	next:
		for _, i := range inserted {
			for _, k := range c.target.columns {
				if i == k {
					continue next
				}
			}
			columns = append(columns, i)
		}
	}
	if len(columns) == 0 {
		return invalidf("DoUpdate on %s has no column to update", def.Name)
	}
	for n, i := range columns {
		if n > 0 {
			b.sql.WriteString(", ")
		}
		b.quote(def.Columns[i].Name)
		b.sql.WriteString(" = excluded.")
		b.quote(def.Columns[i].Name)
	}
	return nil
}

// Upsert inserts v or, on a conflict on the target, does what the conflict says
// (INSERT … ON CONFLICT … DO UPDATE / DO NOTHING) and returns the row as stored. When the
// existing row is kept (DoNothing, or a Where that does not hold) it returns ErrConflict.
// Inside WithTenant only a row of the tenant is updated: on SQLite a conflict with another
// tenant's row keeps it (ErrConflict), on PostgreSQL row-level security fails the statement.
func (t Table[R, I, U, K]) Upsert(ctx context.Context, v I, c Conflict[R, U]) (*R, error) {
	return do[*R](ctx, t.db)(t.prepUpsert(v, c))
}
