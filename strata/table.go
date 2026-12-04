package strata

import (
	"context"
	"crypto/rand"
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

// Option configures First, List, Count and Page.
type Option func(*options)

type options struct {
	where  []Cond
	order  []Order
	limit  int
	offset int
}

// Where adds conditions; all of them must hold.
func Where(conds ...Cond) Option {
	return func(o *options) { o.where = append(o.where, conds...) }
}

// OrderBy adds terms to ORDER BY.
func OrderBy(orders ...Order) Option {
	return func(o *options) { o.order = append(o.order, orders...) }
}

// Limit returns at most n rows.
func Limit(n int) Option { return func(o *options) { o.limit = n } }

// Offset skips n rows (Page uses its cursor instead).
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

func (t Table[R, I, U, K]) start() (*builder, error) {
	def := t.spec.def
	if def.Dialect != "" && def.Dialect != t.db.dialect {
		return nil, fmt.Errorf("%w: table %s is declared for %s, the database is %s", ErrUnsupported, def.Name, def.Dialect, t.db.dialect)
	}
	return &builder{dialect: t.db.dialect, table: def}, nil
}

// tenantCond is the tenant filter inside WithTenant, if the table has a tenant column.
func (t Table[R, I, U, K]) tenantCond() []Cond {
	def := t.spec.def
	if def.tenant < 0 || t.db.tenant == nil {
		return nil
	}
	id := t.db.tenant.id
	return []Cond{compare(def, def.tenant, "=", id)}
}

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

func (t Table[R, I, U, K]) rows(ctx context.Context, b *builder) ([]R, error) {
	if b.err != nil {
		return nil, b.err
	}
	var out []R
	err := t.db.conn.query(ctx, b.sql.String(), b.args, func(scan func(dest ...any) error) error {
		r, dest := t.scanRow()
		if err := scan(dest...); err != nil {
			return fmt.Errorf("strata: %s: %w", t.spec.def.Name, err)
		}
		out = append(out, *r)
		return nil
	})
	return out, err
}

func (t Table[R, I, U, K]) one(ctx context.Context, b *builder) (*R, error) {
	rows, err := t.rows(ctx, b)
	if err != nil {
		return nil, err
	}
	if len(rows) == 0 {
		return nil, fmt.Errorf("%w in %s", ErrNotFound, t.spec.def.Name)
	}
	return &rows[0], nil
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
	if len(o.order) > 0 {
		b.sql.WriteString(" ORDER BY ")
		for i, ord := range o.order {
			if i > 0 {
				b.sql.WriteString(", ")
			}
			if ord.def == nil {
				return nil, invalidf("an empty order")
			}
			if err := b.column(ord.def, ord.index); err != nil {
				return nil, err
			}
			if ord.desc {
				b.sql.WriteString(" DESC")
			} else {
				b.sql.WriteString(" ASC")
			}
		}
	}
	if o.limit < 0 || o.offset < 0 {
		return nil, invalidf("a negative limit or offset")
	}
	if o.limit > 0 {
		fmt.Fprintf(&b.sql, " LIMIT %d", o.limit)
	} else if o.offset > 0 && b.dialect == SQLite {
		b.sql.WriteString(" LIMIT -1")
	}
	if o.offset > 0 {
		fmt.Fprintf(&b.sql, " OFFSET %d", o.offset)
	}
	return b, nil
}

// Get returns the row with this primary key; ErrNotFound when there is none.
func (t Table[R, I, U, K]) Get(ctx context.Context, key K) (*R, error) {
	conds, err := t.keyConds(key)
	if err != nil {
		return nil, err
	}
	b, err := t.selectFrom(options{}, conds)
	if err != nil {
		return nil, err
	}
	return t.one(ctx, b)
}

// First returns the first row the options select; ErrNotFound when there is none.
func (t Table[R, I, U, K]) First(ctx context.Context, opts ...Option) (*R, error) {
	o := collect(opts)
	o.limit = 1
	b, err := t.selectFrom(o, nil)
	if err != nil {
		return nil, err
	}
	return t.one(ctx, b)
}

// List returns the rows the options select: Where, OrderBy, Limit, Offset.
func (t Table[R, I, U, K]) List(ctx context.Context, opts ...Option) ([]R, error) {
	b, err := t.selectFrom(collect(opts), nil)
	if err != nil {
		return nil, err
	}
	return t.rows(ctx, b)
}

// Count returns the number of rows the Where options select.
func (t Table[R, I, U, K]) Count(ctx context.Context, opts ...Option) (int64, error) {
	b, err := t.start()
	if err != nil {
		return 0, err
	}
	o := collect(opts)
	b.sql.WriteString("SELECT count(*) FROM ")
	b.quote(b.table.Name)
	if err := b.where(append(append([]Cond(nil), o.where...), t.tenantCond()...)); err != nil {
		return 0, err
	}
	var n int64
	err = t.db.conn.query(ctx, b.sql.String(), b.args, func(scan func(dest ...any) error) error {
		return scan(&n)
	})
	return n, err
}

// Insert inserts a row and returns it as stored (defaults and identities filled in). Inside
// WithTenant an unset tenant column gets the tenant.
func (t Table[R, I, U, K]) Insert(ctx context.Context, v I) (*R, error) {
	b, err := t.start()
	if err != nil {
		return nil, err
	}
	def := t.spec.def
	values := t.spec.insert(&v)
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
				return nil, fmt.Errorf("%w: %s.%s must be the current tenant", ErrTenant, def.Name, c.Name)
			}
			if !set && c.NotNull && !c.Default {
				return nil, fmt.Errorf("%w: set %s.%s, or insert inside WithTenant", ErrTenant, def.Name, c.Name)
			}
		}
		if !set && c.DefaultRandom && b.dialect == SQLite {
			value, set = randomUUID(), true
		}
		if !set {
			continue
		}
		columns = append(columns, i)
		params = append(params, value)
	}
	b.sql.WriteString("INSERT INTO ")
	b.quote(def.Name)
	if len(columns) == 0 {
		b.sql.WriteString(" DEFAULT VALUES")
	} else {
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
				return nil, err
			}
		}
		b.sql.WriteByte(')')
	}
	b.sql.WriteString(" RETURNING ")
	b.selectList()
	return t.one(ctx, b)
}

