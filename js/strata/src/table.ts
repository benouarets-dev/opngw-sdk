import type { AnyColumn, Column, ColumnValue, ReferentialAction } from "./columns.js"
import type { DialectName } from "./dialect.js"
import { StrataError } from "./errors.js"
import { SQL, TableRef, type SQLWrapper } from "./sql.js"

export const META: unique symbol = Symbol.for("strata.table")

export interface IndexDef {
  name: string
  columns: AnyColumn[]
  unique: boolean
  /** Index method (`btree`, `hash`, `gin`, `hnsw`, `ivfflat`; PostgreSQL). */
  using?: string
  /** Operator class for every column (`vector_cosine_ops`, `jsonb_path_ops`; PostgreSQL). */
  ops?: string
  /** Storage parameters (`WITH (m = 16)`; PostgreSQL). */
  with?: Record<string, number | string>
  where?: SQL
}

export interface ForeignKeyDef {
  name: string
  columns: AnyColumn[]
  references: () => AnyColumn[]
  onDelete?: ReferentialAction
  onUpdate?: ReferentialAction
}

export interface PolicyDef {
  name: string
  as: "permissive" | "restrictive"
  for: "all" | "select" | "insert" | "update" | "delete"
  to: string
  using?: SQL
  withCheck?: SQL
}

export interface TenantDef {
  column: AnyColumn
  /** The PostgreSQL setting that carries the tenant (default `app.tenant_id`). */
  setting: string
  /** Emit a row-level security policy on PostgreSQL (default true). */
  policy: boolean
}

export interface TableMeta {
  name: string
  columns: Record<string, AnyColumn>
  indexes: IndexDef[]
  primaryKey: AnyColumn[] | undefined
  uniques: { name: string; columns: AnyColumn[] }[]
  foreignKeys: ForeignKeyDef[]
  checks: { name: string; sql: SQL }[]
  rls: { enabled: boolean; force: boolean }
  policies: PolicyDef[]
  tenant: TenantDef | undefined
  /** `STRICT` table (SQLite). */
  strict: boolean
  /** Set by `pgTable` / `sqliteTable`. */
  dialect: DialectName | undefined
}

export class TableBase<
  TName extends string = string,
  TColumns extends Record<string, AnyColumn> = Record<string, AnyColumn>,
> implements SQLWrapper {
  declare readonly _: { name: TName; columns: TColumns }
  readonly [META]: TableMeta

  constructor(meta: TableMeta) {
    this[META] = meta
  }

  getSQL(): SQL {
    return new SQL([new TableRef(this[META].name)])
  }
}

export type Table<
  TName extends string = string,
  TColumns extends Record<string, AnyColumn> = Record<string, AnyColumn>,
> = TableBase<TName, TColumns> & TColumns

export type AnyTable = TableBase

/** The row type a `select` returns. */
export type InferSelect<T extends AnyTable> = {
  [K in keyof T["_"]["columns"]]: ColumnValue<T["_"]["columns"][K]>
}

type RequiredInsertKeys<C> = {
  [K in keyof C]: C[K] extends Column<unknown, infer N, infer D>
    ? N extends true
      ? D extends true
        ? never
        : K
      : never
    : never
}[keyof C]

type Simplify<T> = { [K in keyof T]: T[K] } & {}

/** The object an `insert` takes: required columns are not-null ones without a default. */
export type InferInsert<T extends AnyTable> = Simplify<
  { [K in RequiredInsertKeys<T["_"]["columns"]>]: ColumnValue<T["_"]["columns"][K]> } & {
    [K in Exclude<keyof T["_"]["columns"], RequiredInsertKeys<T["_"]["columns"]>>]?: ColumnValue<
      T["_"]["columns"][K]
    >
  }
>

export function tableMeta(table: AnyTable): TableMeta {
  return table[META]
}

export function isTable(value: unknown): value is AnyTable {
  return typeof value === "object" && value !== null && META in value
}

export function snakeCase(key: string): string {
  return key
    .replace(/([a-z0-9])([A-Z])/g, "$1_$2")
    .replace(/([A-Z])([A-Z][a-z])/g, "$1_$2")
    .toLowerCase()
}

// --- extras --------------------------------------------------------------------------------

export class IndexBuilder {
  readonly def: IndexDef
  constructor(name: string, unique: boolean) {
    this.def = { name, columns: [], unique }
  }
  on(...columns: AnyColumn[]): this {
    this.def.columns = columns
    return this
  }
  using(method: string): this {
    this.def.using = method
    return this
  }
  ops(operatorClass: string): this {
    this.def.ops = operatorClass
    return this
  }
  with(parameters: Record<string, number | string>): this {
    this.def.with = parameters
    return this
  }
  where(condition: SQL): this {
    this.def.where = condition
    return this
  }
}

export function index(name: string): IndexBuilder {
  return new IndexBuilder(name, false)
}

export function uniqueIndex(name: string): IndexBuilder {
  return new IndexBuilder(name, true)
}

export type TableExtra =
  | IndexBuilder
  | { type: "primaryKey"; columns: AnyColumn[] }
  | { type: "unique"; name: string; columns: AnyColumn[] }
  | { type: "foreignKey"; def: ForeignKeyDef }
  | { type: "check"; name: string; sql: SQL }
  | { type: "rls"; force: boolean }
  | { type: "policy"; def: PolicyDef }
  | { type: "tenant"; def: TenantDef }
  | { type: "strict" }

/** A composite primary key. */
export function primaryKey(...columns: AnyColumn[]): TableExtra {
  return { type: "primaryKey", columns }
}

export function unique(name: string, ...columns: AnyColumn[]): TableExtra {
  return { type: "unique", name, columns }
}

