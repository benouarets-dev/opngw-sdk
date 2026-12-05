package strata

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"reflect"
	"strings"
)

// Table runs the queries of one table on a database. R is the row, I the insert, U the update
// and K the key type that generated code declares.
type Table[R, I, U, K any] struct {
	spec *Spec[R, I, U, K]
	db   *DB
}

// Def returns the table's definition.
func (t Table[R, I, U, K]) Def() *TableDef { return t.spec.def }

func (t Table[R, I, U, K]) database() *DB { return t.db }

// Option configures Get, First, List, Count and Page (and the relations With loads).
type Option func(*options)

type options struct {
	where  []Cond
	order  []Order
	limit  int
	offset int
	with   []withLoader
}

// Where adds conditions; all of them must hold.
func Where(conds ...Cond) Option {
	return func(o *options) { o.where = append(o.where, conds...) }
}

// OrderBy adds terms to ORDER BY.
func OrderBy(orders ...Order) Option {
	return func(o *options) { o.order = append(o.order, orders...) }
}

// Limit returns at most n rows. In With it is a limit per parent row.
func Limit(n int) Option { return func(o *options) { o.limit = n } }

// Offset skips n rows (Page uses its cursor instead). In With it skips per parent row.
func Offset(n int) Option { return func(o *options) { o.offset = n } }

func collect(opts []Option) options {
	var o options
	for _, opt := range opts {
		if opt != nil {
			opt(&o)
		}
	}
	return o
}

// Page is one page of Table.Page: Next is the cursor of the following page, "" after the last.
type Page[R any] struct {
	Rows []R
	Next string
}

// stmt is one statement, run alone or in a batch: row is called for every row of a statement
// that returns rows, done once afterwards with the number of changed rows (statements without
// rows) .
type stmt struct {
	sql  string
	args []any
	rows bool
	row  func(scan func(dest ...any) error) error
	done func(changes int64) error
}

// run runs a statement on its own.
func (db *DB) run(ctx context.Context, s *stmt) error {
	var changes int64
	if s.rows {
		if err := db.conn.query(ctx, s.sql, s.args, s.row); err != nil {
			return err
		}
	} else {
		n, err := db.conn.exec(ctx, s.sql, s.args)
		if err != nil {
			return err
		}
		changes = n
	}
	if s.done != nil {
		return s.done(changes)
	}
	return nil
}

func (t Table[R, I, U, K]) start() (*builder, error) {
	def := t.spec.def
	if err := checkDialect(def, t.db); err != nil {
		return nil, err
	}
	return &builder{dialect: t.db.dialect, table: def}, nil
}

func checkDialect(def *TableDef, db *DB) error {
	if def.Dialect != "" && def.Dialect != db.dialect {
		return fmt.Errorf("%w: table %s is declared for %s, the database is %s", ErrUnsupported, def.Name, def.Dialect, db.dialect)
	}
	return nil
}

// tenantCondOf is the tenant filter of a table inside WithTenant, if it has a tenant column.
func tenantCondOf(def *TableDef, db *DB) []Cond {
	if def.tenant < 0 || db.tenant == nil {
		return nil
	}
	return []Cond{compare(def, def.tenant, "=", db.tenant.id)}
}

func (t Table[R, I, U, K]) tenantCond() []Cond { return tenantCondOf(t.spec.def, t.db) }

func (t Table[R, I, U, K]) keyConds(key K) ([]Cond, error) {
	def := t.spec.def
	if t.spec.key == nil {
		return nil, fmt.Errorf("%w: %s", ErrNoPrimaryKey, def.Name)
	}
	values := t.spec.key(key)
	conds := make([]Cond, len(def.pk))
	for i, index := range def.pk {
		conds[i] = compare(def, index, "=", values[i])
	}
	return conds, nil
}

// scanRow returns a row and the scan destinations for its columns.
func (t Table[R, I, U, K]) scanRow() (*R, []any) {
	r := new(R)
	fields := t.spec.fields(r)
	dest := make([]any, len(fields))
	for i, f := range fields {
		dest[i] = &scanner{dialect: t.db.dialect, column: &t.spec.def.Columns[i], dest: f}
	}
	return r, dest
}

