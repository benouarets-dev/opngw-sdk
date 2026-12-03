import type { Driver, DriverQuery, DriverResult } from "../driver.js"
import { StrataError } from "../errors.js"

/** The subset of `node:sqlite`'s `DatabaseSync` the driver uses. */
export interface DatabaseSyncLike {
  exec(sql: string): void
  prepare(sql: string): {
    columns?(): { name: string }[]
    setReturnArrays?(enabled: boolean): void
    all(...params: unknown[]): unknown[]
    run(...params: unknown[]): { changes: number | bigint; lastInsertRowid: number | bigint }
  }
  close(): void
}

function param(value: unknown): unknown {
  if (typeof value === "boolean") return value ? 1 : 0
  return value
}

function runOne(db: DatabaseSyncLike, query: DriverQuery): DriverResult {
  const stmt = db.prepare(query.sql)
  const params = query.params.map(param)
  const columns = stmt.columns?.().map((c) => c.name) ?? []
  if (columns.length === 0) {
    const info = stmt.run(...params)
    return { columns, rows: [], changes: Number(info.changes), lastInsertId: info.lastInsertRowid }
  }
  let rows: unknown[][]
  if (stmt.setReturnArrays) {
    stmt.setReturnArrays(true)
    rows = stmt.all(...params) as unknown[][]
  } else {
    rows = (stmt.all(...params) as Record<string, unknown>[]).map((r) => Object.values(r))
  }
  const changes = db.prepare("SELECT changes() AS c").all() as { c: number | bigint }[]
  const writes = /^\s*(insert|update|delete|replace|with)\b/i.test(query.sql)
  return { columns, rows, changes: writes ? Number(changes[0]?.c ?? 0) : 0 }
}

/**
 * A local SQLite database through `node:sqlite` (Node 22.12+), for development and tests. Supports
 * interactive transactions; calls are serialized.
 */
export function nodeSqliteDriver(db: DatabaseSyncLike): Driver & { close(): void } {
  let lock: Promise<unknown> = Promise.resolve()
  const exclusive = <T>(fn: () => Promise<T> | T): Promise<T> => {
    const next = lock.then(fn)
    lock = next.catch(() => undefined)
    return next
  }
  const inTx = (fn: () => DriverResult[]): DriverResult[] => {
    db.exec("BEGIN")
    try {
      const out = fn()
      db.exec("COMMIT")
      return out
    } catch (err) {
      db.exec("ROLLBACK")
      throw err
    }
  }
  const txDriver: Driver = {
    dialect: "sqlite",
    interactiveTransactions: true,
    execute: (q) => Promise.resolve().then(() => runOne(db, q)),
    batch: (qs) => Promise.resolve().then(() => qs.map((q) => runOne(db, q))),
    transaction: () => Promise.reject(new StrataError("nested transactions are not supported")),
  }
  return {
    dialect: "sqlite",
    interactiveTransactions: true,
    execute: (q) => exclusive(() => runOne(db, q)),
    batch: (qs) => exclusive(() => inTx(() => qs.map((q) => runOne(db, q)))),
    transaction: <T>(fn: (tx: Driver) => Promise<T>) =>
      exclusive(async () => {
        db.exec("BEGIN")
        try {
          const out = await fn(txDriver)
          db.exec("COMMIT")
          return out
        } catch (err) {
          db.exec("ROLLBACK")
          throw err
        }
      }),
    close: () => db.close(),
  }
}

/** Opens a SQLite file (`":memory:"` for a temporary database) with foreign keys on. */
export async function openSqlite(path: string): Promise<Driver & { close(): void }> {
  const { DatabaseSync } = (await import("node:sqlite")) as unknown as {
    DatabaseSync: new (path: string) => DatabaseSyncLike
  }
  const db = new DatabaseSync(path)
  db.exec("PRAGMA foreign_keys = ON")
  return nodeSqliteDriver(db)
}
