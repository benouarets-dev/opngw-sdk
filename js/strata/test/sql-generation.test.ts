import { describe, expect, expectTypeOf, test } from "vitest"
import {
  and,
  createDb,
  desc,
  eq,
  excluded,
  gt,
  ilike,
  inArray,
  isNull,
  or,
  sql,
  type Driver,
} from "../src/index.js"
import * as schema from "./schema.js"
import { customers, orderLines, orders } from "./schema.js"

function fakeDriver(dialect: "sqlite" | "postgres"): Driver {
  const fail = () => Promise.reject(new Error("not connected"))
  return { dialect, interactiveTransactions: true, execute: fail, batch: fail, transaction: fail }
}

const lite = createDb(fakeDriver("sqlite"), { schema })
const pg = createDb(fakeDriver("postgres"), { schema })

describe("select", () => {
  test("all columns with where, order, limit", () => {
    const q = lite
      .select()
      .from(orders)
      .where(and(eq(orders.status, "open"), gt(orders.id, 10)))
      .orderBy(desc(orders.id))
      .limit(5)
      .offset(10)
    expect(q.toSQL()).toEqual({
      sql: 'SELECT "orders"."id", "orders"."ref", "orders"."customer_id", "orders"."status", "orders"."meta" FROM "orders" WHERE ("orders"."status" = ? AND "orders"."id" > ?) ORDER BY "orders"."id" DESC LIMIT ? OFFSET ?',
      params: ["open", 10, 5, 10],
    })
    const p = pg.select({ id: orders.id }).from(orders).where(eq(orders.status, "open")).offset(3)
    expect(p.toSQL()).toEqual({
      sql: 'SELECT "orders"."id" FROM "orders" WHERE "orders"."status" = $1 OFFSET $2',
      params: ["open", 3],
    })
    expect(lite.select({ id: orders.id }).from(orders).offset(3).toSQL().sql).toBe(
      'SELECT "orders"."id" FROM "orders" LIMIT -1 OFFSET ?',
    )
  })

  test("joins, grouping and fields", () => {
    const q = pg
      .select({ customer: customers.name, total: schema.totalExpr })
      .from(customers)
      .innerJoin(orders, eq(orders.customerId, customers.id))
      .leftJoin(orderLines, eq(orderLines.orderId, orders.id))
      .groupBy(customers.name)
      .having(gt(schema.totalExpr, 100))
    expect(q.toSQL()).toEqual({
      sql: 'SELECT "customers"."name", sum("order_lines"."quantity" * "order_lines"."price") FROM "customers" INNER JOIN "orders" ON "orders"."customer_id" = "customers"."id" LEFT JOIN "order_lines" ON "order_lines"."order_id" = "orders"."id" GROUP BY "customers"."name" HAVING sum("order_lines"."quantity" * "order_lines"."price") > $1',
      params: [100],
    })
  })

  test("operators per dialect", () => {
    const cond = or(
      ilike(customers.name, "%ada%"),
      inArray(customers.id, [1, 2]),
      isNull(customers.email),
      inArray(customers.id, []),
    )
    expect(lite.select({ id: customers.id }).from(customers).where(cond).toSQL().sql).toBe(
      'SELECT "customers"."id" FROM "customers" WHERE (lower("customers"."name") LIKE lower(?) OR "customers"."id" IN (?, ?) OR "customers"."email" IS NULL OR 1 = 0)',
    )
    expect(pg.select({ id: customers.id }).from(customers).where(cond).toSQL().sql).toBe(
      'SELECT "customers"."id" FROM "customers" WHERE ("customers"."name" ILIKE $1 OR "customers"."id" IN ($2, $3) OR "customers"."email" IS NULL OR 1 = 0)',
    )
  })

  test("values are encoded by their column", () => {
    const at = new Date("2026-01-02T03:04:05.000Z")
    expect(
      lite
        .select({ id: customers.id })
        .from(customers)
        .where(and(eq(customers.vip, true), gt(customers.createdAt, at)))
        .toSQL().params,
    ).toEqual([1, "2026-01-02T03:04:05.000Z"])
    expect(
      pg.select({ id: customers.id }).from(customers).where(eq(customers.vip, true)).toSQL().params,
    ).toEqual([true])
  })

  test("sql template keeps values as parameters", () => {
    const evil = "x'); DROP TABLE orders; --"
    const q = lite
      .select({ n: sql<number>`count(*)` })
      .from(orders)
      .where(sql`${orders.status} = ${evil}`)
    expect(q.toSQL()).toEqual({
      sql: 'SELECT count(*) FROM "orders" WHERE "orders"."status" = ?',
      params: [evil],
    })
    expect(sql`${sql.identifier('we"ird')} IN ${sql.join([1, 2])}`.compile(pg.dialect)).toEqual({
      sql: '"we""ird" IN $1, $2',
      params: [1, 2],
    })
  })

  test("subqueries", () => {
    const vip = lite.select({ id: customers.id }).from(customers).where(eq(customers.vip, true))
    expect(
      lite.select({ id: orders.id }).from(orders).where(inArray(orders.customerId, vip)).toSQL(),
    ).toEqual({
      sql: 'SELECT "orders"."id" FROM "orders" WHERE "orders"."customer_id" IN (SELECT "customers"."id" FROM "customers" WHERE "customers"."vip" = ?)',
      params: [1],
    })
  })
})

