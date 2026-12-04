import { DatabaseSync } from "node:sqlite"
import { mkdtempSync, rmSync, existsSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { afterEach, beforeEach, describe, expect, it } from "vitest"
import { createEnv, durableObject, type Env } from "../src/env.js"
import { handleOpngw } from "../src/invocations.js"
import {
  DurableObject,
  ObjectHost,
  timings,
  type AlarmInfo,
  type ObjectState,
  type ObjectWebSocket,
} from "../src/objects.js"

const UK = "app1-production-C"
const LOBBY = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db"
const BINDINGS = JSON.stringify({
  counters: {
    kind: "durable_object",
    class_name: "Counter",
    component: "api",
    runtime: "container",
    unique_key: UK,
  },
  slow: {
    kind: "durable_object",
    class_name: "Slow",
    component: "api",
    runtime: "container",
    unique_key: "app1-production-S",
  },
})

let constructed = 0
let alarms = 0

class Counter extends DurableObject {
  constructor(ctx: ObjectState, env: Env) {
    super(ctx, env)
    constructed++
  }
  async increment(by: number): Promise<number> {
    const n = ((await this.ctx.storage.get<number>("count")) ?? 0) + by
    await this.ctx.storage.put("count", n)
    return n
  }
  echo(...args: unknown[]): unknown[] {
    return args
  }
  fail(): never {
    throw new RangeError("nope")
  }
  name(): string | undefined {
    return this.ctx.id.name
  }
  async call(other: string): Promise<unknown> {
    const ns = durableObject<{ increment(n: number): number }>("counters", this.env)
    return ns.getByName(other).increment(1)
  }
  async setAlarmAt(ms: number): Promise<void> {
    await this.ctx.storage.setAlarm(ms)
  }
  override async fetch(request: Request): Promise<Response> {
    if (request.headers.get("upgrade") === "websocket") {
      const ws = this.ctx.acceptWebSocket(request, ["room", "a"])
      await ws.serializeAttachment({ user: "ann" })
      return new Response(null, { status: 299 })
    }
    await this.ctx.storage.setAlarm(1800000000000)
    return Response.json(
      {
        url: request.url,
        method: request.method,
        authorization: request.headers.get("authorization"),
        headers: [...request.headers.keys()],
        body: await request.text(),
      },
      { status: 201 },
    )
  }
  override alarm(info: AlarmInfo): void {
    alarms++
    if (info.retryCount === 9) throw new Error("alarm failed")
  }
  override async webSocketMessage(ws: ObjectWebSocket, message: string | ArrayBuffer) {
    const att = ws.deserializeAttachment() as { user: string }
    await ws.send(
      `${typeof message === "string" ? message : "bytes"} from ${att.user} ${ws.tags.join(",")}`,
    )
  }
  override webSocketClose(ws: ObjectWebSocket, code: number, reason: string) {
    void ws.close(code, reason)
  }
}

let slowFails = false
class Slow extends DurableObject {
  constructor(ctx: ObjectState, env: Env) {
    super(ctx, env)
    void ctx
      .blockConcurrencyWhile(() => {
        if (slowFails) return Promise.reject(new Error("setup failed"))
        return Promise.resolve()
      })
      .catch(() => undefined)
  }
  ping(): string {
    return "pong"
  }
}

interface Setup {
  dir: string
  host: ObjectHost
  log: string[]
  call(
    method: string,
    path: string,
    body?: string,
    headers?: Record<string, string>,
  ): Promise<Response>
}

let setup: Setup

beforeEach(() => {
  const dir = mkdtempSync(join(tmpdir(), "opngw-objects-"))
  const log: string[] = []
  const holder: { host?: ObjectHost } = {}
  const call = (
    method: string,
    path: string,
    body?: string,
    headers: Record<string, string> = {},
  ) =>
    holder.host!.handle(
      new Request(`http://localhost${path}`, {
        method,
        body: method === "GET" ? undefined : (body ?? ""),
        headers: { authorization: "Bearer token", ...headers },
      }),
    )
  const fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
    const request = new Request(input, init)
    const url = new URL(request.url)
    const text = await request.text()
    log.push(
      `${request.method} ${url.pathname}${url.search} ${request.headers.get("content-type") ?? ""} ${request.headers.get("x-opngw-object-chain") ?? ""} ${text}`,
    )
    if (url.pathname.includes("/rpc/")) {
      const parts = url.pathname.split("/")
      return call("POST", `/.opngw/v1/objects/Counter/${parts[4]}/rpc/${parts[6]}`, text, {
        "x-opngw-object-namespace": UK,
        "x-opngw-object-name": request.headers.get("x-opngw-object-name") ?? "",
      })
    }
    if (url.pathname.endsWith("/websockets")) {
      return Response.json({
        websockets: [{ id: "ws2", tags: ["room"], attachment: { $opngw: "bytes", v: "AQ==" } }],
      })
    }
    if (url.pathname.endsWith("/auto-response-timestamp"))
      return Response.json({ time: 1800000000000 })
    return new Response(null, { status: 204 })
  }
  const env = createEnv({ url: "http://opngw-bindings", vars: { OPNGW_BINDINGS: BINDINGS }, fetch })
  const host = new ObjectHost({ Counter, Slow }, { env, dir })
  holder.host = host
  setup = { dir, host, log, call }
})

