import { describe, expect, test } from "vitest"
import {
  BindingNotFoundError,
  bucket,
  createEnv,
  InvalidRequestError,
  MethodNotAllowedError,
  NotModifiedError,
  ObjectNotFoundError,
  OpngwError,
  PreconditionFailedError,
  RangeNotSatisfiableError,
  SqliteError,
  TimeoutError,
  TooLargeError,
  UnavailableError,
  UnknownCallError,
  WrongKindError,
} from "../src/index.js"
import { errorFromResponse, type CallKind } from "../src/transport.js"

function answer(status: number, code?: string, headers: Record<string, string> = {}): Response {
  const body = code === undefined ? null : JSON.stringify({ error: { code, message: `m ${code}` } })
  return new Response(status === 304 ? null : body, { status, headers })
}

describe("RPC v1 error codes", () => {
  const cases: [number, string, CallKind, new (...a: never[]) => OpngwError][] = [
    [400, "invalid", {}, InvalidRequestError],
    [404, "binding_not_found", { object: true }, BindingNotFoundError],
    [404, "object_not_found", { object: true }, ObjectNotFoundError],
    [404, "unknown_call", {}, UnknownCallError],
    [405, "method_not_allowed", {}, MethodNotAllowedError],
    [409, "wrong_kind", {}, WrongKindError],
    [412, "precondition_failed", { object: true }, PreconditionFailedError],
    [413, "too_large", {}, TooLargeError],
    [416, "range_not_satisfiable", { object: true }, RangeNotSatisfiableError],
    [502, "unavailable", {}, UnavailableError],
    [504, "timeout", {}, TimeoutError],
    [408, "timeout", { sqlite: true }, TimeoutError],
    [400, "sql", { sqlite: true }, SqliteError],
    [400, "denied", { sqlite: true }, SqliteError],
  ]
  test.each(cases)("%i %s", async (status, code, kind, type) => {
    const fromBody = await errorFromResponse(answer(status, code), "c", kind)
    expect(fromBody).toBeInstanceOf(type)
    expect(fromBody).toMatchObject({ code, status })
    // A HEAD answer: the code in x-opngw-error only.
    const fromHeader = await errorFromResponse(
      new Response(null, { status, headers: { "x-opngw-error": code } }),
      "c",
      kind,
    )
    expect(fromHeader).toBeInstanceOf(type)
    expect(fromHeader.code).toBe(code)
  })

  test("a bare status maps like the Go SDK", async () => {
    expect(await errorFromResponse(answer(404), "c", { object: true })).toBeInstanceOf(
      ObjectNotFoundError,
    )
    expect(await errorFromResponse(answer(404), "c", {})).toBeInstanceOf(BindingNotFoundError)
    expect(await errorFromResponse(answer(304), "c", { object: true })).toBeInstanceOf(
      NotModifiedError,
    )
    expect(await errorFromResponse(answer(400), "c", { sqlite: true })).toMatchObject({
      code: "sql",
    })
    expect(await errorFromResponse(answer(418), "c", {})).toMatchObject({ code: "http_418" })
  })

  test("the legacy not_found code", async () => {
    const legacy = (message: string) =>
      new Response(JSON.stringify({ error: { code: "not_found", message } }), { status: 404 })
    expect(await errorFromResponse(legacy("no object x"), "c", { object: true })).toBeInstanceOf(
      ObjectNotFoundError,
    )
    expect(
      await errorFromResponse(legacy("binding x not found"), "c", { object: true }),
    ).toBeInstanceOf(BindingNotFoundError)
    expect(await errorFromResponse(legacy("no object x"), "c", {})).toBeInstanceOf(
      BindingNotFoundError,
    )
  })

  test("416 carries the object's size, 405 the allowed methods", async () => {
    const range = await errorFromResponse(
      answer(416, "range_not_satisfiable", { "content-range": "bytes */11" }),
      "c",
      { object: true },
    )
    expect(range).toBeInstanceOf(RangeNotSatisfiableError)
    expect(range).toMatchObject({ size: 11 })
    const method = await errorFromResponse(answer(405, "method_not_allowed", { allow: "GET" }), "c")
    expect(method).toBeInstanceOf(MethodNotAllowedError)
    expect(method).toMatchObject({ allow: "GET" })
  })
})

describe("bucket answers over a fake proxy", () => {
  function envWith(respond: (url: string, init?: RequestInit) => Response) {
    const calls: { url: string; init: RequestInit | undefined }[] = []
    const env = createEnv({
      vars: {
        OPNGW_BINDINGS_URL: "http://opngw-bindings",
        OPNGW_BINDINGS: '{"files":{"kind":"bucket"}}',
      },
      fetch: (url, init) => {
        calls.push({ url, init })
        return Promise.resolve(respond(url, init))
      },
    })
    return { files: bucket("files", env), calls }
  }

  test("HEAD tells a missing binding from a missing object by x-opngw-error", async () => {
    const gone = envWith(
      () => new Response(null, { status: 404, headers: { "x-opngw-error": "binding_not_found" } }),
    )
    await expect(gone.files.head("x")).rejects.toBeInstanceOf(BindingNotFoundError)
    await expect(gone.files.get("x")).rejects.toBeInstanceOf(BindingNotFoundError)
    const missing = envWith(
      () => new Response(null, { status: 404, headers: { "x-opngw-error": "object_not_found" } }),
    )
    expect(await missing.files.head("x")).toBeNull()
    // An older proxy: a bare 404 on an object call is the object.
    expect(await envWith(() => new Response(null, { status: 404 })).files.head("x")).toBeNull()
  })

  test("a 404 on PUT and DELETE is the binding", async () => {
    const legacy = envWith(() =>
      Response.json({ error: { code: "not_found", message: "no such thing" } }, { status: 404 }),
    )
    await expect(legacy.files.put("x", "y")).rejects.toBeInstanceOf(BindingNotFoundError)
    await expect(legacy.files.delete("x")).rejects.toBeInstanceOf(BindingNotFoundError)
  })

  test("a 304 answer becomes the object without a body, from a HEAD", async () => {
    const { files, calls } = envWith((_url, init) =>
      init?.method === "HEAD"
        ? new Response(null, {
            status: 200,
            headers: { etag: '"abc"', "content-length": "5", "content-type": "text/plain" },
          })
        : new Response(null, { status: 304, headers: { etag: '"abc"' } }),
    )
    const obj = await files.get("k", { onlyIf: { etagDoesNotMatch: "abc" } })
    expect(obj).not.toBeNull()
    expect(obj && "body" in obj).toBe(false)
    expect(obj).toMatchObject({ size: 5, etag: "abc", httpMetadata: { contentType: "text/plain" } })
    expect(new Headers(calls[0]?.init?.headers).get("if-none-match")).toBe('"abc"')
  })
})
