package dev

import (
	"database/sql"
	"encoding/json"
)

// KV limits of the bindings RPC (opngw ADR-0090).
const (
	kvMaxValue     = 2 << 20
	kvMaxMetadata  = 1024
	kvMinExpiryAhd = 60
)

type kvEntry struct {
	value      []byte
	metadata   sql.NullString
	expiration sql.NullInt64
}

func (s *state) seconds() int64 { return s.now().Unix() }

func (s *state) kvGet(ns, key string) (*kvEntry, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	e := &kvEntry{}
	err := s.db.QueryRow("SELECT value, metadata, expiration FROM kv WHERE namespace = ? AND key = ? AND (expiration IS NULL OR expiration > ?)",
		ns, key, s.seconds()).Scan(&e.value, &e.metadata, &e.expiration)
	if err == sql.ErrNoRows {
		return nil, fail(404, "key_not_found", "no key "+key)
	}
	return e, err
}

// kvPut stores a value; expiration is absolute (seconds since the epoch), 0 for none.
func (s *state) kvPut(ns, key string, value []byte, metadata string, expiration, ttl int64) error {
	if len(value) > kvMaxValue {
		return fail(413, "too_large", "a value has at most 2 MiB")
	}
	if len(metadata) > kvMaxMetadata {
		return fail(413, "too_large", "metadata has at most 1024 bytes")
	}
	if metadata != "" && !json.Valid([]byte(metadata)) {
		return invalid("metadata is not JSON")
	}
	now := s.seconds()
	if ttl != 0 {
		if ttl < kvMinExpiryAhd {
			return invalid("expiration_ttl is at least 60 seconds")
		}
		expiration = now + ttl
	} else if expiration != 0 && expiration < now+kvMinExpiryAhd {
		return invalid("expiration is at least 60 seconds ahead")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	var meta, exp any
	if metadata != "" {
		meta = metadata
	}
	if expiration != 0 {
		exp = expiration
	}
	_, err := s.db.Exec("INSERT OR REPLACE INTO kv (namespace, key, value, metadata, expiration) VALUES (?, ?, ?, ?, ?)", ns, key, value, meta, exp)
	return err
}

func (s *state) kvDelete(ns, key string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, err := s.db.Exec("DELETE FROM kv WHERE namespace = ? AND key = ?", ns, key)
	return err
}

type kvKey struct {
	Name       string          `json:"name"`
	Expiration *int64          `json:"expiration,omitempty"`
	Metadata   json.RawMessage `json:"metadata,omitempty"`
}

type kvListing struct {
	Keys     []kvKey `json:"keys"`
	Complete bool    `json:"list_complete"`
	Cursor   *string `json:"cursor"`
}

func (s *state) kvList(ns, prefix, cursor string, limit int) (*kvListing, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`SELECT key, metadata, expiration FROM kv WHERE namespace = ? AND substr(key, 1, length(?)) = ?
		AND key > ? AND (expiration IS NULL OR expiration > ?) ORDER BY key LIMIT ?`, ns, prefix, prefix, cursor, s.seconds(), limit+1)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := &kvListing{Keys: []kvKey{}, Complete: true}
	for rows.Next() {
		var k kvKey
		var meta sql.NullString
		var exp sql.NullInt64
		if err := rows.Scan(&k.Name, &meta, &exp); err != nil {
			return nil, err
		}
		if len(out.Keys) == limit {
			out.Complete = false
			last := out.Keys[len(out.Keys)-1].Name
			out.Cursor = &last
			break
		}
		if meta.Valid {
			k.Metadata = json.RawMessage(meta.String)
		}
		if exp.Valid {
			e := exp.Int64
			k.Expiration = &e
		}
		out.Keys = append(out.Keys, k)
	}
	return out, rows.Err()
}
