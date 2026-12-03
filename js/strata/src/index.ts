export const VERSION = "0.1.0"

export { sql, SQL, type SQLWrapper, type CompiledQuery } from "./sql.js"
export {
  Column,
  text,
  varchar,
  enumeration,
  integer,
  bigint,
  real,
  boolean,
  timestamp,
  json,
  uuid,
  blob,
  jsonb,
  pgEnum,
  vector,
  type AnyColumn,
  type ColumnValue,
  type ColumnDef,
  type PgEnum,
  type ReferentialAction,
} from "./columns.js"
export {
  table,
  pgTable,
  sqliteTable,
  index,
  uniqueIndex,
  primaryKey,
  unique,
  foreignKey,
  check,
  enableRls,
  policy,
  tenant,
  strict,
  tableMeta,
  isTable,
  type Table,
  type AnyTable,
  type InferSelect,
  type InferInsert,
  type TableMeta,
} from "./table.js"
export { relations, type Relations, type One, type Many } from "./relations.js"
export * from "./operators.js"
export { excluded, type UpdateSet } from "./query/mutations.js"
export type { QueryResult } from "./query/builder.js"
export type { FindConfig, FindResult } from "./query/relational.js"
export { createDb, Database, type DatabaseOptions } from "./db.js"
export {
  sqliteDialect,
  postgresDialect,
  dialectFor,
  type Dialect,
  type DialectName,
} from "./dialect.js"
export type { Driver, DriverQuery, DriverResult } from "./driver.js"
export { bindingDriver, type SqliteBindingLike } from "./drivers/binding.js"
export { nodeSqliteDriver, openSqlite, type DatabaseSyncLike } from "./drivers/node-sqlite.js"
export { StrataError, UnsupportedError } from "./errors.js"
