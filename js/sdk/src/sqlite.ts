import { OpngwError } from "./errors.js"
import { splitStatements } from "./split.js"
import type { WireResult, WireStatement } from "./transport.js"
import { decodeValue, encodeValue, type SqliteBindValue, type SqliteValue } from "./values.js"

/** Runs statements with the semantics of the SQLite query API: one call is one transaction. */
export interface SqliteExecutor {
  query(statements: WireStatement[]): Promise<WireResult[]>
}

/** Meta data of one statement (D1's names). */
export interface SqliteMeta {
  changes: number
  /** The last inserted row id; a decimal string outside ±(2^53 − 1), as integers in rows. */
  last_row_id: number | string
  duration: number
}

/** The result of `all()` and `run()`, shaped like D1's. */
export interface SqliteResult<T = Record<string, SqliteValue>> {
  results: T[]
  success: true
  meta: SqliteMeta
}

/** One statement's raw result: column names, rows as arrays, meta data. */
export interface SqliteRawResult {
  columns: string[]
  rows: SqliteValue[][]
  meta: SqliteMeta
}

export interface SqliteQuery {
  sql: string
  params?: readonly SqliteBindValue[]
}

function toMeta(meta: WireResult["meta"] | undefined): SqliteMeta {
  return {
    changes: meta?.changes ?? 0,
    last_row_id: meta?.last_row_id ?? 0,
    duration: meta?.duration_ms ?? 0,
  }
}

function toRaw(result: WireResult): SqliteRawResult {
  return {
    columns: result.columns,
    rows: result.rows.map((row) => row.map(decodeValue)),
    meta: toMeta(result.meta),
  }
}

function toObjects<T>(raw: SqliteRawResult): T[] {
  return raw.rows.map((row) => {
    const obj: Record<string, SqliteValue> = {}
    raw.columns.forEach((name, i) => {
      obj[name] = row[i] ?? null
    })
    return obj as T
  })
}

/** A prepared statement, D1-like. `bind()` returns a new statement; statements are immutable. */
export class SqlitePreparedStatement {
  constructor(
    private readonly db: SqliteBinding,
    readonly sql: string,
    readonly params: readonly SqliteBindValue[] = [],
  ) {}

  bind(...values: SqliteBindValue[]): SqlitePreparedStatement {
    return new SqlitePreparedStatement(this.db, this.sql, values)
  }

  /** @internal */
  toWire(): WireStatement {
    return { sql: this.sql, params: this.params.map(encodeValue) }
  }

  /** All rows as objects. */
  async all<T = Record<string, SqliteValue>>(): Promise<SqliteResult<T>> {
    const raw = await this.db.executeOne(this)
    return { results: toObjects<T>(raw), success: true, meta: raw.meta }
  }

  /** The first row, or the value of one of its columns; `null` without rows. */
  first<T = Record<string, SqliteValue>>(): Promise<T | null>
  first<T = SqliteValue>(column: string): Promise<T | null>
  async first<T>(column?: string): Promise<T | null> {
    const raw = await this.db.executeOne(this)
    const [row] = toObjects<Record<string, SqliteValue>>(raw)
    if (!row) return null
    if (column === undefined) return row as T
    if (!(column in row)) {
      throw new OpngwError("invalid", `column ${column} is not in the result`)
    }
    return (row[column] ?? null) as T
  }

  /** Runs the statement; the result carries meta data and no rows. */
  async run(): Promise<SqliteResult<never>> {
    const raw = await this.db.executeOne(this)
    return { results: [], success: true, meta: raw.meta }
  }

  /** Rows as arrays; with `columnNames: true` the first entry holds the column names. */
  raw<T extends unknown[] = SqliteValue[]>(options?: { columnNames?: false }): Promise<T[]>
  raw<T extends unknown[] = SqliteValue[]>(options: {
    columnNames: true
  }): Promise<[string[], ...T[]]>
  async raw<T extends unknown[]>(options?: { columnNames?: boolean }): Promise<unknown[]> {
    const raw = await this.db.executeOne(this)
    const rows = raw.rows as unknown as T[]
    return options?.columnNames ? [raw.columns, ...rows] : rows
  }
}

/** A SQLite binding (`kind: sqlite`), shaped like Cloudflare D1. */
export class SqliteBinding {
  readonly kind = "sqlite" as const

  constructor(
    readonly name: string,
    private readonly executor: SqliteExecutor,
  ) {}

  prepare(sql: string): SqlitePreparedStatement {
    return new SqlitePreparedStatement(this, sql)
  }

  /** Runs the statements in one transaction: all or none. */
  async batch<T = Record<string, SqliteValue>>(
    statements: SqlitePreparedStatement[],
  ): Promise<SqliteResult<T>[]> {
    if (statements.length === 0) return []
    const results = await this.executor.query(statements.map((s) => s.toWire()))
    return results.map((r) => {
      const raw = toRaw(r)
      return { results: toObjects<T>(raw), success: true as const, meta: raw.meta }
    })
  }

  /**
   * Runs SQL text without parameters, split at top-level semicolons, as one transaction.
   * Trigger bodies with inner semicolons are not split correctly: use `prepare()` for those.
   */
  async exec(sql: string): Promise<{ count: number; duration: number }> {
    const statements = splitStatements(sql)
    if (statements.length === 0) return { count: 0, duration: 0 }
    const results = await this.executor.query(statements.map((s) => ({ sql: s, params: [] })))
    return {
      count: results.length,
      duration: results.reduce((sum, r) => sum + (r.meta?.duration_ms ?? 0), 0),
    }
  }

  /**
   * Runs statements in one transaction and returns raw results (columns, rows as arrays, meta).
   * Not part of D1: drivers such as Strata's use it to keep duplicate column names apart.
   */
  async execute(statements: readonly SqliteQuery[]): Promise<SqliteRawResult[]> {
    if (statements.length === 0) return []
    const wire = statements.map((s) => ({ sql: s.sql, params: (s.params ?? []).map(encodeValue) }))
    return (await this.executor.query(wire)).map(toRaw)
  }

  /** @internal */
  async executeOne(statement: SqlitePreparedStatement): Promise<SqliteRawResult> {
    const [result] = await this.executor.query([statement.toWire()])
    if (!result) throw new OpngwError("invalid", "the SQLite query API returned no result")
    return toRaw(result)
  }
}
