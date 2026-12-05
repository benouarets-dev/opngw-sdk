import { OpngwError } from "./errors.js"
import { splitStatements } from "./split.js"
import type { WireAnswer, WireResult, WireStatement } from "./transport.js"
import { decodeValue, encodeValue, type SqliteBindValue, type SqliteValue } from "./values.js"

/**
 * Runs statements with the semantics of the SQLite query API: one call is one transaction.
 * `session` is the `x-opngw-session` header (a constraint or a bookmark, opngw ADR-0125),
 * `undefined` outside a session; the answer may carry the bookmark of the state it saw.
 */
export interface SqliteExecutor {
  query(statements: WireStatement[], session?: string): Promise<WireResult[] | WireAnswer>
}

/** Meta data of one statement (D1's names). */
export interface SqliteMeta {
  changes: number
  /** The last inserted row id; a decimal string outside ±(2^53 − 1), as integers in rows. */
  last_row_id: number | string
  duration: number
  /**
   * Whether the primary answered (`false`: a read replica); `undefined` from servers before
   * read replicas (opngw ADR-0125).
   */
  served_by_primary?: boolean
  /** The region of the copy that answered; not sent by opngw yet (D1 has it). */
  served_by_region?: string
}

/** How a session starts (D1's `D1SessionConstraint`). */
export type SqliteSessionConstraint = "first-primary" | "first-unconstrained"

/**
 * A position in a database's history (D1's `D1SessionBookmark`): opaque, except that a larger
 * string is a later state.
 */
export type SqliteSessionBookmark = string

/** What `x-opngw-session` takes: a constraint or a bookmark. */
export const SESSION_PATTERN = /^(first-primary|first-unconstrained|[0-9a-f]{16}-[0-9a-f]{16})$/

const CONSTRAINTS: ReadonlySet<string> = new Set(["first-primary", "first-unconstrained"])