export function foreignKey(def: Omit<ForeignKeyDef, "name"> & { name?: string }): TableExtra {
  return { type: "foreignKey", def: { name: def.name ?? "", ...def } }
}

export function check(name: string, condition: SQL): TableExtra {
  return { type: "check", name, sql: condition }
}

/** Enables row-level security on the table (PostgreSQL); `force` applies it to the owner too. */
export function enableRls(options: { force?: boolean } = {}): TableExtra {
  return { type: "rls", force: options.force ?? false }
}

/** A row-level security policy (PostgreSQL). Implies `enableRls()`. */
export function policy(
  name: string,
  options: {
    as?: PolicyDef["as"]
    for?: PolicyDef["for"]
    to?: string
    using?: SQL
    withCheck?: SQL
  } = {},
): TableExtra {
  const def: PolicyDef = {
    name,
    as: options.as ?? "permissive",
    for: options.for ?? "all",
    to: options.to ?? "public",
  }
  if (options.using) def.using = options.using
  if (options.withCheck) def.withCheck = options.withCheck
  return { type: "policy", def }
}

/**
 * Declares the tenant column. `db.withTenant(id, …)` scopes every query on this table by it; on
 * PostgreSQL a policy `<table>_tenant_isolation` compares it with `current_setting(setting)`.
 */
export function tenant(
  column: AnyColumn,
  options: { setting?: string; policy?: boolean } = {},
): TableExtra {
  return {
    type: "tenant",
    def: { column, setting: options.setting ?? "app.tenant_id", policy: options.policy ?? true },
  }
}

/** A SQLite `STRICT` table. */
export function strict(): TableExtra {
  return { type: "strict" }
}

// --- table ---------------------------------------------------------------------------------

function build<TName extends string, TColumns extends Record<string, AnyColumn>>(
  name: TName,
  columns: TColumns,
  extras: ((t: TColumns) => TableExtra[]) | undefined,
  dialect: DialectName | undefined,
): Table<TName, TColumns> {
  const meta: TableMeta = {
    name,
    columns,
    indexes: [],
    primaryKey: undefined,
    uniques: [],
    foreignKeys: [],
    checks: [],
    rls: { enabled: false, force: false },
    policies: [],
    tenant: undefined,
    strict: false,
    dialect,
  }
  for (const [key, column] of Object.entries(columns)) {
    if (column.tableName)
      throw new StrataError(
        `column ${key} of table ${name} already belongs to table ${column.tableName}`,
      )
    column.key = key
    column.name ||= snakeCase(key)
    column.tableName = name
    if (dialect && column.def.dialect && column.def.dialect !== dialect) {
      throw new StrataError(`table ${name}: column ${key} needs ${column.def.dialect}`)
    }
  }
  for (const extra of extras?.(columns) ?? []) {
    if (extra instanceof IndexBuilder) {
      meta.indexes.push(extra.def)
      continue
    }
    switch (extra.type) {
      case "primaryKey":
        meta.primaryKey = extra.columns
        break
      case "unique":
        meta.uniques.push({ name: extra.name, columns: extra.columns })
        break
      case "foreignKey":
        meta.foreignKeys.push({
          ...extra.def,
          name: extra.def.name || `${name}_${extra.def.columns.map((c) => c.name).join("_")}_fkey`,
        })
        break
      case "check":
        meta.checks.push({ name: extra.name, sql: extra.sql })
        break
      case "rls":
        meta.rls = { enabled: true, force: extra.force || meta.rls.force }
        break
      case "policy":
        meta.rls.enabled = true
        meta.policies.push(extra.def)
        break
      case "tenant":
        meta.tenant = extra.def
        if (extra.def.policy) meta.rls.enabled = true
        break
      case "strict":
        meta.strict = true
        break
    }
  }
  const pkColumns = Object.values(columns).filter((c) => c.def.primaryKey)
  if (meta.primaryKey && pkColumns.length)
    throw new StrataError(`table ${name}: primary key declared twice`)
  if (pkColumns.length > 1)
    throw new StrataError(`table ${name}: use primaryKey(a, b) for a composite key`)
  const table = new TableBase<TName, TColumns>(meta)
  return Object.assign(table, columns)
}

/**
 * A table for both dialects. Column SQL names default to the snake_case of their keys.
 *
 * ```ts
 * export const orders = table("orders", {
 *   id: integer().primaryKey().identity(),
 *   customerId: integer().notNull().references(() => customers.id),
 * }, (t) => [index("orders_customer_idx").on(t.customerId)])
 * ```
 */
export function table<TName extends string, TColumns extends Record<string, AnyColumn>>(
  name: TName,
  columns: TColumns,
  extras?: (t: TColumns) => TableExtra[],
): Table<TName, TColumns> {
  return build(name, columns, extras, undefined)
}

/** A table that exists on PostgreSQL only (and may use `jsonb`, arrays, `vector`, `pgEnum`). */
export function pgTable<TName extends string, TColumns extends Record<string, AnyColumn>>(
  name: TName,
  columns: TColumns,
  extras?: (t: TColumns) => TableExtra[],
): Table<TName, TColumns> {
  return build(name, columns, extras, "postgres")
}

/** A table that exists on SQLite only. */
export function sqliteTable<TName extends string, TColumns extends Record<string, AnyColumn>>(
  name: TName,
  columns: TColumns,
  extras?: (t: TColumns) => TableExtra[],
): Table<TName, TColumns> {
  return build(name, columns, extras, "sqlite")
}

/** The primary key columns of a table. */
export function primaryKeyColumns(table: AnyTable): AnyColumn[] {
  const meta = tableMeta(table)
  return meta.primaryKey ?? Object.values(meta.columns).filter((c) => c.def.primaryKey)
}