afterEach(() => {
  setup.host.close()
  rmSync(setup.dir, { recursive: true, force: true })
})

const ns = { "x-opngw-object-namespace": UK }

describe("class host (ADR-0121 §4)", () => {
  it("answers the registry and its errors", async () => {
    const res = await setup.call("GET", "/.opngw/v1/objects")
    const body = (await res.json()) as {
      sdk: { language: string; version: string }
      classes: string[]
    }
    expect(body.sdk.language).toBe("typescript")
    expect(body.sdk.version).toMatch(/\d/)
    expect(body.classes).toEqual(["Counter", "Slow"])
    let r = await setup.call("POST", `/.opngw/v1/objects/Nope/${LOBBY}/rpc/x`, '{"args":[]}')
    expect(r.status).toBe(404)
    expect(await r.text()).toContain("class_not_found")
    r = await setup.call("POST", "/.opngw/v1/objects/Counter/ABC/rpc/x", '{"args":[]}')
    expect(r.status).toBe(400)
    expect(await r.text()).toContain("invalid")
  })

  it("routes through handleOpngw only with the token", async () => {
    const options = { objects: { Counter }, token: "token" }
    const ok = await handleOpngw(
      new Request("http://localhost/.opngw/v1/objects", {
        headers: { authorization: "Bearer token" },
      }),
      options,
    )
    expect(ok?.status).toBe(200)
    const wrong = await handleOpngw(
      new Request("http://localhost/.opngw/v1/objects", { headers: { authorization: "Bearer x" } }),
      options,
    )
    expect(wrong).toBeNull()
  })

  it("calls RPC methods and keeps their storage in workerd's layout", async () => {
    const path = `/.opngw/v1/objects/Counter/${LOBBY}/rpc/`
    for (const want of ['{"result":2}', '{"result":4}']) {
      const r = await setup.call("POST", `${path}increment`, '{"args":[2]}', {
        ...ns,
        "x-opngw-object-name": "lobby",
      })
      expect(r.status).toBe(200)
      expect(await r.text()).toBe(want)
      expect(r.headers.get("x-opngw-alarm")).toBe("none")
    }
    let r = await setup.call(
      "POST",
      `${path}echo`,
      '{"args":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}',
      ns,
    )
    expect(await r.text()).toBe(
      '{"result":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}',
    )
    r = await setup.call("POST", `${path}name`, '{"args":[]}', {
      ...ns,
      "x-opngw-object-name": "lobby",
    })
    expect(await r.text()).toBe('{"result":"lobby"}')
    for (const [method, want] of [
      ["fail", '{"exception":{"name":"RangeError","message":"nope"}}'],
      [
        "missing",
        '{"exception":{"name":"TypeError","message":"The RPC receiver does not implement the method \\"missing\\"."}}',
      ],
      [
        "fetch",
        '{"exception":{"name":"TypeError","message":"The RPC receiver does not implement the method \\"fetch\\"."}}',
      ],
    ] as const) {
      const res = await setup.call("POST", path + method, '{"args":[]}', ns)
      expect(res.status).toBe(200)
      expect(await res.text()).toBe(want)
    }
    const db = new DatabaseSync(join(setup.dir, UK, `${LOBBY}.sqlite`))
    const row = db.prepare("SELECT value FROM _cf_KV WHERE key = 'count'").get() as {
      value: Uint8Array
    }
    expect(Buffer.from(row.value).toString()).toBe("4")
    expect((db.prepare("PRAGMA journal_mode").get() as { journal_mode: string }).journal_mode).toBe(
      "wal",
    )
    db.close()
  })

  it("passes the event's chain on calls it makes", async () => {
    const r = await setup.call(
      "POST",
      `/.opngw/v1/objects/Counter/${LOBBY}/rpc/call`,
      '{"args":["other"]}',
      {
        ...ns,
        "x-opngw-object-chain": `${UK}/${LOBBY}`,
      },
    )
    expect(await r.text()).toBe('{"result":1}')
    expect(setup.log).toHaveLength(1)
    expect(setup.log[0]).toMatch(
      new RegExp(
        `^POST /v1/objects/counters/[0-9a-f]{64}/rpc/increment application/json ${UK}/${LOBBY} `,
      ),
    )
  })

  it("delivers fetch events as the caller sent them", async () => {
    const r = await setup.call("PUT", `/.opngw/v1/objects/Counter/${LOBBY}/fetch`, "hello", {
      ...ns,
      "x-opngw-object-url": "https://counters/x?y=1",
      "x-opngw-object-authorization": "Bearer user",
      "x-opngw-object-chain": "a/b",
      "x-custom": "1",
    })
    expect(r.status).toBe(201)
    const got = (await r.json()) as {
      url: string
      method: string
      authorization: string
      headers: string[]
      body: string
    }
    expect(got).toMatchObject({
      url: "https://counters/x?y=1",
      method: "PUT",
      authorization: "Bearer user",
      body: "hello",
    })
    expect(got.headers.filter((h) => h.startsWith("x-opngw-"))).toEqual([])
    expect(got.headers).toContain("x-custom")
    expect(r.headers.get("x-opngw-alarm")).toBe("1800000000000")
  })
})