// set writes SET for the fields of an update that are set; false when none is.
func (t Table[R, I, U, K]) set(b *builder, v *U) (bool, error) {
	def := t.spec.def
	n := 0
	for i, raw := range t.spec.update(v) {
		o, ok := raw.(optional)
		if !ok {
			return false, invalidf("update field %s.%s is not a strata.Opt", def.Name, def.Columns[i].Name)
		}
		value, set := o.get()
		if !set {
			continue
		}
		if i == def.tenant && t.db.tenant != nil && !sameTenant(value, t.db.tenant.id) {
			return false, fmt.Errorf("%w: cannot move rows of %s to another tenant", ErrTenant, def.Name)
		}
		if n == 0 {
			b.sql.WriteString(" SET ")
		} else {
			b.sql.WriteString(", ")
		}
		n++
		b.quote(def.Columns[i].Name)
		b.sql.WriteString(" = ")
		if err := b.value(i, value); err != nil {
			return false, err
		}
	}
	return n > 0, nil
}

// Update changes the set fields of the row with this key and returns it; ErrNotFound when there
// is none. Without set fields it returns the row unchanged.
func (t Table[R, I, U, K]) Update(ctx context.Context, key K, v U) (*R, error) {
	conds, err := t.keyConds(key)
	if err != nil {
		return nil, err
	}
	b, err := t.start()
	if err != nil {
		return nil, err
	}
	b.sql.WriteString("UPDATE ")
	b.quote(b.table.Name)
	changed, err := t.set(b, &v)
	if err != nil {
		return nil, err
	}
	if !changed {
		return t.Get(ctx, key)
	}
	if err := b.where(append(conds, t.tenantCond()...)); err != nil {
		return nil, err
	}
	b.sql.WriteString(" RETURNING ")
	b.selectList()
	return t.one(ctx, b)
}

// UpdateWhere changes the set fields of every row the conditions select (at least one; All()
// for every row) and returns how many rows changed.
func (t Table[R, I, U, K]) UpdateWhere(ctx context.Context, v U, conds ...Cond) (int64, error) {
	if len(conds) == 0 {
		return 0, invalidf("UpdateWhere needs a condition (strata.All() for every row)")
	}
	b, err := t.start()
	if err != nil {
		return 0, err
	}
	b.sql.WriteString("UPDATE ")
	b.quote(b.table.Name)
	changed, err := t.set(b, &v)
	if err != nil || !changed {
		return 0, err
	}
	if err := b.where(append(append([]Cond(nil), conds...), t.tenantCond()...)); err != nil {
		return 0, err
	}
	return t.db.conn.exec(ctx, b.sql.String(), b.args)
}

// Delete deletes the row with this key; ErrNotFound when there is none.
func (t Table[R, I, U, K]) Delete(ctx context.Context, key K) error {
	conds, err := t.keyConds(key)
	if err != nil {
		return err
	}
	n, err := t.deleteWhere(ctx, conds)
	if err == nil && n == 0 {
		return fmt.Errorf("%w in %s", ErrNotFound, t.spec.def.Name)
	}
	return err
}

// DeleteWhere deletes every row the conditions select (at least one; All() for every row) and
// returns how many.
func (t Table[R, I, U, K]) DeleteWhere(ctx context.Context, conds ...Cond) (int64, error) {
	if len(conds) == 0 {
		return 0, invalidf("DeleteWhere needs a condition (strata.All() for every row)")
	}
	return t.deleteWhere(ctx, conds)
}

func (t Table[R, I, U, K]) deleteWhere(ctx context.Context, conds []Cond) (int64, error) {
	b, err := t.start()
	if err != nil {
		return 0, err
	}
	b.sql.WriteString("DELETE FROM ")
	b.quote(b.table.Name)
	if err := b.where(append(append([]Cond(nil), conds...), t.tenantCond()...)); err != nil {
		return 0, err
	}
	return t.db.conn.exec(ctx, b.sql.String(), b.args)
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
	rows, err := t.rows(ctx, b)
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
	return page, nil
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

// randomUUID is a version 4 UUID, as crypto.randomUUID() makes on Strata's TypeScript side.
func randomUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}
