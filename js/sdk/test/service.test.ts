import { createServer, type Server } from "node:http"
import type { AddressInfo } from "node:net"
import { afterEach, describe, expect, it } from "vitest"
import { createEnv, service } from "../src/env.js"
import { BindingNotFoundError, UnavailableError, WrongKindError } from "../src/errors.js"
import { ServiceBinding } from "../src/service.js"
import { service as workerdService, type WrappedEnv } from "../src/workerd.js"

interface Seen {
  url: string
  method: string
  headers: Headers
  body: string | null
  redirect: RequestRedirect | undefined
}

function recorder(answer: () => Response = () => new Response("ok")) {
  const seen: Seen[] = []
  const fetch = async (input: string, init?: RequestInit) => {
    const body = init?.body ? await new Response(init.body).text() : null
    seen.push({
      url: input,
      method: init?.method ?? "GET",
      headers: new Headers(init?.headers),
      body,
      redirect: init?.redirect,
    })
    return answer()
  }
  return { seen, fetch }
}

describe("service bindings", () => {
  it("sends the request's path, query, method, headers and body through the RPC", async () => {
    const { seen, fetch } = recorder(() => new Response("charged", { status: 201 }))
    const env = createEnv({
      vars: {
        OPNGW_BINDINGS_URL: "http://opngw-bindings",
        OPNGW_BINDINGS: '{"payments":{"kind":"service"}}',
      },
      fetch,
    })
    const payments = service("payments", env)
    expect(payments.kind).toBe("service")
    const answer = await payments.fetch("http://anything.example/charges/7?currency=EUR", {
      method: "POST",
      headers: { "content-type": "application/json", "x-request-id": "r1" },
      body: JSON.stringify({ amount: 7 }),
    })
    expect(answer.status).toBe(201)
    expect(await answer.text()).toBe("charged")
    expect(seen[0]).toMatchObject({
      url: "http://opngw-bindings/v1/service/payments/charges/7?currency=EUR",
      method: "POST",
      body: '{"amount":7}',
      redirect: "manual",
    })
    expect(seen[0]?.headers.get("x-request-id")).toBe("r1")
    await payments.fetch("/")
    await payments.fetch(new Request("http://payments/health", { method: "HEAD" }))
    expect(seen.slice(1).map((s) => [s.method, s.url, s.body])).toEqual([
      ["GET", "http://opngw-bindings/v1/service/payments/", null],
      ["HEAD", "http://opngw-bindings/v1/service/payments/health", null],
    ])
  })

  it("returns the target's answers, errors included, and throws the proxy's failures", async () => {
    const proxyFailure = (status: number, code: string) => () =>
      Response.json(
        { error: { code, message: code } },
        { status, headers: { "x-opngw-error": code } },
      )
    const call = (answer: () => Response) =>
      new ServiceBinding("payments", (path, init) =>
        recorder(answer).fetch(`http://opngw-bindings/v1/service/payments${path}`, init),
      )
    const notFound = await call(() =>
      Response.json({ error: "no such order" }, { status: 404 }),
    ).fetch("/orders/9")
    expect(notFound.status).toBe(404)
    const redirect = await call(
      () => new Response(null, { status: 302, headers: { location: "/x" } }),
    ).fetch("/")
    expect(redirect.status).toBe(302)

    const env = (answer: () => Response) =>
      service(
        "payments",
        createEnv({
          vars: {
            OPNGW_BINDINGS_URL: "http://opngw-bindings",
            OPNGW_BINDINGS: '{"payments":{"kind":"service"}}',
          },
          fetch: recorder(answer).fetch,
        }),
      )
    await expect(env(proxyFailure(503, "unavailable")).fetch("/")).rejects.toBeInstanceOf(
      UnavailableError,
    )
    await expect(env(proxyFailure(404, "binding_not_found")).fetch("/")).rejects.toBeInstanceOf(
      BindingNotFoundError,
    )
    await expect(env(proxyFailure(409, "wrong_kind")).fetch("/")).rejects.toBeInstanceOf(
      WrongKindError,
    )
    // A target's own error header with another code is its answer.
    const own = await env(
      () => new Response("x", { status: 400, headers: { "x-opngw-error": "mine" } }),
    ).fetch("/")
    expect(own.status).toBe(400)
    // Unreachable proxy.
    const down = service(
      "payments",
      createEnv({
        vars: {
          OPNGW_BINDINGS_URL: "http://opngw-bindings",
          OPNGW_BINDINGS: '{"payments":{"kind":"service"}}',
        },
        fetch: () => Promise.reject(new TypeError("fetch failed")),
      }),
    )
    await expect(down.fetch("/")).rejects.toBeInstanceOf(UnavailableError)
  })

  it("is refused for another kind and builds in workerd over the socket", async () => {
    const env = createEnv({
      vars: {
        OPNGW_BINDINGS_URL: "http://opngw-bindings",
        OPNGW_BINDINGS: '{"cache":{"kind":"sqlite"}}',
      },
    })
    expect(() => service("cache", env)).toThrow(WrongKindError)
    const calls: string[] = []
    const rpc: WrappedEnv["rpc"] = {
      fetch(input) {
        calls.push(input)
        return Promise.resolve(new Response("from target"))
      },
    }
    const payments = workerdService({ rpc, name: "payments" })
    expect(await (await payments.fetch("https://payments/a?b=1")).text()).toBe("from target")
    expect(calls).toEqual(["http://opngw-bindings/v1/service/payments/a?b=1"])
    // A binding workerd built wins in createEnv({ vars: env }), as for the other kinds.
    const isolateEnv = createEnv({
      vars: { payments, OPNGW_BINDINGS: '{"payments":{"kind":"service"}}' },
    })
    expect(service("payments", isolateEnv)).toBe(payments)
  })
})

describe("service bindings to a local target", () => {
  let server: Server | undefined
  afterEach(() => {
    server?.close()
    server = undefined
  })

  it("streams a request body to a local server", async () => {
    server = createServer((req, res) => {
      let size = 0
      req.on("data", (chunk: Buffer) => (size += chunk.length))
      req.on("end", () => {
        res.setHeader("content-type", "application/json")
        res.end(JSON.stringify({ method: req.method, url: req.url, size }))
      })
    })
    await new Promise<void>((resolve) => server!.listen(0, "127.0.0.1", resolve))
    const target = `http://127.0.0.1:${(server.address() as AddressInfo).port}/`
    const env = createEnv({ bindings: { payments: { kind: "service", target } } })
    const chunks = 4
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        for (let i = 0; i < chunks; i++) controller.enqueue(new Uint8Array(256 * 1024))
        controller.close()
      },
    })
    const answer = await service("payments", env).fetch("/upload?x=1", {
      method: "PUT",
      body: stream,
      duplex: "half",
    } as RequestInit)
    expect(await answer.json()).toEqual({
      method: "PUT",
      url: "/upload?x=1",
      size: chunks * 256 * 1024,
    })
  })
})
