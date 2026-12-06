package dev

import (
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"

	_ "modernc.org/sqlite" // the "sqlite" driver
)

// stateSchema holds buckets (every version of every object), KV namespaces, queues, vector
// indexes (vectors as little-endian 32-bit floats) and Analytics Engine data points. The same tables in every SDK's dev runtime,
// so one state file serves them all.
const stateSchema = `
CREATE TABLE IF NOT EXISTS objects (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  bucket TEXT NOT NULL, key TEXT NOT NULL, version_id TEXT,
  latest INTEGER NOT NULL, delete_marker INTEGER NOT NULL,
  body BLOB, size INTEGER NOT NULL, etag TEXT NOT NULL, uploaded INTEGER NOT NULL,
  http_metadata TEXT NOT NULL, custom_metadata TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS objects_key ON objects (bucket, key, seq);
CREATE TABLE IF NOT EXISTS kv (
  namespace TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, metadata TEXT,
  expiration INTEGER, PRIMARY KEY (namespace, key));
CREATE TABLE IF NOT EXISTS messages (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, queue TEXT NOT NULL, id TEXT NOT NULL UNIQUE,
  body BLOB NOT NULL, content_type TEXT NOT NULL, attempts INTEGER NOT NULL,
  enqueued_at INTEGER NOT NULL, visible_at INTEGER NOT NULL, lease TEXT, lease_until INTEGER);
CREATE INDEX IF NOT EXISTS messages_queue ON messages (queue, visible_at, seq);
CREATE TABLE IF NOT EXISTS vector_indexes (
  name TEXT PRIMARY KEY, dimensions INTEGER, mutation INTEGER NOT NULL DEFAULT 0,
  processed_at INTEGER);
CREATE TABLE IF NOT EXISTS vectors (
  vector_index TEXT NOT NULL, id TEXT NOT NULL, namespace TEXT, vector BLOB NOT NULL,
  metadata TEXT, PRIMARY KEY (vector_index, id));
CREATE TABLE IF NOT EXISTS data_points (dataset TEXT NOT NULL, timestamp INTEGER NOT NULL,
  index1 TEXT NOT NULL DEFAULT '', blob1 TEXT NOT NULL DEFAULT '',
  blob2 TEXT NOT NULL DEFAULT '', blob3 TEXT NOT NULL DEFAULT '', blob4 TEXT NOT NULL DEFAULT '',
  blob5 TEXT NOT NULL DEFAULT '', blob6 TEXT NOT NULL DEFAULT '', blob7 TEXT NOT NULL DEFAULT '',
  blob8 TEXT NOT NULL DEFAULT '', blob9 TEXT NOT NULL DEFAULT '',
  blob10 TEXT NOT NULL DEFAULT '', blob11 TEXT NOT NULL DEFAULT '',
  blob12 TEXT NOT NULL DEFAULT '', blob13 TEXT NOT NULL DEFAULT '',
  blob14 TEXT NOT NULL DEFAULT '', blob15 TEXT NOT NULL DEFAULT '',
  blob16 TEXT NOT NULL DEFAULT '', blob17 TEXT NOT NULL DEFAULT '',
  blob18 TEXT NOT NULL DEFAULT '', blob19 TEXT NOT NULL DEFAULT '',
  blob20 TEXT NOT NULL DEFAULT '', double1 REAL NOT NULL DEFAULT 0,
  double2 REAL NOT NULL DEFAULT 0, double3 REAL NOT NULL DEFAULT 0,
  double4 REAL NOT NULL DEFAULT 0, double5 REAL NOT NULL DEFAULT 0,
  double6 REAL NOT NULL DEFAULT 0, double7 REAL NOT NULL DEFAULT 0,
  double8 REAL NOT NULL DEFAULT 0, double9 REAL NOT NULL DEFAULT 0,
  double10 REAL NOT NULL DEFAULT 0, double11 REAL NOT NULL DEFAULT 0,
  double12 REAL NOT NULL DEFAULT 0, double13 REAL NOT NULL DEFAULT 0,
  double14 REAL NOT NULL DEFAULT 0, double15 REAL NOT NULL DEFAULT 0,
  double16 REAL NOT NULL DEFAULT 0, double17 REAL NOT NULL DEFAULT 0,
  double18 REAL NOT NULL DEFAULT 0, double19 REAL NOT NULL DEFAULT 0,
  double20 REAL NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS data_points_time ON data_points (dataset, timestamp);
CREATE INDEX IF NOT EXISTS data_points_index ON data_points (dataset, index1, timestamp);
`

// state is the runtime's store of buckets, KV and queues: one SQLite database, in memory or in
// <dir>/state.sqlite. Calls are serialized.
type state struct {
	mu  sync.Mutex
	db  *sql.DB
	now func() time.Time
}

func openDB(file string) (*sql.DB, error) {
	dsn := "file::memory:"
	if file != "" && file != ":memory:" {
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			return nil, err
		}
		dsn = "file:" + file + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	}
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, err
	}
	// One connection: an in-memory database lives in its connection, and a call is one
	// transaction anyway.
	db.SetMaxOpenConns(1)
	db.SetConnMaxLifetime(0)
	db.SetConnMaxIdleTime(0)
	if _, err := db.Exec("PRAGMA foreign_keys = ON"); err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

func openState(dir string, now func() time.Time) (*state, error) {
	file := ""
	if dir != "" {
		file = filepath.Join(dir, "state.sqlite")
	}
	db, err := openDB(file)
	if err != nil {
		return nil, fmt.Errorf("dev: state: %w", err)
	}
	if _, err := db.Exec(stateSchema); err != nil {
		db.Close()
		return nil, fmt.Errorf("dev: state: %w", err)
	}
	return &state{db: db, now: now}, nil
}

func (s *state) ms() int64 { return s.now().UnixMilli() }

func randomID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

// uuid4 is a random UUID (message and instance ids).
func uuid4() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	h := hex.EncodeToString(b[:])
	return h[:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}

// etagOf is the entity tag of a body: the first 16 bytes of its SHA-256, in hex (as every SDK's
// dev runtime computes it).
func etagOf(body []byte) string {
	sum := sha256.Sum256(body)
	return hex.EncodeToString(sum[:16])
}
