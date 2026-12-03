import { afterAll, beforeAll, describe, expect, test } from "vitest"
import {
  bucket,
  BindingNotFoundError,
  createEnv,
  InvalidRequestError,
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
    await expect(files.list({ limit: 0 })).rejects.toBeInstanceOf(InvalidRequestError)
  })
})

test("a missing bucket binding is not a missing object", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: server.url },
    bindings: { gone: { kind: "bucket" } },
  })
  await expect(bucket("gone", e).get("x")).rejects.toBeInstanceOf(BindingNotFoundError)
})

test("keys are percent-encoded per segment", async () => {
  const e = createEnv({
    vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
  })
  await bucket("other", e).put("a b/ü?#.txt", "x")
  expect(server.requests.at(-1)?.path).toBe("/v1/buckets/other/objects/a%20b/%C3%BC%3F%23.txt")
  expect(await (await bucket("other", e).get("a b/ü?#.txt"))?.text()).toBe("x")
})
