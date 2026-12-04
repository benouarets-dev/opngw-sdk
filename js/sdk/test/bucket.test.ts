import { afterAll, beforeAll, describe, expect, test } from "vitest"
import {
  bucket,
  BindingNotFoundError,
  createEnv,
  InvalidRequestError,
  RangeNotSatisfiableError,
  TooLargeError,
  type BucketBinding,
  type Env,
} from "../src/index.js"
import { startMockBindingsServer, type MockBindingsServer } from "../src/testing/index.js"

let server: MockBindingsServer
beforeAll(async () => {
  server = await startMockBindingsServer({ files: { kind: "bucket" }, other: { kind: "bucket" } })
})
afterAll(() => server.close())

const variants: [string, () => Env][] = [
  [
    "bindings RPC",
    () =>
      createEnv({ vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson } }),
  ],
  ["memory", () => createEnv({ vars: {}, bindings: { files: { kind: "bucket", memory: true } } })],
]

describe.each(variants)("bucket binding over %s", (_label, makeEnv) => {
  let files: BucketBinding
  beforeAll(() => {
    files = bucket("files", makeEnv())
  })

  test("put, get, head and delete", async () => {
    const put = await files.put("receipts/a b/1.txt", "hello world", {
      httpMetadata: { contentType: "text/plain" },
      customMetadata: { owner: "ada" },
    })
    expect(put).toMatchObject({ key: "receipts/a b/1.txt", size: 11 })
    expect(put.etag).not.toBe("")

    const got = await files.get("receipts/a b/1.txt")
    expect(got).not.toBeNull()
    expect(got?.size).toBe(11)
    expect(got?.httpMetadata.contentType).toBe("text/plain")
    expect(got?.customMetadata).toEqual({ owner: "ada" })
    expect(got?.etag).toBe(put.etag)
    expect(await got?.text()).toBe("hello world")

    const head = await files.head("receipts/a b/1.txt")
    expect(head?.size).toBe(11)
    expect(await files.head("missing")).toBeNull()
    expect(await files.get("missing")).toBeNull()

    await files.delete("receipts/a b/1.txt")
    await files.delete(["receipts/a b/1.txt", "never-existed"])
    expect(await files.get("receipts/a b/1.txt")).toBeNull()
  })

  test("ranges", async () => {
    await files.put("range.bin", new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]))
    const part = await files.get("range.bin", { range: { offset: 2, length: 3 } })
    expect(part?.range).toEqual({ offset: 2, length: 3 })
    expect(part?.size).toBe(10)
    expect(await part?.bytes()).toEqual(new Uint8Array([2, 3, 4]))
    const tail = await files.get("range.bin", { range: { suffix: 2 } })
    expect(await tail?.bytes()).toEqual(new Uint8Array([8, 9]))
  })

  test("an unsatisfiable range throws with the object's size", async () => {
    await files.put("short.bin", new Uint8Array(10))
    const err = await files
      .get("short.bin", { range: { offset: 50, length: 5 } })
      .catch((e: unknown) => e)
    expect(err).toBeInstanceOf(RangeNotSatisfiableError)
    expect(err).toMatchObject({ code: "range_not_satisfiable", status: 416, size: 10 })
    await expect(files.get("short.bin", { range: { offset: -1 } })).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
    await expect(files.get("short.bin", { range: { suffix: 0 } })).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
  })

  test("onlyIf: entity tag conditions like R2", async () => {
    const put = await files.put("cond.txt", "v1", { httpMetadata: { contentType: "text/plain" } })
    const hit = await files.get("cond.txt", { onlyIf: { etagMatches: put.etag } })
    expect(hit && "body" in hit && (await hit.text())).toBe("v1")
    expect(await files.get("cond.txt", { onlyIf: { etagMatches: put.httpEtag } })).toHaveProperty(
      "body",
    )
    // A condition that does not hold: the object without a body, with its metadata.
    const miss = await files.get("cond.txt", { onlyIf: { etagMatches: "other" } })
    expect(miss).not.toBeNull()
    expect(miss && "body" in miss).toBe(false)
    expect(miss).toMatchObject({ key: "cond.txt", size: 2, etag: put.etag })
    expect(miss?.httpMetadata.contentType).toBe("text/plain")
    const same = await files.get("cond.txt", { onlyIf: { etagDoesNotMatch: put.etag } })
    expect(same && "body" in same).toBe(false)
    expect(same?.etag).toBe(put.etag)
    const changed = await files.get("cond.txt", { onlyIf: { etagDoesNotMatch: "old" } })
    expect(changed && "body" in changed).toBe(true)
    const viaHeaders = await files.get("cond.txt", {
      onlyIf: new Headers({ "if-none-match": put.httpEtag }),
    })
    expect(viaHeaders && "body" in viaHeaders).toBe(false)
    expect(await files.get("missing", { onlyIf: { etagMatches: "x" } })).toBeNull()
    await expect(
      files.get("cond.txt", { onlyIf: { uploadedAfter: new Date("nonsense") } }),
    ).rejects.toBeInstanceOf(InvalidRequestError)
  })

  test("onlyIf: upload dates like R2, to the second", async () => {
    const put = await files.put("dated.txt", "v1")
    const uploaded = (await files.head("dated.txt"))!.uploaded
    const second = Math.floor(uploaded.getTime() / 1000) * 1000
    const body = async (onlyIf: Parameters<BucketBinding["get"]>[1]) => {
      const o = await files.get("dated.txt", onlyIf)
      return o !== null && "body" in o
    }
    expect(await body({ onlyIf: { uploadedBefore: new Date(second + 999) } })).toBe(true)
    expect(await body({ onlyIf: { uploadedBefore: new Date(second - 1000) } })).toBe(false)
    expect(await body({ onlyIf: { uploadedAfter: new Date(second - 1000) } })).toBe(true)
    expect(await body({ onlyIf: { uploadedAfter: new Date(second) } })).toBe(false)
    // An entity tag condition takes precedence over the date of its side.
    expect(
      await body({ onlyIf: { etagMatches: put.etag, uploadedBefore: new Date(second - 1000) } }),
    ).toBe(true)
    const headers = new Headers({ "if-modified-since": new Date(second).toUTCString() })
    expect(await body({ onlyIf: headers })).toBe(false)
  })

  test("put with onlyIf: null when a condition does not hold, nothing stored", async () => {
    const first = await files.put("p.txt", "v1", { onlyIf: { etagDoesNotMatch: "*" } })
    expect(first?.size).toBe(2)
    const etag = first!.etag
    const at = Math.floor((await files.head("p.txt"))!.uploaded.getTime() / 1000) * 1000
    for (const onlyIf of [
      { etagDoesNotMatch: "*" },
      { etagMatches: "other" },
      { etagDoesNotMatch: etag },
      { uploadedBefore: new Date(at - 1000) },
      { uploadedAfter: new Date(at) },
    ]) {
      expect(await files.put("p.txt", "v2", { onlyIf })).toBeNull()
    }
    expect(await (await files.get("p.txt"))?.text()).toBe("v1")
    expect(await files.put("none.txt", "x", { onlyIf: { etagMatches: "*" } })).toBeNull()
    expect(await files.put("none.txt", "x", { onlyIf: { uploadedBefore: new Date() } })).toBeNull()
    expect(await files.head("none.txt")).toBeNull()
    const second = await files.put("p.txt", "v2", {
      onlyIf: new Headers({ "if-match": `"${etag}"` }),
    })
    expect(second).not.toBeNull()
    expect(await (await files.get("p.txt"))?.text()).toBe("v2")
    // A stream body too.
    const stream = new ReadableStream<Uint8Array>({
      start(c) {
        c.enqueue(new TextEncoder().encode("v3"))
        c.close()
      },
    })
    expect(await files.put("p.txt", stream, { onlyIf: { etagMatches: etag } })).toBeNull()
  })

  test("HTTP and custom metadata", async () => {
    const httpMetadata = {
      contentType: "text/html",
      contentLanguage: "de",
      contentDisposition: 'attachment; filename="a.html"',
      cacheControl: "max-age=60",
    }
    const put = await files.put("meta.html", "<p>", {
      httpMetadata,
      customMetadata: { Owner: "ada", "x-Trace": "1 2" },
    })
    expect(put.customMetadata).toEqual({ owner: "ada", "x-trace": "1 2" })
    const head = await files.head("meta.html")
    expect(head?.httpMetadata).toEqual(httpMetadata)
    expect(head?.customMetadata).toEqual({ owner: "ada", "x-trace": "1 2" })
    const headers = new Headers()
    head?.writeHttpMetadata(headers)
    expect(headers.get("content-language")).toBe("de")
    expect(headers.get("etag")).toBe(head?.httpEtag)
    // Headers as httpMetadata, like R2.
    await files.put("meta2.txt", "x", { httpMetadata: new Headers({ "content-type": "a/b" }) })
    expect((await files.head("meta2.txt"))?.httpMetadata).toEqual({ contentType: "a/b" })

    const big = { a: "x".repeat(1024), b: "y".repeat(1023) }
    await expect(files.put("m", "x", { customMetadata: big })).rejects.toBeInstanceOf(TooLargeError)
    await files.put("m", "x", { customMetadata: { a: "x".repeat(1024), b: "y".repeat(1022) } })
    const bad: Record<string, string>[] = [
      { "a b": "x" },
      { a: "ü" },
      { a: " x" },
      { A: "1", a: "2" },
    ]
    for (const customMetadata of bad) {
      await expect(files.put("m", "x", { customMetadata })).rejects.toBeInstanceOf(
        InvalidRequestError,
      )
    }
  })

  test("keys: UTF-8, dot segments, limits", async () => {
    for (const key of ["a/./b", "../up", "x/..", "ü/ß 1!*'()~", "/lead", "trail/", "a//b"]) {
      await files.put(key, key)
      expect(await (await files.get(key))?.text()).toBe(key)
    }
    const listed = (await files.list({ prefix: "a/" })).objects.map((o) => o.key)
    expect(listed).toContain("a/./b")
    for (const key of [".", "..", "", "k".repeat(1025), "\uD800x"]) {
      await expect(files.get(key)).rejects.toBeInstanceOf(InvalidRequestError)
    }
    await files.put("k".repeat(1024), "max")
    await files.put("é".repeat(512), "max in bytes")
    await expect(files.put("é".repeat(513), "x")).rejects.toBeInstanceOf(InvalidRequestError)
  })

  test("streamed bodies in both directions", async () => {
    const chunk = new Uint8Array(64 * 1024).fill(7)
    const chunks = 32
    let sent = 0
    const stream = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (sent++ < chunks) controller.enqueue(chunk)
        else controller.close()
      },
    })
    const put = await files.put("big.bin", stream, {
      httpMetadata: { contentType: "application/octet-stream" },
    })
    expect(put.size).toBe(chunks * chunk.length)
    const got = await files.get("big.bin")
    let received = 0
    for await (const part of got!.body) received += part.length
    expect(received).toBe(chunks * chunk.length)
  })

  test("list with prefix, delimiter and cursor", async () => {
    for (const k of ["l/a.txt", "l/b.txt", "l/c/d.txt", "l/c/e.txt", "l/f.txt"])
      await files.put(k, k)
    const top = await files.list({ prefix: "l/", delimiter: "/" })
    expect(top.objects.map((o) => o.key)).toEqual(["l/a.txt", "l/b.txt", "l/f.txt"])
    expect(top.delimitedPrefixes).toEqual(["l/c/"])
    expect(top.truncated).toBe(false)

    const keys: string[] = []
    let cursor: string | undefined
    do {
      const page = await files.list({ prefix: "l/", limit: 2, ...(cursor ? { cursor } : {}) })
      keys.push(...page.objects.map((o) => o.key))
      cursor = page.truncated ? page.cursor : undefined
    } while (cursor)
    expect(keys).toEqual(["l/a.txt", "l/b.txt", "l/c/d.txt", "l/c/e.txt", "l/f.txt"])
    const all: string[] = []
    for await (const o of files.listAll({ prefix: "l/", limit: 2 })) all.push(o.key)
    expect(all).toEqual(keys)
    await expect(files.list({ limit: 0 })).rejects.toBeInstanceOf(InvalidRequestError)
  })
})

