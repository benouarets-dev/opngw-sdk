import type { DriverResult } from "../driver.js"
import type { Session } from "../session.js"
import type { CompiledQuery, SQL, SQLWrapper } from "../sql.js"

export interface Built<TResult> {
  sql: SQL
  decode: (result: DriverResult) => TResult
}

/** A statement that runs when awaited and can join `db.batch()`. */
export abstract class QueryBuilder<TResult> implements PromiseLike<TResult>, SQLWrapper {
  declare readonly _result: TResult

  constructor(protected readonly session: Session) {}

  /** @internal */
  abstract build(): Built<TResult>

  getSQL(): SQL {
    return this.build().sql
  }

  /** The SQL text and parameters for this database's dialect. */
  toSQL(): CompiledQuery {
    return this.build().sql.compile(this.session.dialect)
  }

  async execute(): Promise<TResult> {
    const built = this.build()
    const query = built.sql.compile(this.session.dialect)
    return built.decode(await this.session.driver.execute(query))
  }

  then<R1 = TResult, R2 = never>(
    onfulfilled?: ((value: TResult) => R1 | PromiseLike<R1>) | null,
    onrejected?: ((reason: unknown) => R2 | PromiseLike<R2>) | null,
  ): Promise<R1 | R2> {
    return this.execute().then(onfulfilled, onrejected)
  }
}

/** The result of a statement without `returning()`. */
export interface QueryResult {
  changes: number
  lastInsertId: number | bigint | null
}

export function queryResult(result: DriverResult): QueryResult {
  return { changes: result.changes, lastInsertId: result.lastInsertId ?? null }
}
