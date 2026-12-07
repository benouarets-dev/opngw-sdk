/**
 * Analytics Engine (opngw ADR-0140): the `analytics_engine` binding writes data points into a
 * dataset of the tenant, like Cloudflare Workers Analytics Engine's `analytics_engine_datasets`.
 * `writeDataPoint` checks the point with Cloudflare's limits and messages (a `TypeError`, as
 * workerd throws), then sends it without waiting: points written in the same turn go out in one
 * request of the bindings RPC (`POST /v1/analytics_engine/{name}/write`, at most 250 points).
 * Failed sends are logged, never thrown. Data is read with the control plane's SQL API.
 *
 * ```ts
 * env.EVENTS.writeDataPoint({ blobs: ["/home", "DE"], doubles: [1, 0.25], indexes: ["user-1"] })
 * await env.EVENTS.flush() // opngw's: waits for everything written so far
 * ```
 */

import { encodeBase64 } from "./base64.js"

/** One blob or index: text, bytes or `null` (stored as `""`). */
export type AnalyticsEngineValue = ArrayBuffer | ArrayBufferView | string | null

/** A data point, as Cloudflare's `AnalyticsEngineDataPoint`. */
export interface AnalyticsEngineDataPoint {
  indexes?: AnalyticsEngineValue[]
  doubles?: number[]
  blobs?: AnalyticsEngineValue[]
}

/** A blob or index on the wire: a string, `{"base64": …}` for bytes, or `null`. */
export type AnalyticsEngineWireValue = string | { base64: string } | null

/** A data point on the wire of the bindings RPC. */
export interface AnalyticsEngineWirePoint {
  blobs?: AnalyticsEngineWireValue[]
  doubles?: number[]
  indexes?: AnalyticsEngineWireValue[]
}

/** How a dataset reaches the bindings proxy. */
export interface AnalyticsEngineBackend {
  write(points: AnalyticsEngineWirePoint[]): Promise<void>
}

/** What `withContext` needs of an invocation's `ctx`. */
export interface AnalyticsEngineContext {
  waitUntil(promise: Promise<unknown>): void
}

/** Marks datasets so the isolate's entry module can find them in `env`. */
const MARK: unique symbol = Symbol.for("opngw.analytics_engine") as never

/** Cloudflare's limits. */
const MAX_BLOBS = 20
const MAX_DOUBLES = 20
const MAX_INDEXES = 1
const MAX_BLOB_BYTES = 16_000
const MAX_INDEX_BYTES = 96
/** Points of one request, and of one invocation in isolates. */
const MAX_POINTS = 250

const utf8 = new TextEncoder()

function fail(message: string): never {
  throw new TypeError(`writeDataPoint(): ${message}`)
}

function list(point: AnalyticsEngineDataPoint, key: keyof AnalyticsEngineDataPoint): unknown[] {
  const value = point[key]
  if (value === undefined || value === null) return []
  if (!Array.isArray(value)) fail(`${key} is an array`)
  return value
}

/** A blob or index on the wire and its size in bytes. */
function wireValue(value: unknown, what: string): [AnalyticsEngineWireValue, number] {
  if (value === null || value === undefined) return [null, 0]
  if (typeof value === "string") return [value, utf8.encode(value).length]
  let bytes: Uint8Array | undefined
  if (value instanceof ArrayBuffer) bytes = new Uint8Array(value)
  else if (ArrayBuffer.isView(value))
    bytes = new Uint8Array(value.buffer, value.byteOffset, value.byteLength)
  if (!bytes) fail(`${what} is a string, an ArrayBuffer or null`)
  return [{ base64: encodeBase64(bytes) }, bytes.length]
}

/** Checks a point with Cloudflare's limits and messages; its wire form. */
export function encodeDataPoint(point: AnalyticsEngineDataPoint = {}): AnalyticsEngineWirePoint {
  if (typeof point !== "object" || point === null) fail("a data point is an object")
  const blobs = list(point, "blobs")
  const doubles = list(point, "doubles")
  const indexes = list(point, "indexes")
  if (doubles.length > MAX_DOUBLES) fail(`Maximum of ${MAX_DOUBLES} doubles supported.`)
  if (blobs.length > MAX_BLOBS) fail(`Maximum of ${MAX_BLOBS} blobs supported.`)
  if (indexes.length > MAX_INDEXES) fail(`Maximum of ${MAX_INDEXES} indexes supported.`)
  let size = 0
  const wireBlobs = blobs.map((b) => {
    const [v, n] = wireValue(b, "a blob")
    size += n
    return v
  })
  if (size > MAX_BLOB_BYTES) fail(`Cumulative size of blobs exceeds ${MAX_BLOB_BYTES} bytes).`)
  const wireIndexes = indexes.map((i) => {
    const [v, n] = wireValue(i, "an index")
    if (n > MAX_INDEX_BYTES) fail(`Size of indexes[0] exceeds ${MAX_INDEX_BYTES} bytes).`)
    return v
  })
  for (const d of doubles) {
    if (typeof d !== "number" || !Number.isFinite(d)) fail("doubles are finite numbers")
  }
  const out: AnalyticsEngineWirePoint = {}
  if (point.blobs != null) out.blobs = wireBlobs
  if (point.doubles != null) out.doubles = doubles as number[]
  if (point.indexes != null) out.indexes = wireIndexes
  return out
}

/**
 * A dataset of Analytics Engine. In isolates every invocation gets its own dataset from
 * {@link AnalyticsEngineDataset.withContext}, whose sends go to `ctx.waitUntil`.
 */
export class AnalyticsEngineDataset {
  readonly kind = "analytics_engine" as const
  readonly [MARK] = true
  private pending: AnalyticsEngineWirePoint[] = []
  private scheduled = false
  private written = 0
  private readonly inflight = new Set<Promise<void>>()

  constructor(
    readonly name: string,
    private readonly backend: AnalyticsEngineBackend,
    private readonly ctx?: AnalyticsEngineContext,
  ) {}

  /**
   * Checks the point (throws a `TypeError` with Cloudflare's message) and sends it in the
   * background with the other points of this turn.
   */
  writeDataPoint(point?: AnalyticsEngineDataPoint): void {
    const wire = encodeDataPoint(point)
    if (this.ctx) {
      if (this.written >= MAX_POINTS) {
        console.warn(
          `analytics engine ${this.name}: more than ${MAX_POINTS} data points in one invocation; the point is dropped`,
        )
        return
      }
      this.written++
    }
    this.pending.push(wire)
    if (!this.scheduled) {
      this.scheduled = true
      queueMicrotask(() => this.send())
    }
  }

  /** Waits until everything written so far is sent (opngw's; Cloudflare has none). */
  async flush(): Promise<void> {
    this.send()
    while (this.inflight.size > 0) await Promise.all([...this.inflight])
  }

  /** The dataset of one invocation: its sends go to `ctx.waitUntil`, at most 250 points. */
  withContext(ctx: AnalyticsEngineContext): AnalyticsEngineDataset {
    return new AnalyticsEngineDataset(this.name, this.backend, ctx)
  }

  private send(): void {
    this.scheduled = false
    const points = this.pending
    this.pending = []
    for (let i = 0; i < points.length; i += MAX_POINTS) {
      const sent: Promise<void> = this.backend
        .write(points.slice(i, i + MAX_POINTS))
        .catch((err: unknown) => {
          console.error(`analytics engine ${this.name}: writing data points failed:`, err)
        })
        .finally(() => this.inflight.delete(sent))
      this.inflight.add(sent)
      this.ctx?.waitUntil(sent)
    }
  }
}
