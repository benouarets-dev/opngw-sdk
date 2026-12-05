import { describe, expect, it } from "vitest"

import { parseDatabaseChange } from "../src/database-changes.js"
import { InvalidRequestError } from "../src/errors.js"

// ADR-0128 §2's example.
const sqlite = {
  id: "db:0000000000000042",
  cursor: "0000000000000042",
  database: "db",
  engine: "sqlite",
  type: "UPDATE",
  schema: "main",
  table: "orders",
  commit_timestamp: "2026-12-05T10:00:00.123Z",
  primary_key: { id: 42 },
  record: { id: 42, status: "paid", total: 1200 },
  old_record: { id: 42 },
}

const postgres = {
  id: "shop:00000000016B3748-00000002",
  cursor: "00000000016B3748-00000002",
  database: "shop",
  engine: "postgres",
  type: "DELETE",
  schema: "public",
  table: "orders",
  commit_timestamp: "2026-12-05T10:00:01.5Z",
  primary_key: { id: "9007199254740993" },
  record: null,
  old_record: { id: "9007199254740993" },
  too_large: false,
  webhook: "orders-to-queue",
}

describe("parseDatabaseChange", () => {
  it("parses a SQLite event", () => {
    expect(parseDatabaseChange(sqlite)).toEqual(sqlite)
    expect(parseDatabaseChange(JSON.stringify(sqlite))).toEqual(sqlite)
    expect(parseDatabaseChange(new TextEncoder().encode(JSON.stringify(sqlite)))).toEqual(sqlite)
  })

  it("parses a PostgreSQL event delivered by a webhook", () => {
    const change = parseDatabaseChange(postgres)
    expect(change).toEqual(postgres)
    expect(change.record).toBeNull()
    expect(change.webhook).toBe("orders-to-queue")
  })

  it("parses TRUNCATE with null rows and drops unknown fields", () => {
    const change = parseDatabaseChange({
      ...postgres,
      type: "TRUNCATE",
      primary_key: null,
      old_record: null,
      extra: 1,
    })
    expect(change.type).toBe("TRUNCATE")
    expect(change.primary_key).toBeNull()
    expect("extra" in change).toBe(false)
  })

  it("rejects malformed events", () => {
    for (const bad of [
      null,
      "not json",
      [sqlite],
      { ...sqlite, id: 42 },
      { ...sqlite, engine: "mysql" },
      { ...sqlite, type: "UPSERT" },
      { ...sqlite, table: undefined },
      { ...sqlite, record: [1] },
      { ...sqlite, too_large: "yes" },
    ]) {
      expect(() => parseDatabaseChange(bad)).toThrow(InvalidRequestError)
    }
  })
})
