// Runs the shared vectors of testdata/realtime-changes (see its README) against RealtimeClient
// with a fake socket, a fake scheduler and a fixed clock.
import { readdirSync, readFileSync } from "node:fs"
import { fileURLToPath } from "node:url"

import { describe, expect, it } from "vitest"

import { createEnv, realtime } from "../src/env.js"
import { OpngwError } from "../src/errors.js"
import {
  RealtimeClient,
  type RealtimeChannel,
  type RealtimeSocket,
  type RealtimeTimers,
} from "../src/realtime-changes.js"

const dir = fileURLToPath(new URL("../../../testdata/realtime-changes/", import.meta.url))
const load = (file: string) =>
  JSON.parse(readFileSync(dir + file, "utf8")) as Record<string, unknown>

type Json = Record<string, unknown>

interface Vector {
  name: string
  client: {
    url: string
    api_key: string
    vsn: "1.0.0" | "2.0.0"
    access_token?: string
    token_source?: (string | null)[]
    now_ms?: number
  }
  channels: { name: string; database?: string; after?: string; bindings: Json[] }[]
  steps: (Json & { op: string })[]
}

class FakeSocket implements RealtimeSocket {
  onopen: ((event: unknown) => void) | null = null
  onmessage: ((event: { data: unknown }) => void) | null = null
  onclose: ((event: { code: number; reason: string }) => void) | null = null
  onerror: ((event: unknown) => void) | null = null

  constructor(
    readonly url: string,
    private readonly sent: string[],
    private readonly closes: number[],
  ) {}

  send(data: string): void {
    this.sent.push(data)
  }

  close(code?: number): void {
    this.closes.push(code ?? 1005)
  }
}

const tick = () => new Promise<void>((resolve) => setTimeout(resolve, 0))

async function until(what: string, ready: () => boolean): Promise<void> {
  for (let i = 0; i < 50 && !ready(); i++) await tick()
  if (!ready()) throw new Error(`timed out waiting for ${what}`)
}

async function settle(): Promise<void> {
  for (let i = 0; i < 5; i++) await tick()
}

function decode(text: string, vsn: string): Json {
  const value: unknown = JSON.parse(text)
  if (vsn === "1.0.0") {
    expect(Array.isArray(value), `vsn 1.0.0 frames are objects: ${text}`).toBe(false)
    const o = value as Json
    expect(Object.keys(o).sort()).toEqual(["event", "join_ref", "payload", "ref", "topic"])
    return o
  }
  expect(Array.isArray(value) && value.length === 5, `vsn 2.0.0 frames are arrays: ${text}`).toBe(
    true,
  )
  const [join_ref, ref, topic, event, payload] = value as unknown[]
  return { join_ref, ref, topic, event, payload }
}

function encode(frame: Json, vsn: string): string {
  if (vsn === "1.0.0") return JSON.stringify(frame)
  return JSON.stringify([frame.join_ref, frame.ref, frame.topic, frame.event, frame.payload])
}

function matches(actual: unknown, expected: unknown, path: string): void {
  if (typeof expected === "object" && expected !== null && !Array.isArray(expected)) {
    expect(typeof actual === "object" && actual !== null, path).toBe(true)
    for (const [k, v] of Object.entries(expected)) {
      const a = (actual as Json)[k]
      if (k === "change") expect(a, `${path}.${k}`).toEqual(v)
      else matches(a, v, `${path}.${k}`)
    }
    return
  }
  expect(actual, path).toEqual(expected)
}

