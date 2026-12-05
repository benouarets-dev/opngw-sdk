package opngw

import (
	"encoding/json"
)

// DatabaseChange is one change of a captured table (opngw ADR-0128), with Supabase's Database
// Webhooks names. A webhook delivers it as a queue message body or a workflow's params; there is
// no binding: parse what the consumer received with [ParseDatabaseChange].
type DatabaseChange struct {
	// ID is <resource>:<cursor>, unique per environment.
	ID string `json:"id"`
	// Cursor orders the events of one stream (compared as strings); treat it as opaque.
	Cursor string `json:"cursor"`
	// Database is the database resource's name.
	Database string `json:"database"`
	// Engine is sqlite or postgres.
	Engine string `json:"engine"`
	// Type is INSERT, UPDATE, DELETE or TRUNCATE (PostgreSQL only; the row fields are nil).
	Type string `json:"type"`
	// Schema is main on SQLite.
	Schema string `json:"schema"`
	Table  string `json:"table"`
	// CommitTimestamp is the RFC 3339 time of the commit.
	CommitTimestamp string `json:"commit_timestamp"`
	// PrimaryKey has the row's primary key columns; nil for a table without one.
	PrimaryKey map[string]any `json:"primary_key"`
	// Record is the row after the change; nil for DELETE, TRUNCATE and a too large event.
	// Values as the bindings RPC gives them (ADR-0083): integers beyond ±(2^53 − 1) are strings.
	Record map[string]any `json:"record"`
	// OldRecord has the primary key (or, with REPLICA IDENTITY FULL, the whole row) before an
	// UPDATE or DELETE.
	OldRecord map[string]any `json:"old_record"`
	// TooLarge: the event exceeded 64 KiB and Record and OldRecord were left out.
	TooLarge bool `json:"too_large,omitempty"`
	// Webhook names the webhook that delivered the event.
	Webhook string `json:"webhook,omitempty"`
}

// ParseDatabaseChange reads the change event in a queue message body or a workflow's params:
// a map[string]any, or its JSON as json.RawMessage, []byte or string (a [Message]'s Body, a
// [WorkflowEvent]'s Payload). It fails with ErrInvalid when a field is missing or of another type.
func ParseDatabaseChange(body any) (DatabaseChange, error) {
	var value map[string]any
	switch b := body.(type) {
	case map[string]any:
		value = b
	case json.RawMessage:
		return parseDatabaseChangeJSON(b)
	case []byte:
		return parseDatabaseChangeJSON(b)
	case string:
		return parseDatabaseChangeJSON([]byte(b))
	default:
		return DatabaseChange{}, invalid("", "database change: not a JSON object")
	}
	if value == nil {
		return DatabaseChange{}, invalid("", "database change: not a JSON object")
	}
	var c DatabaseChange
	text := func(name string, required bool) (string, error) {
		v, ok := value[name]
		if !ok || v == nil {
			if required {
				return "", invalid("", "database change: %s is not a string", name)
			}
			return "", nil
		}
		s, ok := v.(string)
		if !ok {
			return "", invalid("", "database change: %s is not a string", name)
		}
		return s, nil
	}
	row := func(name string) (map[string]any, error) {
		v, ok := value[name]
		if !ok || v == nil {
			return nil, nil
		}
		m, ok := v.(map[string]any)
		if !ok {
			return nil, invalid("", "database change: %s is neither an object nor null", name)
		}
		return m, nil
	}
	var err error
	for _, field := range []struct {
		name     string
		to       *string
		required bool
	}{
		{"id", &c.ID, true},
		{"cursor", &c.Cursor, true},
		{"database", &c.Database, true},
		{"engine", &c.Engine, true},
		{"type", &c.Type, true},
		{"schema", &c.Schema, true},
		{"table", &c.Table, true},
		{"commit_timestamp", &c.CommitTimestamp, true},
		{"webhook", &c.Webhook, false},
	} {
		if *field.to, err = text(field.name, field.required); err != nil {
			return DatabaseChange{}, err
		}
	}
	switch c.Engine {
	case "sqlite", "postgres":
	default:
		return DatabaseChange{}, invalid("", "database change: unknown engine %q", c.Engine)
	}
	switch c.Type {
	case "INSERT", "UPDATE", "DELETE", "TRUNCATE":
	default:
		return DatabaseChange{}, invalid("", "database change: unknown type %q", c.Type)
	}
	if c.PrimaryKey, err = row("primary_key"); err != nil {
		return DatabaseChange{}, err
	}
	if c.Record, err = row("record"); err != nil {
		return DatabaseChange{}, err
	}
	if c.OldRecord, err = row("old_record"); err != nil {
		return DatabaseChange{}, err
	}
	if v, ok := value["too_large"]; ok && v != nil {
		b, ok := v.(bool)
		if !ok {
			return DatabaseChange{}, invalid("", "database change: too_large is not a boolean")
		}
		c.TooLarge = b
	}
	return c, nil
}

func parseDatabaseChangeJSON(data []byte) (DatabaseChange, error) {
	var value any
	if err := json.Unmarshal(data, &value); err != nil {
		return DatabaseChange{}, invalid("", "database change: not JSON")
	}
	m, ok := value.(map[string]any)
	if !ok {
		return DatabaseChange{}, invalid("", "database change: not a JSON object")
	}
	return ParseDatabaseChange(m)
}
