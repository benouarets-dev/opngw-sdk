import type { Driver, DriverQuery, DriverResult } from "../driver.js"
import { UnsupportedError } from "../errors.js"

/**
 * What Strata needs from a SQLite binding: `SqliteBinding.execute()` of `@opngw/sdk` (structural,
 * so Strata does not depend on the SDK).
 */
export type SqliteBindValueLike =
  null | undefined | number | bigint | string | boolean | Uint8Array | ArrayBuffer

export interface SqliteBindingLike {
  execute(
    statements: readonly { sql: string; params?: readonly SqliteBindValueLike[] }[],
  ): Promise<
    { columns: string[]; rows: unknown[][]; meta: { changes: number; last_row_id: number } }[]
  >
}

function encodeParam(value: unknown): SqliteBindValueLike {
  return (typeof value === "boolean" ? (value ? 1 : 0) : value) as SqliteBindValueLike
}

/**
 * A driver over the SQLite binding (`env.cache`). Every request is one transaction (ADR-0064):
 * `db.batch()` is atomic, `db.transaction()` throws.
 */
export function bindingDriver(binding: SqliteBindingLike): Driver {
  const run = async (queries: DriverQuery[]): Promise<DriverResult[]> => {
    const results = await binding.execute(
      queries.map((q) => ({ sql: q.sql, params: q.params.map(encodeParam) })),
    )
    return results.map((r) => ({
      columns: r.columns,
      rows: r.rows,
      changes: r.meta.changes,
      lastInsertId: r.meta.last_row_id,
    }))
  }
  return {
    dialect: "sqlite",
    interactiveTransactions: false,
    async execute(query) {
      const [result] = await run([query])
      return result!
    },
    batch: (queries) => (queries.length ? run(queries) : Promise.resolve([])),
    transaction() {
      return Promise.reject(
        new UnsupportedError(
          "the SQLite binding has no interactive transactions (every request is one transaction); use db.batch([...])",
        ),
      )
    },
  }
}
