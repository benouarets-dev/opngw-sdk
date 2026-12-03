import { Column, type AnyColumn } from "./columns.js"
import { DialectSwitch, isSQLWrapper, Param, SQL, sql, toSQL, type SQLWrapper } from "./sql.js"

type Operand<T> = T | SQLWrapper

/** The right-hand side: columns and fragments embed, plain values bind with the column's codec. */
function bindTo(left: unknown, value: unknown): SQL {
  if (isSQLWrapper(value)) return value.getSQL()
  return new SQL([new Param(value, left instanceof Column ? left : undefined)])
}

function binary(left: SQLWrapper, op: string, right: unknown): SQL<boolean> {
  return new SQL<boolean>([left.getSQL(), ` ${op} `, bindTo(left, right)])
}

type Value<C> = C extends Column<infer D> ? D : unknown

export const eq = <C extends SQLWrapper>(left: C, right: Operand<Value<C>>) =>
  binary(left, "=", right)
export const ne = <C extends SQLWrapper>(left: C, right: Operand<Value<C>>) =>
  binary(left, "<>", right)
export const gt = <C extends SQLWrapper>(left: C, right: Operand<Value<C>>) =>
  binary(left, ">", right)
export const gte = <C extends SQLWrapper>(left: C, right: Operand<Value<C>>) =>
  binary(left, ">=", right)
export const lt = <C extends SQLWrapper>(left: C, right: Operand<Value<C>>) =>
  binary(left, "<", right)
export const lte = <C extends SQLWrapper>(left: C, right: Operand<Value<C>>) =>
  binary(left, "<=", right)
export const like = (left: SQLWrapper, pattern: Operand<string>) => binary(left, "LIKE", pattern)
export const notLike = (left: SQLWrapper, pattern: Operand<string>) =>
  binary(left, "NOT LIKE", pattern)

/** Case-insensitive `LIKE`: `ILIKE` on PostgreSQL, `lower(a) LIKE lower(b)` on SQLite. */
export function ilike(left: SQLWrapper, pattern: Operand<string>): SQL<boolean> {
  const right = bindTo(left, pattern)
  return new SQL<boolean>([
    new DialectSwitch((d) =>
      d.name === "postgres"
        ? sql`${left} ILIKE ${right}`
        : sql`lower(${left}) LIKE lower(${right})`,
    ),
  ])
}

export const isNull = (value: SQLWrapper) => sql<boolean>`${value} IS NULL`
export const isNotNull = (value: SQLWrapper) => sql<boolean>`${value} IS NOT NULL`

export function between<C extends SQLWrapper>(
  value: C,
  min: Operand<Value<C>>,
  max: Operand<Value<C>>,
): SQL<boolean> {
  return new SQL<boolean>([
    value.getSQL(),
    " BETWEEN ",
    bindTo(value, min),
    " AND ",
    bindTo(value, max),
  ])
}

function list<C extends SQLWrapper>(
  left: C,
  values: readonly Value<C>[] | SQLWrapper,
  negate: boolean,
): SQL<boolean> {
  if (isSQLWrapper(values)) {
    return new SQL<boolean>([left.getSQL(), negate ? " NOT IN (" : " IN (", values.getSQL(), ")"])
  }
  if (values.length === 0) return sql.raw<boolean>(negate ? "1 = 1" : "1 = 0")
  return new SQL<boolean>([
    left.getSQL(),
    negate ? " NOT IN (" : " IN (",
    sql.join(values.map((v) => bindTo(left, v))),
    ")",
  ])
}

/** `IN (…)` with a list (an empty list matches nothing) or a subquery. */
export const inArray = <C extends SQLWrapper>(left: C, values: readonly Value<C>[] | SQLWrapper) =>
  list(left, values, false)
export const notInArray = <C extends SQLWrapper>(
  left: C,
  values: readonly Value<C>[] | SQLWrapper,
) => list(left, values, true)

export const exists = (subquery: SQLWrapper) => sql<boolean>`EXISTS (${subquery})`
export const notExists = (subquery: SQLWrapper) => sql<boolean>`NOT EXISTS (${subquery})`

function combine(op: string, conditions: (SQLWrapper | undefined)[]): SQL<boolean> | undefined {
  const present = conditions.filter((c): c is SQLWrapper => c !== undefined)
  if (present.length === 0) return undefined
  if (present.length === 1) return present[0]!.getSQL() as SQL<boolean>
  return new SQL<boolean>([
    "(",
    sql.join(
      present.map((c) => c.getSQL()),
      ` ${op} `,
    ),
    ")",
  ])
}

/** All conditions; `undefined` entries are skipped. */
export const and = (...conditions: (SQLWrapper | undefined)[]) => combine("AND", conditions)
/** Any condition; `undefined` entries are skipped. */
export const or = (...conditions: (SQLWrapper | undefined)[]) => combine("OR", conditions)
export const not = (condition: SQLWrapper) => sql<boolean>`NOT (${condition})`

export const asc = (value: SQLWrapper) => sql`${value} ASC`
export const desc = (value: SQLWrapper) => sql`${value} DESC`

// --- pgvector -----------------------------------------------------------------------------

function vectorOperand(column: SQLWrapper, value: Operand<number[]>): SQL {
  return isSQLWrapper(value)
    ? value.getSQL()
    : new SQL([new Param(value, column instanceof Column ? column : undefined), "::vector"])
}

/** Euclidean distance (`<->`, pgvector). */
export const l2Distance = (column: AnyColumn | SQLWrapper, value: Operand<number[]>) =>
  sql<number>`(${column} <-> ${vectorOperand(column, value)})`.mapWith(Number)
/** Cosine distance (`<=>`, pgvector). */
export const cosineDistance = (column: AnyColumn | SQLWrapper, value: Operand<number[]>) =>
  sql<number>`(${column} <=> ${vectorOperand(column, value)})`.mapWith(Number)
/** Negative inner product (`<#>`, pgvector). */
export const innerProduct = (column: AnyColumn | SQLWrapper, value: Operand<number[]>) =>
  sql<number>`(${column} <#> ${vectorOperand(column, value)})`.mapWith(Number)

export { toSQL }
