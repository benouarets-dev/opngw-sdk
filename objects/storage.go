package objects

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"iter"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	opngw "github.com/benouarets-dev/opngw-sdk"
	_ "modernc.org/sqlite" // the pure-Go SQLite driver "sqlite"
)

// Limits of the key-value API, as Cloudflare's.
const (
	maxKey   = 2048
	maxValue = 2 << 20
)

// Storage is an object's storage (opngw ADR-0121 §5): one SQLite file in workerd's layout with
// the key-value API in _cf_KV, the object's own tables (SQL), transactions and the alarm. Every
// call is synchronous and committed when it returns (the output gate).
type Storage struct {
	db        *sql.DB
	conn      *sql.Conn
	meta      *sql.DB
	id        string
	name      string
	sql       *SQL
	mu        sync.Mutex
	depth     int
	closeOnce sync.Once
}

// openSQLite opens a database file in WAL mode with synchronous = NORMAL and busy_timeout 5 s.
func openSQLite(path string) (*sql.DB, *sql.Conn, error) {
	db, err := sql.Open("sqlite", path)
	if err != nil {
		return nil, nil, err
	}
	conn, err := db.Conn(context.Background())
	if err != nil {
		_ = db.Close()
		return nil, nil, err
	}
	for _, p := range []string{"PRAGMA busy_timeout = 5000", "PRAGMA journal_mode = WAL", "PRAGMA synchronous = NORMAL"} {
		if _, err := conn.ExecContext(context.Background(), p); err != nil {
			_ = conn.Close()
			_ = db.Close()
			return nil, nil, err
		}
	}
	return db, conn, nil
}

func (r *Registry) openStorage(uniqueKey, id, name string) (*Storage, error) {
	dir := filepath.Join(r.dir, uniqueKey)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	meta, err := r.meta(uniqueKey)
	if err != nil {
		return nil, err
	}
	db, conn, err := openSQLite(filepath.Join(dir, id+".sqlite"))
	if err != nil {
		return nil, err
	}
	if _, err := conn.ExecContext(context.Background(), `CREATE TABLE IF NOT EXISTS _cf_KV (key TEXT PRIMARY KEY, value BLOB) WITHOUT ROWID`); err != nil {
		_ = conn.Close()
		_ = db.Close()
		return nil, err
	}
	s := &Storage{db: db, conn: conn, meta: meta, id: id, name: name}
	s.sql = &SQL{s: s}
	return s, nil
}

// meta returns the namespace's metadata.sqlite with _cf_ALARM.
func (r *Registry) meta(uniqueKey string) (*sql.DB, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if db, ok := r.metas[uniqueKey]; ok {
		return db, nil
	}
	dir := filepath.Join(r.dir, uniqueKey)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	db, conn, err := openSQLite(filepath.Join(dir, "metadata.sqlite"))
	if err != nil {
		return nil, err
	}
	_ = conn.Close()
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(`PRAGMA busy_timeout = 5000`); err != nil {
		_ = db.Close()
		return nil, err
	}
	if _, err := db.Exec(`CREATE TABLE IF NOT EXISTS _cf_ALARM (actor_id TEXT PRIMARY KEY, scheduled_time INTEGER, actor_name TEXT) WITHOUT ROWID`); err != nil {
		_ = db.Close()
		return nil, err
	}
	r.metas[uniqueKey] = db
	return db, nil
}

func (s *Storage) close() {
	s.closeOnce.Do(func() {
		_ = s.conn.Close()
		_ = s.db.Close()
	})
}

var bg = context.Background()

func (s *Storage) exec(query string, args ...any) (sql.Result, error) {
	return s.conn.ExecContext(bg, query, args...)
}

func tooLarge(format string, args ...any) error {
	return fmt.Errorf("%w: %s", opngw.ErrTooLarge, fmt.Sprintf(format, args...))
}

func checkKey(key string) error {
	if len(key) > maxKey {
		return tooLarge("a key has at most 2048 bytes")
	}
	return nil
}

// --- key-value ----------------------------------------------------------------------------------

