import { afterAll, beforeAll, expect, test } from "vitest"
import {
  bindingNames,
  ConfigurationError,
  createEnv,
  loadEnv,
  parseBindings,
  postgres,
  sqlite,
  UnavailableError,
} from "../src/index.js"
import { startMockBindingsServer, type MockBindingsServer } from "../src/testing/index.js"

let server: MockBindingsServer
beforeAll(async () => {
  server = await startMockBindingsServer({
    db: {
      kind: "postgres",
      connectionString: "postgres://shop_app:s3cret@db:5432/shop?sslmode=disable",
      ownerConnectionString: "postgres://shop_owner:0wner@db:5432/shop?sslmode=disable",
    },
    cache: { kind: "sqlite" },
  })
})
afterAll(() => server.close())

test("postgres binding resolves connection data per role", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
  })
  const db = postgres("db", e)
  expect(() => db.connectionString).toThrow(ConfigurationError)
  const info = await db.info()
  expect(info).toEqual({
    connectionString: "postgres://shop_app:s3cret@db:5432/shop?sslmode=disable",
    host: "db",
    port: 5432,
    database: "shop",
    user: "shop_app",
    password: "s3cret",
  })
  expect(db.connectionString).toBe(info.connectionString)
  expect(db.user).toBe("shop_app")
  expect((await db.info("owner")).user).toBe("shop_owner")
  expect(server.requests.some((r) => r.path === "/v1/postgres/db?role=owner")).toBe(true)
})

test("loadEnv discovers bindings and resolves postgres up front", async () => {
  const e = await loadEnv({ vars: { OPNGW_BINDINGS_URL: server.url } })
  expect(bindingNames(e).sort()).toEqual(["cache", "db"])
  expect(postgres("db", e).host).toBe("db")
  expect(await sqlite("cache", e).prepare("SELECT 1 AS one").first("one")).toBe(1)
})

test("local postgres from a connection string", () => {
  const e = createEnv({
    vars: {},
    bindings: {
      db: { kind: "postgres", connectionString: "postgres://u:p%40ss@localhost:55432/app" },
    },
  })
  expect(postgres("db", e).password).toBe("p@ss")
  expect(postgres("db", e).port).toBe(55432)
})

test("OPNGW_BINDINGS may carry local configs", async () => {
  const e = createEnv({ vars: { OPNGW_BINDINGS: '{"cache":{"kind":"sqlite","file":":memory:"}}' } })
  expect(await sqlite("cache", e).prepare("SELECT 2 AS two").first("two")).toBe(2)
})

test("configuration errors are explicit", async () => {
  expect(() => parseBindings("{")).toThrow(ConfigurationError)
  expect(() => parseBindings('{"x":{}}')).toThrow(/no kind/)
  const e = createEnv({
    vars: { OPNGW_BINDINGS: '{"q":{"kind":"queue"},"cache":{"kind":"sqlite"}}' },
  })
  expect(() => e.q).toThrow(/does not support/)
  await expect(sqlite("cache", e).prepare("SELECT 1").all()).rejects.toThrow(
    /OPNGW_BINDINGS_URL is not set/,
  )
  expect(Object.keys(e)).toEqual(["q", "cache"])
  expect("cache" in e).toBe(true)
})

test("network failures are UnavailableError", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: "http://127.0.0.1:1" },
    bindings: { cache: { kind: "sqlite" } },
  })
  await expect(sqlite("cache", e).prepare("SELECT 1").all()).rejects.toBeInstanceOf(
    UnavailableError,
  )
})
