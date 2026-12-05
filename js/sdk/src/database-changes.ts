/**
 * Change events of a database (opngw ADR-0128): every change of a captured table is one event
 * with Supabase's Database Webhooks names, delivered by a webhook as a queue message body or a
 * workflow's `params`. No binding: parse what the consumer received.
 */
import { InvalidRequestError } from "./errors.js"

/** The database engine of the stream. */
export type DatabaseEngine = "sqlite" | "postgres"

/** The kind of change; `TRUNCATE` is PostgreSQL only (its row fields are null). */
export type DatabaseChangeType = "INSERT" | "UPDATE" | "DELETE" | "TRUNCATE"

/** Column values as the bindings RPC gives them (ADR-0083). */
export type DatabaseRow = Record<string, unknown>

/** One change of a captured table, with the event's wire names. */
export interface DatabaseChange {
  /** `<resource>:<cursor>`, unique per environment. */
  id: string
  /** Orders the events of one stream (compared as strings); treat it as opaque. */
  cursor: string
  /** The database resource's name. */
  database: string
  engine: DatabaseEngine
  type: DatabaseChangeType
  /** `main` on SQLite. */
  schema: string
  table: string
  /** RFC 3339 time of the commit. */
  commit_timestamp: string
  /** The row's primary key columns; null for a table without one and for `TRUNCATE`. */
  primary_key: DatabaseRow | null
  /** The row after the change; null for `DELETE`, `TRUNCATE` and a too large event. */
  record: DatabaseRow | null
  /** The primary key (or, with `REPLICA IDENTITY FULL`, the whole row) before the change. */
  old_record: DatabaseRow | null
  /** The event exceeded 64 KiB: `record` and `old_record` were left out. */
  too_large?: boolean
  /** The webhook that delivered the event. */
  webhook?: string
}

const ENGINES: readonly string[] = ["sqlite", "postgres"]
const TYPES: readonly string[] = ["INSERT", "UPDATE", "DELETE", "TRUNCATE"]

const invalid = (message: string) =>
  new InvalidRequestError("invalid", `database change: ${message}`)

const isObject = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value)

function decode(body: unknown): unknown {
  if (body instanceof ArrayBuffer) body = new Uint8Array(body)
  if (body instanceof Uint8Array) body = new TextDecoder().decode(body)
  if (typeof body !== "string") return body
  try {
    return JSON.parse(body)
  } catch {
    throw invalid("not JSON")
  }
}

/**
 * The change event in a queue message body or a workflow's `params`: an object, or its JSON as
 * a string or bytes. Throws {@link InvalidRequestError} when a field is missing or of another
 * type; fields the event does not define are left out.
 */
export function parseDatabaseChange(body: unknown): DatabaseChange {
  const value = decode(body)
  if (!isObject(value)) throw invalid("not a JSON object")
  const text = (name: string): string => {
    const field = value[name]
    if (typeof field !== "string") throw invalid(`${name} is not a string`)
    return field
  }
  const row = (name: string): DatabaseRow | null => {
    const field = value[name]
    if (field === undefined || field === null) return null
    if (!isObject(field)) throw invalid(`${name} is neither an object nor null`)
    return field
  }
  const engine = text("engine")
  if (!ENGINES.includes(engine)) throw invalid(`unknown engine ${engine}`)
  const type = text("type")
  if (!TYPES.includes(type)) throw invalid(`unknown type ${type}`)
  const change: DatabaseChange = {
    id: text("id"),
    cursor: text("cursor"),
    database: text("database"),
    engine: engine as DatabaseEngine,
    type: type as DatabaseChangeType,
    schema: text("schema"),
    table: text("table"),
    commit_timestamp: text("commit_timestamp"),
    primary_key: row("primary_key"),
    record: row("record"),
    old_record: row("old_record"),
  }
  if (value.too_large !== undefined && value.too_large !== null) {
    if (typeof value.too_large !== "boolean") throw invalid("too_large is not a boolean")
    change.too_large = value.too_large
  }
  if (value.webhook !== undefined && value.webhook !== null) change.webhook = text("webhook")
  return change
}
