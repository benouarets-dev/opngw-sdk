import { dialectFor, type Dialect } from "./dialect.js"
import type { Driver } from "./driver.js"
import { StrataError, UnsupportedError } from "./errors.js"
import { QueryBuilder } from "./query/builder.js"
import { decodeRows, type SelectFields } from "./query/fields.js"
import type { QueryResult } from "./query/builder.js"
import { DeleteQuery, InsertInto, UpdateTable } from "./query/mutations.js"
import { RelationalQuery } from "./query/relational.js"
import { SelectFrom } from "./query/select.js"
import { Relations } from "./relations.js"
import type { Session } from "./session.js"
import { sql, type SQLWrapper } from "./sql.js"
import { isTable, tableMeta, type AnyTable } from "./table.js"

export interface DatabaseOptions<TSchema> {
  /** Tables and relations (usually `import * as schema from "./schema"`). */
  schema?: TSchema
  /** Tenancy on PostgreSQL: the setting `withTenant` sets with `SET LOCAL` (default `app.tenant_id`). */
  tenantSetting?: string
}

type TableKeys<TSchema> = {
  [K in keyof TSchema]: TSchema[K] extends AnyTable ? K : never
}[keyof TSchema]

export type QueryApi<TSchema> = {
  [K in TableKeys<TSchema>]: TSchema[K] extends AnyTable
    ? RelationalQuery<TSchema, TSchema[K]>
    : never
}

type BatchResults<T extends readonly QueryBuilder<unknown>[]> = {
  -readonly [K in keyof T]: T[K]["_result"]
}

/** A database: query builders, relational queries, batches, transactions and tenancy. */
export class Database<TSchema = Record<string, never>> {
  readonly dialect: Dialect
  readonly query: QueryApi<TSchema>
  private readonly session: Session

  constructor(
    readonly driver: Driver,
    private readonly options: DatabaseOptions<TSchema> = {},
    tenant?: { id: unknown },
  ) {
    this.dialect = dialectFor(driver.dialect)
    this.session = { driver, dialect: this.dialect, tenant }
    const schema = (options.schema ?? {}) as Record<string, unknown>
    const relations = Object.values(schema).filter((v): v is Relations => v instanceof Relations)
    const query: Record<string, RelationalQuery<TSchema, AnyTable>> = {}
    for (const [key, value] of Object.entries(schema)) {
      if (!isTable(value)) continue
      const meta = tableMeta(value)
      if (meta.dialect && meta.dialect !== driver.dialect) {
        throw new StrataError(
          `table ${meta.name} is declared for ${meta.dialect}, the driver speaks ${driver.dialect}`,
        )
      }
      query[key] = new RelationalQuery(this.session, value, relations)
    }
    this.query = query as QueryApi<TSchema>
  }

  /** `SELECT` all columns of the table (`select()`) or the given fields. */
  select(): SelectFrom<undefined>
  select<F extends SelectFields>(fields: F): SelectFrom<F>
  select(fields?: SelectFields): SelectFrom<SelectFields | undefined> {
    return new SelectFrom(this.session, fields, false)
  }

  selectDistinct(): SelectFrom<undefined>
  selectDistinct<F extends SelectFields>(fields: F): SelectFrom<F>
  selectDistinct(fields?: SelectFields): SelectFrom<SelectFields | undefined> {
    return new SelectFrom(this.session, fields, true)
  }

  insert<T extends AnyTable>(table: T): InsertInto<T> {
    return new InsertInto(this.session, table)
  }

  update<T extends AnyTable>(table: T): UpdateTable<T> {
    return new UpdateTable(this.session, table)
  }

  delete<T extends AnyTable>(table: T): DeleteQuery<T, QueryResult> {
    return new DeleteQuery(this.session, table)
  }

  /** Runs a raw statement; rows come back as objects keyed by column name. */
  async execute<T = Record<string, unknown>>(query: SQLWrapper): Promise<T[]> {
    const result = await this.driver.execute(query.getSQL().compile(this.dialect))
    const selections = result.columns.map((name) => ({ path: [name] as [string], value: sql`` }))
    return decodeRows(result.rows, selections, this.dialect, new Set()) as T[]
  }

  /**
   * Runs the statements atomically and returns their results in order. On the SQLite binding this
   * is one request (ADR-0064); elsewhere a transaction.
   */
  async batch<const T extends readonly QueryBuilder<unknown>[]>(
    queries: T,
  ): Promise<BatchResults<T>> {
    const built = queries.map((q) => q.build())
    const results = await this.driver.batch(built.map((b) => b.sql.compile(this.dialect)))
    return results.map((r, i) => built[i]!.decode(r)) as BatchResults<T>
  }

  /**
   * An interactive transaction. Not available on the SQLite binding (each request is a
   * transaction there): use {@link Database.batch}.
   */
  async transaction<R>(fn: (tx: Database<TSchema>) => Promise<R>): Promise<R> {
    if (!this.driver.interactiveTransactions) {
      throw new UnsupportedError(
        "this driver has no interactive transactions (the SQLite binding runs every request as one transaction); use db.batch([...]) for atomic writes",
      )
    }
    return this.driver.transaction((tx) => fn(new Database(tx, this.options, this.session.tenant)))
  }

  /**
   * Runs `fn` for one tenant. Queries on tables with a declared tenant column are scoped to it
   * (filters on reads, updates and deletes; inserts get the column filled in). On PostgreSQL `fn`
   * runs in a transaction with `SET LOCAL <setting> = id`, so row-level security policies apply.
   */
  async withTenant<R>(
    id: string | number | bigint,
    fn: (db: Database<TSchema>) => Promise<R>,
  ): Promise<R> {
    const tenant = { id }
    if (this.driver.dialect === "postgres") {
      if (!this.driver.interactiveTransactions)
        throw new UnsupportedError("withTenant on PostgreSQL needs interactive transactions")
      const setting = this.options.tenantSetting ?? "app.tenant_id"
      return this.driver.transaction(async (tx) => {
        await tx.execute({ sql: "SELECT set_config($1, $2, true)", params: [setting, String(id)] })
        return fn(new Database(tx, this.options, tenant))
      })
    }
    return fn(new Database(this.driver, this.options, tenant))
  }
}

/** Creates a database on a driver. */
export function createDb<TSchema = Record<string, never>>(
  driver: Driver,
  options: DatabaseOptions<TSchema> = {},
): Database<TSchema> {
  return new Database(driver, options)
}
