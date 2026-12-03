import { StrataError } from "../errors.js"
import * as operators from "../operators.js"
import { Many, One, Relations, resolveRelation, type Relation } from "../relations.js"
import type { Session } from "../session.js"
import { SQL, sql, type SQLWrapper } from "../sql.js"
import { isTable, tableMeta, type AnyTable, type InferSelect } from "../table.js"
import { decodeRows, selectionSQL, tableSelections, tenantCondition } from "./fields.js"

type Simplify<T> = { [K in keyof T]: T[K] } & {}
export type Operators = typeof operators

/** The relations declared for the table named `TName` in a schema. */
export type RelationsOf<TSchema, TName extends string> = {
  [K in keyof TSchema]: TSchema[K] extends Relations<TName, infer C> ? C : never
}[keyof TSchema]

export interface FindConfig<TSchema, T extends AnyTable> {
  columns?: { [K in keyof InferSelect<T>]?: boolean }
  where?: SQLWrapper | ((table: T, ops: Operators) => SQLWrapper | undefined)
  orderBy?: SQLWrapper[] | ((table: T, ops: Operators) => SQLWrapper[])
  limit?: number
  offset?: number
  with?: {
    [K in keyof RelationsOf<TSchema, T["_"]["name"]>]?:
      | true
      | (RelationsOf<TSchema, T["_"]["name"]>[K] extends One<infer U> | Many<infer U>
          ? FindConfig<TSchema, U>
          : never)
  }
}

type TrueKeys<C> = { [K in keyof C]: C[K] extends true ? K : never }[keyof C]

type Picked<T extends AnyTable, C> = C extends { columns: infer Cols }
  ? [TrueKeys<Cols>] extends [never]
    ? InferSelect<T>
    : Pick<InferSelect<T>, TrueKeys<Cols> & keyof InferSelect<T>>
  : InferSelect<T>

type RelationResult<TSchema, R, C> =
  R extends Many<infer U>
    ? FindResult<TSchema, U, C extends true ? object : C>[]
    : R extends One<infer U>
      ? FindResult<TSchema, U, C extends true ? object : C> | null
      : never

/** A row of a relational query with the requested relations attached. */
export type FindResult<TSchema, T extends AnyTable, C> = Simplify<
  Picked<T, C> &
    (C extends { with: infer W }
      ? {
          [K in keyof W & keyof RelationsOf<TSchema, T["_"]["name"]>]: RelationResult<
            TSchema,
            RelationsOf<TSchema, T["_"]["name"]>[K],
            W[K]
          >
        }
      : object)
>

/** A map key for a join value (numbers, strings, bigints; objects by their JSON). */
function keyOf(value: unknown): string {
  return typeof value === "object" && value !== null ? JSON.stringify(value) : String(value)
}

/** Parameters per statement stay well below the SQLite query API's 100 (ADR-0064). */
const CHUNK = 90

type LooseConfig = FindConfig<unknown, AnyTable>

function resolveCallback<R>(
  value: R | ((t: AnyTable, ops: Operators) => R) | undefined,
  table: AnyTable,
): R | undefined {
  return typeof value === "function"
    ? (value as (t: AnyTable, ops: Operators) => R)(table, operators)
    : value
}

/** `db.query.<table>`: relational queries without N+1 — one query per relation level. */
export class RelationalQuery<TSchema, T extends AnyTable> {
  constructor(
    private readonly session: Session,
    private readonly table: T,
    private readonly relations: Relations[],
  ) {}

  async findMany<C extends FindConfig<TSchema, T>>(
    config?: C,
  ): Promise<FindResult<TSchema, T, C>[]> {
    const loose = (config ?? {}) as LooseConfig
    return this.project(
      this.table,
      await this.load(this.table, loose, undefined),
      loose,
    ) as FindResult<TSchema, T, C>[]
  }

  async findFirst<C extends Omit<FindConfig<TSchema, T>, "limit">>(
    config?: C,
  ): Promise<FindResult<TSchema, T, C> | null> {
    const loose = { ...((config ?? {}) as LooseConfig), limit: 1 }
    const rows = this.project(this.table, await this.load(this.table, loose, undefined), loose)
    return (rows[0] ?? null) as FindResult<TSchema, T, C> | null
  }

  /** Drops the columns `columns` did not ask for, after all relations were attached. */
  private project(
    table: AnyTable,
    rows: Record<string, unknown>[],
    config: LooseConfig,
  ): Record<string, unknown>[] {
    const relations = this.relationsFor(table)
    for (const [name, sub] of Object.entries(config.with ?? {})) {
      const relation = relations[name]
      if (!sub || sub === true || !relation) continue
      for (const row of rows) {
        const value = row[name]
        if (Array.isArray(value))
          this.project(relation.target, value as Record<string, unknown>[], sub as LooseConfig)
        else if (value)
          this.project(relation.target, [value as Record<string, unknown>], sub as LooseConfig)
      }
    }
    const keep = new Set(
      Object.entries(config.columns ?? {})
        .filter(([, v]) => v)
        .map(([k]) => k),
    )
    if (keep.size) {
      for (const row of rows)
        for (const key of Object.keys(tableMeta(table).columns)) if (!keep.has(key)) delete row[key]
    }
    return rows
  }