// Get reads the value of key into v (as [opngw.DecodeValue]: a *any gets the generic value) and
// reports whether there was one.
func (s *Storage) Get(key string, v any) (bool, error) {
	if err := checkKey(key); err != nil {
		return false, err
	}
	var data []byte
	err := s.conn.QueryRowContext(bg, `SELECT value FROM _cf_KV WHERE key = ?`, key).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	return true, opngw.DecodeValue(data, v)
}

// GetMany returns the generic values of the keys that exist (at most 128 keys).
func (s *Storage) GetMany(keys []string) (map[string]any, error) {
	if len(keys) > 128 {
		return nil, fmt.Errorf("%w: at most 128 keys", opngw.ErrInvalid)
	}
	out := map[string]any{}
	for _, k := range keys {
		var v any
		ok, err := s.Get(k, &v)
		if err != nil {
			return nil, err
		}
		if ok {
			out[k] = v
		}
	}
	return out, nil
}

// Put stores value (encoded by [opngw.EncodeValue], at most 2 MiB) under key (at most 2 KiB).
func (s *Storage) Put(key string, value any) error {
	if err := checkKey(key); err != nil {
		return err
	}
	data, err := opngw.EncodeValue(value)
	if err != nil {
		return err
	}
	if len(data) > maxValue {
		return tooLarge("a value has at most 2 MiB")
	}
	_, err = s.exec(`INSERT OR REPLACE INTO _cf_KV (key, value) VALUES (?, ?)`, key, []byte(data))
	return err
}

// PutMany stores every entry, all or none (at most 128).
func (s *Storage) PutMany(entries map[string]any) error {
	if len(entries) > 128 {
		return fmt.Errorf("%w: at most 128 entries", opngw.ErrInvalid)
	}
	return s.Transaction(func() error {
		for k, v := range entries {
			if err := s.Put(k, v); err != nil {
				return err
			}
		}
		return nil
	})
}

// Delete removes key and reports whether it existed.
func (s *Storage) Delete(key string) (bool, error) {
	if err := checkKey(key); err != nil {
		return false, err
	}
	res, err := s.exec(`DELETE FROM _cf_KV WHERE key = ?`, key)
	if err != nil {
		return false, err
	}
	n, _ := res.RowsAffected()
	return n > 0, nil
}

// DeleteMany removes the keys and returns how many existed (at most 128).
func (s *Storage) DeleteMany(keys []string) (int, error) {
	if len(keys) > 128 {
		return 0, fmt.Errorf("%w: at most 128 keys", opngw.ErrInvalid)
	}
	count := 0
	err := s.Transaction(func() error {
		for _, k := range keys {
			ok, err := s.Delete(k)
			if err != nil {
				return err
			}
			if ok {
				count++
			}
		}
		return nil
	})
	return count, err
}

// DeleteAll removes the object's whole storage: every key and every table of its own. The
// alarm stays (DeleteAlarm removes it), as on Cloudflare.
func (s *Storage) DeleteAll() error {
	return s.Transaction(func() error {
		rows, err := s.conn.QueryContext(bg, `SELECT type, name FROM sqlite_master WHERE name NOT LIKE '\_cf\_%' ESCAPE '\' AND name NOT LIKE 'sqlite\_%' ESCAPE '\' AND type IN ('table', 'view', 'trigger')`)
		if err != nil {
			return err
		}
		var drops []string
		for rows.Next() {
			var kind, name string
			if err := rows.Scan(&kind, &name); err != nil {
				rows.Close()
				return err
			}
			drops = append(drops, fmt.Sprintf(`DROP %s IF EXISTS "%s"`, strings.ToUpper(kind), strings.ReplaceAll(name, `"`, `""`)))
		}
		rows.Close()
		for _, d := range drops {
			if _, err := s.exec(d); err != nil {
				return err
			}
		}
		_, err = s.exec(`DELETE FROM _cf_KV`)
		return err
	})
}

// ListOptions select the entries of [Storage.List]: keys from Start (inclusive) or after
// StartAfter, before End, with Prefix; Reverse orders them descending; Limit > 0 bounds them.
type ListOptions struct {
	Start      string
	StartAfter string
	End        string
	Prefix     string
	Reverse    bool
	Limit      int
}

