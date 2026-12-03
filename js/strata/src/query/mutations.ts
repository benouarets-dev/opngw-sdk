import type { AnyColumn } from "../columns.js"
import { StrataError } from "../errors.js"
import type { Session } from "../session.js"
import { Identifier, isSQLWrapper, Param, SQL, sql, type SQLWrapper } from "../sql.js"
import { tableMeta, type AnyTable, type InferInsert, type InferSelect } from "../table.js"
import { QueryBuilder, queryResult, type Built, type QueryResult } from "./builder.js"
import {
  decodeRows,
  tableSelections,
  withTenant,
  type FieldsResult,
  type SelectFields,
  type Selection,
} from "./fields.js"

type Simplify<T> = { [K in keyof T]: T[K] } & {}

/** Values for `set` and `onConflictDoUpdate`: column values or SQL expressions. */
export type UpdateSet<T extends AnyTable> = {
  [K in keyof InferInsert<T>]?: InferInsert<T>[K] | SQLWrapper
}

/** `excluded.<column>` in `onConflictDoUpdate({ set })`. */
export function excluded(column: AnyColumn): SQL {
  return new SQL(["excluded.", new Identifier(column.name)])
}

/** Unqualified column name (INSERT column lists, SET, RETURNING). */
function bare(column: AnyColumn): SQL {
  return new SQL([new Identifier(column.name)])
}

function assignments(table: AnyTable, set: Record<string, unknown>): SQL {
  const columns = tableMeta(table).columns
  const parts: SQL[] = []
  for (const [key, value] of Object.entries(set)) {
    if (value === undefined) continue
    const column = columns[key]
    if (!column) throw new StrataError(`table ${tableMeta(table).name} has no column ${key}`)
    parts.push(
      sql`${bare(column)} = ${isSQLWrapper(value) ? value.getSQL() : new SQL([new Param(value, column)])}`,
    )
  }
  if (parts.length === 0) throw new StrataError("nothing to set")
  return sql.join(parts)
}

function returningClause(selections: Selection[] | undefined): SQL | undefined {
  if (!selections) return undefined
  return sql` RETURNING ${sql.join(selections.map((s) => (s.value instanceof SQL ? s.value : bare(s.value))))}`
}

function returningSelections(table: AnyTable, fields: SelectFields | undefined): Selection[] {
  return fields
    ? Object.entries(fields).map(([key, value]) => ({ path: [key], value }))
    : tableSelections(table)
}

function decodeReturning<T>(
  session: Session,
  selections: Selection[] | undefined,
): Built<T>["decode"] {
  return (result) =>
    (selections
      ? decodeRows(result.rows, selections, session.dialect, new Set())
      : queryResult(result)) as T
}

function checkTenant(session: Session, table: AnyTable, values: Record<string, unknown>): void {
  const t = tableMeta(table).tenant
  if (!t || !session.tenant) return
  const current = values[t.column.key]
  if (current === undefined) values[t.column.key] = session.tenant.id
  else if (current !== session.tenant.id) {
    throw new StrataError(
      `table ${tableMeta(table).name}: ${t.column.key} must be the current tenant`,
    )
  }
}

// --- INSERT --------------------------------------------------------------------------------

export class InsertInto<T extends AnyTable> {
  constructor(
    private readonly session: Session,
    private readonly table: T,
  ) {}

  values(values: InferInsert<T> | InferInsert<T>[]): InsertQuery<T, QueryResult> {
    const rows = (Array.isArray(values) ? values : [values]) as Record<string, unknown>[]
    if (rows.length === 0) throw new StrataError("insert needs at least one row")
    return new InsertQuery(this.session, this.table, rows)
  }
}

export class InsertQuery<T extends AnyTable, TResult> extends QueryBuilder<TResult> {
  private conflict: SQL | undefined
  private returningFields: Selection[] | undefined

  constructor(
    session: Session,
    private readonly table: T,
    private readonly rows: Record<string, unknown>[],
  ) {
    super(session)
  }

  onConflictDoNothing(options: { target?: AnyColumn | AnyColumn[] } = {}): this {
    const target =
      options.target === undefined
        ? []
        : Array.isArray(options.target)
          ? options.target
          : [options.target]
    this.conflict = target.length
      ? sql` ON CONFLICT (${sql.join(target.map(bare))}) DO NOTHING`
      : sql` ON CONFLICT DO NOTHING`
    return this
  }

  onConflictDoUpdate(options: {
    target: AnyColumn | AnyColumn[]
    set: UpdateSet<T>
    where?: SQLWrapper
  }): this {
    const target = Array.isArray(options.target) ? options.target : [options.target]
    const where = options.where ? sql` WHERE ${options.where}` : sql``
    this.conflict = sql` ON CONFLICT (${sql.join(target.map(bare))}) DO UPDATE SET ${assignments(this.table, options.set)}${where}`
    return this
  }

  returning(): InsertQuery<T, InferSelect<T>[]>
  returning<F extends SelectFields>(fields: F): InsertQuery<T, Simplify<FieldsResult<F>>[]>
  // eslint-disable-next-line @typescript-eslint/prefer-return-this-type -- the result type changes
  returning(fields?: SelectFields): InsertQuery<T, unknown> {
    this.returningFields = returningSelections(this.table, fields)
    return this
  }

