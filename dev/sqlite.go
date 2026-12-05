package dev

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"regexp"
	"strconv"
	"sync"
	"time"
)

// maxSafe is the largest integer JSON numbers carry exactly in JavaScript (2^53 − 1).
const maxSafe = 1<<53 - 1

// sqliteDB is a SQLite binding's database with the query API's semantics (D1-like): one call is
// one transaction, integers beyond ±(2^53 − 1) come back as decimal strings, blobs as
// {"blob": base64}.
type sqliteDB struct {
	mu sync.Mutex
	db *sql.DB
	// commits counts the committed batches; the bookmark is 0000000000000000-<commits> (a dev
	// runtime is always the primary, opngw ADR-0125).
	commits uint64
}

// validSession is what x-opngw-session takes: a constraint or a bookmark.
var validSession = regexp.MustCompile(`^(first-primary|first-unconstrained|[0-9a-f]{16}-[0-9a-f]{16})$`)

func (d *sqliteDB) bookmark() string {
	return fmt.Sprintf("%016x-%016x", 0, d.commits)
}

type wireStatement struct {
	SQL    string            `json:"sql"`
	Params []json.RawMessage `json:"params"`
}

type wireResult struct {
	Columns []string `json:"columns"`
	Rows    [][]any  `json:"rows"`
	Meta    wireMeta `json:"meta"`
}

type wireMeta struct {
	Changes         int64   `json:"changes"`
	LastRowID       any     `json:"last_row_id"`
	DurationMs      float64 `json:"duration_ms"`
	ServedByPrimary bool    `json:"served_by_primary"`
}

// sqlError is a statement that SQLite refused: 400 sql.
type sqlError struct{ err error }

func (e *sqlError) Error() string { return e.err.Error() }

func exactInt(v int64) any {
	if v > maxSafe || v < -maxSafe {
		return strconv.FormatInt(v, 10)
	}
	return v
}

func decodeParam(raw json.RawMessage) (any, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var v any
	if err := dec.Decode(&v); err != nil {
		return nil, err
	}
	switch x := v.(type) {
	case nil, string:
		return x, nil
	case bool:
		if x {
			return int64(1), nil
		}
		return int64(0), nil
	case json.Number:
		if i, err := strconv.ParseInt(x.String(), 10, 64); err == nil {
			return i, nil
		}
		f, err := strconv.ParseFloat(x.String(), 64)
		if err != nil {
			return nil, err
		}
		return f, nil
	case map[string]any:
		if b, ok := x["blob"].(string); ok {
			return base64.StdEncoding.DecodeString(b)
		}
	}
	return nil, errors.New("a parameter is null, a number, a string, a boolean or {\"blob\": base64}")
}

func wireValue(v any) any {
	switch x := v.(type) {
	case int64:
		return exactInt(x)
	case float64:
		if math.IsInf(x, 0) || math.IsNaN(x) {
			return nil
		}
		return x
	case []byte:
		return map[string]string{"blob": base64.StdEncoding.EncodeToString(x)}
	case time.Time:
		return x.Format(time.RFC3339Nano)
	}
	return v
}

// query runs the statements in one transaction and returns their results and the bookmark
// after it.
func (d *sqliteDB) query(ctx context.Context, statements []wireStatement) ([]wireResult, string, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	results, err := d.run(ctx, statements)
	if err != nil {
		return nil, "", err
	}
	d.commits++
	return results, d.bookmark(), nil
}

func (d *sqliteDB) run(ctx context.Context, statements []wireStatement) ([]wireResult, error) {
	tx, err := d.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	results := make([]wireResult, 0, len(statements))
	for _, s := range statements {
		started := time.Now()
		var before int64
		if err := tx.QueryRowContext(ctx, "SELECT total_changes()").Scan(&before); err != nil {
			return nil, err
		}
		params := make([]any, len(s.Params))
		for i, raw := range s.Params {
			p, err := decodeParam(raw)
			if err != nil {
				return nil, &sqlError{fmt.Errorf("parameter %d: %w", i+1, err)}
			}
			params[i] = p
		}
		rows, err := tx.QueryContext(ctx, s.SQL, params...)
		if err != nil {
			return nil, &sqlError{err}
		}
		columns, err := rows.Columns()
		if err != nil {
			rows.Close()
			return nil, &sqlError{err}
		}
		out := [][]any{}
		for rows.Next() {
			values := make([]any, len(columns))
			ptrs := make([]any, len(columns))
			for i := range values {
				ptrs[i] = &values[i]
			}
			if err := rows.Scan(ptrs...); err != nil {
				rows.Close()
				return nil, &sqlError{err}
			}
			for i, v := range values {
				values[i] = wireValue(v)
			}
			out = append(out, values)
		}
		if err := rows.Err(); err != nil {
			rows.Close()
			return nil, &sqlError{err}
		}
		rows.Close()
		var after, last int64
		if err := tx.QueryRowContext(ctx, "SELECT total_changes(), last_insert_rowid()").Scan(&after, &last); err != nil {
			return nil, err
		}
		if columns == nil {
			columns = []string{}
		}
		results = append(results, wireResult{
			Columns: columns,
			Rows:    out,
			Meta: wireMeta{
				Changes:         after - before,
				LastRowID:       exactInt(last),
				DurationMs:      float64(time.Since(started).Microseconds()) / 1000,
				ServedByPrimary: true,
			},
		})
	}
	if err := tx.Commit(); err != nil {
		return nil, &sqlError{err}
	}
	return results, nil
}
