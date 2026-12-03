package opngw

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"time"
)

// SQLite is a SQLite binding (kind sqlite), shaped like Cloudflare D1: statements are prepared,
// bound and run; a batch runs in one transaction.
type SQLite struct {
	name string
	exec sqliteExecutor
}

// Meta is what a statement reports besides its rows (D1's meta).
type Meta struct {
	// Changes is the number of rows the statement inserted, updated or deleted.
	Changes int64
	// LastRowID is the rowid of the last inserted row.
	LastRowID int64
	// Duration is how long the database took for the statement.
	Duration time.Duration
}

// Row is one row of a result.
type Row struct {
	Columns []string
	// Values hold nil, int64, float64, string or []byte. Integers outside ±(2^53 − 1) arrive as
	// decimal strings (ADR-0083); Scan reads them into integers exactly.
	Values []any
}

// Result is the result of one statement.
type Result struct {
	Columns []string
	Rows    []Row
	Meta    Meta
}

// Get returns the value of a column, nil when the row has none of that name.
func (r *Row) Get(column string) any {
	for i, c := range r.Columns {
		if c == column && i < len(r.Values) {
			return r.Values[i]
		}
	}
	return nil
}

// Map returns the row as a map from column name to value (a later column of the same name
// wins).
func (r *Row) Map() map[string]any {
	m := make(map[string]any, len(r.Columns))
	for i, c := range r.Columns {
		if i < len(r.Values) {
			m[c] = r.Values[i]
		}
	}
	return m
}

// Scan copies the row's values into dest, one per column, like database/sql's Rows.Scan:
// pointers to integers, floats, strings, []byte, bool, time.Time, any, a sql.Scanner, or a
// pointer to a pointer for NULL-able columns.
func (r *Row) Scan(dest ...any) error {
	if len(dest) != len(r.Values) {
		return fmt.Errorf("opngw: Scan expects %d destinations, got %d", len(r.Values), len(dest))
	}
	for i, d := range dest {
		if err := convertAssign(d, r.Values[i]); err != nil {
			return fmt.Errorf("opngw: column %s: %w", r.Columns[i], err)
		}
	}
	return nil
}

// Maps returns every row as a map (D1's results).
func (r *Result) Maps() []map[string]any {
	out := make([]map[string]any, len(r.Rows))
	for i := range r.Rows {
		out[i] = r.Rows[i].Map()
	}
	return out
}

// Name returns the binding's name.
func (d *SQLite) Name() string { return d.name }

// Prepare returns a statement for sql; bind its parameters with Bind.
func (d *SQLite) Prepare(sql string) *Statement {
	return &Statement{db: d, sql: sql}
}

// Batch runs the statements in one transaction: all of them or none.
func (d *SQLite) Batch(ctx context.Context, statements ...*Statement) ([]*Result, error) {
	if len(statements) == 0 {
		return nil, nil
	}
	wire := make([]wireStatement, len(statements))
	for i, s := range statements {
		if s.db != nil && s.db != d {
			return nil, invalid(d.name, "statement %d belongs to binding %s", i, s.db.name)
		}
		w, err := s.wire()
		if err != nil {
			return nil, err
		}
		wire[i] = w
	}
	return d.query(ctx, wire)
}

// ExecResult is what Exec reports.
type ExecResult struct {
	// Count is the number of statements run.
	Count int
	// Duration is the database's time for all of them.
	Duration time.Duration
}

// Exec runs SQL text without parameters, split at top-level semicolons, as one transaction.
// Trigger bodies with inner semicolons are not split correctly: send those with Prepare.
func (d *SQLite) Exec(ctx context.Context, sql string) (ExecResult, error) {
	parts := splitStatements(sql)
	if len(parts) == 0 {
		return ExecResult{}, nil
	}
	wire := make([]wireStatement, len(parts))
	for i, p := range parts {
		wire[i] = wireStatement{SQL: p, Params: []json.RawMessage{}}
	}
	results, err := d.query(ctx, wire)
	if err != nil {
		return ExecResult{}, err
	}
	out := ExecResult{Count: len(results)}
	for _, r := range results {
		out.Duration += r.Meta.Duration
	}
	return out, nil
}

func (d *SQLite) query(ctx context.Context, statements []wireStatement) ([]*Result, error) {
	raw, err := d.exec.query(ctx, d.name, statements)
	if err != nil {
		return nil, err
	}
	if len(raw) != len(statements) {
		return nil, newError(d.name, "unavailable",
			fmt.Sprintf("the SQLite query API returned %d results for %d statements", len(raw), len(statements)), ErrUnavailable)
	}
	out := make([]*Result, len(raw))
	for i, r := range raw {
		res, err := r.result()
		if err != nil {
			return nil, newError(d.name, "unavailable", err.Error(), ErrUnavailable)
		}
		out[i] = res
	}
	return out, nil
}

// Statement is a prepared statement. Statements are immutable: Bind returns a new one.
type Statement struct {
	db     *SQLite
	sql    string
	params []any
}

// SQL returns the statement's text.
func (s *Statement) SQL() string { return s.sql }