test("a missing bucket binding is not a missing object", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: server.url },
    bindings: { gone: { kind: "bucket" } },
  })
  const gone = bucket("gone", e)
  await expect(gone.get("x")).rejects.toBeInstanceOf(BindingNotFoundError)
  await expect(gone.head("x")).rejects.toBeInstanceOf(BindingNotFoundError)
  await expect(gone.put("x", "y")).rejects.toBeInstanceOf(BindingNotFoundError)
  await expect(gone.list()).rejects.toBeInstanceOf(BindingNotFoundError)
})

test("conditions and dot segments on the wire", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
  })
  const other = bucket("other", e)
  await other.put("w.txt", "x")
  await other.get("w.txt", { onlyIf: { etagMatches: "abc", etagDoesNotMatch: "*" } })
  const sent = server.requests.findLast((r) => r.headers["if-match"] === `"abc"`)
  expect(sent?.headers).toMatchObject({ "if-match": '"abc"', "if-none-match": "*" })
  const when = new Date(Date.UTC(2026, 11, 3, 10, 0, 0, 250))
  await other.get("w.txt", { onlyIf: { uploadedBefore: when, uploadedAfter: when } })
  // The condition fails (the object is newer), so a HEAD follows the GET.
  expect(server.requests.findLast((r) => r.method === "GET")?.headers).toMatchObject({
    "if-unmodified-since": "Thu, 03 Dec 2026 10:00:00 GMT",
    "if-modified-since": "Thu, 03 Dec 2026 10:00:00 GMT",
  })
  await other.put("w.txt", "y", { onlyIf: { etagMatches: "e", uploadedAfter: when } })
  expect(server.requests.at(-1)).toMatchObject({
    method: "PUT",
    headers: { "if-match": '"e"', "if-modified-since": "Thu, 03 Dec 2026 10:00:00 GMT" },
  })
  await other.put("a/../b", "x")
  expect(server.requests.at(-1)?.path).toBe("/v1/buckets/other/objects/a%2F..%2Fb")
  await other.put("(1)!*", "x")
  expect(server.requests.at(-1)?.path).toBe("/v1/buckets/other/objects/%281%29%21%2A")
})

test("keys are percent-encoded per segment", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
  })
  await bucket("other", e).put("a b/ü?#.txt", "x")
  expect(server.requests.at(-1)?.path).toBe("/v1/buckets/other/objects/a%20b/%C3%BC%3F%23.txt")
  expect(await (await bucket("other", e).get("a b/ü?#.txt"))?.text()).toBe("x")
})
