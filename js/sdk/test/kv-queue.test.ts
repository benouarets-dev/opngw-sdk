import { describe, expect, it } from "vitest"
import { createEnv, kv, queue } from "../src/env.js"
import { FullError, InvalidRequestError, TooLargeError, WrongKindError } from "../src/errors.js"
import { handleOpngw } from "../src/invocations.js"
import { KvNamespace, memoryKvBackend } from "../src/kv.js"
import { memoryQueueBackend, messageBatch, QueueBinding } from "../src/queue.js"
import { kv as workerdKv, queue as workerdQueue, type WrappedEnv } from "../src/workerd.js"

interface Seen {
  url: string
  method: string
  headers: Headers
  body: Uint8Array | null
}

function recorder(answer: (seen: Seen) => Response) {
  const seen: Seen[] = []
  const fetch = async (input: string, init?: RequestInit) => {
    const body = init?.body ? new Uint8Array(await new Response(init.body).arrayBuffer()) : null
    const entry = {
      url: input,
      method: init?.method ?? "GET",
      headers: new Headers(init?.headers),
      body,
    }
    seen.push(entry)
    return answer(entry)
  }
  return { seen, fetch }
}

const vars = {
  OPNGW_BINDINGS_URL: "http://opngw-bindings",
  OPNGW_BINDINGS: '{"config":{"kind":"kv"},"jobs":{"kind":"queue"},"cache":{"kind":"sqlite"}}',
}

describe("KV over the bindings RPC", () => {
  it("gets values with metadata, types and cacheTtl", async () => {
    const { seen, fetch } = recorder(
      () =>
        new Response('{"a":1}', {
          headers: {
            "x-opngw-kv-metadata": encodeURIComponent('{"plan":"proé"}'),
            "x-opngw-kv-expiration": "1900000000",
          },
        }),
    )
    const config = kv("config", createEnv({ vars, fetch }))
    expect(await config.get("user/1 ä", { type: "json", cacheTtl: 60 })).toEqual({ a: 1 })
    expect(seen[0]?.url).toBe(
      "http://opngw-bindings/v1/kv/config/values/user%2F1%20%C3%A4?cache_ttl=60",
    )
    const { value, metadata } = await config.getWithMetadata<{ plan: string }>("k")
    expect(value).toBe('{"a":1}')
    expect(metadata).toEqual({ plan: "proé" })
    const buffer = await config.get("k", "arrayBuffer")
    expect(new TextDecoder().decode(buffer ?? new ArrayBuffer(0))).toBe('{"a":1}')
    await expect(config.get("k", { cacheTtl: 5 })).rejects.toBeInstanceOf(InvalidRequestError)
  })

  it("returns null for a missing key and throws for a missing binding", async () => {
    const { fetch } = recorder(({ url }) =>
      url.includes("/config/")
        ? Response.json(
            { error: { code: "key_not_found", message: "no such key" } },
            { status: 404, headers: { "x-opngw-error": "key_not_found" } },
          )
        : Response.json(
            { error: { code: "binding_not_found", message: "no binding" } },
            { status: 404 },
          ),
    )
    const env = createEnv({
      vars: { ...vars, OPNGW_BINDINGS: '{"config":{"kind":"kv"},"other":{"kind":"kv"}}' },
      fetch,
    })
    expect(await kv("config", env).get("nothing")).toBeNull()
    expect(await kv("config", env).getWithMetadata("nothing")).toEqual({
      value: null,
      metadata: null,
      cacheStatus: null,
    })
    await expect(kv("other", env).get("x")).rejects.toMatchObject({ code: "binding_not_found" })
  })

  it("puts with expiration and metadata, deletes and lists", async () => {
    const { seen, fetch } = recorder(({ url, method }) => {
      if (method === "GET") {
        return Response.json(
          url.includes("cursor")
            ? { keys: [{ name: "b" }], list_complete: true, cursor: null }
            : { keys: [{ name: "a", metadata: { x: 1 } }], list_complete: false, cursor: "YQ" },
        )
      }
      return new Response(null, { status: 204 })
    })
    const config = kv("config", createEnv({ vars, fetch }))
    await config.put("k", new Uint8Array([0, 255]), { expirationTtl: 3600, metadata: { v: 2 } })
    expect(seen[0]?.method).toBe("PUT")
    expect(seen[0]?.url).toBe("http://opngw-bindings/v1/kv/config/values/k?expiration_ttl=3600")
    expect(seen[0]?.headers.get("x-opngw-kv-metadata")).toBe(encodeURIComponent('{"v":2}'))
    expect([...(seen[0]?.body ?? [])]).toEqual([0, 255])
    await config.delete("k")
    expect(seen[1]?.method).toBe("DELETE")
    const page = await config.list({ prefix: "a", limit: 1 })
    expect(seen[2]?.url).toBe("http://opngw-bindings/v1/kv/config/keys?prefix=a&limit=1")
    expect(page).toEqual({
      keys: [{ name: "a", metadata: { x: 1 } }],
      list_complete: false,
      cursor: "YQ",
      cacheStatus: null,
    })
    if (page.list_complete) throw new Error("unreachable")
    const next = await config.list({ cursor: page.cursor })
    expect(next).toEqual({ keys: [{ name: "b" }], list_complete: true, cacheStatus: null })
    await expect(config.put("k", "x".repeat((2 << 20) + 1))).rejects.toBeInstanceOf(TooLargeError)
    await expect(config.put("k", "v", { metadata: "m".repeat(1100) })).rejects.toBeInstanceOf(
      TooLargeError,
    )
    await expect(config.put("x".repeat(513), "v")).rejects.toBeInstanceOf(TooLargeError)
  })

  it("maps 507 full", async () => {
    const { fetch } = recorder(() =>
      Response.json({ error: { code: "full", message: "full" } }, { status: 507 }),
    )
    await expect(kv("config", createEnv({ vars, fetch })).put("k", "v")).rejects.toBeInstanceOf(
      FullError,
    )
  })

  it("refuses another kind", () => {
    expect(() => kv("cache", createEnv({ vars }))).toThrow(WrongKindError)
  })

  it("keeps values in memory like the proxy", async () => {
    let now = 1_000_000_000_000
    const config = new KvNamespace(
      "config",
      memoryKvBackend(() => now),
    )
    await config.put("user/2", "b")
    await config.put("user/1", "a", { metadata: { n: 1 }, expirationTtl: 60 })
    await config.put("team/1", "t")
    expect(await config.get(["user/1", "nope"])).toEqual(
      new Map([
        ["user/1", "a"],
        ["nope", null],
      ]),
    )
    const first = await config.list({ prefix: "user/", limit: 1 })
    expect(first.keys).toEqual([{ name: "user/1", metadata: { n: 1 }, expiration: 1_000_000_060 }])
    if (first.list_complete) throw new Error("unreachable")
    const rest = await config.list({ prefix: "user/", cursor: first.cursor })
    expect(rest).toEqual({ keys: [{ name: "user/2" }], list_complete: true, cacheStatus: null })
    now += 61_000
    expect(await config.get("user/1")).toBeNull()
    await expect(config.put("x", "v", { expirationTtl: 10 })).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
  })
})

