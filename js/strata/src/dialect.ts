import type { ColumnDef } from "./columns.js"
import { StrataError } from "./errors.js"
import { SQL } from "./sql.js"

export type DialectName = "sqlite" | "postgres"

/** How a SQL dialect quotes, binds, types and converts values. */
export interface Dialect {
  readonly name: DialectName
  quote(identifier: string): string
  placeholder(index: number): string
  /** A value as an SQL literal (DDL only: defaults, checks, policies). */
  literal(value: unknown): string
  /** The column's SQL type. */
  columnType(def: ColumnDef): string
  /** The database-side default expression, if any. */
  defaultExpression(def: ColumnDef): SQL | undefined
  encode(def: ColumnDef, value: unknown): unknown
  decode(def: ColumnDef, value: unknown): unknown
}

function quoteIdent(identifier: string): string {
  return `"${identifier.replace(/"/g, '""')}"`
}

function quoteString(value: string): string {
  return `'${value.replace(/'/g, "''")}'`
}

function hex(bytes: Uint8Array): string {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("")
}

function toDate(value: unknown): Date {
  if (value instanceof Date) return value
  if (typeof value === "string" || typeof value === "number") return new Date(value)
  throw new StrataError(`not a timestamp: ${String(value)}`)
}

function toBytes(value: unknown): Uint8Array {
  if (value instanceof Uint8Array) {
    // Buffer (node-postgres) is a Uint8Array subclass; hand out a plain one.
    return Object.getPrototypeOf(value) === Uint8Array.prototype
      ? value
      : new Uint8Array(value.buffer, value.byteOffset, value.byteLength)
  }
  if (value instanceof ArrayBuffer) return new Uint8Array(value)
  throw new StrataError("not binary data")
}

function literal(value: unknown, dialect: DialectName): string {
  if (value === null || value === undefined) return "NULL"
  switch (typeof value) {
    case "number":
      if (!Number.isFinite(value)) throw new StrataError(`cannot inline ${String(value)}`)
      return String(value)
    case "bigint":
      return value.toString()
    case "boolean":
      return dialect === "postgres" ? (value ? "true" : "false") : value ? "1" : "0"
    case "string":
      return quoteString(value)
  }
  if (value instanceof Date) return quoteString(value.toISOString())
  if (value instanceof Uint8Array) {
    return dialect === "postgres" ? `'\\x${hex(value)}'::bytea` : `X'${hex(value)}'`
  }
  if (Array.isArray(value) && dialect === "postgres") {
    return `ARRAY[${value.map((v) => literal(v, dialect)).join(", ")}]`
  }
  return quoteString(JSON.stringify(value))
}

function enumCheckValues(def: ColumnDef): string {
  return (def.enumValues ?? []).map(quoteString).join(", ")
}

export const sqliteDialect: Dialect = {
  name: "sqlite",
  quote: quoteIdent,
  placeholder: () => "?",
  literal: (v) => literal(v, "sqlite"),
  columnType(def) {
    if (def.dialect === "postgres") {
      throw new StrataError(
        `column type ${def.kind}${def.array ? "[]" : ""} exists on PostgreSQL only`,
      )
    }
    switch (def.kind) {
      case "integer":
      case "bigint":
      case "boolean":
        return "integer"
      case "real":
        return "real"
      case "blob":
        return "blob"
      default:
        return "text"
    }
  },
  defaultExpression(def) {
    if (def.default)
      return "sql" in def.default
        ? def.default.sql
        : new SQL([literal(this.encode(def, def.default.value), "sqlite")])
    if (def.defaultNow) return new SQL(["(strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))"])
    return undefined
  },
  encode(def, value) {
    switch (def.kind) {
      case "boolean":
        return value ? 1 : 0
      case "timestamp":
        return toDate(value).toISOString()
      case "json":
      case "jsonb":
        return JSON.stringify(value)
      case "blob":
        return toBytes(value)
      default:
        return value
    }
  },
  decode(def, value) {
    switch (def.kind) {
      case "boolean":
        return value === 1 || value === true || value === "1"
      case "timestamp":
        return toDate(value)
      case "json":
      case "jsonb":
        return typeof value === "string" ? (JSON.parse(value) as unknown) : value
      case "bigint":
        return def.bigintMode === "bigint" ? BigInt(value as number) : Number(value)
      case "blob":
        return toBytes(value)
      default:
        return value
    }
  },
}

