import { createEnv, sqlite } from "@opngw/sdk"
import { startMockBindingsServer, type MockBindingsServer } from "@opngw/sdk/testing"
import { afterAll, beforeAll, describe, expect, test } from "vitest"
import {
  asc,
  bindingDriver,
  createDb,
  desc,
  eq,
  openSqlite,
  sql,
  UnsupportedError,
  type Database,
  type Driver,
} from "../src/index.js"
import * as schema from "./schema.js"
import { customers, orderLines, orders, SQLITE_DDL } from "./schema.js"

let server: MockBindingsServer
beforeAll(async () => {
  server = await startMockBindingsServer({ cache: { kind: "sqlite" } })
})
afterAll(() => server.close())

async function ddl(driver: Driver) {
  const statements = SQLITE_DDL.split(";")
    .map((s) => s.trim())
    .filter(Boolean)
  await driver.batch(statements.map((s) => ({ sql: s, params: [] })))
}

const drivers: [string, () => Promise<Driver>][] = [
  ["node:sqlite", () => openSqlite(":memory:")],
  [
    "SQLite binding (@opngw/sdk over RPC v1)",
    () =>
      Promise.resolve(
        bindingDriver(
          sqlite(
            "cache",
            createEnv({
              vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
            }),
          ),
        ),
      ),
  ],
]

describe.each(drivers)("Strata on %s", (label, open) => {
  let db: Database<typeof schema>

  beforeAll(async () => {
    const driver = await open()
    await ddl(driver)
    db = createDb(driver, { schema })
  })

  test("insert, returning and select round-trip types", async () => {
    const [ada] = await db
      .insert(customers)
      .values({ name: "Ada", email: "ada@example.com", vip: true })
      .returning()
    expect(ada).toMatchObject({ id: 1, name: "Ada", vip: true })
    expect(ada!.createdAt).toBeInstanceOf(Date)
    const res = await db.insert(customers).values([
      { name: "Bob", email: "bob@example.com" },
      { name: "Cy", email: "cy@example.com" },
    ])
    expect(res.changes).toBe(2)

    const [order] = await db
      .insert(orders)
      .values({ customerId: 1, meta: { source: "web" } })
      .returning({ id: orders.id, ref: orders.ref })
    expect(order!.ref).toMatch(/^[0-9a-f-]{36}$/)
    await db.insert(orders).values([{ customerId: 1, status: "paid" }, { customerId: 2 }])
    await db.insert(orderLines).values([
      { orderId: 1, sku: "a", price: 2.5, quantity: 2 },
      { orderId: 1, sku: "b", price: 1 },
      { orderId: 2, sku: "c", price: 10 },
      { orderId: 3, sku: "d", price: 3 },
    ])

    const rows = await db
      .select()
      .from(orders)
      .where(eq(orders.customerId, 1))
      .orderBy(asc(orders.id))
    expect(rows.map((r) => [r.id, r.status, r.meta])).toEqual([
      [1, "open", { source: "web" }],
      [2, "paid", null],
    ])
    const vip = await db
      .select({ name: customers.name, vip: customers.vip })
      .from(customers)
      .orderBy(asc(customers.id))
    expect(vip).toEqual([
      { name: "Ada", vip: true },
      { name: "Bob", vip: false },
      { name: "Cy", vip: false },
    ])
  })

  test("joins and aggregates", async () => {
    const joined = await db
      .select()
      .from(customers)
      .leftJoin(orders, eq(orders.customerId, customers.id))
      .orderBy(asc(customers.id), asc(orders.id))
    expect(joined.map((r) => [r.customers.name, r.orders?.id ?? null])).toEqual([
      ["Ada", 1],
      ["Ada", 2],
      ["Bob", 3],
      ["Cy", null],
    ])
    const totals = await db
      .select({
        customer: customers.name,
        total: sql<number>`sum(${orderLines.quantity} * ${orderLines.price})`,
      })
      .from(customers)
      .innerJoin(orders, eq(orders.customerId, customers.id))
      .innerJoin(orderLines, eq(orderLines.orderId, orders.id))
      .groupBy(customers.name)
      .orderBy(desc(sql`2`))
    expect(totals).toEqual([
      { customer: "Ada", total: 16 },
      { customer: "Bob", total: 3 },
    ])
  })

  test("relational queries load relations without N+1", async () => {
    const before = label.includes("binding") ? server.requests.length : 0
    const result = await db.query.customers.findMany({
      orderBy: (c, { asc }) => [asc(c.id)],
      with: {
        orders: {
          orderBy: (o, { asc }) => [asc(o.id)],
          with: { lines: { columns: { sku: true } } },
        },
      },
    })
    if (label.includes("binding")) expect(server.requests.length - before).toBe(3)
    expect(
      result.map((c) => [c.name, c.orders.map((o) => [o.id, o.lines.map((l) => l.sku)])]),
    ).toEqual([
      [
        "Ada",
        [
          [1, ["a", "b"]],
          [2, ["c"]],
        ],
      ],
      ["Bob", [[3, ["d"]]]],
      ["Cy", []],
    ])
    const first = await db.query.orderLines.findFirst({
      where: (l, { eq }) => eq(l.sku, "d"),
      with: { order: { with: { customer: true } } },
    })
    expect(first?.order?.customer?.name).toBe("Bob")
    const limited = await db.query.customers.findMany({
      where: (c, { eq }) => eq(c.id, 1),
      with: { orders: { limit: 1, orderBy: (o, { desc }) => [desc(o.id)] } },
    })
    expect(limited[0]!.orders.map((o) => o.id)).toEqual([2])
  })

  test("update and delete with returning", async () => {
    const updated = await db
      .update(orders)
      .set({ status: "cancelled" })
      .where(eq(orders.id, 3))
      .returning({ id: orders.id, status: orders.status })
    expect(updated).toEqual([{ id: 3, status: "cancelled" }])
    const res = await db.delete(orderLines).where(eq(orderLines.sku, "b"))
    expect(res.changes).toBe(1)
  })

  test("batch is atomic", async () => {
    const [ins, count] = await db.batch([
      db.insert(customers).values({ name: "Dee", email: "dee@example.com" }),
      db.select({ n: sql<number>`count(*)` }).from(customers),
    ] as const)
    expect(ins.changes).toBe(1)
    expect(count[0]!.n).toBe(4)
    await expect(
      db.batch([
        db.insert(customers).values({ name: "Eve", email: "eve@example.com" }),
        db.insert(customers).values({ name: "Dup", email: "dee@example.com" }),
      ]),
    ).rejects.toThrow()
    expect(await db.select().from(customers).where(eq(customers.email, "eve@example.com"))).toEqual(
      [],
    )
  })

  test("transactions", async () => {
    if (label.includes("binding")) {
      await expect(db.transaction(() => Promise.resolve())).rejects.toBeInstanceOf(UnsupportedError)
      return
    }
    await expect(
      db.transaction(async (tx) => {
        await tx.insert(customers).values({ name: "Tx", email: "tx@example.com" })
        throw new Error("roll back")
      }),
    ).rejects.toThrow("roll back")
    expect(await db.select().from(customers).where(eq(customers.name, "Tx"))).toEqual([])
    const id = await db.transaction(async (tx) => {
      const [c] = await tx
        .insert(customers)
        .values({ name: "Tx", email: "tx@example.com" })
        .returning({ id: customers.id })
      return c!.id
    })
    expect(id).toBeGreaterThan(0)
  })

  test("raw execute", async () => {
    expect(await db.execute(sql`SELECT ${1} + ${2} AS three`)).toEqual([{ three: 3 }])
  })
})