describe("queues over the bindings RPC", () => {
  it("sends messages with content types and delays", async () => {
    const { seen, fetch } = recorder(() => Response.json({ ids: ["1", "2", "3"] }))
    const jobs = queue("jobs", createEnv({ vars, fetch }))
    await jobs.send({ order: 7 })
    await jobs.sendBatch(
      [
        { body: "text", contentType: "text" },
        { body: new Uint8Array([1, 2]), delaySeconds: 5 },
        { body: ["x"], contentType: "v8" },
      ],
      { delaySeconds: 60 },
    )
    expect(seen[0]?.url).toBe("http://opngw-bindings/v1/queue/jobs/messages")
    expect(JSON.parse(new TextDecoder().decode(seen[0]?.body ?? undefined))).toEqual({
      messages: [{ body: { order: 7 }, content_type: "json" }],
    })
    expect(JSON.parse(new TextDecoder().decode(seen[1]?.body ?? undefined))).toEqual({
      messages: [
        { body: "text", content_type: "text", delay_seconds: 60 },
        { body: "AQI=", content_type: "bytes", delay_seconds: 5 },
        { body: ["x"], content_type: "json", delay_seconds: 60 },
      ],
    })
    await expect(jobs.send("x".repeat(140_000))).rejects.toBeInstanceOf(TooLargeError)
    await expect(jobs.send(1, { delaySeconds: 50_000 })).rejects.toBeInstanceOf(InvalidRequestError)
    await expect(
      jobs.sendBatch(Array.from({ length: 101 }, (_, i) => ({ body: i }))),
    ).rejects.toBeInstanceOf(TooLargeError)
    await expect(
      jobs.sendBatch(Array.from({ length: 3 }, () => ({ body: "y".repeat(100_000) }))),
    ).rejects.toBeInstanceOf(TooLargeError)
  })

  it("pulls and acknowledges", async () => {
    const { seen, fetch } = recorder(({ url }) =>
      url.endsWith("/pull")
        ? Response.json({
            messages: [
              {
                id: "m1",
                lease_id: "l.m1",
                timestamp: 1_700_000_000_000,
                attempts: 1,
                content_type: "bytes",
                body: "AAE=",
              },
            ],
          })
        : Response.json({ acked: 1, retried: 1 }),
    )
    const jobs = queue("jobs", createEnv({ vars, fetch }))
    const [message] = await jobs.pull({ batchSize: 5, visibilityTimeoutMs: 1000 })
    expect(JSON.parse(new TextDecoder().decode(seen[0]?.body ?? undefined))).toEqual({
      batch_size: 5,
      visibility_timeout_ms: 1000,
    })
    expect(message?.timestamp.getTime()).toBe(1_700_000_000_000)
    expect([...new Uint8Array(message?.body as ArrayBuffer)]).toEqual([0, 1])
    expect(
      await jobs.ack({ acks: ["l.m1"], retries: [{ leaseId: "l.m2", delaySeconds: 3 }] }),
    ).toEqual({
      acked: 1,
      retried: 1,
    })
    expect(JSON.parse(new TextDecoder().decode(seen[1]?.body ?? undefined))).toEqual({
      acks: ["l.m1"],
      retries: [{ lease_id: "l.m2", delay_seconds: 3 }],
    })
  })

  it("keeps messages in memory with leases", async () => {
    let now = 0
    const jobs = new QueueBinding(
      "jobs",
      memoryQueueBackend(() => now),
    )
    await jobs.sendBatch([{ body: 1 }, { body: 2 }, { body: 3, delaySeconds: 10 }])
    const first = await jobs.pull({ visibilityTimeoutMs: 100 })
    expect(first.map((m) => m.body)).toEqual([1, 2])
    expect(await jobs.pull()).toEqual([])
    now = 200
    const again = await jobs.pull()
    expect(again.map((m) => [m.body, m.attempts])).toEqual([
      [1, 2],
      [2, 2],
    ])
    expect(
      await jobs.ack({
        acks: [again[0]?.leaseId ?? ""],
        retries: [{ leaseId: again[1]?.leaseId ?? "" }],
      }),
    ).toEqual({ acked: 1, retried: 1 })
    expect(await jobs.ack([first[0]?.leaseId ?? ""])).toEqual({ acked: 0, retried: 0 })
    now = 10_000
    expect((await jobs.pull()).map((m) => m.body)).toEqual([2, 3])
  })
})

