import type { AnyColumn } from "./columns.js"
import { StrataError } from "./errors.js"
import { tableMeta, type AnyTable } from "./table.js"

export interface RelationConfig {
  /** Columns of the source table. */
  fields: AnyColumn[]
  /** Columns of the target table they match. */
  references: AnyColumn[]
}

export class One<TTarget extends AnyTable = AnyTable> {
  readonly kind = "one" as const
  constructor(
    readonly target: TTarget,
    readonly config: RelationConfig | undefined,
  ) {}
}

export class Many<TTarget extends AnyTable = AnyTable> {
  readonly kind = "many" as const
  constructor(
    readonly target: TTarget,
    readonly config: RelationConfig | undefined,
  ) {}
}

export type Relation = One | Many

export class Relations<
  TName extends string = string,
  TConfig extends Record<string, Relation> = Record<string, Relation>,
> {
  declare readonly _name: TName
  constructor(
    readonly table: AnyTable,
    readonly config: TConfig,
  ) {}
}

export interface RelationHelpers {
  /** To-one. With `fields`/`references` the source holds the key; without, it is inferred. */
  one: <T extends AnyTable>(target: T, config?: RelationConfig) => One<T>
  /** To-many: the target holds a key referencing the source (inferred unless given). */
  many: <T extends AnyTable>(target: T, config?: RelationConfig) => Many<T>
}

/**
 * Declares the relations of a table for relational queries.
 *
 * ```ts
 * export const ordersRelations = relations(orders, ({ one, many }) => ({
 *   customer: one(customers, { fields: [orders.customerId], references: [customers.id] }),
 *   lines: many(orderLines),
 * }))
 * ```
 */
export function relations<T extends AnyTable, TConfig extends Record<string, Relation>>(
  table: T,
  define: (helpers: RelationHelpers) => TConfig,
): Relations<T["_"]["name"], TConfig> {
  const helpers: RelationHelpers = {
    one: (target, config) => new One(target, config),
    many: (target, config) => new Many(target, config),
  }
  return new Relations(table, define(helpers))
}

/** The join keys of a relation: `sourceColumns[i]` matches `targetColumns[i]`. */
export interface ResolvedRelation {
  sourceColumns: AnyColumn[]
  targetColumns: AnyColumn[]
}

function foreignKeysFrom(from: AnyTable, to: AnyTable): ResolvedRelation[] {
  const toName = tableMeta(to).name
  const out: ResolvedRelation[] = []
  for (const column of Object.values(tableMeta(from).columns)) {
    const ref = column.def.references?.column()
    if (ref && ref.tableName === toName) out.push({ sourceColumns: [column], targetColumns: [ref] })
  }
  for (const fk of tableMeta(from).foreignKeys) {
    const refs = fk.references()
    if (refs[0]?.tableName === toName) out.push({ sourceColumns: fk.columns, targetColumns: refs })
  }
  return out
}

/** Resolves the join keys, inferring them from foreign keys or the inverse relation. */
export function resolveRelation(
  source: AnyTable,
  name: string,
  relation: Relation,
  all: Relations[],
): ResolvedRelation {
  if (relation.config) {
    return relation.kind === "one"
      ? { sourceColumns: relation.config.fields, targetColumns: relation.config.references }
      : { sourceColumns: relation.config.references, targetColumns: relation.config.fields }
  }
  const sourceName = tableMeta(source).name
  const targetName = tableMeta(relation.target).name
  // An explicit inverse relation on the target wins.
  for (const r of all) {
    if (tableMeta(r.table).name !== targetName) continue
    for (const inverse of Object.values(r.config)) {
      if (
        inverse.config &&
        tableMeta(inverse.target).name === sourceName &&
        inverse.kind !== relation.kind
      ) {
        return { sourceColumns: inverse.config.references, targetColumns: inverse.config.fields }
      }
    }
  }
  const candidates =
    relation.kind === "many"
      ? foreignKeysFrom(relation.target, source).map((fk) => ({
          sourceColumns: fk.targetColumns,
          targetColumns: fk.sourceColumns,
        }))
      : [
          ...foreignKeysFrom(source, relation.target),
          ...foreignKeysFrom(relation.target, source).map((fk) => ({
            sourceColumns: fk.targetColumns,
            targetColumns: fk.sourceColumns,
          })),
        ]
  if (candidates.length !== 1) {
    throw new StrataError(
      `relation ${sourceName}.${name}: ${candidates.length ? "several" : "no"} foreign keys between ${sourceName} and ${targetName}; pass { fields, references }`,
    )
  }
  return candidates[0]!
}
