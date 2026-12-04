package strata

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"

	opngw "github.com/benouarets-dev/opngw-sdk"
)

// Errors of the runtime, for errors.Is.
var (
	// ErrNotFound: Get, First, Update or Delete found no row (inside WithTenant: no row of the
	// tenant).
	ErrNotFound = errors.New("strata: no row")
	// ErrConflict: an upsert kept the existing row (DoNothing, or a Where that did not hold).
	ErrConflict = errors.New("strata: conflict, the existing row was kept")
	// ErrTenant: a write names another tenant than the one of WithTenant, or an insert outside
	// WithTenant leaves the tenant column unset.
	ErrTenant = errors.New("strata: tenant mismatch")
	// ErrNoPrimaryKey: Get, Update or Delete on a table without a primary key.
	ErrNoPrimaryKey = errors.New("strata: the table has no primary key")
	// ErrUnsupported: the database cannot do this, e.g. an interactive transaction on the SQLite
	// binding (every call is one transaction there), or a table of the other dialect.
	ErrUnsupported = errors.New("strata: not supported by this database")
	// ErrInvalid: a value or option the runtime refuses (a value of the wrong type, a cursor of
	// another ordering, a nullable column in a cursor's ordering, …).
	ErrInvalid = errors.New("strata: invalid")
)

func invalidf(format string, args ...any) error {
	return fmt.Errorf("%w: "+format, append([]any{ErrInvalid}, args...)...)
}

// DefaultTenantSetting is the PostgreSQL setting WithTenant sets, as in Strata's TypeScript
// runtime and the policies of its migrations.
const DefaultTenantSetting = "app.tenant_id"

// DB is a database the generated queries run on: the SQLite binding of the SDK or a
// database/sql handle. It is safe for concurrent use; transactions and WithTenant hand their
// function a DB of their own.
type DB struct {
	dialect Dialect
	conn    runner
	sqlDB   *sql.DB
	tx      *sql.Tx
	depth   int
	tenant  *tenantScope
}

type tenantScope struct{ id any }

// runner runs statements; query calls each once per row with a function that scans it.
type runner interface {
	query(ctx context.Context, query string, args []any, each func(scan func(dest ...any) error) error) error
	exec(ctx context.Context, query string, args []any) (int64, error)
}

// NewSQLite returns a database on the SQLite binding of the opngw SDK (env.SQLite). Every call
// is one transaction there: Transaction fails with ErrUnsupported.
func NewSQLite(binding *opngw.SQLite) *DB {
	return &DB{dialect: SQLite, conn: bindingRunner{binding}}
}

// NewSQL returns a database on a database/sql handle of the dialect: PostgreSQL through pgx's
// stdlib driver (also opened by the SDK's PostgreSQL binding, opngw.Postgres.Open) or another
// driver, or SQLite through a database/sql SQLite driver.
func NewSQL(db *sql.DB, dialect Dialect) *DB {
	if dialect != SQLite && dialect != Postgres {
		panic(fmt.Sprintf("strata: unknown dialect %q", dialect))
	}
	return &DB{dialect: dialect, conn: sqlRunner{db}, sqlDB: db}
}

// Dialect returns the database's dialect.
func (db *DB) Dialect() Dialect { return db.dialect }

// Tenant returns the tenant of WithTenant, if any.
func (db *DB) Tenant() (id any, ok bool) {
	if db.tenant == nil {
		return nil, false
	}
	return db.tenant.id, true
}

// Exec runs a statement with the dialect's placeholders (? on SQLite, $1 on PostgreSQL) and
// returns the number of rows it changed.
func (db *DB) Exec(ctx context.Context, query string, args ...any) (int64, error) {
	return db.conn.exec(ctx, query, args)
}

// Query runs a statement and calls each with a scan function per row (dest as for
// database/sql's Rows.Scan).
func (db *DB) Query(ctx context.Context, query string, args []any, each func(scan func(dest ...any) error) error) error {
	return db.conn.query(ctx, query, args, each)
}