describe("storage (ADR-0121 §5)", () => {
  it("has workerd's key-value, SQL, transactions and alarms", async () => {
    const s = setup.host.openStorage(UK, LOBBY, "lobby")
    try {
      const when = new Date(1800000000123)
      await s.put({ a: 1, b: "two", c: new Uint8Array([3]), d: when, "pre:1": true, "pre:2": null })
      expect(await s.get("b")).toBe("two")
      expect(await s.get("zz")).toBeUndefined()
      expect(await s.get(["a", "c", "d", "zz"])).toEqual(
        new Map<string, unknown>([
          ["a", 1],
          ["c", new Uint8Array([3])],
          ["d", when],
        ]),
      )
      const keys = async (o: Parameters<typeof s.list>[0]) =>
        [...(await s.list(o)).keys()].join(",")
      expect(await keys({})).toBe("a,b,c,d,pre:1,pre:2")
      expect(await keys({ prefix: "pre:" })).toBe("pre:1,pre:2")
      expect(await keys({ start: "b", end: "d" })).toBe("b,c")
      expect(await keys({ startAfter: "b", limit: 2 })).toBe("c,d")
      expect(await keys({ reverse: true, limit: 3 })).toBe("pre:2,pre:1,d")
      expect(await s.delete("a")).toBe(true)
      expect(await s.delete("a")).toBe(false)
      expect(await s.delete(["b", "c", "zz"])).toBe(2)
      await expect(s.put("k".repeat(2049), 1)).rejects.toThrow(/2048/)
      await expect(s.put("f", () => {})).rejects.toThrow(/cannot be sent/)

      s.sql.exec("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB, score REAL)")
      const ins = s.sql.exec(
        "INSERT INTO t (name, data, score) VALUES (?, ?, ?), (?, ?, ?)",
        "x",
        new Uint8Array([1]),
        1.5,
        "y",
        null,
        2,
      )
      expect(ins.rowsWritten).toBe(2)
      const c = s.sql.exec(
        "SELECT id, name, data, score FROM t ORDER BY id -- comment; with a semicolon",
      )
      expect(c.columnNames).toEqual(["id", "name", "data", "score"])
      expect([c.rowsRead, c.rowsWritten]).toEqual([2, 0])
      const first = c.next().value as Record<string, unknown>
      expect(first).toEqual({ id: 1, name: "x", data: new Uint8Array([1]).buffer, score: 1.5 })
      expect([...c.raw()]).toEqual([[2, "y", null, 2]])
      expect(s.sql.exec("SELECT count(*) AS n FROM t").one()).toEqual({ n: 2 })
      expect(() => s.sql.exec("SELECT * FROM t").one()).toThrow(/exactly one/)
      expect([...s.sql.exec("SELECT name FROM t ORDER BY id")].map((r) => r.name)).toEqual([
        "x",
        "y",
      ])
      for (const bad of [
        "SELECT * FROM _cf_KV",
        'select * from "_CF_kv"',
        "SELECT 1; SELECT 2",
        "DELETE FROM [_cf_KV]",
      ]) {
        expect(() => s.sql.exec(bad)).toThrow()
      }
      expect(s.sql.exec("SELECT '_cf_KV; x' AS a;").one()).toEqual({ a: "_cf_KV; x" })
      expect(s.sql.databaseSize).toBeGreaterThan(0)
      expect(() =>
        s.transactionSync(() => {
          s.sql.exec("INSERT INTO t (name) VALUES ('z')")
          void s.put("tx", 1)
          throw new Error("roll back")
        }),
      ).toThrow("roll back")
      expect(s.sql.exec("SELECT count(*) AS n FROM t").one()).toEqual({ n: 2 })
      expect(await s.get("tx")).toBeUndefined()
      await s.transaction(async (txn) => {
        await txn.put("tx", 2)
      })
      expect(await s.get("tx")).toBe(2)

      expect(await s.getAlarm()).toBeNull()
      await s.setAlarm(new Date(1800000000000))
      const meta = new DatabaseSync(join(setup.dir, UK, "metadata.sqlite"))
      const q = meta.prepare("SELECT scheduled_time, actor_name FROM _cf_ALARM WHERE actor_id = ?")
      q.setReadBigInts(true)
      expect(q.get(LOBBY)).toEqual({ scheduled_time: 1800000000000000000n, actor_name: "lobby" })
      meta.close()
      expect(await s.getAlarm()).toBe(1800000000000)
      await s.deleteAll()
      expect((await s.list()).size).toBe(0)
      expect(() => s.sql.exec("SELECT * FROM t")).toThrow()
      expect(await s.getAlarm()).not.toBeNull()
      await s.deleteAlarm()
      await s.sync()
    } finally {
      s.close()
    }
  })
})

