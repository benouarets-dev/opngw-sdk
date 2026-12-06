import { mkdtempSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { DatabaseSync } from "node:sqlite"
import { afterEach, describe, expect, it, vi } from "vitest"

import { AnalyticsEngineDataset } from "../src/analytics-engine.js"
import { DevClock, startDevRuntime, type DevRuntime } from "../src/dev/index.js"
import { analyticsEngine, createEnv } from "../src/env.js"
import { BindingNotFoundError, WrongKindError } from "../src/errors.js"
import { analytics_engine } from "../src/workerd.js"

function fake(status = 204) {
  const sent: { path: string; points: Record<string, unknown>[] }[] = []
  const fetch = async (input: string, init?: RequestInit) => {
    const text = await new Response(init?.body).text()
    sent.push({
      path: new URL(input).pathname,
      points: (JSON.parse(text) as { data_points: Record<string, unknown>[] }).data_points,
    })
    return status === 204
      ? new Response(null, { status })
      : Response.json({ error: { code: "invalid", message: "no" } }, { status })
  }
  const env = createEnv({
    url: "http://proxy",
    vars: {
      OPNGW_BINDINGS: JSON.stringify({
        events: { kind: "analytics_engine", dataset: "events" },
        db: { kind: "sqlite" },
      }),
    },
    fetch,
  })
  return { sent, env, events: analyticsEngine("events", env) }
}

afterEach(() => vi.restoreAllMocks())

describe("analytics engine binding", () => {
  it("checks points with Cloudflare's limits and messages", () => {
    const { events } = fake()
    const message = (point: unknown) => {
      try {
        events.writeDataPoint(point as never)
      } catch (err) {
        expect(err).toBeInstanceOf(TypeError)
        return (err as Error).message
      }
      return "no error"
    }
    expect(message({ blobs: Array(21).fill("x") })).toBe(
      "writeDataPoint(): Maximum of 20 blobs supported.",
    )
    expect(message({ doubles: Array(21).fill(1) })).toBe(
      "writeDataPoint(): Maximum of 20 doubles supported.",
    )
    expect(message({ indexes: ["a", "b"] })).toBe(
      "writeDataPoint(): Maximum of 1 indexes supported.",
    )
    expect(message({ indexes: ["ü".repeat(49)] })).toBe(
      "writeDataPoint(): Size of indexes[0] exceeds 96 bytes).",
    )
    expect(message({ blobs: ["x".repeat(8000), new Uint8Array(8001)] })).toBe(
      "writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes).",
    )
    expect(message({ doubles: [Number.NaN] })).toBe("writeDataPoint(): doubles are finite numbers")
    expect(message({ blobs: ["x".repeat(8000), null, "y".repeat(8000)] })).toBe("no error")
  })

  it("sends the points of one turn together, at most 250 per request", async () => {
    const { sent, events } = fake()
    events.writeDataPoint({ blobs: ["a", null, new Uint8Array([104, 105])], doubles: [1.5] })
    events.writeDataPoint({ indexes: ["k"] })
    events.writeDataPoint()
    expect(sent).toHaveLength(0)
    await events.flush()
    expect(sent).toEqual([
      {
        path: "/v1/analytics_engine/events/write",
        points: [
          { blobs: ["a", null, { base64: "aGk=" }], doubles: [1.5] },
          { indexes: ["k"] },
          {},
        ],
      },
    ])
    for (let i = 0; i < 300; i++) events.writeDataPoint({ doubles: [i] })
    await events.flush()
    expect(sent.slice(1).map((s) => s.points.length)).toEqual([250, 50])
  })

  it("logs failed sends instead of throwing", async () => {
    const error = vi.spyOn(console, "error").mockImplementation(() => undefined)
    const { events } = fake(400)
    events.writeDataPoint({ blobs: ["a"] })
    await events.flush()
    expect(error).toHaveBeenCalledOnce()
  })

  it("refuses missing and other bindings", () => {
    const { env } = fake()
    expect(() => analyticsEngine("nope", env)).toThrow(BindingNotFoundError)
    expect(() => analyticsEngine("db", env)).toThrow(WrongKindError)
  })

  it("gives isolates a dataset per invocation whose sends go to waitUntil", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined)
    const bodies: string[] = []
    const dataset = analytics_engine({
      name: "events",
      rpc: {
        fetch: (_input, init) => {
          bodies.push(init?.body as string)
          return Promise.resolve(new Response(null, { status: 204 }))
        },
      },
    })
    expect(dataset).toBeInstanceOf(AnalyticsEngineDataset)
    expect(
      (dataset as unknown as Record<symbol, unknown>)[Symbol.for("opngw.analytics_engine")],
    ).toBe(true)
    const waited: Promise<unknown>[] = []
    const invocation = dataset.withContext({ waitUntil: (p) => void waited.push(p) })
    for (let i = 0; i < 251; i++) invocation.writeDataPoint({ doubles: [i] })
    await Promise.resolve()
    expect(waited).toHaveLength(1)
    await Promise.all(waited)
    expect((JSON.parse(bodies[0]!) as { data_points: unknown[] }).data_points).toHaveLength(250)
    expect(warn).toHaveBeenCalledOnce()
  })
})

describe("analytics engine in the dev runtime", () => {
  const open: DevRuntime<never>[] = []
  afterEach(async () => {
    await Promise.all(open.splice(0).map((r) => r.close()))
  })

  it("stores rows in state.sqlite's data_points and checks points", async () => {
    const dir = mkdtempSync(join(tmpdir(), "opngw-dev-ae-"))
    const clock = new DevClock(new Date("2026-12-04T10:00:00.000Z"))
    const runtime = await startDevRuntime<never>({
      dir,
      clock,
      bindings: { events: { kind: "analytics_engine" } },
    })
    open.push(runtime)
    expect(JSON.parse(runtime.bindingsJson())).toEqual({
      events: { kind: "analytics_engine", dataset: "events" },
    })
    const events = analyticsEngine("events", runtime.env())
    events.writeDataPoint({ blobs: ["/home", null], doubles: [2], indexes: ["u1"] })
    events.writeDataPoint({ blobs: [new Uint8Array([0xff, 0x41])] })
    await events.flush()
    const db = new DatabaseSync(join(dir, "state.sqlite"))
    const rows = db
      .prepare(
        "SELECT dataset, timestamp, index1, blob1, blob2, blob3, double1, double2 FROM data_points ORDER BY rowid",
      )
      .all()
    db.close()
    expect(rows).toEqual([
      {
        dataset: "events",
        timestamp: Date.parse("2026-12-04T10:00:00.000Z"),
        index1: "u1",
        blob1: "/home",
        blob2: "",
        blob3: "",
        double1: 2,
        double2: 0,
      },
      {
        dataset: "events",
        timestamp: Date.parse("2026-12-04T10:00:00.000Z"),
        index1: "",
        blob1: "�A",
        blob2: "",
        blob3: "",
        double1: 0,
        double2: 0,
      },
    ])
    const res = await fetch(`${runtime.url}/v1/analytics_engine/events/write`, {
      method: "POST",
      body: JSON.stringify({ data_points: [{}, { indexes: ["a", "b"] }] }),
    })
    expect(res.status).toBe(400)
    expect(await res.json()).toEqual({
      error: { code: "invalid", message: "writeDataPoint(): Maximum of 1 indexes supported." },
    })
  })
})
