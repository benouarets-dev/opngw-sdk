import { Column, type AnyColumn, type ColumnValue } from "../columns.js"
import type { Dialect } from "../dialect.js"
import { StrataError } from "../errors.js"
import { eq, and } from "../operators.js"
import type { Session } from "../session.js"
import { SQL, sql } from "../sql.js"
import { tableMeta, type AnyTable } from "../table.js"

export type SelectFields = Record<string, AnyColumn | SQL>

export type FieldsResult<F> = {
  [K in keyof F]: F[K] extends AnyColumn ? ColumnValue<F[K]> : F[K] extends SQL<infer T> ? T : never
}

/** A selected value and where it lands in the result object. */
export interface Selection {
  path: [string] | [string, string]
  value: AnyColumn | SQL
}

export function selectionSQL(selections: Selection[]): SQL {
  return sql.join(selections.map((s) => s.value))
}

export function decodeValue(value: AnyColumn | SQL, raw: unknown, dialect: Dialect): unknown {
  if (value instanceof Column) return value.decode(raw, dialect)
  return value.decoder && raw !== null ? value.decoder(raw) : raw
}

/** Turns array rows into (possibly nested) objects; a joined table whose columns are all null is null. */
export function decodeRows(
  rows: unknown[][],
  selections: Selection[],
  dialect: Dialect,
  nullableGroups: Set<string>,
): Record<string, unknown>[] {
  return rows.map((row) => {
    const out: Record<string, unknown> = {}
    const groupHasValue = new Map<string, boolean>()
    selections.forEach((s, i) => {
      const raw = row[i] ?? null
      const value = decodeValue(s.value, raw, dialect)
      if (s.path.length === 1) {
        out[s.path[0]] = value
      } else {
        const [group, key] = s.path
        const target = (out[group] ??= {}) as Record<string, unknown>
        target[key] = value
        if (raw !== null) groupHasValue.set(group, true)
      }
    })
    for (const group of nullableGroups) if (!groupHasValue.get(group)) out[group] = null
    return out
  })
}

export function tableSelections(table: AnyTable, group?: string): Selection[] {
  return Object.entries(tableMeta(table).columns).map(([key, column]) => ({
    path: group === undefined ? [key] : [group, key],
    value: column,
  }))
}

/** The tenant condition for a table inside `withTenant`, or undefined. */
export function tenantCondition(session: Session, table: AnyTable): SQL | undefined {
  const t = tableMeta(table).tenant
  if (!t || !session.tenant) return undefined
  return eq(t.column, session.tenant.id)
}

export function withTenant(
  session: Session,
  table: AnyTable,
  where: SQL | undefined,
): SQL | undefined {
  return and(tenantCondition(session, table), where)
}

export function requireColumnsOf(table: AnyTable, columns: AnyColumn[], what: string): void {
  const name = tableMeta(table).name
  for (const c of columns) {
    if (c.tableName !== name)
      throw new StrataError(`${what}: column ${c.tableName}.${c.name} is not a column of ${name}`)
  }
}