// rowsStmt is a statement that returns rows of the table.
func (t Table[R, I, U, K]) rowsStmt(b *builder) (*stmt, func() ([]R, error)) {
	var out []R
	s := &stmt{sql: b.sql.String(), args: b.args, rows: true}
	s.row = func(scan func(dest ...any) error) error {
		r, dest := t.scanRow()
		if err := scan(dest...); err != nil {
			return fmt.Errorf("strata: %s: %w", t.spec.def.Name, err)
		}
		out = append(out, *r)
		return nil
	}
	return s, func() ([]R, error) { return out, nil }
}

// oneStmt is a statement that returns one row of the table; ErrNotFound without one.
func (t Table[R, I, U, K]) oneStmt(b *builder) (*stmt, func() (*R, error)) {
	s, rows := t.rowsStmt(b)
	return s, func() (*R, error) {
		out, _ := rows()
		if len(out) == 0 {
			return nil, fmt.Errorf("%w in %s", ErrNotFound, t.spec.def.Name)
		}
		return &out[0], nil
	}
}

// execStmt is a statement without rows that reports how many rows it changed.
func execStmt(b *builder) (*stmt, func() (int64, error)) {
	var n int64
	s := &stmt{sql: b.sql.String(), args: b.args}
	s.done = func(changes int64) error {
		n = changes
		return nil
	}
	return s, func() (int64, error) { return n, nil }
}

// do runs a prepared statement and returns its result: do[T](ctx, db)(t.prepX(…)).
func do[T any](ctx context.Context, db *DB) func(s *stmt, result func() (T, error), err error) (T, error) {
	return func(s *stmt, result func() (T, error), err error) (T, error) {
		var zero T
		if err != nil {
			return zero, err
		}
		if err := db.run(ctx, s); err != nil {
			return zero, err
		}
		return result()
	}
}

func (t Table[R, I, U, K]) selectFrom(o options, extra []Cond) (*builder, error) {
	b, err := t.start()
	if err != nil {
		return nil, err
	}
	b.sql.WriteString("SELECT ")
	b.selectList()
	b.sql.WriteString(" FROM ")
	b.quote(b.table.Name)
	conds := append(append(append([]Cond(nil), o.where...), extra...), t.tenantCond()...)
	if err := b.where(conds); err != nil {
		return nil, err
	}
	if err := b.orderBy(o.order); err != nil {
		return nil, err
	}
	if err := b.limits(o.limit, o.offset); err != nil {
		return nil, err
	}
	return b, nil
}

func (b *builder) orderBy(order []Order) error {
	if len(order) == 0 {
		return nil
	}
	b.sql.WriteString(" ORDER BY ")
	return b.orderTerms(order)
}

func (b *builder) orderTerms(order []Order) error {
	for i, ord := range order {
		if i > 0 {
			b.sql.WriteString(", ")
		}
		if ord.def == nil {
			return invalidf("an empty order")
		}
		if ord.expr != nil {
			if !b.has(ord.def) {
				return invalidf("an expression over %s in a query on %s", ord.def.Name, b.table.Name)
			}
			if err := ord.expr(b); err != nil {
				return err
			}
		} else if err := b.column(ord.def, ord.index); err != nil {
			return err
		}
		if ord.desc {
			b.sql.WriteString(" DESC")
		} else {
			b.sql.WriteString(" ASC")
		}
	}
	return nil
}

func (b *builder) limits(limit, offset int) error {
	if limit < 0 || offset < 0 {
		return invalidf("a negative limit or offset")
	}
	if limit > 0 {
		fmt.Fprintf(&b.sql, " LIMIT %d", limit)
	} else if offset > 0 && b.dialect == SQLite {
		b.sql.WriteString(" LIMIT -1")
	}
	if offset > 0 {
		fmt.Fprintf(&b.sql, " OFFSET %d", offset)
	}
	return nil
}

// loaded runs the With options of o on rows the table returned.
func (t Table[R, I, U, K]) loaded(ctx context.Context, rows []R, o options, err error) ([]R, error) {
	if err != nil || len(o.with) == 0 || len(rows) == 0 {
		return rows, err
	}
	return rows, loadWith(ctx, t.db, t.spec, rows, o.with)
}

func noWith(o options, what string) error {
	if len(o.with) > 0 {
		return fmt.Errorf("%w: With in %s", ErrUnsupported, what)
	}
	return nil
}