// Transaction runs fn in a transaction: committed when fn returns nil, rolled back otherwise.
// Inside a transaction it is a savepoint. The SQLite binding has no interactive transactions:
// ErrUnsupported.
func (db *DB) Transaction(ctx context.Context, fn func(tx *DB) error) (err error) {
	switch {
	case db.tx != nil:
		name := fmt.Sprintf("strata_sp_%d", db.depth+1)
		if _, err := db.tx.ExecContext(ctx, "SAVEPOINT "+name); err != nil {
			return err
		}
		child := *db
		child.depth++
		defer func() {
			if p := recover(); p != nil {
				_, _ = db.tx.ExecContext(ctx, "ROLLBACK TO SAVEPOINT "+name)
				panic(p)
			}
		}()
		if err := fn(&child); err != nil {
			if _, rerr := db.tx.ExecContext(ctx, "ROLLBACK TO SAVEPOINT "+name); rerr != nil {
				return errors.Join(err, rerr)
			}
			return err
		}
		_, err = db.tx.ExecContext(ctx, "RELEASE SAVEPOINT "+name)
		return err
	case db.sqlDB != nil:
		tx, err := db.sqlDB.BeginTx(ctx, nil)
		if err != nil {
			return err
		}
		child := &DB{dialect: db.dialect, conn: sqlRunner{tx}, tx: tx, tenant: db.tenant}
		defer func() {
			if p := recover(); p != nil {
				_ = tx.Rollback()
				panic(p)
			}
		}()
		if err := fn(child); err != nil {
			if rerr := tx.Rollback(); rerr != nil && !errors.Is(rerr, sql.ErrTxDone) {
				return errors.Join(err, rerr)
			}
			return err
		}
		return tx.Commit()
	default:
		return fmt.Errorf("%w: the SQLite binding runs every call as one transaction", ErrUnsupported)
	}
}

// WithTenant runs fn with a database scoped to one tenant: queries on tables with a tenant
// column read, change and delete only the tenant's rows, inserts fill the column in, and
// writes naming another tenant fail with ErrTenant. On PostgreSQL fn runs in a transaction
// that sets app.tenant_id to id (transaction-local), so row-level security applies too.
func (db *DB) WithTenant(ctx context.Context, id any, fn func(db *DB) error) error {
	return db.WithTenantSettings(ctx, id, nil, fn)
}

// WithTenantSettings is WithTenant with the PostgreSQL settings to set (the tenant settings of
// the schema; none means app.tenant_id). Generated code passes the schema's settings.
func (db *DB) WithTenantSettings(ctx context.Context, id any, settings []string, fn func(db *DB) error) error {
	value, err := tenantText(id)
	if err != nil {
		return err
	}
	scoped := func(d *DB) error {
		child := *d
		child.tenant = &tenantScope{id: id}
		return fn(&child)
	}
	if db.dialect != Postgres {
		return scoped(db)
	}
	if len(settings) == 0 {
		settings = []string{DefaultTenantSetting}
	}
	set := func(tx *DB) error {
		for _, s := range settings {
			if _, err := tx.conn.exec(ctx, "SELECT set_config($1, $2, true)", []any{s, value}); err != nil {
				return err
			}
		}
		return scoped(tx)
	}
	if db.tx != nil {
		// Already in a transaction: the setting holds until it ends, as with Strata's TypeScript
		// runtime.
		return set(db)
	}
	return db.Transaction(ctx, set)
}

func tenantText(id any) (string, error) {
	switch v := id.(type) {
	case string:
		if v == "" {
			return "", invalidf("the tenant id is empty")
		}
		return v, nil
	case int, int8, int16, int32, int64, uint, uint8, uint16, uint32, uint64:
		return fmt.Sprint(v), nil
	case nil:
		return "", invalidf("the tenant id is nil")
	}
	return "", invalidf("a tenant id is a string or an integer, not %T", id)
}

// --- runners ---------------------------------------------------------------------------------