describe("alarms (ADR-0121 §8)", () => {
  it("lists, runs and clears alarms", async () => {
    let r = await setup.call(
      "POST",
      `/.opngw/v1/objects/Counter/${LOBBY}/rpc/setAlarmAt`,
      '{"args":[1800000000000]}',
      {
        ...ns,
        "x-opngw-object-name": "lobby",
      },
    )
    expect(r.headers.get("x-opngw-alarm")).toBe("1800000000000")
    r = await setup.call("GET", "/.opngw/v1/objects/alarms")
    expect(await r.json()).toEqual({
      alarms: [{ namespace: UK, id: LOBBY, name: "lobby", time: 1800000000000 }],
    })
    const before = alarms
    r = await setup.call(
      "POST",
      `/.opngw/v1/objects/Counter/${LOBBY}/alarm`,
      '{"retry_count": 9, "is_retry": true}',
      ns,
    )
    expect(r.status).toBe(500)
    expect(await r.text()).toContain("alarm failed")
    expect(r.headers.get("x-opngw-alarm")).toBe("1800000000000")
    r = await setup.call(
      "POST",
      `/.opngw/v1/objects/Counter/${LOBBY}/alarm`,
      '{"retry_count": 0, "is_retry": false}',
      ns,
    )
    expect(r.status).toBe(204)
    expect(r.headers.get("x-opngw-alarm")).toBe("none")
    expect(alarms).toBe(before + 2)
    r = await setup.call("GET", "/.opngw/v1/objects/alarms")
    expect(await r.json()).toEqual({ alarms: [] })
  })
})