async function run(v: Vector): Promise<void> {
  const { vsn } = v.client
  const sent: string[] = []
  const closes: number[] = []
  const connects: FakeSocket[] = []
  const outputs: Json[] = []
  const pending = new Map<string, { delay: number; fn: () => void }>()
  let socket: FakeSocket | null = null
  const timers: RealtimeTimers = {
    set(kind, delay, fn) {
      const timer = { delay, fn }
      pending.set(kind, timer)
      return () => {
        if (pending.get(kind) === timer) pending.delete(kind)
      }
    },
    now: () => v.client.now_ms ?? 0,
  }
  const tokens = [...(v.client.token_source ?? [])]
  const client = new RealtimeClient(v.client.url, v.client.api_key, {
    vsn,
    timers,
    ...(v.client.access_token !== undefined ? { accessToken: v.client.access_token } : {}),
    ...(v.client.token_source
      ? {
          getAccessToken: () => {
            outputs.push({ type: "token_request" })
            return Promise.resolve(tokens.shift() ?? null)
          },
        }
      : {}),
    webSocket: (url) => {
      const s = new FakeSocket(url, sent, closes)
      connects.push(s)
      return s
    },
    onError: (e) =>
      outputs.push({ type: "error", kind: e.kind, code: e.closeCode, fatal: e.fatal }),
  })
  const channels = new Map<string, RealtimeChannel>()
  for (const c of v.channels) {
    const channel = client.channel(c.name, {
      ...(c.database !== undefined ? { database: c.database } : {}),
      ...(c.after !== undefined ? { after: c.after } : {}),
    })
    c.bindings.forEach((b, i) => {
      channel.on("postgres_changes", b, (change) => {
        outputs.push({
          type: "change",
          channel: c.name,
          binding: i,
          change: JSON.parse(JSON.stringify(change)) as unknown,
        })
      })
    })
    channel.on("system", (notice) =>
      outputs.push({ type: "system", channel: c.name, payload: notice }),
    )
    channels.set(c.name, channel)
  }
  const channel = (name: unknown) => channels.get(name as string)!
  const idle = async (where: string) => {
    await settle()
    expect(sent, `${where}: frames sent`).toEqual([])
    expect(outputs, `${where}: outputs`).toEqual([])
    expect(
      connects.map((s) => s.url),
      `${where}: connects`,
    ).toEqual([])
    expect(closes, `${where}: closes`).toEqual([])
  }

  for (const [n, step] of v.steps.entries()) {
    const at = `${v.name} step ${n} (${step.op})`
    switch (step.op) {
      case "subscribe": {
        const name = step.channel as string
        channel(name).subscribe((status, error) => {
          const o: Json = { type: "status", channel: name, status }
          if (error) o.error = { kind: error.kind, message: error.message }
          outputs.push(o)
        })
        break
      }
      case "unsubscribe":
        void channel(step.channel).unsubscribe()
        break
      case "set_auth":
        client.setAuth(step.token as string)
        break
      case "disconnect":
        client.disconnect()
        break
      case "expect_connect":
        await until(`${at}: a connect`, () => connects.length > 0)
        socket = connects.shift()!
        expect(socket.url, at).toBe(step.url)
        break
      case "open":
        socket!.onopen?.({})
        break
      case "close":
        socket!.onclose?.({ code: step.code as number, reason: step.reason as string })
        break
      case "expect_closed":
        await until(`${at}: a close`, () => closes.length > 0)
        expect(closes.shift(), at).toBe(step.code)
        break
      case "expect_send":
        await until(`${at}: a frame`, () => sent.length > 0)
        expect(decode(sent.shift()!, vsn), at).toEqual(step.frame)
        break
      case "receive":
        socket!.onmessage?.({
          data: typeof step.text === "string" ? step.text : encode(step.frame as Json, vsn),
        })
        break
      case "expect":
        await until(`${at}: an output`, () => outputs.length > 0)
        matches(outputs.shift(), step.output, at)
        break
      case "expect_cursor":
        await settle()
        expect(channel(step.channel).cursor, at).toBe(step.cursor)
        break
      case "expect_timer":
        await until(`${at}: timer ${step.timer as string}`, () => pending.has(step.timer as string))
        expect(pending.get(step.timer as string)!.delay, at).toBe(step.delay_ms)
        break
      case "expect_no_timer":
        await settle()
        expect(pending.has(step.timer as string), at).toBe(false)
        break
      case "fire": {
        await until(`${at}: timer ${step.timer as string}`, () => pending.has(step.timer as string))
        const timer = pending.get(step.timer as string)!
        pending.delete(step.timer as string)
        timer.fn()
        break
      }
      case "expect_idle":
        await idle(at)
        break
      default:
        throw new Error(`${at}: unknown op`)
    }
  }
  await idle(`${v.name}: end`)
}

const files = readdirSync(dir)
  .filter((f) => f.endsWith(".json") && f !== "changes-token.json")
  .sort()

describe("realtime changes client (testdata/realtime-changes)", () => {
  it("has vectors", () => {
    expect(files.length).toBeGreaterThanOrEqual(10)
  })
  for (const file of files) {
    it(file, async () => {
      await run(load(file) as unknown as Vector)
    })
  }

  it("builds the endpoint from a URL with or without /websocket", () => {
    expect(new RealtimeClient("wss://h/realtime/v1/", "rtpk_1").endpoint).toBe(
      "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=2.0.0",
    )
    expect(
      new RealtimeClient("wss://h/realtime/v1/websocket", "rtpk_1", { vsn: "1.0.0" }).endpoint,
    ).toBe("wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=1.0.0")
  })
})

describe("createChangesToken (testdata/realtime-changes/changes-token.json)", () => {
  const vector = load("changes-token.json") as {
    binding: string
    cases: {
      input: { claims: Record<string, unknown>; ttl?: number }
      request: { method: string; path: string; body: unknown }
      response: { status: number; headers?: Record<string, string>; body: unknown }
      result?: unknown
      error?: { code: string; status: number }
    }[]
  }
  for (const [n, c] of vector.cases.entries()) {
    it(`case ${n}`, async () => {
      const seen: { method: string; path: string; body: unknown }[] = []
      const fetch = async (input: string, init?: RequestInit) => {
        const text = init?.body ? await new Response(init.body).text() : ""
        seen.push({
          method: init?.method ?? "GET",
          path: new URL(input).pathname,
          body: text ? (JSON.parse(text) as unknown) : undefined,
        })
        return Response.json(c.response.body, {
          status: c.response.status,
          headers: c.response.headers ?? {},
        })
      }
      const env = createEnv({
        url: "http://proxy",
        vars: { OPNGW_BINDINGS: JSON.stringify({ [vector.binding]: { kind: "realtime" } }) },
        fetch,
      })
      const rtc = realtime(vector.binding, env)
      if (c.error) {
        const error: unknown = await rtc.createChangesToken(c.input).catch((e: unknown) => e)
        expect(error).toBeInstanceOf(OpngwError)
        expect((error as OpngwError).code).toBe(c.error.code)
        expect((error as OpngwError).status).toBe(c.error.status)
      } else {
        expect(await rtc.createChangesToken(c.input)).toEqual(c.result)
      }
      expect(seen).toEqual([c.request])
    })
  }
})
