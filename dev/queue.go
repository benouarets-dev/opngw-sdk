package dev

import (
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"time"
)

// Queue limits of the bindings RPC (opngw ADR-0090).
const (
	queueMaxMessage = 128 << 10
	queueMaxBatch   = 100
	queueMaxBytes   = 256 << 10
	queueMaxDelay   = 43200
)

// queueSettings are a queue's consumer settings that apply to every delivery, pushed or pulled.
type queueSettings struct {
	retries       int
	retryDelay    time.Duration
	deadLetter    string
	deliveryDelay time.Duration
}

type wireSend struct {
	Body         json.RawMessage `json:"body"`
	ContentType  string          `json:"content_type"`
	DelaySeconds *int64          `json:"delay_seconds"`
}

// pulled is a leased message as the RPC and the queue invocation carry it.
type pulled struct {
	ID          string          `json:"id"`
	LeaseID     string          `json:"lease_id,omitempty"`
	Timestamp   int64           `json:"timestamp"`
	Attempts    int             `json:"attempts"`
	ContentType string          `json:"content_type"`
	Body        json.RawMessage `json:"body"`
}

func encodeQueueBody(m wireSend) ([]byte, error) {
	switch m.ContentType {
	case "json", "":
		if len(m.Body) == 0 {
			return []byte("null"), nil
		}
		return m.Body, nil
	case "text":
		var s string
		if err := json.Unmarshal(m.Body, &s); err != nil {
			return nil, invalid("a text message has a string body")
		}
		return []byte(s), nil
	case "bytes":
		var s string
		if err := json.Unmarshal(m.Body, &s); err != nil {
			return nil, invalid("a bytes message has a base64 body")
		}
		b, err := base64.StdEncoding.DecodeString(s)
		if err != nil {
			return nil, invalid("a bytes message has a base64 body")
		}
		return b, nil
	}
	return nil, invalid("content_type is json, text or bytes")
}

func decodeQueueBody(contentType string, body []byte) json.RawMessage {
	switch contentType {
	case "text":
		b, _ := json.Marshal(string(body))
		return b
	case "bytes":
		b, _ := json.Marshal(base64.StdEncoding.EncodeToString(body))
		return b
	}
	return body
}