func (t Table[R, I, U, K]) prepGet(key K, o options) (*stmt, func() (*R, error), error) {
	conds, err := t.keyConds(key)
	if err != nil {
		return nil, nil, err
	}
	b, err := t.selectFrom(o, conds)
	if err != nil {
		return nil, nil, err
	}
	s, res := t.oneStmt(b)
	return s, res, nil
}

// Get returns the row with this primary key; ErrNotFound when there is none. Options: With
// (relations) and Where.
func (t Table[R, I, U, K]) Get(ctx context.Context, key K, opts ...Option) (*R, error) {
	o := collect(opts)
	r, err := do[*R](ctx, t.db)(t.prepGet(key, o))
	return t.loadOne(ctx, r, o, err)
}

func (t Table[R, I, U, K]) loadOne(ctx context.Context, r *R, o options, err error) (*R, error) {
	if err != nil {
		return nil, err
	}
	rows, err := t.loaded(ctx, []R{*r}, o, nil)
	if err != nil {
		return nil, err
	}
	return &rows[0], nil
}

func (t Table[R, I, U, K]) prepFirst(o options) (*stmt, func() (*R, error), error) {
	o.limit = 1
	b, err := t.selectFrom(o, nil)
	if err != nil {
		return nil, nil, err
	}
	s, res := t.oneStmt(b)
	return s, res, nil
}

// First returns the first row the options select; ErrNotFound when there is none.
func (t Table[R, I, U, K]) First(ctx context.Context, opts ...Option) (*R, error) {
	o := collect(opts)
	r, err := do[*R](ctx, t.db)(t.prepFirst(o))
	return t.loadOne(ctx, r, o, err)
}

func (t Table[R, I, U, K]) prepList(o options) (*stmt, func() ([]R, error), error) {
	b, err := t.selectFrom(o, nil)
	if err != nil {
		return nil, nil, err
	}
	s, res := t.rowsStmt(b)
	return s, res, nil
}

// List returns the rows the options select: Where, OrderBy, Limit, Offset, With.
func (t Table[R, I, U, K]) List(ctx context.Context, opts ...Option) ([]R, error) {
	o := collect(opts)
	rows, err := do[[]R](ctx, t.db)(t.prepList(o))
	return t.loaded(ctx, rows, o, err)
}

func (t Table[R, I, U, K]) prepCount(o options) (*stmt, func() (int64, error), error) {
	b, err := t.start()
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString("SELECT count(*) FROM ")
	b.quote(b.table.Name)
	if err := b.where(append(append([]Cond(nil), o.where...), t.tenantCond()...)); err != nil {
		return nil, nil, err
	}
	var n int64
	s := &stmt{sql: b.sql.String(), args: b.args, rows: true}
	s.row = func(scan func(dest ...any) error) error { return scan(&n) }
	return s, func() (int64, error) { return n, nil }, nil
}

// Count returns the number of rows the Where options select.
func (t Table[R, I, U, K]) Count(ctx context.Context, opts ...Option) (int64, error) {
	return do[int64](ctx, t.db)(t.prepCount(collect(opts)))
}

// insertColumns returns the columns and values an insert writes: set fields, the tenant inside
// WithTenant, generated defaults.
func (t Table[R, I, U, K]) insertColumns(v *I) ([]int, []any, error) {
	def := t.spec.def
	values := t.spec.insert(v)
	var columns []int
	var params []any
	for i, raw := range values {
		c := &def.Columns[i]
		value, set := raw, true
		if o, ok := raw.(optional); ok {
			value, set = o.get()
		}
		if i == def.tenant {
			if !set && t.db.tenant != nil {
				value, set = t.db.tenant.id, true
			}
			if set && t.db.tenant != nil && !sameTenant(value, t.db.tenant.id) {
				return nil, nil, fmt.Errorf("%w: %s.%s must be the current tenant", ErrTenant, def.Name, c.Name)
			}
			if !set && c.NotNull && !c.Default {
				return nil, nil, fmt.Errorf("%w: set %s.%s, or insert inside WithTenant", ErrTenant, def.Name, c.Name)
			}
		}
		if !set && c.Generate != "" {
			g, err := c.Generate.Generate()
			if err != nil {
				return nil, nil, fmt.Errorf("%s.%s: %w", def.Name, c.Name, err)
			}
			value, set = g, true
		}
		if !set && c.DefaultRandom && t.db.dialect == SQLite {
			value, set = randomUUID(), true
		}
		if !set {
			continue
		}
		columns = append(columns, i)
		params = append(params, value)
	}
	return columns, params, nil
}