  private relationsFor(table: AnyTable): Record<string, Relation> {
    const name = tableMeta(table).name
    const out: Record<string, Relation> = {}
    for (const r of this.relations)
      if (tableMeta(r.table).name === name) Object.assign(out, r.config)
    return out
  }

  /** Loads rows of `table` (optionally restricted to `keyColumn IN keys`) and their relations. */
  private async load(
    table: AnyTable,
    config: LooseConfig,
    restrict: { column: SQL; keys: unknown[] } | undefined,
  ): Promise<Record<string, unknown>[]> {
    const dialect = this.session.dialect
    const selections = tableSelections(table)
    const where = resolveCallback(config.where, table)?.getSQL()
    const order = (resolveCallback(config.orderBy, table) ?? []).map((o) => o.getSQL())

    const queryFor = (keys: unknown[] | undefined): SQL => {
      const conditions = operators.and(
        tenantCondition(this.session, table),
        where,
        keys && restrict ? operators.inArray(restrict.column, keys) : undefined,
      )
      const whereSQL = conditions ? sql` WHERE ${conditions}` : sql``
      const orderSQL = order.length ? sql` ORDER BY ${sql.join(order)}` : sql``
      if (restrict && (config.limit !== undefined || config.offset !== undefined)) {
        // Per-parent limits: number the rows of each parent and keep a window of them.
        const from = config.offset ?? 0
        const to = config.limit === undefined ? undefined : from + config.limit
        const bounds =
          to === undefined
            ? sql`"__strata_rn" > ${from}`
            : sql`"__strata_rn" > ${from} AND "__strata_rn" <= ${to}`
        return sql`SELECT * FROM (SELECT ${selectionSQL(selections)}, ROW_NUMBER() OVER (PARTITION BY ${restrict.column}${orderSQL}) AS "__strata_rn" FROM ${table}${whereSQL}) AS "__strata_sub" WHERE ${bounds}`
      }
      let limitSQL = sql``
      if (config.limit !== undefined) limitSQL = sql` LIMIT ${config.limit}`
      if (config.offset !== undefined) {
        limitSQL = sql`${config.limit === undefined && dialect.name === "sqlite" ? sql` LIMIT -1` : limitSQL} OFFSET ${config.offset}`
      }
      return sql`SELECT ${selectionSQL(selections)} FROM ${table}${whereSQL}${orderSQL}${limitSQL}`
    }

    const statements: SQL[] = []
    if (restrict) {
      for (let i = 0; i < restrict.keys.length; i += CHUNK)
        statements.push(queryFor(restrict.keys.slice(i, i + CHUNK)))
    } else {
      statements.push(queryFor(undefined))
    }
    const results = await Promise.all(
      statements.map((s) => this.session.driver.execute(s.compile(dialect))),
    )
    const rows = results.flatMap((r) => decodeRows(r.rows, selections, dialect, new Set()))

    const relations = this.relationsFor(table)
    for (const [name, sub] of Object.entries(config.with ?? {})) {
      if (!sub) continue
      const relation = relations[name]
      if (!relation) throw new StrataError(`table ${tableMeta(table).name} has no relation ${name}`)
      const resolved = resolveRelation(table, name, relation, this.relations)
      if (resolved.sourceColumns.length !== 1 || resolved.targetColumns.length !== 1) {
        throw new StrataError(
          `relation ${tableMeta(table).name}.${name}: composite keys are not supported in relational queries yet`,
        )
      }
      const sourceKey = resolved.sourceColumns[0]!.key
      const target = resolved.targetColumns[0]!
      const keys = [
        ...new Map(rows.map((r) => [keyOf(r[sourceKey]), r[sourceKey]])).values(),
      ].filter((k) => k !== null)
      const subConfig: LooseConfig = sub === true ? {} : (sub as LooseConfig)
      if (!isTable(relation.target)) throw new StrataError(`relation ${name} has no target table`)
      const related = keys.length
        ? await this.load(relation.target, subConfig, { column: target.getSQL(), keys })
        : []
      const groups = new Map<string, Record<string, unknown>[]>()
      for (const r of related) {
        const k = keyOf(r[target.key])
        const list = groups.get(k)
        if (list) list.push(r)
        else groups.set(k, [r])
      }
      for (const row of rows) {
        const found = row[sourceKey] === null ? [] : (groups.get(keyOf(row[sourceKey])) ?? [])
        row[name] = relation.kind === "many" ? found : (found[0] ?? null)
      }
    }

    return rows
  }
}
