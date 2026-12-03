import type { Session } from "../session.js"
import { SQL, sql, type SQLWrapper } from "../sql.js"
import { tableMeta, type AnyTable, type InferSelect } from "../table.js"
import { and } from "../operators.js"
import { QueryBuilder, type Built } from "./builder.js"
import {
  decodeRows,
  selectionSQL,
  tableSelections,
  tenantCondition,
  type FieldsResult,
  type SelectFields,
  type Selection,
} from "./fields.js"

type Simplify<T> = { [K in keyof T]: T[K] } & {}

interface Join {
  kind: "INNER" | "LEFT"
  table: AnyTable
  on: SQL
}

export class SelectFrom<TFields extends SelectFields | undefined> {
  constructor(
    private readonly session: Session,
    private readonly fields: TFields,
    private readonly distinct: boolean,
  ) {}

  from<T extends AnyTable>(
    table: T,
  ): SelectQuery<
    TFields extends SelectFields ? Simplify<FieldsResult<TFields>> : InferSelect<T>,
    TFields,
    { [K in T["_"]["name"]]: InferSelect<T> }
  > {
    return new SelectQuery(this.session, this.fields, table, this.distinct)
  }
}

/** `SELECT`; awaiting it yields `TRow[]`. */
export class SelectQuery<
  TRow,
  TFields extends SelectFields | undefined,
  TTables,
> extends QueryBuilder<TRow[]> {
  private readonly joins: Join[] = []
  private whereClause: SQL | undefined
  private readonly order: SQL[] = []
  private readonly groups: SQL[] = []
  private havingClause: SQL | undefined
  private limitValue: number | undefined
  private offsetValue: number | undefined

  constructor(
    session: Session,
    private readonly fields: TFields,
    private readonly table: AnyTable,
    private readonly distinct: boolean,
  ) {
    super(session)
  }

  private join<T extends AnyTable>(kind: Join["kind"], table: T, on: SQLWrapper): this {
    this.joins.push({ kind, table, on: on.getSQL() })
    return this
  }

  innerJoin<T extends AnyTable>(
    table: T,
    on: SQLWrapper,
  ): SelectQuery<
    TFields extends SelectFields
      ? TRow
      : Simplify<TTables & { [K in T["_"]["name"]]: InferSelect<T> }>,
    TFields,
    TTables & { [K in T["_"]["name"]]: InferSelect<T> }
  > {
    return this.join("INNER", table, on) as never
  }

  leftJoin<T extends AnyTable>(
    table: T,
    on: SQLWrapper,
  ): SelectQuery<
    TFields extends SelectFields
      ? TRow
      : Simplify<TTables & { [K in T["_"]["name"]]: InferSelect<T> | null }>,
    TFields,
    TTables & { [K in T["_"]["name"]]: InferSelect<T> | null }
  > {
    return this.join("LEFT", table, on) as never
  }

  where(condition: SQLWrapper | undefined): this {
    this.whereClause = condition?.getSQL()
    return this
  }

  orderBy(...order: SQLWrapper[]): this {
    this.order.push(...order.map((o) => o.getSQL()))
    return this
  }

  groupBy(...groups: SQLWrapper[]): this {
    this.groups.push(...groups.map((g) => g.getSQL()))
    return this
  }

  having(condition: SQLWrapper): this {
    this.havingClause = condition.getSQL()
    return this
  }

  limit(limit: number): this {
    this.limitValue = limit
    return this
  }

  offset(offset: number): this {
    this.offsetValue = offset
    return this
  }

  /** @internal */
  build(): Built<TRow[]> {
    const selections: Selection[] = []
    const nullable = new Set<string>()
    if (this.fields) {
      for (const [key, value] of Object.entries(this.fields))
        selections.push({ path: [key], value })
    } else if (this.joins.length === 0) {
      selections.push(...tableSelections(this.table))
    } else {
      selections.push(...tableSelections(this.table, tableMeta(this.table).name))
      for (const j of this.joins) {
        const name = tableMeta(j.table).name
        selections.push(...tableSelections(j.table, name))
        if (j.kind === "LEFT") nullable.add(name)
      }
    }
    const parts: SQL[] = [
      sql`SELECT ${sql.raw(this.distinct ? "DISTINCT " : "")}${selectionSQL(selections)} FROM ${this.table}`,
    ]
    for (const j of this.joins) {
      const on = and(j.on, tenantCondition(this.session, j.table))!
      parts.push(sql` ${sql.raw(j.kind)} JOIN ${j.table} ON ${on}`)
    }
    const where = and(tenantCondition(this.session, this.table), this.whereClause)
    if (where) parts.push(sql` WHERE ${where}`)
    if (this.groups.length) parts.push(sql` GROUP BY ${sql.join(this.groups)}`)
    if (this.havingClause) parts.push(sql` HAVING ${this.havingClause}`)
    if (this.order.length) parts.push(sql` ORDER BY ${sql.join(this.order)}`)
    if (this.limitValue !== undefined) parts.push(sql` LIMIT ${this.limitValue}`)
    if (this.offsetValue !== undefined) {
      // SQLite needs a LIMIT before OFFSET.
      if (this.limitValue === undefined && this.session.dialect.name === "sqlite")
        parts.push(sql` LIMIT -1`)
      parts.push(sql` OFFSET ${this.offsetValue}`)
    }
    const dialect = this.session.dialect
    return {
      sql: sql.join(parts, ""),
      decode: (result) => decodeRows(result.rows, selections, dialect, nullable) as TRow[],
    }
  }
}