// insertInto writes INSERT INTO … VALUES … of an insert.
func (t Table[R, I, U, K]) insertInto(v *I) (*builder, []int, error) {
	b, err := t.start()
	if err != nil {
		return nil, nil, err
	}
	def := t.spec.def
	columns, params, err := t.insertColumns(v)
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString("INSERT INTO ")
	b.quote(def.Name)
	if len(columns) == 0 {
		b.sql.WriteString(" DEFAULT VALUES")
		return b, columns, nil
	}
	b.sql.WriteString(" (")
	for n, i := range columns {
		if n > 0 {
			b.sql.WriteString(", ")
		}
		b.quote(def.Columns[i].Name)
	}
	b.sql.WriteString(") VALUES (")
	for n, i := range columns {
		if n > 0 {
			b.sql.WriteString(", ")
		}
		if err := b.value(i, params[n]); err != nil {
			return nil, nil, err
		}
	}
	b.sql.WriteByte(')')
	return b, columns, nil
}

func (t Table[R, I, U, K]) prepInsert(v I) (*stmt, func() (*R, error), error) {
	b, _, err := t.insertInto(&v)
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString(" RETURNING ")
	b.selectList()
	s, res := t.oneStmt(b)
	return s, res, nil
}

// Insert inserts a row and returns it as stored (defaults and identities filled in). Inside
// WithTenant an unset tenant column gets the tenant.
func (t Table[R, I, U, K]) Insert(ctx context.Context, v I) (*R, error) {
	return do[*R](ctx, t.db)(t.prepInsert(v))
}

// setValues returns the columns and values of the set fields of an update.
func (t Table[R, I, U, K]) setValues(v *U) ([]int, []any, error) {
	def := t.spec.def
	var columns []int
	var values []any
	for i, raw := range t.spec.update(v) {
		o, ok := raw.(optional)
		if !ok {
			return nil, nil, invalidf("update field %s.%s is not a strata.Opt", def.Name, def.Columns[i].Name)
		}
		value, set := o.get()
		if !set {
			continue
		}
		if i == def.tenant && t.db.tenant != nil && !sameTenant(value, t.db.tenant.id) {
			return nil, nil, fmt.Errorf("%w: cannot move rows of %s to another tenant", ErrTenant, def.Name)
		}
		columns = append(columns, i)
		values = append(values, value)
	}
	return columns, values, nil
}

// set writes SET for the fields of an update that are set; false when none is.
func (t Table[R, I, U, K]) set(b *builder, v *U) (bool, error) {
	columns, values, err := t.setValues(v)
	if err != nil || len(columns) == 0 {
		return false, err
	}
	b.sql.WriteString(" SET ")
	for n, i := range columns {
		if n > 0 {
			b.sql.WriteString(", ")
		}
		b.quote(t.spec.def.Columns[i].Name)
		b.sql.WriteString(" = ")
		if err := b.value(i, values[n]); err != nil {
			return false, err
		}
	}
	return true, nil
}

func (t Table[R, I, U, K]) prepUpdate(key K, v U) (*stmt, func() (*R, error), error) {
	conds, err := t.keyConds(key)
	if err != nil {
		return nil, nil, err
	}
	b, err := t.start()
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString("UPDATE ")
	b.quote(b.table.Name)
	changed, err := t.set(b, &v)
	if err != nil {
		return nil, nil, err
	}
	if !changed {
		return t.prepGet(key, options{})
	}
	if err := b.where(append(conds, t.tenantCond()...)); err != nil {
		return nil, nil, err
	}
	b.sql.WriteString(" RETURNING ")
	b.selectList()
	s, res := t.oneStmt(b)
	return s, res, nil
}

// Update changes the set fields of the row with this key and returns it; ErrNotFound when there
// is none. Without set fields it returns the row unchanged.
func (t Table[R, I, U, K]) Update(ctx context.Context, key K, v U) (*R, error) {
	return do[*R](ctx, t.db)(t.prepUpdate(key, v))
}