// Entry is one key and its generic value.
type Entry struct {
	Key   string
	Value any
}

// List returns the entries in key order (bytes of UTF-8, as workerd).
func (s *Storage) List(opts ListOptions) ([]Entry, error) {
	var where []string
	var args []any
	if opts.Start != "" {
		where, args = append(where, "key >= ?"), append(args, opts.Start)
	}
	if opts.StartAfter != "" {
		where, args = append(where, "key > ?"), append(args, opts.StartAfter)
	}
	if opts.End != "" {
		where, args = append(where, "key < ?"), append(args, opts.End)
	}
	if opts.Prefix != "" {
		where, args = append(where, "substr(key, 1, length(?)) = ?"), append(args, opts.Prefix, opts.Prefix)
	}
	query := `SELECT key, value FROM _cf_KV`
	if len(where) > 0 {
		query += " WHERE " + strings.Join(where, " AND ")
	}
	if opts.Reverse {
		query += " ORDER BY key DESC"
	} else {
		query += " ORDER BY key"
	}
	if opts.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(opts.Limit)
	}
	rows, err := s.conn.QueryContext(bg, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Entry{}
	for rows.Next() {
		var key string
		var data []byte
		if err := rows.Scan(&key, &data); err != nil {
			return nil, err
		}
		var v any
		if err := opngw.DecodeValue(data, &v); err != nil {
			return nil, err
		}
		out = append(out, Entry{Key: key, Value: v})
	}
	return out, rows.Err()
}

// Transaction runs fn in a transaction: committed when it returns nil, rolled back when it
// returns an error or panics. Transactions nest (savepoints).
func (s *Storage) Transaction(fn func() error) (err error) {
	s.mu.Lock()
	s.depth++
	name := "opngw_tx_" + strconv.Itoa(s.depth)
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		s.depth--
		s.mu.Unlock()
	}()
	if _, err := s.exec("SAVEPOINT " + name); err != nil {
		return err
	}
	defer func() {
		if p := recover(); p != nil {
			_, _ = s.exec("ROLLBACK TO " + name)
			_, _ = s.exec("RELEASE " + name)
			panic(p)
		}
	}()
	if err := fn(); err != nil {
		_, _ = s.exec("ROLLBACK TO " + name)
		_, _ = s.exec("RELEASE " + name)
		return err
	}
	_, err = s.exec("RELEASE " + name)
	return err
}

// Sync returns once every write is durable; writes are committed when they return, so at once.
func (s *Storage) Sync() error { return nil }

// SQL returns the object's SQL API.
func (s *Storage) SQL() *SQL { return s.sql }

// --- alarms -------------------------------------------------------------------------------------

func (s *Storage) alarmNanos() (int64, bool) {
	var ns int64
	if err := s.meta.QueryRow(`SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?`, s.id).Scan(&ns); err != nil {
		return 0, false
	}
	return ns, true
}

func (s *Storage) alarmHeader() string {
	ns, ok := s.alarmNanos()
	if !ok {
		return "none"
	}
	return strconv.FormatInt(ns/1e6, 10)
}

// GetAlarm returns the object's alarm, or nil.
func (s *Storage) GetAlarm() (*time.Time, error) {
	var ns int64
	err := s.meta.QueryRow(`SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?`, s.id).Scan(&ns)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	t := time.UnixMilli(ns / 1e6).UTC()
	return &t, nil
}

// SetAlarm sets the object's alarm (one per object; millisecond precision). The proxy delivers
// the alarm event when it is due.
func (s *Storage) SetAlarm(t time.Time) error {
	var name any
	if s.name != "" {
		name = s.name
	}
	_, err := s.meta.Exec(`INSERT OR REPLACE INTO _cf_ALARM (actor_id, scheduled_time, actor_name) VALUES (?, ?, ?)`,
		s.id, t.UnixMilli()*1e6, name)
	return err
}

// DeleteAlarm removes the object's alarm.
func (s *Storage) DeleteAlarm() error {
	_, err := s.meta.Exec(`DELETE FROM _cf_ALARM WHERE actor_id = ?`, s.id)
	return err
}

// --- SQL ----------------------------------------------------------------------------------------

