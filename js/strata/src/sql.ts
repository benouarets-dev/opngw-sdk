import type { Column } from "./columns.js"
import type { Dialect } from "./dialect.js"
import { StrataError } from "./errors.js"

/** A bound value; when `column` is set, its codec encodes the value for the dialect. */
export class Param {
  constructor(
    readonly value: unknown,
    readonly column?: Column,
  ) {}
}

/** A quoted identifier (table, column, alias, index …). */
export class Identifier {
  constructor(readonly name: string) {}
}

/** A table reference, rendered as its quoted name. */
export class TableRef {
  constructor(readonly name: string) {}
}

/** A column reference, rendered as `"table"."column"` (or bare in unqualified contexts). */
export class ColumnRef {
  constructor(readonly column: Column) {}
}

/** A fragment that renders differently per dialect. */
export class DialectSwitch {
  constructor(readonly render: (dialect: Dialect) => SQL) {}
}

export type Chunk = string | Param | Identifier | TableRef | ColumnRef | DialectSwitch | SQL

/** Anything that turns into SQL (query builders, columns, tables). */
export interface SQLWrapper {
  getSQL(): SQL
}

export interface CompileOptions {
  /** Render columns without their table (DDL, `INSERT` column lists, `SET`). */
  unqualified?: boolean
  /** Inline every parameter as a literal (DDL: defaults, checks, policies). */
  inline?: boolean
}

export interface CompiledQuery {
  sql: string
  params: unknown[]
}

/**
 * A SQL fragment with safe parameters. `T` is the type the fragment yields when selected.
 * Build it with the {@link sql} template tag.
 */
export class SQL<T = unknown> implements SQLWrapper {
  declare readonly _type: T
  /** Decodes a selected value; set with {@link SQL.mapWith}. */
  decoder: ((value: unknown) => unknown) | undefined

  constructor(readonly chunks: Chunk[]) {}

  getSQL(): this {
    return this
  }

  /** Decodes the selected value with a function or a column's codec. */
  mapWith<U>(decoder: ((value: unknown) => U) | Column<U>): SQL<U> {
    const out = new SQL<U>(this.chunks)
    out.decoder = typeof decoder === "function" ? decoder : (v: unknown) => decoder.decodeAny(v)
    return out
  }

  /** Appends another fragment. */
  append(other: SQL): SQL<T> {
    return new SQL<T>([...this.chunks, other])
  }

  compile(dialect: Dialect, options: CompileOptions = {}): CompiledQuery {
    const params: unknown[] = []
    const text = render(this, dialect, options, params)
    return { sql: text, params }
  }
}

function render(
  fragment: SQL,
  dialect: Dialect,
  options: CompileOptions,
  params: unknown[],
): string {
  let out = ""
  for (const chunk of fragment.chunks) {
    if (typeof chunk === "string") out += chunk
    else if (chunk instanceof SQL) out += render(chunk, dialect, options, params)
    else if (chunk instanceof Param) {
      const value = chunk.column ? chunk.column.encode(chunk.value, dialect) : chunk.value
      if (options.inline) out += dialect.literal(value)
      else {
        params.push(value)
        out += dialect.placeholder(params.length)
      }
    } else if (chunk instanceof Identifier || chunk instanceof TableRef) {
      out += dialect.quote(chunk.name)
    } else if (chunk instanceof ColumnRef) {
      const col = chunk.column
      out += options.unqualified
        ? dialect.quote(col.name)
        : `${dialect.quote(col.tableName)}.${dialect.quote(col.name)}`
    } else {
      out += render(chunk.render(dialect), dialect, options, params)
    }
  }
  return out
}

export function isSQLWrapper(value: unknown): value is SQLWrapper {
  return (
    typeof value === "object" &&
    value !== null &&
    "getSQL" in value &&
    typeof (value as SQLWrapper).getSQL === "function"
  )
}

function toChunk(value: unknown): Chunk {
  if (value instanceof SQL) return value
  if (isSQLWrapper(value)) return value.getSQL()
  return new Param(value)
}

/**
 * The `sql` template tag: interpolated values become parameters, while columns, tables, query
 * builders and other fragments are embedded as SQL.
 *
 * ```ts
 * sql<number>`count(*) filter (where ${orders.total} > ${100})`
 * ```
 */
export function sql<T = unknown>(strings: TemplateStringsArray, ...values: unknown[]): SQL<T> {
  const chunks: Chunk[] = []
  strings.forEach((s, i) => {
    if (s) chunks.push(s)
    if (i < values.length) chunks.push(toChunk(values[i]))
  })
  return new SQL<T>(chunks)
}

/** Raw SQL text, not escaped. Never pass user input. */
sql.raw = <T = unknown>(text: string): SQL<T> => new SQL<T>([text])

/** A quoted identifier. */
sql.identifier = (name: string): SQL => new SQL([new Identifier(name)])

/** A bound parameter. */
sql.param = (value: unknown): SQL => new SQL([new Param(value)])

/** Joins fragments with a separator (default `, `). */
sql.join = (items: readonly unknown[], separator: string | SQL = ", "): SQL => {
  const chunks: Chunk[] = []
  items.forEach((item, i) => {
    if (i > 0) chunks.push(separator)
    chunks.push(toChunk(item))
  })
  return new SQL(chunks)
}

/** Embeds any wrapper, column, or value as SQL. */
export function toSQL(value: unknown): SQL {
  const chunk = toChunk(value)
  return chunk instanceof SQL ? chunk : new SQL([chunk])
}

export function assertNever(value: never, what: string): never {
  throw new StrataError(`unexpected ${what}: ${String(value)}`)
}