func (t Table[R, I, U, K]) prepUpdateWhere(v U, conds []Cond) (*stmt, func() (int64, error), error) {
	if len(conds) == 0 {
		return nil, nil, invalidf("UpdateWhere needs a condition (strata.All() for every row)")
	}
	b, err := t.start()
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString("UPDATE ")
	b.quote(b.table.Name)
	changed, err := t.set(b, &v)
	if err != nil {
		return nil, nil, err
	}
	if !changed {
		// Nothing to write: a statement that changes nothing (a batch keeps its order).
		b = &builder{dialect: b.dialect, table: b.table}
		b.sql.WriteString("SELECT 0 WHERE 1 = 0")
		s := &stmt{sql: b.sql.String(), rows: true, row: func(func(...any) error) error { return nil }}
		return s, func() (int64, error) { return 0, nil }, nil
	}
	if err := b.where(append(append([]Cond(nil), conds...), t.tenantCond()...)); err != nil {
		return nil, nil, err
	}
	s, res := execStmt(b)
	return s, res, nil
}

// UpdateWhere changes the set fields of every row the conditions select (at least one; All()
// for every row) and returns how many rows changed.
func (t Table[R, I, U, K]) UpdateWhere(ctx context.Context, v U, conds ...Cond) (int64, error) {
	return do[int64](ctx, t.db)(t.prepUpdateWhere(v, conds))
}

func (t Table[R, I, U, K]) prepDelete(key K) (*stmt, func() (struct{}, error), error) {
	conds, err := t.keyConds(key)
	if err != nil {
		return nil, nil, err
	}
	s, n, err := t.prepDeleteWhere(conds, true)
	if err != nil {
		return nil, nil, err
	}
	return s, func() (struct{}, error) {
		if changed, _ := n(); changed == 0 {
			return struct{}{}, fmt.Errorf("%w in %s", ErrNotFound, t.spec.def.Name)
		}
		return struct{}{}, nil
	}, nil
}

// Delete deletes the row with this key; ErrNotFound when there is none.
func (t Table[R, I, U, K]) Delete(ctx context.Context, key K) error {
	_, err := do[struct{}](ctx, t.db)(t.prepDelete(key))
	return err
}

func (t Table[R, I, U, K]) prepDeleteWhere(conds []Cond, byKey bool) (*stmt, func() (int64, error), error) {
	if len(conds) == 0 && !byKey {
		return nil, nil, invalidf("DeleteWhere needs a condition (strata.All() for every row)")
	}
	b, err := t.start()
	if err != nil {
		return nil, nil, err
	}
	b.sql.WriteString("DELETE FROM ")
	b.quote(b.table.Name)
	if err := b.where(append(append([]Cond(nil), conds...), t.tenantCond()...)); err != nil {
		return nil, nil, err
	}
	s, res := execStmt(b)
	return s, res, nil
}

// DeleteWhere deletes every row the conditions select (at least one; All() for every row) and
// returns how many.
func (t Table[R, I, U, K]) DeleteWhere(ctx context.Context, conds ...Cond) (int64, error) {
	return do[int64](ctx, t.db)(t.prepDeleteWhere(conds, false))
}

