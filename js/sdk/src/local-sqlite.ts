import { encodeBase64, decodeBase64 } from "./base64.js"
import { InvalidRequestError, SqliteError } from "./errors.js"
import { SESSION_PATTERN, type SqliteExecutor } from "./sqlite.js"
import type { WireAnswer, WireResult, WireStatement } from "./transport.js"
import { WireBigInt } from "./values.js"

// The subset of node:sqlite this module uses (typed here so the SDK compiles without Node types).
interface StatementSync {
  setReturnArrays?(enabled: boolean): void
  setReadBigInts(enabled: boolean): void
  columns?(): { name: string }[]
  all(...params: unknown[]): unknown[]
  run(...params: unknown[]): { changes: number | bigint; lastInsertRowid: number | bigint }
}
interface DatabaseSync {
  exec(sql: string): void
  prepare(sql: string): StatementSync
  close(): void
}

function toNative(value: WireStatement["params"][number]): unknown {
  if (value instanceof WireBigInt) return value.value
  if (value !== null && typeof value === "object") return decodeBase64(value.blob)
  return value
}

const SAFE = BigInt(Number.MAX_SAFE_INTEGER)

/** An integer as RPC v1 sends it: a number within ±(2^53 − 1), a decimal string beyond. */
function exactInteger(value: number | bigint): number | string {
  if (typeof value === "number") return value
  return value >= -SAFE && value <= SAFE ? Number(value) : value.toString()
}

function toWire(value: unknown): unknown {
  if (value instanceof Uint8Array) return { blob: encodeBase64(value) }
  if (typeof value === "bigint") return exactInteger(value)
  return value
}

/**
 * A SQLite file opened with `node:sqlite` (Node 22.12+), with the request semantics of the SQLite
 * query API: every call is one transaction. For local development and tests only.
 */
export class LocalSqliteExecutor implements SqliteExecutor {
  private db: Promise<DatabaseSync> | undefined
  private queue: Promise<unknown> = Promise.resolve()
  /** Committed batches: the bookmark is `0000000000000000-<commits>` (always the primary). */
  private commits = 0n

  constructor(readonly file: string) {}

  private open(): Promise<DatabaseSync> {
    this.db ??= import("node:sqlite").then((m) => {
      const db = new (
        m as unknown as { DatabaseSync: new (path: string) => DatabaseSync }
      ).DatabaseSync(this.file)
      db.exec("PRAGMA foreign_keys = ON")
      return db
    })
    return this.db
  }

  /**
   * Runs the statements in one transaction. `session` (`x-opngw-session`) is checked like the
   * proxy checks it; a local file is always the primary, and its bookmark counts the batches.
   */
  query(statements: WireStatement[], session?: string): Promise<WireAnswer> {
    if (session !== undefined && !SESSION_PATTERN.test(session)) {
      return Promise.reject(
        new InvalidRequestError(
          "invalid",
          "x-opngw-session is first-primary, first-unconstrained or a bookmark",
          400,
        ),
      )
    }
    const run = this.queue.then(async () => {
      const results = this.runAll(await this.open(), statements)
      this.commits += 1n
      return {
        results,
        bookmark: `0000000000000000-${this.commits.toString(16).padStart(16, "0")}`,
      }
    })
    this.queue = run.catch(() => undefined)
    return run
  }

  private runAll(db: DatabaseSync, statements: WireStatement[]): WireResult[] {
    const results: WireResult[] = []
    const totals = db.prepare("SELECT total_changes() AS c, last_insert_rowid() AS r")
    totals.setReadBigInts(true)
    db.exec("BEGIN")
    try {
      for (const s of statements) {
        const started = performance.now()
        const before = Number((totals.all()[0] as { c: number | bigint }).c)
        const stmt = db.prepare(s.sql)
        // Integers are read exactly and sent like the proxy sends them.
        stmt.setReadBigInts(true)
        const params = s.params.map(toNative)
        const columns = stmt.columns?.().map((c) => c.name) ?? []
        let rows: unknown[][] = []
        if (columns.length > 0 && stmt.setReturnArrays) {
          stmt.setReturnArrays(true)
          rows = (stmt.all(...params) as unknown[][]).map((row) => row.map(toWire))
        } else if (columns.length > 0) {
          rows = (stmt.all(...params) as Record<string, unknown>[]).map((row) =>
            Object.values(row).map(toWire),
          )
        } else {
          stmt.run(...params)
        }
        const after = totals.all()[0] as { c: number | bigint; r: number | bigint }
        results.push({
          columns,
          rows,
          meta: {
            changes: Number(after.c) - before,
            last_row_id: exactInteger(after.r),
            duration_ms: performance.now() - started,
            served_by_primary: true,
          },
        })
      }
      db.exec("COMMIT")
    } catch (err) {
      db.exec("ROLLBACK")
      const message = err instanceof Error ? err.message : String(err)
      throw new SqliteError("sql", `sqlite ${this.file}: ${message}`, 400, { cause: err })
    }
    return results
  }

  async close(): Promise<void> {
    if (this.db) (await this.db).close()
    this.db = undefined
  }
}
