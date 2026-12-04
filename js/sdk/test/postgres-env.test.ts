import { afterAll, beforeAll, expect, test } from "vitest"
import {
  bindingNames,
  ConfigurationError,
  connectionInfo,
  parseConnectionString,
  passwordVariable,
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
    vars: { OPNGW_BINDINGS: '{"q":{"kind":"durable_object"},"cache":{"kind":"sqlite"}}' },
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

test("the application role comes from OPNGW_BINDINGS and the password variable without a call", async () => {
  const before = server.requests.length
  const e = createEnv({
    vars: {
      OPNGW_BINDINGS_URL: server.url,
      OPNGW_BINDINGS: JSON.stringify({
        "own-db": { kind: "postgres", host: "own-db", port: 5432, database: "shop", user: "app" },
      }),
      OPNGW_BINDING_OWN_DB_PASSWORD: "p@ss/w:rd?",
    },
  })
  const db = postgres("own-db", e)
  // Ready synchronously, nothing asked.
  expect(db.connectionString).toBe(
    "postgres://app:p%40ss%2Fw%3Ard%3F@own-db:5432/shop?sslmode=disable",
  )
  expect(db.password).toBe("p@ss/w:rd?")
  expect((await db.info()).user).toBe("app")
  expect(server.requests.length).toBe(before)
  expect(passwordVariable("my-db.x")).toBe("OPNGW_BINDING_MY_DB_X_PASSWORD")
})

test("a connection string that does not read back to the values is rebuilt escaped", () => {
  expect(
    connectionInfo(
      { host: "db", port: 5432, database: "shop", user: "app", password: "a b@c/d" },
      "postgres://app:a b@c/d@db:5432/shop?sslmode=disable",
    ).connectionString,
  ).toBe("postgres://app:a%20b%40c%2Fd@db:5432/shop?sslmode=disable")
  const kept = "postgres://app:x@db:5432/shop?sslmode=disable&application_name=a"
  expect(
    connectionInfo({ host: "db", port: 5432, database: "shop", user: "app", password: "x" }, kept)
      .connectionString,
  ).toBe(kept)
  expect(
    connectionInfo({ host: "::1", database: "d", user: "u", password: "p" }).connectionString,
  ).toBe("postgres://u:p@[::1]:5432/d?sslmode=disable")
  expect(parseConnectionString("postgres://u:p@[::1]:5432/d").host).toBe("::1")
})