type bindingRunner struct{ b *opngw.SQLite }

func (r bindingRunner) query(ctx context.Context, query string, args []any, each func(scan func(dest ...any) error) error) error {
	res, err := r.b.Prepare(query).Bind(args...).All(ctx)
	if err != nil {
		return err
	}
	for i := range res.Rows {
		if err := each(res.Rows[i].Scan); err != nil {
			return err
		}
	}
	return nil
}

func (r bindingRunner) exec(ctx context.Context, query string, args []any) (int64, error) {
	meta, err := r.b.Prepare(query).Bind(args...).Run(ctx)
	return meta.Changes, err
}

// batch runs statements as one request of the binding, one transaction in the database.
func (r bindingRunner) batch(ctx context.Context, stmts []*stmt) error {
	prepared := make([]*opngw.Statement, len(stmts))
	for i, s := range stmts {
		prepared[i] = r.b.Prepare(s.sql).Bind(s.args...)
	}
	results, err := r.b.Batch(ctx, prepared...)
	if err != nil {
		return err
	}
	for i, s := range stmts {
		res := results[i]
		if s.row != nil {
			for j := range res.Rows {
				if err := s.row(res.Rows[j].Scan); err != nil {
					return err
				}
			}
		}
		if s.done != nil {
			if err := s.done(res.Meta.Changes); err != nil {
				return err
			}
		}
	}
	return nil
}

type sqlConn interface {
	QueryContext(ctx context.Context, query string, args ...any) (*sql.Rows, error)
	ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error)
}

type sqlRunner struct{ c sqlConn }

func (r sqlRunner) query(ctx context.Context, query string, args []any, each func(scan func(dest ...any) error) error) error {
	rows, err := r.c.QueryContext(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		if err := each(rows.Scan); err != nil {
			return err
		}
	}
	return rows.Err()
}