describe("WebSockets (ADR-0121 §7)", () => {
  it("accepts, receives and calls the proxy", async () => {
    const base = `/.opngw/v1/objects/Counter/${LOBBY}`
    let r = await setup.call("GET", `${base}/fetch`, undefined, {
      ...ns,
      upgrade: "websocket",
      "sec-websocket-key": "k",
      "x-opngw-websocket-id": "0123456789abcdef0123456789abcdef",
      "x-opngw-object-url": "http://counters/ws",
    })
    expect(r.status).toBe(200)
    expect(JSON.parse(r.headers.get("x-opngw-websocket-accept")!)).toEqual({
      tags: ["room", "a"],
      attachment: { user: "ann" },
    })
    expect(setup.log).toEqual([])
    r = await setup.call(
      "POST",
      `${base}/websocket/message`,
      '{"websocket": {"id": "ws1", "tags": ["room"], "attachment": {"user": "bob"}}, "message": "hi"}',
      ns,
    )
    expect(r.status).toBe(204)
    r = await setup.call(
      "POST",
      `${base}/websocket/close`,
      '{"websocket": {"id": "ws1", "tags": [], "attachment": null}, "code": 1000, "reason": "bye", "was_clean": true}',
      ns,
    )
    expect(r.status).toBe(204)
    expect(setup.log).toEqual([
      `POST /v1/objects/counters/${LOBBY}/websockets/ws1/send text/plain; charset=utf-8  hi from bob room`,
      `POST /v1/objects/counters/${LOBBY}/websockets/ws1/close application/json  {"code":1000,"reason":"bye"}`,
    ])

    const instance = await setup.host.acquire({
      className: "Counter",
      cls: Counter,
      uniqueKey: UK,
      binding: undefined,
      id: LOBBY,
      name: undefined,
      chain: undefined,
    })
    try {
      const state = instance.state!
      // The handle's calls need a binding; the instance was built by the events above with one.
      const sockets = await state.getWebSockets("room")
      expect(sockets.map((w) => w.id)).toEqual(["ws2"])
      expect(sockets[0]!.deserializeAttachment()).toEqual(new Uint8Array([1]))
      await sockets[0]!.serializeAttachment(7)
      await sockets[0]!.send(new Uint8Array([9]))
      await state.setWebSocketAutoResponse({ request: "ping", response: "pong" })
      await state.setWebSocketAutoResponse()
      expect((await state.getWebSocketAutoResponseTimestamp(sockets[0]!))?.getTime()).toBe(
        1800000000000,
      )
    } finally {
      instance.release()
    }
    expect(setup.log.slice(2)).toEqual([
      `GET /v1/objects/counters/${LOBBY}/websockets?tag=room   `,
      `PUT /v1/objects/counters/${LOBBY}/websockets/ws2/attachment application/json  7`,
      `POST /v1/objects/counters/${LOBBY}/websockets/ws2/send application/octet-stream  \t`,
      `PUT /v1/objects/counters/${LOBBY}/auto-response application/json  {"request":"ping","response":"pong"}`,
      `DELETE /v1/objects/counters/${LOBBY}/auto-response   `,
      `GET /v1/objects/counters/${LOBBY}/websockets/ws2/auto-response-timestamp   `,
    ])
  })
})

