import type { DialectName } from "./dialect.js"

export interface DriverQuery {
  sql: string
  params: unknown[]
}

/** One statement's result: rows as arrays so duplicate column names stay apart. */
export interface DriverResult {
  columns: string[]
  rows: unknown[][]
  changes: number
  lastInsertId?: number | bigint | null
}

/** What Strata runs on. Implement it to plug in another database client. */
export interface Driver {
  readonly dialect: DialectName
  /** Whether `transaction()` supports interactive transactions. */
  readonly interactiveTransactions: boolean
  execute(query: DriverQuery): Promise<DriverResult>
  /** Runs the queries atomically: all or none. */
  batch(queries: DriverQuery[]): Promise<DriverResult[]>
  /** Runs `fn` in a transaction on a driver bound to it; throws when not supported. */
  transaction<T>(fn: (tx: Driver) => Promise<T>): Promise<T>
}
