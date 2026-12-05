package opngw

import (
	"encoding/json"
	"errors"
	"reflect"
	"testing"
)

// ADR-0128 §2's example.
const sqliteChange = `{
  "id": "db:0000000000000042",
  "cursor": "0000000000000042",
  "database": "db",
  "engine": "sqlite",
  "type": "UPDATE",
  "schema": "main",
  "table": "orders",
  "commit_timestamp": "2026-12-05T10:00:00.123Z",
  "primary_key": { "id": 42 },
  "record": { "id": 42, "status": "paid", "total": 1200 },
  "old_record": { "id": 42 }
}`

const postgresChange = `{
  "id": "shop:00000000016B3748-00000002",
  "cursor": "00000000016B3748-00000002",
  "database": "shop",
  "engine": "postgres",
  "type": "DELETE",
  "schema": "public",
  "table": "orders",
  "commit_timestamp": "2026-12-05T10:00:01.5Z",
  "primary_key": { "id": "9007199254740993" },
  "record": null,
  "old_record": { "id": "9007199254740993" },
  "too_large": true,
  "webhook": "orders-to-queue"
}`

func TestParseDatabaseChange(t *testing.T) {
	want := DatabaseChange{
		ID:              "db:0000000000000042",
		Cursor:          "0000000000000042",
		Database:        "db",
		Engine:          "sqlite",
		Type:            "UPDATE",
		Schema:          "main",
		Table:           "orders",
		CommitTimestamp: "2026-12-05T10:00:00.123Z",
		PrimaryKey:      map[string]any{"id": float64(42)},
		Record:          map[string]any{"id": float64(42), "status": "paid", "total": float64(1200)},
		OldRecord:       map[string]any{"id": float64(42)},
	}
	var decoded map[string]any
	if err := json.Unmarshal([]byte(sqliteChange), &decoded); err != nil {
		t.Fatal(err)
	}
	for _, body := range []any{sqliteChange, []byte(sqliteChange), json.RawMessage(sqliteChange), decoded} {
		got, err := ParseDatabaseChange(body)
		if err != nil {
			t.Fatalf("%T: %v", body, err)
		}
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("%T: got %+v", body, got)
		}
	}

	got, err := ParseDatabaseChange(json.RawMessage(postgresChange))
	if err != nil {
		t.Fatal(err)
	}
	if got.Engine != "postgres" || got.Type != "DELETE" || got.Record != nil || !got.TooLarge ||
		got.Webhook != "orders-to-queue" || got.PrimaryKey["id"] != "9007199254740993" ||
		got.Cursor != "00000000016B3748-00000002" {
		t.Fatalf("postgres: %+v", got)
	}
}

func TestParseDatabaseChangeRejects(t *testing.T) {
	change := func(key string, value any) map[string]any {
		var m map[string]any
		if err := json.Unmarshal([]byte(sqliteChange), &m); err != nil {
			t.Fatal(err)
		}
		if value == nil {
			delete(m, key)
		} else {
			m[key] = value
		}
		return m
	}
	for _, body := range []any{
		nil,
		42,
		"not json",
		"[1]",
		change("id", float64(42)),
		change("table", nil),
		change("engine", "mysql"),
		change("type", "UPSERT"),
		change("record", []any{1}),
		change("too_large", "yes"),
		change("webhook", true),
	} {
		if _, err := ParseDatabaseChange(body); !errors.Is(err, ErrInvalid) {
			t.Fatalf("%v: %v", body, err)
		}
	}
}
