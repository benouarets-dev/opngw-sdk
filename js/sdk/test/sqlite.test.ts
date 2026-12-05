import { afterAll, beforeAll, describe, expect, test } from "vitest"
import {
  BindingNotFoundError,
  createEnv,
  sqlite,
  SqliteError,
  WrongKindError,
  type Env,
  type SqliteBinding,
} from "../src/index.js"
import { startMockBindingsServer, type MockBindingsServer } from "../src/testing/index.js"

let server: MockBindingsServer

beforeAll(async () => {
  server = await startMockBindingsServer({ cache: { kind: "sqlite" }, files: { kind: "bucket" } })
})
afterAll(() => server.close())

const variants: [string, () => Env][] = [
  [
    "bindings RPC",
    () =>
      createEnv({ vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson } }),
  ],
  [
    "local node:sqlite",
    () => createEnv({ vars: {}, bindings: { cache: { kind: "sqlite", file: ":memory:" } } }),
  ],
]

describe.each(variants)("SQLite binding over %s", (_label, makeEnv) => {
  let db: SqliteBinding
  beforeAll(async () => {
    db = sqlite("cache", makeEnv())
    await db.exec(`
      DROP TABLE IF EXISTS carts;
      CREATE TABLE carts (id INTEGER PRIMARY KEY, name TEXT NOT NULL, total REAL, paid INTEGER, data BLOB);
      -- a comment; with a semicolon
      INSERT INTO carts (name, total, paid) VALUES ('first; cart', 1.5, 1);
    `)
  })

  test("sessions: served by the primary, bookmarks only move forward", async () => {
    const session = db.withSession("first-primary")
    expect(session.getBookmark()).toBeNull()
    const read = await session.prepare("SELECT count(*) AS n FROM carts").all()
    expect(read.meta.served_by_primary).toBe(true)
    const first = session.getBookmark()
    expect(first).toMatch(/^[0-9a-f]{16}-[0-9a-f]{16}$/)
    await session.batch([session.prepare("SELECT 1"), session.prepare("SELECT 2")])
    expect(session.getBookmark()! > first!).toBe(true)
    const next = db.withSession(session.getBookmark()!)
    expect(await next.prepare("SELECT 1 AS one").first("one")).toBe(1)
    expect(next.getBookmark()! >= session.getBookmark()!).toBe(true)
    await expect(db.withSession("first-replica").prepare("SELECT 1").run()).rejects.toMatchObject({
      code: "invalid",
    })
  })

  test("all, first, run and raw", async () => {
    const insert = await db
      .prepare("INSERT INTO carts (name, total, paid) VALUES (?, ?, ?)")
      .bind("second", 2, false)
      .run()
    expect(insert.success).toBe(true)
    expect(insert.meta.changes).toBe(1)
    expect(insert.meta.last_row_id).toBe(2)

    const all = await db
      .prepare("SELECT id, name, paid FROM carts ORDER BY id")
      .all<{ id: number; name: string; paid: number }>()
    expect(all.results).toEqual([
      { id: 1, name: "first; cart", paid: 1 },
      { id: 2, name: "second", paid: 0 },
    ])
    expect(await db.prepare("SELECT name FROM carts WHERE id = ?").bind(2).first("name")).toBe(
      "second",
    )
    expect(await db.prepare("SELECT * FROM carts WHERE id = ?").bind(99).first()).toBeNull()
    expect(await db.prepare("SELECT id, name FROM carts ORDER BY id").raw()).toEqual([
      [1, "first; cart"],
      [2, "second"],
    ])
    expect(await db.prepare("SELECT 1 AS a, 2 AS a").raw({ columnNames: true })).toEqual([
      ["a", "a"],
      [1, 2],
    ])
  })

  test("blobs, nulls and 64-bit integers round-trip", async () => {
    const bytes = new Uint8Array([0, 1, 2, 250, 255])
    await db
      .prepare("INSERT INTO carts (id, name, data, total) VALUES (?, ?, ?, ?)")
      .bind(10, "blob", bytes, null)
      .run()
    const row = await db
      .prepare("SELECT data, total FROM carts WHERE id = 10")
      .first<{ data: Uint8Array; total: null }>()
    expect(row?.data).toEqual(bytes)
    expect(row?.total).toBeNull()
    expect(
      await db
        .prepare("SELECT ? + 0 AS v")
        .bind(2n ** 40n)
        .first("v"),
    ).toBe(2 ** 40)
  })

  test("integers beyond ±(2^53 − 1) come back as decimal strings, booleans as 0/1", async () => {
    await db.exec("CREATE TABLE IF NOT EXISTS big (id INTEGER PRIMARY KEY, v INTEGER, b INTEGER)")
    const max = 2n ** 63n - 1n
    const run = await db
      .prepare("INSERT INTO big (id, v, b) VALUES (?, ?, ?)")
      .bind(max, -(2n ** 53n), true)
      .run()
    expect(run.meta.last_row_id).toBe("9223372036854775807")
    const row = await db.prepare("SELECT id, v, b FROM big WHERE id = ?").bind(max).first()
    expect(row).toEqual({ id: "9223372036854775807", v: "-9007199254740992", b: 1 })
    expect(
      await db
        .prepare("SELECT ? AS edge")
        .bind(2 ** 53 - 1)
        .first("edge"),
    ).toBe(2 ** 53 - 1)
  })

  test("batch is one transaction", async () => {
    const before = await db.prepare("SELECT count(*) AS n FROM carts").first<number>("n")
    const results = await db.batch([
      db.prepare("INSERT INTO carts (name) VALUES (?)").bind("a"),
      db.prepare("SELECT count(*) AS n FROM carts"),
    ])
    expect(results[1]?.results).toEqual([{ n: (before ?? 0) + 1 }])

    await expect(
      db.batch([
        db.prepare("INSERT INTO carts (name) VALUES (?)").bind("b"),
        db.prepare("INSERT INTO carts (name) VALUES (NULL)"),
      ]),
    ).rejects.toBeInstanceOf(SqliteError)
    expect(await db.prepare("SELECT count(*) AS n FROM carts").first("n")).toBe((before ?? 0) + 1)
  })

  test("execute returns raw results", async () => {
    const [r] = await db.execute([{ sql: "SELECT ? AS x, ? AS x", params: [1, "y"] }])
    expect(r).toMatchObject({ columns: ["x", "x"], rows: [[1, "y"]] })
  })

  test("SQL errors are typed", async () => {
    const err = await db
      .prepare("SELECT * FROM missing")
      .all()
      .catch((e: unknown) => e)
    expect(err).toBeInstanceOf(SqliteError)
    expect(err).toMatchObject({ code: "sql", status: 400 })
    expect((err as SqliteError).message).toMatch(/missing/)
  })
})

