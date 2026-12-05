import { afterEach, describe, expect, it } from "vitest"

import { startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import { browser, createEnv } from "../src/env.js"
import {
  InvalidRequestError,
  OpngwError,
  RateLimitedError,
  UnsupportedError,
  WrongKindError,
} from "../src/errors.js"
import { browser as workerdBrowser } from "../src/workerd.js"

interface Seen {
  url: string
  method: string
  headers: Headers
  body: string | undefined
}

/** A bindings RPC with canned browser answers. */
function rpc() {
  const seen: Seen[] = []
  const fetch = (url: string, init?: RequestInit): Promise<Response> => {
    const method = init?.method ?? "GET"
    seen.push({
      url,
      method,
      headers: new Headers(init?.headers),
      body: typeof init?.body === "string" ? init.body : undefined,
    })
    const u = new URL(url)
    const path = u.pathname
    const answer = (): Response => {
      if (path === "/v1/browser/web/v1/devtools/browser/s1/live_view") {
        const live = `https://console.example/browser/live/tok?${u.searchParams}`
        return Response.json({ liveViewUrl: live, devtoolsFrontendUrl: live, expiresAt: 5 })
      }
      if (method === "POST" && path === "/v1/browser/web/v1/devtools/browser")
        return Response.json({ sessionId: `s-${u.searchParams.get("keep_alive") ?? ""}` })
      if (method === "GET" && path === "/v1/browser/web/v1/devtools/browser/s1")
        return Response.json({ sessionId: "s1", startTime: 1000, connectionId: "c1" })
      if (path === "/v1/browser/web/v1/devtools/browser/gone")
        return Response.json(
          { error: { code: "session_not_found", message: "no such session" } },
          { status: 404 },
        )
      if (method === "DELETE") return Response.json({ status: "closing" })
      if (path === "/v1/browser/web/v1/sessions")
        return Response.json({ sessions: [{ sessionId: "s1", startTime: 1000 }] })
      if (path === "/v1/browser/web/v1/history")
        return Response.json({
          history: [
            { sessionId: "s0", startTime: 1, endTime: 2, closeReason: 2, closeReasonText: "x" },
          ],
        })
      if (path === "/v1/browser/web/v1/limits")
        return Response.json({
          activeSessions: [{ id: "s1" }],
          maxConcurrentSessions: 2,
          allowedBrowserAcquisitions: 1,
          timeUntilNextAllowedBrowserAcquisition: 0,
        })
      if (path === "/v1/browser/busy/v1/devtools/browser")
        return Response.json(
          { error: { code: "too_many_sessions", message: "maxConcurrentSessions reached" } },
          { status: 429 },
        )
      if (path === "/v1/browser/web/quick/content")
        return Response.json({ success: true, result: "<p>hi</p>", errors: [] })
      if (path === "/v1/browser/web/quick/links")
        return Response.json({ success: true, result: ["https://a.example/"] })
      if (path === "/v1/browser/web/quick/scrape")
        return Response.json({
          success: true,
          result: [
            {
              selector: "h1",
              results: [
                {
                  text: "Hi",
                  html: "Hi",
                  attributes: [{ name: "id", value: "t" }],
                  height: 1,
                  width: 2,
                  top: 3,
                  left: 4,
                },
              ],
            },
          ],
        })
      if (path === "/v1/browser/web/quick/screenshot")
        return new Response(new Uint8Array([0x89, 0x50]), {
          headers: { "content-type": "image/png", "x-browser-ms-used": "42" },
        })
      if (path === "/v1/browser/web/quick/json")
        return Response.json(
          { success: false, errors: [{ code: 2001, message: "Rate limit exceeded" }] },
          { status: 429, headers: { "retry-after": "3" } },
        )
      return Response.json(
        { error: { code: "unknown_call", message: "no such call" } },
        { status: 404 },
      )
    }
    return Promise.resolve(answer())
  }
  return { seen, fetch }
}

function env() {
  const r = rpc()
  const e = createEnv({
    url: "https://bindings.example",
    bindings: { web: { kind: "browser" }, busy: { kind: "browser" }, cache: { kind: "kv" } },
    fetch: r.fetch,
  })
  return { ...r, env: e }
}

describe("browser binding", () => {
  it("manages sessions over the bindings RPC", async () => {
    const { env: e, seen } = env()
    expect(() => browser("cache", e)).toThrow(WrongKindError)
    const b = browser("web", e)
    expect(await b.acquire(30_000)).toBe("s-30000")
    expect(seen.at(-1)?.method).toBe("POST")
    await expect(b.acquire(5)).rejects.toBeInstanceOf(InvalidRequestError)
    expect(await b.getSession("s1")).toEqual({
      sessionId: "s1",
      startTime: 1000,
      connectionId: "c1",
    })
    expect(await b.getSession("gone")).toBeNull()
    expect(await b.closeSession("s1")).toBe("closing")
    expect(await b.sessions()).toEqual([{ sessionId: "s1", startTime: 1000 }])
    expect((await b.history())[0]?.endTime).toBe(2)
    expect((await b.limits()).activeSessions).toEqual([{ id: "s1" }])
    expect(b.webSocketUrl("s 1")).toBe(
      "wss://bindings.example/v1/browser/web/v1/devtools/browser/s%201",
    )
    const live = await b.liveViewUrl("s1", {
      targetId: "T1",
      mode: "interactive",
      expiresInMs: 60_000,
    })
    expect(live).toEqual({
      liveViewUrl:
        "https://console.example/browser/live/tok?mode=interactive&target_id=T1&expires_in_ms=60000",
      devtoolsFrontendUrl:
        "https://console.example/browser/live/tok?mode=interactive&target_id=T1&expires_in_ms=60000",
      expiresAt: 5,
    })
    await expect(b.liveViewUrl("s1", { expiresInMs: 0 })).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
    const failed = await browser("busy", e)
      .acquire()
      .catch((err: unknown) => err)
    expect(failed).toBeInstanceOf(RateLimitedError)
    expect((failed as OpngwError).code).toBe("too_many_sessions")
  })

  it("runs the quick actions with Cloudflare's answers", async () => {
    const { env: e, seen } = env()
    const b = browser("web", e)
    expect(await b.content({ url: "https://example.com" })).toBe("<p>hi</p>")
    expect(JSON.parse(seen.at(-1)!.body!)).toEqual({ url: "https://example.com" })
    expect(await b.links({ url: "x" })).toEqual(["https://a.example/"])
    expect(
      (await b.scrape({ url: "x", elements: [{ selector: "h1" }] }))[0]?.results[0]?.left,
    ).toBe(4)
    expect(Array.from(await b.screenshot({ url: "x" }))).toEqual([0x89, 0x50])
    const raw = await b.quickAction("screenshot", { url: "x" })
    expect(raw.status).toBe(200)
    expect(raw.headers.get("x-browser-ms-used")).toBe("42")
    const failed = await b.json({ url: "x", prompt: "p" }).catch((err: unknown) => err)
    expect(failed).toBeInstanceOf(RateLimitedError)
    expect((failed as RateLimitedError).code).toBe("2001")
    expect((failed as RateLimitedError).status).toBe(429)
    expect((failed as RateLimitedError).retryAfter).toBe(3)
    const unknown = await b.markdown({ url: "x" }).catch((err: unknown) => err)
    expect((unknown as OpngwError).code).toBe("unknown_call")
  })

  it("gives isolates Cloudflare's binding shape", async () => {
    const r = rpc()
    const b = workerdBrowser({ name: "web", rpc: { fetch: r.fetch } })
    const res = await b.fetch("https://fake.host/v1/devtools/browser?keep_alive=60000", {
      method: "POST",
    })
    expect(await res.json()).toEqual({ sessionId: "s-60000" })
    expect(r.seen.at(-1)?.url).toBe(
      "http://opngw-bindings/v1/browser/web/v1/devtools/browser?keep_alive=60000",
    )
    expect(await b.acquire({ keepAlive: 20_000 })).toEqual({ sessionId: "s-20000" })
    const session = await b.launch()
    expect(session.sessionId).toBe("s-")
    await session.webSocket.fetch("https://fake.host/anything")
    expect(r.seen.at(-1)?.url).toBe("http://opngw-bindings/v1/browser/web/v1/devtools/browser/s-")
    expect(r.seen.at(-1)?.headers.get("upgrade")).toBe("websocket")
    expect(await b.listSessions()).toEqual([{ sessionId: "s1", startTime: 1000 }])
    expect(await b.getSession("gone")).toBeNull()
    expect(await b.closeSession("s1")).toEqual({ status: "closing" })
    expect(await b.history()).toHaveLength(1)
    expect(await b.limits()).toMatchObject({ maxConcurrentSessions: 2 })
    expect((await b.quickAction("content", { url: "x" })).status).toBe(200)
    expect(
      await b.getLiveView("s1", { mode: "interactive", liveViewUrlExpiresInMs: 1000 }),
    ).toEqual({
      liveViewUrl: "https://console.example/browser/live/tok?mode=interactive&expires_in_ms=1000",
      devtoolsFrontendUrl:
        "https://console.example/browser/live/tok?mode=interactive&expires_in_ms=1000",
      expiresAt: 5,
    })
    expect(() => b.script()).toThrow(UnsupportedError)
    expect(() => b.devtools).toThrow(UnsupportedError)
    await expect(b.acquire({ recording: true } as never)).rejects.toMatchObject({
      code: "unsupported_in_opngw",
    })
  })
})

describe("browser in the dev runtime", () => {
  const open: DevRuntime<never>[] = []
  afterEach(async () => {
    await Promise.all(open.splice(0).map((r) => r.close()))
  })

  it("lists the binding and answers 501 unsupported_in_dev", async () => {
    const runtime = await startDevRuntime<never>({ bindings: { web: { kind: "browser" } } })
    open.push(runtime)
    const b = browser("web", runtime.env())
    const failed = await b.acquire().catch((err: unknown) => err)
    expect(failed).toMatchObject({ code: "unsupported_in_dev", status: 501 })
    const quick = await b.content({ url: "https://example.com" }).catch((err: unknown) => err)
    expect(quick).toMatchObject({ code: "unsupported_in_dev", status: 501 })
  })
})
