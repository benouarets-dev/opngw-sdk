import { mkdtempSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { afterEach, describe, expect, it } from "vitest"

import { Cron, DevClock, startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import { createEnv, type Env } from "../src/env.js"
import type { BucketBinding } from "../src/bucket.js"
import type { KvNamespace } from "../src/kv.js"
import type { MessageBatch } from "../src/queue.js"
import type { QueueBinding } from "../src/queue.js"
import type { ServiceBinding } from "../src/service.js"
import type { SqliteBinding } from "../src/sqlite.js"
import type { WorkflowBinding } from "../src/workflow-binding.js"
import { WorkflowEntrypoint, type WorkflowEvent, type WorkflowStep } from "../src/workflows.js"

const START = new Date("2026-12-04T10:00:00.000Z")
const open: DevRuntime<never>[] = []
afterEach(async () => {
  await Promise.all(open.splice(0).map((r) => r.close()))
})

async function dev(options: Parameters<typeof startDevRuntime<never>>[0]) {
  const runtime = await startDevRuntime<never>({ clock: new DevClock(START), ...options })
  open.push(runtime)
  return { runtime, env: runtime.env<Record<string, unknown>>() }
}

describe("dev runtime", () => {
  it("SQLite has D1's semantics, on a file under dir", async () => {
    const dir = mkdtempSync(join(tmpdir(), "opngw-dev-"))
    const { env } = await dev({ dir, bindings: { db: { kind: "sqlite" } } })
    const db = env.db as SqliteBinding
    await db.exec(
      "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB); INSERT INTO t (id, name) VALUES (9007199254740993, 'big')",
    )
    const result = await db
      .prepare("INSERT INTO t (name, data) VALUES (?, ?)")
      .bind("x", new Uint8Array([1, 2]))
      .run()
    expect(result.meta.last_row_id).toBe("9007199254740994")
    expect(result.meta.changes).toBe(1)
    const row = await db
      .prepare("SELECT data FROM t WHERE name = ?")
      .bind("x")
      .first<{ data: Uint8Array }>()
    expect([...row!.data]).toEqual([1, 2])
    await expect(
      db.batch([
        db.prepare("INSERT INTO t (name) VALUES ('a')"),
        db.prepare("INSERT INTO nope VALUES (1)"),
      ]),
    ).rejects.toThrow()
    expect(await db.prepare("SELECT count(*) AS n FROM t").first("n")).toBe(2)
  })

  it("SQLite sessions: bookmarks of a local counter, a bad session header is invalid", async () => {
    const { runtime, env } = await dev({ bindings: { db: { kind: "sqlite" } } })
    const db = env.db as SqliteBinding
    const session = db.withSession("first-primary")
    await session.prepare("CREATE TABLE t (x)").run()
    expect(session.getBookmark()).toBe("0000000000000000-0000000000000001")
    const insert = await session.prepare("INSERT INTO t VALUES (1)").run()
    expect(insert.meta.served_by_primary).toBe(true)
    expect(session.getBookmark()).toBe("0000000000000000-0000000000000002")
    for (const value of ["first-replica", "00000000000000AA-0000000000000001", "1-2"]) {
      const res = await fetch(`${runtime.url}/v1/sqlite/db/query`, {
        method: "POST",
        headers: { "content-type": "application/json", "x-opngw-session": value },
        body: JSON.stringify({ sql: "SELECT 1", params: [] }),
      })
      expect(res.status).toBe(400)
      expect(((await res.json()) as { error: { code: string } }).error.code).toBe("invalid")
    }
  })

  it("buckets: versions, conditions, ranges, metadata", async () => {
    const { env } = await dev({
      bindings: { files: { kind: "bucket" }, archive: { kind: "bucket", versioning: true } },
    })
    const files = env.files as BucketBinding
    const put = await files.put("a/b.txt", "hello world", {
      httpMetadata: { contentType: "text/plain" },
      customMetadata: { owner: "ada" },
    })
    expect(put.version).toBeUndefined()
    const got = await files.get("a/b.txt", { range: { offset: 6, length: 5 } })
    expect(await got!.text()).toBe("world")
    expect(got!.customMetadata).toEqual({ owner: "ada" })
    const notModified = await files.get("a/b.txt", { onlyIf: { etagDoesNotMatch: put.etag } })
    expect(notModified && "body" in notModified).toBe(false)
    expect(await files.put("a/b.txt", "x", { onlyIf: { etagMatches: "nope" } })).toBeNull()
    expect((await files.list({ delimiter: "/" })).delimitedPrefixes).toEqual(["a/"])

    const archive = env.archive as BucketBinding
    const v1 = await archive.put("doc", "one")
    const v2 = await archive.put("doc", "two")
    expect(v1.version).toBeTruthy()
    expect(v1.version).not.toBe(v2.version)
    const old = await archive.get("doc", { versionId: v1.version! })
    expect(await old!.text()).toBe("one")
    expect(old!.version).toBe(v1.version)
    expect((await archive.head("doc"))!.version).toBe(v2.version)
    await archive.put("other", "x")
    await archive.delete("doc")
    expect(await archive.head("doc")).toBeNull()
    const page = await archive.listVersions({ limit: 1 })
    expect(page.truncated).toBe(true)
    expect(page.cursor).toBe("doc")
    expect(page.versions.map((v) => v.deleteMarker)).toEqual([true, false, false])
    const marker = page.versions[0]!.versionId
    expect(await archive.head("doc", { versionId: marker })).toBeNull()
    const rest = await archive.listVersions({ cursor: page.cursor! })
    expect(rest.versions.map((v) => v.key)).toEqual(["other"])
    await archive.deleteVersion("doc", marker)
    expect((await archive.head("doc"))!.version).toBe(v2.version)
  })

  it("KV expires on the runtime's clock", async () => {
    const { runtime, env } = await dev({ bindings: { cache: { kind: "kv" } } })
    const kv = env.cache as KvNamespace
    await kv.put("k", "v", { expirationTtl: 60, metadata: { n: 1 } })
    await expect(kv.put("short", "v", { expirationTtl: 1 })).rejects.toThrow()
    expect(await kv.getWithMetadata("k")).toMatchObject({ value: "v", metadata: { n: 1 } })
    runtime.clock.advance(61_000)
    expect(await kv.get("k")).toBeNull()
    expect((await kv.list()).keys).toEqual([])
  })

  it("queue consumers retry and dead-letter", async () => {
    const seen: Record<string, number> = {}
    const { runtime, env } = await dev({
      bindings: {
        jobs: {
          kind: "queue",
          consumer: { batchSize: 5, retries: 1, retryDelay: 30, deadLetter: "dlq" },
        },
        dlq: { kind: "queue" },
      },
      invocations: {
        queue: (batch: MessageBatch) => {
          for (const m of batch.messages) {
            const body = String(m.body)
            seen[body] = (seen[body] ?? 0) + 1
            if (body === "bad") m.retry({ delaySeconds: 0 })
          }
        },
      },
    })
    const jobs = env.jobs as QueueBinding<string>
    await jobs.send("good", { contentType: "text" })
    await jobs.send("bad", { contentType: "text" })
    await runtime.drain()
    expect(seen).toEqual({ good: 1, bad: 2 })
    const dead = await (env.dlq as QueueBinding<string>).pull()
    expect(dead.map((m) => m.body)).toEqual(["bad"])
  })

  it("workflows, cron and service bindings", async () => {
    const fires: string[] = []
    class Checkout extends WorkflowEntrypoint<unknown, { id: string }> {
      async run(event: WorkflowEvent<{ id: string }>, step: WorkflowStep) {
        const charged = await step.do("charge", () => `charged ${event.payload.id}`)
        await step.sleep("cool down", "1 hour")
        const ok = await step.waitForEvent<boolean>("approval", {
          type: "approved",
          timeout: "1 day",
        })
        return { charged, approved: ok.payload }
      }
    }
    const { runtime, env } = await dev({
      crons: ["*/15 * * * *"],
      bindings: {
        checkout: { kind: "workflow" },
        payments: {
          kind: "service",
          fetch: (r) =>
            new Response(
              `${r.method} ${new URL(r.url).pathname}${new URL(r.url).search} ${r.headers.get("x-opngw-caller")}`,
            ),
        },
      },
      invocations: {
        workflows: { checkout: Checkout },
        scheduled: (c) => {
          fires.push(`${c.cron}@${new Date(c.scheduledTime).toISOString().slice(11, 16)}`)
        },
      },
    })
    const wf = env.checkout as WorkflowBinding<{ id: string }>
    const instance = await wf.create({ id: "o-1", params: { id: "o-1" } })
    await runtime.drain()
    expect((await instance.status()).status).toBe("waiting")
    await instance.sendEvent({ type: "approved", payload: true })
    await runtime.drain()
    expect(await instance.status()).toMatchObject({
      status: "complete",
      output: { charged: "charged o-1", approved: true },
    })
    await runtime.tick()
    await runtime.scheduled("0 3 * * *")
    expect(fires.at(-1)).toBe("0 3 * * *@11:00")
    const res = await (env.payments as ServiceBinding).fetch("http://payments/pay?x=1", {
      method: "POST",
    })
    expect(await res.text()).toBe("POST /pay?x=1 dev/local")
  })

  it("another process sees the same bindings through environ()", async () => {
    const { runtime } = await dev({ bindings: { cache: { kind: "kv" } } })
    const vars = runtime.environ()
    expect(vars.OPNGW_BINDINGS).toBe('{"cache":{"kind":"kv"}}')
    const other: Env = createEnv({ vars })
    await (other as unknown as { cache: KvNamespace }).cache.put("shared", "yes")
    expect(await runtime.env<{ cache: KvNamespace }>().cache.get("shared")).toBe("yes")
  })

  it("parses cron like opngw", () => {
    expect(new Cron("0 9 * * 1-5").next(START)).toEqual(new Date("2026-12-07T09:00:00.000Z"))
    const both = new Cron("0 0 13 * 5")
    expect(both.matches(new Date("2026-12-04T00:00:00Z"))).toBe(true)
    expect(both.matches(new Date("2026-12-13T00:00:00Z"))).toBe(true)
    expect(new Cron("0 0 * * 7").matches(new Date("2026-12-06T00:00:00Z"))).toBe(true)
    for (const bad of ["* * * *", "60 * * * *", "*/0 * * * *", "MON * * * *"]) {
      expect(() => new Cron(bad)).toThrow(/cron/)
    }
  })
})