describe("queue consumers", () => {
  const TOKEN = "t0ken"
  const call = (body: unknown) =>
    new Request("http://worker:8080/.opngw/v1/queue", {
      method: "POST",
      headers: { authorization: `Bearer ${TOKEN}`, "content-type": "application/json" },
      body: JSON.stringify(body),
    })
  const batch = {
    version: 1,
    queue: "jobs",
    messages: [
      { id: "a", timestamp: 1, attempts: 1, content_type: "json", body: { n: 1 } },
      { id: "b", timestamp: 2, attempts: 3, content_type: "text", body: "later" },
      { id: "c", timestamp: 3, attempts: 1, content_type: "bytes", body: "AAE=" },
    ],
  }

  it("answers with the decisions; undecided messages are acknowledged", async () => {
    const seen: unknown[] = []
    const answer = await handleOpngw(call(batch), {
      token: TOKEN,
      env: {},
      queue(b) {
        expect(b.queue).toBe("jobs")
        for (const m of b.messages) {
          seen.push(m.body instanceof ArrayBuffer ? [...new Uint8Array(m.body)] : m.body)
          if (m.body === "later") m.retry({ delaySeconds: 30 })
        }
      },
    })
    expect(answer?.status).toBe(200)
    expect(await answer?.json()).toEqual({
      ack: ["a", "c"],
      retry: [{ id: "b", delay_seconds: 30 }],
    })
    expect(seen).toEqual([{ n: 1 }, "later", [0, 1]])
  })

  it("retries what was not acknowledged when the handler throws", async () => {
    const answer = await handleOpngw(call(batch), {
      token: TOKEN,
      env: {},
      queue(b) {
        b.messages[0]?.ack()
        b.retryAll()
        throw new Error("down")
      },
    })
    expect(await answer?.json()).toEqual({
      ack: ["a"],
      retry: [{ id: "b" }, { id: "c" }],
      error: "down",
    })
  })

  it("refuses without a handler or token", async () => {
    expect((await handleOpngw(call(batch), { token: TOKEN, env: {} }))?.status).toBe(501)
    expect((await handleOpngw(call(batch), { token: "other", env: {} }))?.status).toBe(401)
  })

  it("builds batches like Cloudflare's", () => {
    const { batch: b, answer } = messageBatch({ queue: "q", messages: [{ id: "x", body: 1 }] })
    b.ackAll()
    b.messages[0]?.retry()
    expect(answer(false)).toEqual({ ack: ["x"], retry: [] })
  })
})

describe("isolates", () => {
  it("builds env.<kv> and env.<queue> over the bindings socket", async () => {
    const urls: string[] = []
    const wrapped = (name: string): WrappedEnv => ({
      name,
      rpc: {
        fetch: (input: string) => {
          urls.push(input)
          return Promise.resolve(
            input.includes("/queue/") ? Response.json({ ids: ["1"] }) : new Response("v"),
          )
        },
      },
    })
    expect(await workerdKv(wrapped("config")).get("k")).toBe("v")
    await workerdQueue(wrapped("jobs")).send("x")
    expect(urls).toEqual([
      "http://opngw-bindings/v1/kv/config/values/k",
      "http://opngw-bindings/v1/queue/jobs/messages",
    ])
  })
})