describe("binding resolution", () => {
  test("unknown bindings name the known ones", () => {
    const e = createEnv({
      vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
    })
    expect(() => e.nope).toThrow(BindingNotFoundError)
    expect(() => e.nope).toThrow(/cache, files/)
    expect(() => sqlite("files", e)).toThrow(WrongKindError)
  })

  test("the proxy's wrong_kind and not_found map to typed errors", async () => {
    const e = createEnv({
      vars: { OPNGW_BINDINGS_URL: server.url },
      bindings: { files: { kind: "sqlite" }, gone: { kind: "sqlite" } },
    })
    await expect(sqlite("files", e).prepare("SELECT 1").all()).rejects.toBeInstanceOf(
      WrongKindError,
    )
    await expect(sqlite("gone", e).prepare("SELECT 1").all()).rejects.toBeInstanceOf(
      BindingNotFoundError,
    )
  })

  test("direct query API with a bearer token", async () => {
    const e = createEnv({
      vars: {},
      bindings: {
        cache: { kind: "sqlite", queryUrl: `${server.url}/v1/sqlite/cache/query`, token: "t0k" },
      },
    })
    expect(await sqlite("cache", e).prepare("SELECT 41 + 1 AS v").first("v")).toBe(42)
    expect(server.requests.at(-1)?.headers.authorization).toBe("Bearer t0k")
  })

  test("the request body follows the contract", async () => {
    const e = createEnv({
      vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
    })
    await sqlite("cache", e).prepare("SELECT ?").bind(true).all()
    expect(server.requests.at(-1)).toMatchObject({ method: "POST", path: "/v1/sqlite/cache/query" })
  })
})

test("64-bit integers are bare JSON numbers on the wire, strings stay strings", async () => {
  const { toJson, encodeValue } = await import("../src/values.js")
  expect(toJson({ params: [encodeValue(2n ** 63n - 1n), encodeValue(-(2n ** 60n)), "x"] })).toBe(
    '{"params":[9223372036854775807,-1152921504606846976,"x"]}',
  )
  expect(toJson({ s: "\u0000opngw-bigint:1" })).toBe('{"s":"\\u0000opngw-bigint:1"}')
})