describe("instances (ADR-0121 §2, §9)", () => {
  it("evicts an idle object and builds it again", async () => {
    const old = timings.evictAfterMs
    timings.evictAfterMs = 50
    try {
      const start = constructed
      const call = async () => {
        const r = await setup.call(
          "POST",
          `/.opngw/v1/objects/Counter/${LOBBY}/rpc/increment`,
          '{"args":[1]}',
          ns,
        )
        return r.text()
      }
      await call()
      await call()
      expect(constructed).toBe(start + 1)
      await new Promise((r) => setTimeout(r, 200))
      expect(await call()).toBe('{"result":3}')
      expect(constructed).toBe(start + 2)
    } finally {
      timings.evictAfterMs = old
    }
  })

  it("resets an object whose blockConcurrencyWhile failed", async () => {
    const path = `/.opngw/v1/objects/Slow/${LOBBY}/rpc/ping`
    const h = { "x-opngw-object-namespace": "app1-production-S" }
    slowFails = true
    let r = await setup.call("POST", path, '{"args":[]}', h)
    expect(r.status).toBe(500)
    expect(await r.text()).toContain("setup failed")
    slowFails = false
    r = await setup.call("POST", path, '{"args":[]}', h)
    expect(await r.text()).toBe('{"result":"pong"}')
    expect(existsSync(join(setup.dir, "app1-production-S", `${LOBBY}.sqlite`))).toBe(true)
  })

  it("holds events while blockConcurrencyWhile runs", async () => {
    const instance = await setup.host.acquire({
      className: "Counter",
      cls: Counter,
      uniqueKey: UK,
      binding: undefined,
      id: LOBBY,
      name: undefined,
      chain: undefined,
    })
    let release!: () => void
    const blocked = instance.state!.blockConcurrencyWhile(
      () => new Promise<void>((r) => (release = r)),
    )
    let answered = false
    const event = setup
      .call("POST", `/.opngw/v1/objects/Counter/${LOBBY}/rpc/increment`, '{"args":[1]}', ns)
      .then((r) => {
        answered = true
        return r.status
      })
    await new Promise((r) => setTimeout(r, 50))
    expect(answered).toBe(false)
    release()
    await blocked
    expect(await event).toBe(200)
    instance.release()
  })
})

describe("forwardWebSocket (ADR-0121 §7)", () => {
  it("joins a client's upgrade with the object's", async () => {
    const { createServer } = await import("node:http")
    const { connect } = await import("node:net")
    const { forwardWebSocket } = await import("../src/objects.js")
    const seen: string[] = []
    const proxyServer = createServer((_req, res) => res.writeHead(400).end())
    proxyServer.on("upgrade", (req, socket) => {
      seen.push(
        `${req.url} ${String(req.headers["x-opngw-object-name"])} ${String(req.headers["x-opngw-object-url"])}`,
      )
      socket.write(
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n",
      )
      socket.on("data", (d: Buffer) => socket.write(d.toString().toUpperCase()))
    })
    await new Promise<void>((r) => proxyServer.listen(0, "127.0.0.1", r))
    const proxyPort = (proxyServer.address() as { port: number }).port
    const env = createEnv({
      url: `http://127.0.0.1:${proxyPort}`,
      vars: { OPNGW_BINDINGS: BINDINGS },
    })
    const rooms = durableObject("counters", env)
    const app = createServer((_req, res) => res.writeHead(404).end())
    app.on("upgrade", (req, socket, head) =>
      forwardWebSocket(rooms.getByName("lobby"), req, socket, head),
    )
    await new Promise<void>((r) => app.listen(0, "127.0.0.1", r))
    const appPort = (app.address() as { port: number }).port
    try {
      const client = connect(appPort, "127.0.0.1")
      client.write(
        "GET /ws HTTP/1.1\r\nHost: rooms\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n\r\n",
      )
      let text = ""
      await new Promise<void>((resolve) => {
        client.on("data", (d: Buffer) => {
          text += d.toString()
          if (text.includes("\r\n\r\n") && !text.includes("HELLO")) client.write("hello\n")
          if (text.includes("HELLO")) resolve()
        })
      })
      client.destroy()
      expect(text.startsWith("HTTP/1.1 101")).toBe(true)
      expect(seen).toEqual([`/v1/objects/counters/${LOBBY}/fetch/ws lobby http://rooms/ws`])
    } finally {
      app.close()
      proxyServer.close()
      app.closeAllConnections()
      proxyServer.closeAllConnections()
    }
  })
})