// Page returns up to limit rows after the cursor ("" for the first page), in the order of the
// OrderBy options followed by the primary key (keyset pagination: stable under inserts, no
// OFFSET). The ordering columns must be NOT NULL; a cursor only fits the ordering it came from.
func (t Table[R, I, U, K]) Page(ctx context.Context, cursor string, limit int, opts ...Option) (Page[R], error) {
	def := t.spec.def
	o := collect(opts)
	if limit <= 0 {
		return Page[R]{}, invalidf("a page needs a positive limit")
	}
	if o.limit != 0 || o.offset != 0 {
		return Page[R]{}, invalidf("Page takes its limit as an argument and no Offset")
	}
	if len(def.pk) == 0 {
		return Page[R]{}, fmt.Errorf("%w: %s (Page orders by it last)", ErrNoPrimaryKey, def.Name)
	}
	order := append([]Order(nil), o.order...)
	for _, ord := range order {
		if ord.expr != nil {
			return Page[R]{}, invalidf("Page orders by columns only, not by an expression such as Rank")
		}
	}
	for _, index := range def.pk {
		seen := false
		for _, ord := range order {
			seen = seen || (ord.def == def && ord.index == index)
		}
		if !seen {
			order = append(order, Order{def: def, index: index})
		}
	}
	terms := make([]string, len(order))
	for i, ord := range order {
		if ord.def != def {
			if ord.def == nil {
				return Page[R]{}, invalidf("an empty order")
			}
			return Page[R]{}, invalidf("column %s.%s in a query on %s", ord.def.Name, ord.def.Columns[ord.index].Name, def.Name)
		}
		c := def.Columns[ord.index]
		if !c.NotNull {
			return Page[R]{}, invalidf("cursor order by %s.%s, which may be NULL", def.Name, c.Name)
		}
		if !cursorKind(c) {
			return Page[R]{}, invalidf("cursor order by %s.%s of type %s", def.Name, c.Name, c.Kind)
		}
		dir := "asc"
		if ord.desc {
			dir = "desc"
		}
		terms[i] = c.Name + " " + dir
	}
	signature := def.Name + ":" + strings.Join(terms, ",")
	o.order = order
	o.limit = limit + 1
	var extra []Cond
	if cursor != "" {
		values, err := decodeCursor(cursor, signature, def, order)
		if err != nil {
			return Page[R]{}, err
		}
		extra = append(extra, after(def, order, values))
	}
	b, err := t.selectFrom(o, extra)
	if err != nil {
		return Page[R]{}, err
	}
	s, res := t.rowsStmt(b)
	rows, err := do[[]R](ctx, t.db)(s, res, nil)
	if err != nil {
		return Page[R]{}, err
	}
	page := Page[R]{Rows: rows}
	if len(rows) > limit {
		page.Rows = rows[:limit]
		last := &page.Rows[limit-1]
		fields := t.spec.fields(last)
		values := make([]any, len(order))
		for i, ord := range order {
			values[i] = reflect.ValueOf(fields[ord.index]).Elem().Interface()
		}
		if page.Next, err = encodeCursor(signature, def, order, values); err != nil {
			return Page[R]{}, err
		}
	}
	page.Rows, err = t.loaded(ctx, page.Rows, o, nil)
	return page, err
}

// after is the keyset condition: the rows after values in the order.
func after(def *TableDef, order []Order, values []any) Cond {
	var or []Cond
	for i := range order {
		var and []Cond
		for j := 0; j < i; j++ {
			and = append(and, compare(def, order[j].index, "=", values[j]))
		}
		op := ">"
		if order[i].desc {
			op = "<"
		}
		and = append(and, compare(def, order[i].index, op, values[i]))
		or = append(or, And(and...))
	}
	return Or(or...)
}

func cursorKind(c ColumnDef) bool {
	if c.Array {
		return false
	}
	switch c.Kind {
	case KindJSON, KindJSONB, KindBlob, KindVector:
		return false
	}
	return true
}

type cursorData struct {
	Order  string            `json:"o"`
	Values []json.RawMessage `json:"v"`
}

func encodeCursor(signature string, def *TableDef, order []Order, values []any) (string, error) {
	data := cursorData{Order: signature, Values: make([]json.RawMessage, len(values))}
	for i, v := range values {
		c := &def.Columns[order[i].index]
		plain, err := cursorValue(c, v)
		if err != nil {
			return "", err
		}
		if data.Values[i], err = json.Marshal(plain); err != nil {
			return "", err
		}
	}
	text, err := json.Marshal(data)
	if err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(text), nil
}

func decodeCursor(cursor, signature string, def *TableDef, order []Order) ([]any, error) {
	text, err := base64.RawURLEncoding.DecodeString(cursor)
	if err != nil {
		return nil, invalidf("not a cursor")
	}
	var data cursorData
	if err := json.Unmarshal(text, &data); err != nil {
		return nil, invalidf("not a cursor")
	}
	if data.Order != signature || len(data.Values) != len(order) {
		return nil, invalidf("the cursor belongs to another ordering")
	}
	out := make([]any, len(order))
	for i, raw := range data.Values {
		if out[i], err = fromCursor(&def.Columns[order[i].index], raw); err != nil {
			return nil, err
		}
	}
	return out, nil
}

func sameTenant(value, tenant any) bool {
	rv := reflect.ValueOf(value)
	for rv.IsValid() && rv.Kind() == reflect.Pointer {
		if rv.IsNil() {
			return false
		}
		rv = rv.Elem()
	}
	if !rv.IsValid() {
		return false
	}
	return fmt.Sprint(rv.Interface()) == fmt.Sprint(tenant)
}