// Bind returns a statement with these parameters (replacing earlier ones). Supported values:
// nil, bool (as 1/0), integers (64 bits), floats, string, []byte (a blob), time.Time (RFC 3339
// text in UTC), json.Number, *big.Int (64 bits) and driver.Valuer such as sql.NullString.
func (s *Statement) Bind(values ...any) *Statement {
	return &Statement{db: s.db, sql: s.sql, params: append([]any(nil), values...)}
}

// All runs the statement and returns all rows.
func (s *Statement) All(ctx context.Context) (*Result, error) {
	return s.one(ctx)
}

// First runs the statement and returns its first row; ErrNoRows when there is none.
func (s *Statement) First(ctx context.Context) (*Row, error) {
	r, err := s.one(ctx)
	if err != nil {
		return nil, err
	}
	if len(r.Rows) == 0 {
		return nil, newError(s.db.name, "no_rows", "the statement returned no rows", ErrNoRows)
	}
	return &r.Rows[0], nil
}

// Run runs the statement for its effect and returns its meta data.
func (s *Statement) Run(ctx context.Context) (Meta, error) {
	r, err := s.one(ctx)
	if err != nil {
		return Meta{}, err
	}
	return r.Meta, nil
}

func (s *Statement) one(ctx context.Context) (*Result, error) {
	w, err := s.wire()
	if err != nil {
		return nil, err
	}
	results, err := s.db.query(ctx, []wireStatement{w})
	if err != nil {
		return nil, err
	}
	return results[0], nil
}

func (s *Statement) wire() (wireStatement, error) {
	params := make([]json.RawMessage, len(s.params))
	for i, v := range s.params {
		p, err := encodeParam(v)
		if err != nil {
			return wireStatement{}, invalid(s.db.name, "parameter %d: %v", i+1, err)
		}
		params[i] = p
	}
	return wireStatement{SQL: s.sql, Params: params}, nil
}

// --- wire -----------------------------------------------------------------------------------

type wireStatement struct {
	SQL    string            `json:"sql"`
	Params []json.RawMessage `json:"params"`
}

type wireResult struct {
	Columns []string `json:"columns"`
	Rows    [][]any  `json:"rows"`
	Meta    struct {
		Changes    json.Number `json:"changes"`
		LastRowID  any         `json:"last_row_id"`
		DurationMS json.Number `json:"duration_ms"`
	} `json:"meta"`
}

func (w *wireResult) result() (*Result, error) {
	r := &Result{
		Columns: w.Columns,
		Rows:    make([]Row, len(w.Rows)),
		Meta: Meta{
			Changes:   int64Of(w.Meta.Changes),
			LastRowID: int64Of(w.Meta.LastRowID),
			Duration:  milliseconds(w.Meta.DurationMS),
		},
	}
	for i, row := range w.Rows {
		values := make([]any, len(row))
		for j, v := range row {
			decoded, err := decodeValue(v)
			if err != nil {
				return nil, err
			}
			values[j] = decoded
		}
		r.Rows[i] = Row{Columns: w.Columns, Values: values}
	}
	return r, nil
}

// sqliteExecutor runs statements with the semantics of the SQLite query API: one call, one
// transaction.
type sqliteExecutor interface {
	query(ctx context.Context, name string, statements []wireStatement) ([]wireResult, error)
}

// rpcSQLite is POST /v1/sqlite/{name}/query on the bindings proxy.
type rpcSQLite struct {
	env      *Env
	name     string
	override string
}

func (x *rpcSQLite) query(ctx context.Context, name string, statements []wireStatement) ([]wireResult, error) {
	r, err := x.env.rpc(name, x.override)
	if err != nil {
		return nil, err
	}
	return postQuery(ctx, r.client, r.base+"/v1/sqlite/"+url.PathEscape(name)+"/query", "", name, statements)
}

// directSQLite is a database node's query API (ADR-0064) with a bearer token.
type directSQLite struct {
	url    string
	token  string
	client *http.Client
}

func (x *directSQLite) query(ctx context.Context, name string, statements []wireStatement) ([]wireResult, error) {
	return postQuery(ctx, x.client, x.url, x.token, name, statements)
}

// postQuery posts {"sql", "params"} for one statement or {"batch": […]} for several.
func postQuery(ctx context.Context, client *http.Client, target, token, name string, statements []wireStatement) ([]wireResult, error) {
	var body any = map[string]any{"batch": statements}
	if len(statements) == 1 {
		body = statements[0]
	}
	data, err := json.Marshal(body)
	if err != nil {
		return nil, invalid(name, "cannot encode the statements: %v", err)
	}
	header := http.Header{"Content-Type": {"application/json"}}
	if token != "" {
		header.Set("Authorization", "Bearer "+token)
	}
	req := call{binding: name, method: http.MethodPost, url: target, header: header, body: bytes.NewReader(data), sqlite: true}
	res, err := send(ctx, client, req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode != http.StatusOK {
		return nil, responseError(res, req)
	}
	var out struct {
		Results []wireResult `json:"results"`
	}
	if err := decodeJSON(res, name, &out); err != nil {
		return nil, err
	}
	return out.Results, nil
}
