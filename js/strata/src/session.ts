import type { Dialect } from "./dialect.js"
import type { Driver } from "./driver.js"

export interface Session {
  driver: Driver
  dialect: Dialect
  /** Set inside `db.withTenant()`: queries on tables with a tenant column are scoped to it. */
  tenant: { id: unknown } | undefined
}