function answerOf(answer: WireResult[] | WireAnswer): WireAnswer {
  return Array.isArray(answer) ? { results: answer } : answer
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
  const out: SqliteMeta = {
    changes: meta?.changes ?? 0,
    last_row_id: meta?.last_row_id ?? 0,
    duration: meta?.duration_ms ?? 0,
  }
  if (typeof meta?.served_by_primary === "boolean") out.served_by_primary = meta.served_by_primary
  if (typeof meta?.served_by_region === "string") out.served_by_region = meta.served_by_region
  return out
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
    /** The session the statement runs in (from `SqliteSession.prepare`), else none. */
    private readonly session?: SqliteSession,
  ) {}

  bind(...values: SqliteBindValue[]): SqlitePreparedStatement {
    return new SqlitePreparedStatement(this.db, this.sql, values, this.session)
  }

  /** @internal */
  toWire(): WireStatement {
    return { sql: this.sql, params: this.params.map(encodeValue) }
  }

  /** All rows as objects. */
  async all<T = Record<string, SqliteValue>>(): Promise<SqliteResult<T>> {
    const raw = await this.db.executeOne(this, this.session)
    return { results: toObjects<T>(raw), success: true, meta: raw.meta }
  }

  /** The first row, or the value of one of its columns; `null` without rows. */
  first<T = Record<string, SqliteValue>>(): Promise<T | null>
  first<T = SqliteValue>(column: string): Promise<T | null>
  async first<T>(column?: string): Promise<T | null> {
    const raw = await this.db.executeOne(this, this.session)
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
    const raw = await this.db.executeOne(this, this.session)
    return { results: [], success: true, meta: raw.meta }
  }

  /** Rows as arrays; with `columnNames: true` the first entry holds the column names. */
  raw<T extends unknown[] = SqliteValue[]>(options?: { columnNames?: false }): Promise<T[]>
  raw<T extends unknown[] = SqliteValue[]>(options: {
    columnNames: true
  }): Promise<[string[], ...T[]]>
  async raw<T extends unknown[]>(options?: { columnNames?: boolean }): Promise<unknown[]> {
    const raw = await this.db.executeOne(this, this.session)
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
  batch<T = Record<string, SqliteValue>>(
    statements: SqlitePreparedStatement[],
  ): Promise<SqliteResult<T>[]> {
    return this.runBatch<T>(statements)
  }

  /**
   * Starts a session (D1's `withSession`, opngw ADR-0125): its queries see at least the state of
   * the session's earlier queries, while reads may be answered by a read replica. Starts with
   * `"first-unconstrained"` (any copy, the default), `"first-primary"`, or a bookmark of an
   * earlier session's `getBookmark()` to continue at least from there. Queries outside a
   * session always reach the primary.
   */
  withSession(
    // D1's signature: the constraints stay in the type for editors, though a bookmark is any string.
    // eslint-disable-next-line @typescript-eslint/no-redundant-type-constituents
    constraintOrBookmark: SqliteSessionConstraint | SqliteSessionBookmark = "first-unconstrained",
  ): SqliteSession {
    return new SqliteSession(this, constraintOrBookmark)
  }

  /** @internal */
  async runBatch<T>(
    statements: SqlitePreparedStatement[],
    session?: SqliteSession,
  ): Promise<SqliteResult<T>[]> {
    if (statements.length === 0) return []
    const results = await this.query(
      statements.map((s) => s.toWire()),
      session,
    )
    return results.map((r) => {
      const raw = toRaw(r)
      return { results: toObjects<T>(raw), success: true as const, meta: raw.meta }
    })
  }

  /** @internal */
  async query(statements: WireStatement[], session?: SqliteSession): Promise<WireResult[]> {
    if (!session) return answerOf(await this.executor.query(statements)).results
    const answer = answerOf(await this.executor.query(statements, session.header()))
    if (typeof answer.bookmark === "string") session.saw(answer.bookmark)
    return answer.results
  }

  /**
   * Runs SQL text without parameters, split at top-level semicolons, as one transaction.
   * Trigger bodies with inner semicolons are not split correctly: use `prepare()` for those.
   */
  async exec(sql: string): Promise<{ count: number; duration: number }> {
    const statements = splitStatements(sql)
    if (statements.length === 0) return { count: 0, duration: 0 }
    const results = await this.query(statements.map((s) => ({ sql: s, params: [] })))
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
    return (await this.query(wire)).map(toRaw)
  }

  /** @internal */
  async executeOne(
    statement: SqlitePreparedStatement,
    session?: SqliteSession,
  ): Promise<SqliteRawResult> {
    const [result] = await this.query([statement.toWire()], session)
    if (!result) throw new OpngwError("invalid", "the SQLite query API returned no result")
    return toRaw(result)
  }
}

/**
 * A session of a SQLite binding (D1's `D1DatabaseSession`, opngw ADR-0125): a sequence of
 * queries with sequential consistency over read replicas. The session sends the largest bookmark
 * it has seen with every query, so it never reads an older state than one it has seen.
 */
export class SqliteSession {
  #bookmark: SqliteSessionBookmark | null = null

  /** @internal */
  constructor(
    private readonly db: SqliteBinding,
    /** A constraint or a bookmark. */
    private readonly initial: string,
  ) {}

  /** A statement that runs in this session. */
  prepare(sql: string): SqlitePreparedStatement {
    return new SqlitePreparedStatement(this.db, sql, [], this)
  }

  /** Runs the statements in one transaction in this session. */
  batch<T = Record<string, SqliteValue>>(
    statements: SqlitePreparedStatement[],
  ): Promise<SqliteResult<T>[]> {
    return this.db.runBatch<T>(statements, this)
  }

  /**
   * The latest state the session has seen: pass it to `withSession` to continue there. `null`
   * before the first query (and from servers before read replicas).
   */
  getBookmark(): SqliteSessionBookmark | null {
    return this.#bookmark
  }

  /** @internal The `x-opngw-session` of the next query. */
  header(): string {
    const initial = this.initial
    const bookmark = this.#bookmark
    if (bookmark === null) return initial
    return !CONSTRAINTS.has(initial) && initial > bookmark ? initial : bookmark
  }

  /** @internal */
  saw(bookmark: SqliteSessionBookmark): void {
    if (this.#bookmark === null || bookmark > this.#bookmark) this.#bookmark = bookmark
  }
}