  /** @internal */
  build(): Built<TResult> {
    const meta = tableMeta(this.table)
    const dialect = this.session.dialect
    const rows = this.rows.map((r) => {
      const row = { ...r }
      checkTenant(this.session, this.table, row)
      for (const [key, column] of Object.entries(meta.columns)) {
        if (row[key] !== undefined) continue
        if (column.def.defaultFn) row[key] = column.def.defaultFn()
        else if (column.def.defaultRandom && dialect.name === "sqlite")
          row[key] = crypto.randomUUID()
      }
      return row
    })
    const keys = Object.keys(meta.columns).filter((k) => rows.some((r) => r[k] !== undefined))
    let body: SQL
    if (keys.length === 0) {
      body = sql` DEFAULT VALUES`
      if (rows.length > 1)
        throw new StrataError("several rows without values cannot be inserted at once")
    } else {
      const tuples = rows.map((row) => {
        const cells = keys.map((key) => {
          const column = meta.columns[key]!
          const value = row[key]
          if (value !== undefined)
            return isSQLWrapper(value) ? value.getSQL() : new SQL([new Param(value, column)])
          if (dialect.name === "postgres") return sql.raw("DEFAULT")
          // SQLite has no DEFAULT in VALUES: inline the column's default (or NULL).
          return dialect.defaultExpression(column.def) ?? sql.raw("NULL")
        })
        return sql`(${sql.join(cells)})`
      })
      body = sql` (${sql.join(keys.map((k) => bare(meta.columns[k]!)))}) VALUES ${sql.join(tuples)}`
    }
    return {
      sql: sql.join(
        [
          sql`INSERT INTO ${this.table}`,
          body,
          this.conflict ?? sql``,
          returningClause(this.returningFields) ?? sql``,
        ],
        "",
      ),
      decode: decodeReturning<TResult>(this.session, this.returningFields),
    }
  }
}

// --- UPDATE --------------------------------------------------------------------------------

export class UpdateTable<T extends AnyTable> {
  constructor(
    private readonly session: Session,
    private readonly table: T,
  ) {}

  set(values: UpdateSet<T>): UpdateQuery<T, QueryResult> {
    return new UpdateQuery(this.session, this.table, values)
  }
}

export class UpdateQuery<T extends AnyTable, TResult> extends QueryBuilder<TResult> {
  private whereClause: SQL | undefined
  private returningFields: Selection[] | undefined

  constructor(
    session: Session,
    private readonly table: T,
    private readonly values: Record<string, unknown>,
  ) {
    super(session)
  }

  where(condition: SQLWrapper | undefined): this {
    this.whereClause = condition?.getSQL()
    return this
  }

  returning(): UpdateQuery<T, InferSelect<T>[]>
  returning<F extends SelectFields>(fields: F): UpdateQuery<T, Simplify<FieldsResult<F>>[]>
  // eslint-disable-next-line @typescript-eslint/prefer-return-this-type -- the result type changes
  returning(fields?: SelectFields): UpdateQuery<T, unknown> {
    this.returningFields = returningSelections(this.table, fields)
    return this
  }

  /** @internal */
  build(): Built<TResult> {
    const t = tableMeta(this.table).tenant
    if (
      t &&
      this.session.tenant &&
      this.values[t.column.key] !== undefined &&
      this.values[t.column.key] !== this.session.tenant.id
    ) {
      throw new StrataError(
        `table ${tableMeta(this.table).name}: cannot move rows to another tenant`,
      )
    }
    const where = withTenant(this.session, this.table, this.whereClause)
    return {
      sql: sql.join(
        [
          sql`UPDATE ${this.table} SET ${assignments(this.table, this.values)}`,
          where ? sql` WHERE ${where}` : sql``,
          returningClause(this.returningFields) ?? sql``,
        ],
        "",
      ),
      decode: decodeReturning<TResult>(this.session, this.returningFields),
    }
  }
}

// --- DELETE --------------------------------------------------------------------------------

export class DeleteQuery<T extends AnyTable, TResult> extends QueryBuilder<TResult> {
  private whereClause: SQL | undefined
  private returningFields: Selection[] | undefined

  constructor(
    session: Session,
    private readonly table: T,
  ) {
    super(session)
  }

  where(condition: SQLWrapper | undefined): this {
    this.whereClause = condition?.getSQL()
    return this
  }

  returning(): DeleteQuery<T, InferSelect<T>[]>
  returning<F extends SelectFields>(fields: F): DeleteQuery<T, Simplify<FieldsResult<F>>[]>
  // eslint-disable-next-line @typescript-eslint/prefer-return-this-type -- the result type changes
  returning(fields?: SelectFields): DeleteQuery<T, unknown> {
    this.returningFields = returningSelections(this.table, fields)
    return this
  }

  /** @internal */
  build(): Built<TResult> {
    const where = withTenant(this.session, this.table, this.whereClause)
    return {
      sql: sql.join(
        [
          sql`DELETE FROM ${this.table}`,
          where ? sql` WHERE ${where}` : sql``,
          returningClause(this.returningFields) ?? sql``,
        ],
        "",
      ),
      decode: decodeReturning<TResult>(this.session, this.returningFields),
    }
  }
}