function pgScalarType(def: ColumnDef): string {
  switch (def.kind) {
    case "text":
    case "enum":
      return "text"
    case "varchar":
      return def.length === undefined ? "varchar" : `varchar(${def.length})`
    case "integer":
      return "integer"
    case "bigint":
      return "bigint"
    case "real":
      return "double precision"
    case "boolean":
      return "boolean"
    case "timestamp":
      return def.withTimezone === false ? "timestamp" : "timestamptz"
    case "json":
      return "json"
    case "jsonb":
      return "jsonb"
    case "uuid":
      return "uuid"
    case "blob":
      return "bytea"
    case "pgEnum":
      return quoteIdent(def.pgEnum!.enumName)
    case "vector":
      return `vector(${def.dimensions ?? 0})`
  }
}

function pgEncodeScalar(def: ColumnDef, value: unknown): unknown {
  switch (def.kind) {
    case "timestamp":
      return toDate(value)
    case "json":
    case "jsonb":
      // node-postgres would turn JS arrays into PostgreSQL arrays; send JSON text instead.
      return JSON.stringify(value)
    case "bigint":
      return typeof value === "bigint" ? value.toString() : value
    case "blob":
      return toBytes(value)
    case "vector":
      return `[${(value as number[]).join(",")}]`
    default:
      return value
  }
}

function pgDecodeScalar(def: ColumnDef, value: unknown): unknown {
  switch (def.kind) {
    case "timestamp":
      return toDate(value)
    case "bigint":
      return def.bigintMode === "bigint" ? BigInt(value as string) : Number(value)
    case "integer":
    case "real":
      return typeof value === "string" ? Number(value) : value
    case "blob":
      return toBytes(value)
    case "boolean":
      return value === true || value === "t" || value === "true"
    case "json":
    case "jsonb":
      // node-postgres parses json itself; strings only arrive from drivers that do not.
      return value
    case "vector":
      return typeof value === "string" ? (JSON.parse(value) as number[]) : value
    default:
      return value
  }
}

export const postgresDialect: Dialect = {
  name: "postgres",
  quote: quoteIdent,
  placeholder: (i) => `$${i}`,
  literal: (v) => literal(v, "postgres"),
  columnType(def) {
    return pgScalarType(def) + (def.array ? "[]" : "")
  },
  defaultExpression(def) {
    if (def.default) {
      if ("sql" in def.default) return def.default.sql
      const v = def.default.value
      if (def.kind === "json" || def.kind === "jsonb")
        return new SQL([`${quoteString(JSON.stringify(v))}::${def.kind}`])
      return new SQL([literal(v, "postgres")])
    }
    if (def.defaultNow) return new SQL(["now()"])
    if (def.defaultRandom) return new SQL(["gen_random_uuid()"])
    return undefined
  },
  encode(def, value) {
    if (def.array && Array.isArray(value))
      return value.map((v: unknown) => (v === null ? null : pgEncodeScalar(def, v)))
    return pgEncodeScalar(def, value)
  },
  decode(def, value) {
    if (def.array && Array.isArray(value))
      return value.map((v: unknown) => (v === null ? null : pgDecodeScalar(def, v)))
    return pgDecodeScalar(def, value)
  },
}

export function dialectFor(name: DialectName): Dialect {
  return name === "postgres" ? postgresDialect : sqliteDialect
}

/** The `CHECK` expression of an enumeration column, if it has one. */
export function enumCheck(def: ColumnDef, column: string): string | undefined {
  return def.kind === "enum" && def.enumValues?.length
    ? `${quoteIdent(column)} IN (${enumCheckValues(def)})`
    : undefined
}