func (r sqlRunner) exec(ctx context.Context, query string, args []any) (int64, error) {
	res, err := r.c.ExecContext(ctx, query, args...)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// --- statements -------------------------------------------------------------------------------

// builder writes one statement and collects its parameters.
type builder struct {
	dialect Dialect
	table   *TableDef
	// joined are the other tables of the statement (joins); columns of the table and of these
	// may appear in it.
	joined []*TableDef
	// qualify writes columns as "table"."column".
	qualify bool
	sql     strings.Builder
	args    []any
}

func (b *builder) has(def *TableDef) bool {
	if def == b.table {
		return true
	}
	for _, j := range b.joined {
		if j == def {
			return true
		}
	}
	return false
}

func (b *builder) quote(name string) {
	b.sql.WriteByte('"')
	b.sql.WriteString(strings.ReplaceAll(name, `"`, `""`))
	b.sql.WriteByte('"')
}

func (b *builder) param(v any) {
	b.args = append(b.args, v)
	if b.dialect == Postgres {
		fmt.Fprintf(&b.sql, "$%d", len(b.args))
	} else {
		b.sql.WriteByte('?')
	}
}

// value encodes v for column index of the builder's table and adds it as a parameter.
func (b *builder) value(index int, v any) error { return b.valueOf(b.table, index, v) }

// valueOf encodes v for column index of def and adds it as a parameter.
func (b *builder) valueOf(def *TableDef, index int, v any) error {
	encoded, err := encode(b.dialect, &def.Columns[index], v)
	if err != nil {
		return fmt.Errorf("%s.%s: %w", def.Name, def.Columns[index].Name, err)
	}
	b.param(encoded)
	return nil
}

func (b *builder) column(def *TableDef, index int) error {
	if def == nil {
		return invalidf("an empty column")
	}
	if !b.has(def) {
		return invalidf("column %s.%s in a query on %s", def.Name, def.Columns[index].Name, b.table.Name)
	}
	if b.qualify {
		b.quote(def.Name)
		b.sql.WriteByte('.')
	}
	b.quote(def.Columns[index].Name)
	return nil
}

// selected writes a column of a select list: arrays and vectors as text on PostgreSQL, so
// every driver hands them over the same way.
func (b *builder) selected(def *TableDef, index int) error {
	if err := b.column(def, index); err != nil {
		return err
	}
	c := &def.Columns[index]
	if b.dialect == Postgres && (c.Array || c.Kind == KindVector) {
		b.sql.WriteString("::text")
	}
	return nil
}

// selectList writes the columns of a row of the builder's table.
func (b *builder) selectList() {
	b.selectListOf(b.table)
}

func (b *builder) selectListOf(def *TableDef) {
	for i := range def.Columns {
		if i > 0 {
			b.sql.WriteString(", ")
		}
		_ = b.selected(def, i)
	}
}

func (b *builder) where(conds []Cond) error {
	if len(conds) == 0 {
		return nil
	}
	b.sql.WriteString(" WHERE ")
	return And(conds...).render(b)
}

// Cond is a condition of WHERE: from a typed column (Eq, Lt, In, …), And, Or, Not or All.
type Cond struct {
	render func(b *builder) error
}

func (c Cond) valid() bool { return c.render != nil }

func compare(def *TableDef, index int, op string, v any) Cond {
	return Cond{render: func(b *builder) error {
		if err := b.column(def, index); err != nil {
			return err
		}
		b.sql.WriteString(" " + op + " ")
		return b.valueOf(def, index, v)
	}}
}

func in[T any](def *TableDef, index int, not bool, values []T) Cond {
	return Cond{render: func(b *builder) error {
		if len(values) == 0 {
			if not {
				b.sql.WriteString("1 = 1")
			} else {
				b.sql.WriteString("1 = 0")
			}
			return nil
		}
		if err := b.column(def, index); err != nil {
			return err
		}
		if not {
			b.sql.WriteString(" NOT")
		}
		b.sql.WriteString(" IN (")
		for i, v := range values {
			if i > 0 {
				b.sql.WriteString(", ")
			}
			if err := b.valueOf(def, index, v); err != nil {
				return err
			}
		}
		b.sql.WriteByte(')')
		return nil
	}}
}

func isNull(def *TableDef, index int, null bool) Cond {
	return Cond{render: func(b *builder) error {
		if err := b.column(def, index); err != nil {
			return err
		}
		if null {
			b.sql.WriteString(" IS NULL")
		} else {
			b.sql.WriteString(" IS NOT NULL")
		}
		return nil
	}}
}

func join(op string, conds []Cond) Cond {
	return Cond{render: func(b *builder) error {
		if len(conds) == 0 {
			if op == " AND " {
				b.sql.WriteString("1 = 1")
			} else {
				b.sql.WriteString("1 = 0")
			}
			return nil
		}
		if len(conds) == 1 {
			if !conds[0].valid() {
				return invalidf("an empty condition")
			}
			return conds[0].render(b)
		}
		b.sql.WriteByte('(')
		for i, c := range conds {
			if !c.valid() {
				return invalidf("an empty condition")
			}
			if i > 0 {
				b.sql.WriteString(op)
			}
			if err := c.render(b); err != nil {
				return err
			}
		}
		b.sql.WriteByte(')')
		return nil
	}}
}

// And holds when every condition holds (and always without conditions).
func And(conds ...Cond) Cond { return join(" AND ", conds) }

// Or holds when one of the conditions holds (and never without conditions).
func Or(conds ...Cond) Cond { return join(" OR ", conds) }

// Not negates a condition.
func Not(c Cond) Cond {
	return Cond{render: func(b *builder) error {
		if !c.valid() {
			return invalidf("an empty condition")
		}
		b.sql.WriteString("NOT (")
		if err := c.render(b); err != nil {
			return err
		}
		b.sql.WriteByte(')')
		return nil
	}}
}

// All matches every row: UpdateWhere and DeleteWhere need at least one condition, so changing
// every row is explicit.
func All() Cond {
	return Cond{render: func(b *builder) error {
		b.sql.WriteString("1 = 1")
		return nil
	}}
}
