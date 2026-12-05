import { afterEach, describe, expect, it } from "vitest"

import { DevClock, startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import { createEnv, vectorize } from "../src/env.js"
import { InvalidRequestError, TooLargeError, WrongKindError } from "../src/errors.js"
import { VectorizeIndex, type VectorizeBackend } from "../src/vectorize.js"
import { vectorize as workerdVectorize } from "../src/workerd.js"

const START = new Date("2026-12-05T10:00:00.000Z")
const open: DevRuntime<never>[] = []
afterEach(async () => {
  await Promise.all(open.splice(0).map((r) => r.close()))
})

async function dev(bindings: Parameters<typeof startDevRuntime<never>>[0]["bindings"]) {
  const runtime = await startDevRuntime<never>({ clock: new DevClock(START), bindings })
  open.push(runtime)
  return { runtime, env: runtime.env<Record<string, unknown>>() }
}

interface Seen {
  url: string
  method: string
  body: unknown
}

function rpc(answers: Record<string, unknown>) {
  const seen: Seen[] = []
  const fetch = (url: string, init?: RequestInit): Promise<Response> => {
    const body: unknown = typeof init?.body === "string" ? JSON.parse(init.body) : undefined
    seen.push({ url, method: init?.method ?? "GET", body })
    const op = url.split("/").pop()!
    const answer = answers[op]
    if (answer instanceof Response) return Promise.resolve(answer)
    return Promise.resolve(Response.json(answer ?? {}))
  }
  return { seen, fetch }
}

describe("vectorize binding", () => {
  it("sends Cloudflare's calls to the bindings RPC and returns Cloudflare's shapes", async () => {
    const { seen, fetch } = rpc({
      upsert: { mutationId: "7", count: 1, ids: ["a"] },
      query: {
        count: 1,
        matches: [{ id: "a", score: 0.99, namespace: "n", metadata: { g: "x" } }],
      },
      get_by_ids: { vectors: [{ id: "a", values: [1, 0], metadata: { g: "x" } }] },
      delete_by_ids: { mutationId: "8", count: 1, ids: ["a"] },
      VECTORS: {
        dimensions: 2,
        metric: "cosine",
        vectorCount: 0,
        processedUpToDatetime: 5,
        processedUpToMutation: 8,
      },
    })
    const env = createEnv({
      url: "http://opngw-bindings",
      bindings: { VECTORS: { kind: "vectorize" } },
      fetch,
    })
    const index = vectorize("VECTORS", env)
    expect(index).toBeInstanceOf(VectorizeIndex)
    expect(index.kind).toBe("vectorize")

    const mutation = await index.upsert([
      { id: "a", values: new Float32Array([1, 0]), namespace: "n", metadata: { g: "x" } },
    ])
    expect(mutation).toEqual({ mutationId: "7", count: 1, ids: ["a"] })
    expect(seen[0]).toEqual({
      url: "http://opngw-bindings/v1/vectorize/VECTORS/upsert",
      method: "POST",
      body: { vectors: [{ id: "a", values: [1, 0], namespace: "n", metadata: { g: "x" } }] },
    })

    const found = await index.query([1, 0], {
      topK: 3,
      returnMetadata: "all",
      filter: { g: { $in: ["x", "y"] } },
    })
    expect(found).toEqual({
      count: 1,
      matches: [{ id: "a", score: 0.99, namespace: "n", metadata: { g: "x" } }],
    })
    expect(seen[1]!.body).toEqual({
      vector: [1, 0],
      topK: 3,
      returnMetadata: "all",
      filter: { g: { $in: ["x", "y"] } },
    })
    await index.queryById("a", { namespace: "n" })
    expect(seen[2]!.body).toEqual({ id: "a", namespace: "n" })

    expect(await index.getByIds(["a"])).toEqual([{ id: "a", values: [1, 0], metadata: { g: "x" } }])
    expect(await index.deleteByIds(["a"])).toEqual({ mutationId: "8", count: 1, ids: ["a"] })
    expect(await index.describe()).toEqual({
      dimensions: 2,
      metric: "cosine",
      vectorCount: 0,
      processedUpToDatetime: 5,
      processedUpToMutation: 8,
    })
    expect(seen.at(-1)).toMatchObject({
      url: "http://opngw-bindings/v1/vectorize/VECTORS",
      method: "GET",
    })
  })

  it("checks Vectorize's limits before sending", async () => {
    const calls: string[] = []
    const backend: VectorizeBackend = {
      call: (op) => {
        calls.push(op)
        return Promise.resolve({})
      },
      describe: () => Promise.resolve({}),
    }
    const index = new VectorizeIndex("v", backend)
    const many = Array.from({ length: 1001 }, (_, i) => ({ id: String(i), values: [1] }))
    await expect(index.insert(many)).rejects.toBeInstanceOf(TooLargeError)
    await expect(
      index.getByIds(Array.from({ length: 1001 }, (_, i) => String(i))),
    ).rejects.toBeInstanceOf(TooLargeError)
    for (const bad of [
      () => index.insert([{ id: "", values: [1] }]),
      () => index.insert([{ id: "x".repeat(65), values: [1] }]),
      () => index.insert([{ id: "a", values: [] }]),
      () => index.insert([{ id: "a", values: new Array(1537).fill(0) }]),
      () => index.insert([{ id: "a", values: [Number.NaN] }]),
      () => index.insert([{ id: "a", values: [1], namespace: "n".repeat(65) }]),
      () => index.insert([{ id: "a", values: [1], metadata: { big: "x".repeat(10 << 10) } }]),
      () => index.query([1], { topK: 0 }),
      () => index.query([1], { topK: 101 }),
      () => index.query([1], { topK: 51, returnValues: true }),
      () => index.query([1], { topK: 51, returnMetadata: "all" }),
      () => index.query([1], { filter: {} }),
      () => index.queryById(""),
    ]) {
      await expect(bad()).rejects.toBeInstanceOf(InvalidRequestError)
    }
    expect(calls).toEqual([])
    await index.query([1], { topK: 100, returnMetadata: "indexed" })
    expect(calls).toEqual(["query"])
  })

  it("is a binding of its own kind", () => {
    const env = createEnv({
      url: "http://x",
      bindings: { v: { kind: "vectorize" }, kv: { kind: "kv" } },
    })
    expect(() => vectorize("kv", env)).toThrow(WrongKindError)
  })

  it("is the isolate binding of kind vectorize", async () => {
    const { seen, fetch } = rpc({ query: { count: 0, matches: [] } })
    const index = workerdVectorize({ name: "VECTORS", rpc: { fetch } })
    expect(await index.query([1, 2])).toEqual({ count: 0, matches: [] })
    expect(seen[0]!.url).toMatch(/\/v1\/vectorize\/VECTORS\/query$/)
  })
})

describe("dev runtime vector indexes", () => {
  it("searches like the proxy: scores, filters, namespaces, limits", async () => {
    const { env, runtime } = await dev({
      movies: { kind: "vectorize", metadataIndexes: { genre: "string" } },
      dots: { kind: "vectorize", metric: "dot-product", dimensions: 2 },
    })
    expect(JSON.parse(runtime.bindingsJson())).toMatchObject({
      movies: { kind: "vectorize", dimensions: null, metric: "cosine" },
      dots: { kind: "vectorize", dimensions: 2, metric: "dot-product" },
    })
    const movies = env.movies as VectorizeIndex
    expect(await movies.describe()).toMatchObject({ dimensions: 0, vectorCount: 0 })
    const written = await movies.insert([
      { id: "a", values: [1, 0, 0], metadata: { genre: "drama", year: 1999 } },
      {
        id: "b",
        values: [0.9, 0.1, 0],
        namespace: "x",
        metadata: { genre: "comedy", year: 2005, nested: { k: 1 } },
      },
      { id: "c", values: [0, 1, 0], metadata: { genre: "drama".padEnd(80, "!"), year: 2010 } },
      { id: "d", values: [0, 0, 1] },
    ])
    expect(written).toEqual({ mutationId: "1", count: 4, ids: ["a", "b", "c", "d"] })
    expect((await movies.insert([{ id: "a", values: [0, 0, 1] }])).count).toBe(0)
    await expect(movies.insert([{ id: "z", values: [1, 2] }])).rejects.toBeInstanceOf(
      InvalidRequestError,
    )

    const top = await movies.query([1, 0, 0], { topK: 2, returnValues: true })
    expect(top.matches.map((m) => m.id)).toEqual(["a", "b"])
    expect(top.matches[0]!.score).toBeCloseTo(1, 6)
    expect(top.matches[0]!.values).toEqual([1, 0, 0])
    expect(top.matches[1]!.namespace).toBe("x")

    const drama = await movies.query([1, 0, 0], {
      topK: 1,
      filter: { year: { $gt: 2000 }, genre: { $gte: "drama", $lt: "dramb" } },
      returnMetadata: "indexed",
    })
    expect(drama.matches.map((m) => m.id)).toEqual(["c"])
    expect(drama.matches[0]!.metadata).toEqual({ genre: "drama".padEnd(64, "!") })
    const notDrama = await movies.query([1, 0, 0], { filter: { genre: { $nin: ["drama"] } } })
    expect(notDrama.matches.map((m) => m.id)).toEqual(["b", "c", "d"])
    expect(
      (await movies.query([1, 0, 0], { filter: { "nested.k": 1 } })).matches.map((m) => m.id),
    ).toEqual(["b"])
    expect((await movies.query([1, 0, 0], { namespace: "x" })).count).toBe(1)
    expect((await movies.queryById("c", { topK: 1 })).matches[0]!.id).toBe("c")
    expect((await movies.queryById("nope")).count).toBe(0)
    await expect(
      movies.query([1, 0, 0], { filter: { genre: { $eq: "a", $ne: "b" } } }),
    ).rejects.toBeInstanceOf(InvalidRequestError)

    await movies.upsert([{ id: "a", values: [0, 0, 1], namespace: "y" }])
    expect(await movies.getByIds(["a", "nope", "c", "a"])).toEqual([
      { id: "a", values: [0, 0, 1], namespace: "y" },
      { id: "c", values: [0, 1, 0], metadata: { genre: "drama".padEnd(80, "!"), year: 2010 } },
    ])
    expect(await movies.deleteByIds(["a", "nope"])).toEqual({
      mutationId: "4",
      count: 1,
      ids: ["a"],
    })
    expect(await movies.describe()).toEqual({
      dimensions: 3,
      metric: "cosine",
      vectorCount: 3,
      processedUpToDatetime: START.getTime(),
      processedUpToMutation: 4,
    })

    const dots = env.dots as VectorizeIndex
    await dots.upsert([
      { id: "p", values: [1, 0] },
      { id: "q", values: [0, 3] },
    ])
    const best = await dots.query([0, 2], { topK: 1 })
    expect(best.matches[0]).toEqual({ id: "q", score: -6 })
  })
})