describe("mutations", () => {
  test("insert fills JS defaults and inlines database defaults on SQLite", () => {
    const q = lite.insert(orders).values([
      { customerId: 1, ref: "r1" },
      { customerId: 2, ref: "r2", status: "paid" },
    ])
    expect(q.toSQL()).toEqual({
      sql: 'INSERT INTO "orders" ("ref", "customer_id", "status") VALUES (?, ?, \'open\'), (?, ?, ?)',
      params: ["r1", 1, "r2", 2, "paid"],
    })
    const p = pg
      .insert(orders)
      .values([{ customerId: 1 }, { customerId: 2, status: "paid" }])
      .returning({ id: orders.id })
    expect(p.toSQL()).toEqual({
      sql: 'INSERT INTO "orders" ("customer_id", "status") VALUES ($1, DEFAULT), ($2, $3) RETURNING "id"',
      params: [1, 2, "paid"],
    })
    const random = lite.insert(orders).values({ customerId: 1 }).toSQL()
    expect(random.params[0]).toMatch(/^[0-9a-f-]{36}$/)
  })

  test("upserts", () => {
    const q = pg
      .insert(customers)
      .values({ name: "Ada", email: "ada@example.com" })
      .onConflictDoUpdate({ target: customers.email, set: { name: excluded(customers.name) } })
    expect(q.toSQL().sql).toBe(
      'INSERT INTO "customers" ("name", "email") VALUES ($1, $2) ON CONFLICT ("email") DO UPDATE SET "name" = excluded."name"',
    )
    expect(
      lite.insert(customers).values({ name: "A", email: "a" }).onConflictDoNothing().toSQL().sql,
    ).toBe('INSERT INTO "customers" ("name", "email") VALUES (?, ?) ON CONFLICT DO NOTHING')
  })

  test("update and delete", () => {
    expect(
      lite
        .update(orders)
        .set({ status: "paid", meta: { source: "web" } })
        .where(eq(orders.id, 3))
        .returning()
        .toSQL(),
    ).toEqual({
      sql: 'UPDATE "orders" SET "status" = ?, "meta" = ? WHERE "orders"."id" = ? RETURNING "id", "ref", "customer_id", "status", "meta"',
      params: ["paid", '{"source":"web"}', 3],
    })
    expect(pg.delete(orders).where(eq(orders.id, 3)).toSQL()).toEqual({
      sql: 'DELETE FROM "orders" WHERE "orders"."id" = $1',
      params: [3],
    })
  })
})

test("result types are inferred", () => {
  type Row = Awaited<ReturnType<typeof selectAll>>[number]
  const selectAll = () => lite.select().from(orders)
  expectTypeOf<Row>().toEqualTypeOf<{
    id: number
    ref: string
    customerId: number
    status: "open" | "paid" | "cancelled"
    meta: { source: string } | null
  }>()
  const joined = () =>
    lite.select().from(orders).leftJoin(customers, eq(customers.id, orders.customerId))
  type Joined = Awaited<ReturnType<typeof joined>>[number]
  expectTypeOf<Joined["customers"]>().toEqualTypeOf<{
    id: number
    name: string
    email: string
    vip: boolean
    createdAt: Date
  } | null>()
  expectTypeOf<Joined["orders"]["id"]>().toEqualTypeOf<number>()
  const fields = () => lite.select({ id: orders.id, n: sql<number>`1` }).from(orders)
  expectTypeOf<Awaited<ReturnType<typeof fields>>[number]>().toEqualTypeOf<{
    id: number
    n: number
  }>()
  const rel = () =>
    lite.query.orders.findMany({
      columns: { id: true },
      with: { lines: true, customer: { columns: { name: true } } },
    })
  type Rel = Awaited<ReturnType<typeof rel>>[number]
  expectTypeOf<Rel["id"]>().toEqualTypeOf<number>()
  expectTypeOf<Rel["customer"]>().toEqualTypeOf<{ name: string } | null>()
  expectTypeOf<Rel["lines"][number]["sku"]>().toEqualTypeOf<string>()
  // @ts-expect-error -- customerId is required
  lite.insert(orders).values({ status: "open" })
})
