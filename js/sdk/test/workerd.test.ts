import { describe, expect, it } from "vitest"
import { createEnv, sqlite as sqliteOf } from "../src/env.js"
import { BindingNotFoundError, OpngwError } from "../src/errors.js"
import { bucket, postgres, sqlite, type WrappedEnv } from "../src/workerd.js"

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

  it("refuses PostgreSQL in isolates with a clear code", () => {
    const { rpc } = socket(() => new Response())
    const db = postgres({ rpc, name: "db" }) as { kind: string; connectionString: string }
    expect(db.kind).toBe("postgres")
    expect(() => db.connectionString).toThrow(OpngwError)
    expect(() => db.connectionString).toThrow(
      expect.objectContaining({ code: "unsupported_in_isolates" }),
    )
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