// SQL is the object's SQL API (workerd's ctx.storage.sql).
type SQL struct{ s *Storage }

// Exec runs one statement with its bindings and returns its cursor; the rows are read at once.
// Tables whose names start with _cf_ are refused (SQLITE_AUTH, as workerd).
func (q *SQL) Exec(query string, bindings ...any) (*Cursor, error) {
	if err := checkStatement(query); err != nil {
		return nil, err
	}
	var before int64
	if err := q.s.conn.QueryRowContext(bg, `SELECT total_changes()`).Scan(&before); err != nil {
		return nil, err
	}
	rows, err := q.s.conn.QueryContext(bg, query, bindings...)
	if err != nil {
		return nil, err
	}
	columns, err := rows.Columns()
	if err != nil {
		rows.Close()
		return nil, err
	}
	c := &Cursor{columns: columns}
	for rows.Next() {
		row := make([]any, len(columns))
		ptrs := make([]any, len(columns))
		for i := range row {
			ptrs[i] = &row[i]
		}
		if err := rows.Scan(ptrs...); err != nil {
			rows.Close()
			return nil, err
		}
		c.rows = append(c.rows, row)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	var after int64
	if err := q.s.conn.QueryRowContext(bg, `SELECT total_changes()`).Scan(&after); err != nil {
		return nil, err
	}
	c.read = int64(len(c.rows))
	c.written = after - before
	return c, nil
}

// DatabaseSize returns the database's size in bytes.
func (q *SQL) DatabaseSize() (int64, error) {
	var pages, size int64
	if err := q.s.conn.QueryRowContext(bg, `PRAGMA page_count`).Scan(&pages); err != nil {
		return 0, err
	}
	if err := q.s.conn.QueryRowContext(bg, `PRAGMA page_size`).Scan(&size); err != nil {
		return 0, err
	}
	return pages * size, nil
}

// Cursor holds the rows of one statement: int64, float64, string, []byte or nil per column.
// ToArray, Raw and Next consume the rows not read yet.
type Cursor struct {
	columns []string
	rows    [][]any
	pos     int
	read    int64
	written int64
}

// ColumnNames returns the statement's column names.
func (c *Cursor) ColumnNames() []string { return c.columns }

// RowsRead returns how many rows the statement returned.
func (c *Cursor) RowsRead() int64 { return c.read }

// RowsWritten returns how many rows the statement changed.
func (c *Cursor) RowsWritten() int64 { return c.written }

func (c *Cursor) object(row []any) map[string]any {
	m := make(map[string]any, len(row))
	for i, name := range c.columns {
		m[name] = row[i]
	}
	return m
}

// Next returns the next row as column → value, and false at the end.
func (c *Cursor) Next() (map[string]any, bool) {
	if c.pos >= len(c.rows) {
		return nil, false
	}
	c.pos++
	return c.object(c.rows[c.pos-1]), true
}

// All iterates over the rows not read yet.
func (c *Cursor) All() iter.Seq[map[string]any] {
	return func(yield func(map[string]any) bool) {
		for {
			row, ok := c.Next()
			if !ok || !yield(row) {
				return
			}
		}
	}
}

// ToArray returns the rows not read yet as column → value.
func (c *Cursor) ToArray() []map[string]any {
	out := []map[string]any{}
	for row, ok := c.Next(); ok; row, ok = c.Next() {
		out = append(out, row)
	}
	return out
}

// Raw returns the rows not read yet as arrays of values in column order.
func (c *Cursor) Raw() [][]any {
	out := c.rows[c.pos:]
	c.pos = len(c.rows)
	if out == nil {
		out = [][]any{}
	}
	return out
}

// One returns the only row; it fails unless the statement returned exactly one.
func (c *Cursor) One() (map[string]any, error) {
	rest := c.ToArray()
	switch len(rest) {
	case 1:
		return rest[0], nil
	case 0:
		return nil, &opngw.ObjectError{Name: "Error", Message: "Expected exactly one result from SQL query, but got no results."}
	}
	return nil, &opngw.ObjectError{Name: "Error", Message: "Expected exactly one result from SQL query, but got multiple results."}
}
