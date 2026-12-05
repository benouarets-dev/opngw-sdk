import { describe, expect, it } from "vitest"
import { createEnv, sqlite as sqliteOf } from "../src/env.js"
import { BindingNotFoundError, OpngwError } from "../src/errors.js"
import { bucket, durable_object, postgres, sqlite, type WrappedEnv } from "../src/workerd.js"

/** A fake socket of the bindings proxy that records the calls. */
function socket(answer: (url: string, init?: RequestInit) => Response) {
  const calls: { url: string; method: string; body?: string }[] = []
  const rpc: WrappedEnv["rpc"] = {
    fetch(input, init) {
      calls.push({ url: input, method: init?.method ?? "GET", body: init?.body as string })
      return Promise.resolve(answer(input, init))
    },
  }
  return { rpc, calls }
}

describe("workerd bindings module", () => {
  it("builds a D1-like SQLite binding over the socket", async () => {
    const { rpc, calls } = socket(() =>
      Response.json({
        results: [
          { columns: ["one"], rows: [[1]], meta: { changes: 0, last_row_id: 0, duration_ms: 1 } },
        ],
      }),
    )
    const db = sqlite({ rpc, name: "cache" })
    expect(db.kind).toBe("sqlite")
    const { results } = await db.prepare("SELECT ? AS one").bind(1).all()
    expect(results).toEqual([{ one: 1 }])
    expect(calls[0]?.url).toBe("http://opngw-bindings/v1/sqlite/cache/query")
    expect(JSON.parse(calls[0]?.body ?? "{}")).toEqual({ sql: "SELECT ? AS one", params: [1] })
  })

  it("runs D1 sessions: the constraint first, then the largest bookmark", async () => {
    const headers: (string | null)[] = []
    const bookmarks = [
      "0000000000000001-0000000000000005",
      "0000000000000001-0000000000000003",
      undefined,
    ]
    let primary = true
    const { rpc } = socket((_url, init) => {
      headers.push(new Headers(init?.headers).get("x-opngw-session"))
      const meta = { changes: 0, last_row_id: 0, duration_ms: 1, served_by_primary: primary }
      primary = !primary
      const bookmark = bookmarks.shift()
      return Response.json({
        results: [{ columns: [], rows: [], meta }],
        ...(bookmark ? { bookmark } : {}),
      })
    })
    const db = sqlite({ rpc, name: "cache" })
    const plain = await db.prepare("SELECT 1").run()
    expect(plain.meta.served_by_primary).toBe(true)
    const session = db.withSession()
    expect(session.getBookmark()).toBeNull()
    const first = await session.prepare("SELECT ?").bind(1).run()
    expect(first.meta.served_by_primary).toBe(false)
    expect(session.getBookmark()).toBe("0000000000000001-0000000000000003")
    await session.batch([session.prepare("SELECT 2")])
    expect(session.getBookmark()).toBe("0000000000000001-0000000000000003")
    expect(headers).toEqual([null, "first-unconstrained", "0000000000000001-0000000000000003"])
  })

  it("starts sessions at the primary or at a bookmark; old servers send none", async () => {
    const headers: (string | null)[] = []
    const { rpc } = socket((_url, init) => {
      headers.push(new Headers(init?.headers).get("x-opngw-session"))
      return Response.json({
        results: [{ columns: [], rows: [], meta: { changes: 0, last_row_id: 0, duration_ms: 1 } }],
      })
    })
    const db = sqlite({ rpc, name: "cache" })
    const run = await db.withSession("first-primary").prepare("SELECT 1").run()
    expect(run.meta.served_by_primary).toBeUndefined()
    const later = db.withSession("00000000000000aa-0000000000000001")
    await later.prepare("SELECT 1").first()
    await later.prepare("SELECT 1").raw()
    expect(later.getBookmark()).toBeNull()
    expect(headers).toEqual([
      "first-primary",
      "00000000000000aa-0000000000000001",
      "00000000000000aa-0000000000000001",
    ])
  })

  it("builds an R2-like bucket binding over the socket", async () => {
    const { rpc, calls } = socket(() => new Response(null, { status: 204 }))
    const files = bucket({ rpc, name: "files" })
    await files.delete("a/b c.txt")
    expect(calls[0]).toMatchObject({
      url: "http://opngw-bindings/v1/buckets/files/objects/a/b%20c.txt",
      method: "DELETE",
    })
  })

  it("follows RPC v1's errors and conditions in isolates", async () => {
    const { rpc, calls } = socket((_url, init) =>
      init?.method === "HEAD"
        ? new Response(null, { status: 404, headers: { "x-opngw-error": "binding_not_found" } })
        : Response.json(
            { error: { code: "precondition_failed", message: "if-match" } },
            { status: 412, headers: { "x-opngw-error": "precondition_failed" } },
          ),
    )
    const files = bucket({ rpc, name: "files" })
    // The condition failed, then the HEAD for the metadata finds no binding.
    await expect(files.get("k", { onlyIf: { etagMatches: "e" } })).rejects.toBeInstanceOf(
      BindingNotFoundError,
    )
    expect(calls.map((c) => c.method)).toEqual(["GET", "HEAD"])
    const db = sqlite({ rpc: socket(() => Response.json({ results: [] })).rpc, name: "cache" })
    expect(db.kind).toBe("sqlite")
  })

  it("sends 64-bit integers exactly from isolates", async () => {
    const { rpc, calls } = socket(() =>
      Response.json({
        results: [
          {
            columns: ["v"],
            rows: [["9223372036854775807"]],
            meta: { changes: 0, last_row_id: "9223372036854775807", duration_ms: 1 },
          },
        ],
      }),
    )
    const db = sqlite({ rpc, name: "cache" })
    const out = await db
      .prepare("SELECT ? AS v")
      .bind(2n ** 63n - 1n)
      .run()
    expect(out.meta.last_row_id).toBe("9223372036854775807")
    expect(calls[0]?.body).toBe('{"sql":"SELECT ? AS v","params":[9223372036854775807]}')
  })

  it("gives PostgreSQL in isolates Hyperdrive's values, read lazily, and owner()", async () => {
    const { rpc, calls } = socket(() =>
      Response.json({
        connection_string: "postgres://owner@10.0.0.2:5432/app",
        host: "10.0.0.2",
        port: 5432,
        database: "app",
        user: "app_owner",
        password: "p@ss word",
      }),
    )
    let reads = 0
    const hyperdrive = {
      get connectionString() {
        reads++
        return "postgresql://app:secret@abc.hyperdrive.local:5432/app?sslmode=disable"
      },
      host: "abc.hyperdrive.local",
      port: 5432,
      user: "app",
      password: "secret",
      database: "app",
      connect: () => "socket",
    }
    const db = postgres({ rpc, name: "db", hyperdrive })
    expect(reads).toBe(0)
    expect(db.kind).toBe("postgres")
    expect(db.connectionString).toBe(
      "postgresql://app:secret@abc.hyperdrive.local:5432/app?sslmode=disable",
    )
    expect([db.host, db.port, db.user, db.password, db.database]).toEqual([
      "abc.hyperdrive.local",
      5432,
      "app",
      "secret",
      "app",
    ])
    expect(db.connect()).toBe("socket")
    const owner = await db.owner()
    expect(owner).toEqual({
      connectionString:
        "postgresql://app_owner:p%40ss%20word@abc.hyperdrive.local:5432/app?sslmode=disable",
      host: "abc.hyperdrive.local",
      port: 5432,
      user: "app_owner",
      password: "p@ss word",
      database: "app",
    })
    expect(calls.at(-1)?.url).toBe("http://opngw-bindings/v1/postgres/db?role=owner")
    expect((await db.info("owner")).user).toBe("app_owner")

    const bare = postgres({ rpc, name: "db" })
    expect(() => bare.connectionString).toThrow(expect.objectContaining({ code: "not_configured" }))
    expect(() => bare.connect()).toThrow(OpngwError)
  })

  it("builds the Durable Object client of a container class over the socket", async () => {
    const { rpc, calls } = socket(() => Response.json({ result: 3 }))
    const rooms = durable_object({
      rpc,
      name: "rooms",
      class_name: "Counter",
      unique_key: "app1-production-C",
    })
    expect(rooms.kind).toBe("durable_object")
    expect(rooms.runtime).toBe("container")
    const id = rooms.idFromName("lobby")
    expect(id.toString()).toBe("4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db")
    const stub = rooms.get(id) as unknown as { increment(n: number): Promise<unknown> }
    expect(await stub.increment(1)).toBe(3)
    expect(calls.at(-1)?.url).toBe(
      `http://opngw-bindings/v1/objects/rooms/${id.toString()}/rpc/increment`,
    )
    expect(calls.at(-1)?.body).toBe('{"args":[1]}')
  })

  it("lets createEnv({ vars: env }) hand out the runtime's bindings", () => {
    const { rpc } = socket(() => new Response())
    const cache = sqlite({ rpc, name: "cache" })
    const env = createEnv({
      vars: {
        cache,
        OPNGW_BINDINGS: '{"cache":{"kind":"sqlite"}}',
        OPNGW_BINDINGS_URL: "http://opngw-bindings",
      },
    })
    expect(env.cache).toBe(cache)
    expect(sqliteOf("cache", env)).toBe(cache)
    // A local configuration still wins.
    const local = createEnv({
      vars: { cache },
      bindings: { cache: { kind: "sqlite", file: ":memory:" } },
    })
    expect(local.cache).not.toBe(cache)
  })
})