func (s *state) queueSend(queue string, messages []wireSend, settings queueSettings) ([]string, error) {
	if len(messages) == 0 || len(messages) > queueMaxBatch {
		return nil, invalid("1 to 100 messages")
	}
	bodies := make([][]byte, len(messages))
	total := 0
	for i, m := range messages {
		b, err := encodeQueueBody(m)
		if err != nil {
			return nil, err
		}
		if len(b) > queueMaxMessage {
			return nil, fail(413, "too_large", "a message has at most 128 KiB")
		}
		if m.DelaySeconds != nil && (*m.DelaySeconds < 0 || *m.DelaySeconds > queueMaxDelay) {
			return nil, invalid("delay_seconds is 0 to 43200")
		}
		total += len(b)
		bodies[i] = b
	}
	if total > queueMaxBytes {
		return nil, fail(413, "too_large", "a batch has at most 256 KiB")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.ms()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	ids := make([]string, len(messages))
	for i, m := range messages {
		delay := settings.deliveryDelay.Milliseconds()
		if m.DelaySeconds != nil {
			delay = *m.DelaySeconds * 1000
		}
		ct := m.ContentType
		if ct == "" {
			ct = "json"
		}
		ids[i] = uuid4()
		if _, err := tx.Exec("INSERT INTO messages (queue, id, body, content_type, attempts, enqueued_at, visible_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
			queue, ids[i], bodies[i], ct, now, now+delay); err != nil {
			return nil, err
		}
	}
	return ids, tx.Commit()
}

// settle moves dead messages (whose lease ran out after their last allowed attempt) to the
// dead-letter queue or deletes them, and frees the other expired leases.
func (s *state) settle(tx *sql.Tx, queue string, settings queueSettings, now int64) error {
	rows, err := tx.Query("SELECT id, attempts FROM messages WHERE queue = ? AND lease IS NOT NULL AND lease_until <= ?", queue, now)
	if err != nil {
		return err
	}
	var dead, free []string
	for rows.Next() {
		var id string
		var attempts int
		if err := rows.Scan(&id, &attempts); err != nil {
			rows.Close()
			return err
		}
		if attempts >= settings.retries+1 {
			dead = append(dead, id)
		} else {
			free = append(free, id)
		}
	}
	rows.Close()
	for _, id := range free {
		if _, err := tx.Exec("UPDATE messages SET lease = NULL, lease_until = NULL WHERE id = ?", id); err != nil {
			return err
		}
	}
	for _, id := range dead {
		if err := s.bury(tx, id, settings, now); err != nil {
			return err
		}
	}
	return nil
}

// bury moves a dead message to the dead-letter queue (same id, attempts reset) or deletes it.
func (s *state) bury(tx *sql.Tx, id string, settings queueSettings, now int64) error {
	if settings.deadLetter == "" {
		_, err := tx.Exec("DELETE FROM messages WHERE id = ?", id)
		return err
	}
	_, err := tx.Exec("UPDATE messages SET queue = ?, attempts = 0, visible_at = ?, lease = NULL, lease_until = NULL WHERE id = ?",
		settings.deadLetter, now, id)
	return err
}

func (s *state) queuePull(queue string, batchSize int, visibility time.Duration, settings queueSettings) ([]pulled, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.ms()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	if err := s.settle(tx, queue, settings, now); err != nil {
		return nil, err
	}
	rows, err := tx.Query("SELECT id, body, content_type, attempts, enqueued_at FROM messages WHERE queue = ? AND lease IS NULL AND visible_at <= ? ORDER BY seq LIMIT ?",
		queue, now, batchSize)
	if err != nil {
		return nil, err
	}
	out := []pulled{}
	bodies := 0
	for rows.Next() {
		var p pulled
		var body []byte
		if err := rows.Scan(&p.ID, &body, &p.ContentType, &p.Attempts, &p.Timestamp); err != nil {
			rows.Close()
			return nil, err
		}
		if len(out) > 0 && bodies+len(body) > 640<<10 {
			break
		}
		bodies += len(body)
		p.Body = decodeQueueBody(p.ContentType, body)
		p.Attempts++
		p.LeaseID = randomID()
		out = append(out, p)
	}
	rows.Close()
	for _, p := range out {
		if _, err := tx.Exec("UPDATE messages SET attempts = ?, lease = ?, lease_until = ? WHERE id = ?",
			p.Attempts, p.LeaseID, now+visibility.Milliseconds(), p.ID); err != nil {
			return nil, err
		}
	}
	return out, tx.Commit()
}

type queueRetry struct {
	LeaseID      string `json:"lease_id"`
	DelaySeconds *int64 `json:"delay_seconds"`
}

// queueAck settles leases: acknowledged messages are deleted, retried ones become visible after
// their delay, or are dead after their last allowed attempt. A lease that ran out settles
// nothing.
func (s *state) queueAck(queue string, acks []string, retries []queueRetry, settings queueSettings) (int, int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.ms()
	tx, err := s.db.Begin()
	if err != nil {
		return 0, 0, err
	}
	defer tx.Rollback()
	acked, retried := 0, 0
	for _, lease := range acks {
		res, err := tx.Exec("DELETE FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?", queue, lease, now)
		if err != nil {
			return 0, 0, err
		}
		n, _ := res.RowsAffected()
		acked += int(n)
	}
	for _, r := range retries {
		var id string
		var attempts int
		err := tx.QueryRow("SELECT id, attempts FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?", queue, r.LeaseID, now).Scan(&id, &attempts)
		if err == sql.ErrNoRows {
			continue
		}
		if err != nil {
			return 0, 0, err
		}
		retried++
		if attempts >= settings.retries+1 {
			if err := s.bury(tx, id, settings, now); err != nil {
				return 0, 0, err
			}
			continue
		}
		delay := settings.retryDelay.Milliseconds()
		if r.DelaySeconds != nil {
			delay = *r.DelaySeconds * 1000
		}
		if _, err := tx.Exec("UPDATE messages SET lease = NULL, lease_until = NULL, visible_at = ? WHERE id = ?", now+delay, id); err != nil {
			return 0, 0, err
		}
	}
	return acked, retried, tx.Commit()
}
