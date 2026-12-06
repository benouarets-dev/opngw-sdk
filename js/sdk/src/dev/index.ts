/**
 * `@opngw/sdk/dev`: a local opngw for development and tests (Node only). SQLite bindings on files
 * or in memory (D1's semantics), buckets with conditions, ranges, metadata and versions, KV with
 * expiration, queues with consumers, retries and dead-letter queues, a workflow engine, cron,
 * service and PostgreSQL bindings, all behind a bindings RPC server (version 1), so this SDK
 * (`runtime.env()`), any other SDK or a container (`runtime.environ()`) uses it unchanged.
 *
 * ```ts
 * const dev = await startDevRuntime({
 *   bindings: { db: { kind: "sqlite" }, jobs: { kind: "queue", consumer: { deadLetter: "dlq" } }, dlq: { kind: "queue" } },
 *   invocations: { queue: handleJobs },
 * })
 * await dev.env().jobs.send({ id: 1 })
 * await dev.drain()
 * ```
 */
import { createServer, type IncomingMessage, type ServerResponse } from "node:http"
import type { AddressInfo } from "node:net"
import { join } from "node:path"
import { randomBytes } from "node:crypto"

import { createEnv, type BindingConfig, type Env } from "../env.js"
import { OpngwError } from "../errors.js"
import {
  handleOpngw,
  QUEUE_PATH,
  SCHEDULED_PATH,
  TOKEN_VARIABLE,
  WORKFLOW_PATH,
  type InvocationOptions,
} from "../invocations.js"
import { LocalSqliteExecutor } from "../local-sqlite.js"
import { parseConnectionString } from "../postgres.js"
import { WireBigInt } from "../values.js"
import type { WireStatement } from "../transport.js"
import {
  WorkflowTestEngine,
  type WorkflowClock,
  type WorkflowTestInstance,
} from "../testing/workflow-engine.js"
import { Cron } from "./cron.js"
import { checkEmailPolicy, DevMailbox } from "./email.js"
import { DevVectorIndex } from "./vectorize.js"
import { writeDataPoints } from "./analytics-engine.js"
import { devImagesInfo, devImagesTransform } from "./images.js"
import {
  httpDate,
  invalid,
  RpcFailure,
  State,
  versionIdOf,
  type Conditions,
  type QueueSettings,
} from "./state.js"

export { Cron } from "./cron.js"

/** The runtime's time: the real clock, or a virtual one (`new DevClock(start)`). */
export class DevClock implements WorkflowClock {
  private t: number | undefined
  constructor(start?: Date) {
    this.t = start?.getTime()
  }
  get virtual(): boolean {
    return this.t !== undefined
  }
  now(): number {
    return this.t ?? Date.now()
  }
  /** Moves a virtual clock forward to `ms`. */
  set(ms: number): void {
    if (this.t !== undefined && ms > this.t) this.t = ms
  }
  advance(ms: number): void {
    this.set(this.now() + ms)
  }
}

/** A queue's consumer (the manifest's `triggers.queues` entry); retries apply to pulls too. */
export interface DevConsumer {
  /** 1–100; default 10. */
  batchSize?: number
  /** Default 3. */
  retries?: number
  /** Seconds a retried message waits that names no delay of its own. */
  retryDelay?: number
  deadLetter?: string
}

/** One binding of the dev runtime. */
export interface DevBinding {
  kind:
    | "sqlite"
    | "bucket"
    | "kv"
    | "queue"
    | "workflow"
    | "service"
    | "postgres"
    | "email"
    | "vectorize"
    | "images"
    | "browser"
    | "stream"
    | "media"
    | "realtime"
    | "analytics_engine"
  /** SQLite: the database file; default `<dir>/<name>.sqlite`, or memory without `dir`. */
  file?: string
  /** Bucket: keep every version of the objects (opngw ADR-0107). */
  versioning?: boolean
  /** Queue: deliver batches to the runtime's invocations target. */
  consumer?: DevConsumer
  /** Queue: seconds every message waits that names no delay of its own. */
  deliveryDelay?: number
  /** Workflow: the name in each call; default the binding's name. */
  workflow?: string
  /** Workflow: the component's `workflow.retries`; default 3. */
  retries?: number
  /** Service: a URL, or a fetch handler in this process. */
  target?: string
  fetch?: (request: Request) => Response | Promise<Response>
  /** PostgreSQL: what `GET /v1/postgres/{name}` answers. */
  connectionString?: string
  ownerConnectionString?: string
  /**
   * Email: the senders the binding allows (addresses, or domains for any address there); every
   * message is kept (`<dir>/email/<name>/<id>.eml`) and logged instead of sent.
   */
  allowedSenderAddresses?: string[]
  /** Email: the one recipient every message must go to; excludes `allowedDestinationAddresses`. */
  destinationAddress?: string
  /** Email: the recipients the binding allows. */
  allowedDestinationAddresses?: string[]
  /** Vector index (opngw ADR-0126): fixed dimensions; without, the first write fixes them. */
  dimensions?: number | null
  /** Vector index: cosine (default), euclidean or dot-product. */
  metric?: string
  /** Vector index: properties with a metadata index and their types. */
  metadataIndexes?: Record<string, string>
  /** Analytics Engine (opngw ADR-0140): the dataset; default the binding's name. */
  dataset?: string
}

export interface DevRuntimeOptions<E = unknown> {
  bindings: Record<string, DevBinding>
  /** Keeps the state across runs (`state.sqlite`, `<name>.sqlite`); default memory. */
  dir?: string
  /** Cron expressions (five fields, UTC) fired at the invocations target. */
  crons?: string[]
  /** The component in this process: `handleOpngw`'s options (scheduled, queue, workflows, env). */
  invocations?: InvocationOptions<E>
  /** Or a component's URL (a container) that answers `POST /.opngw/v1/…`. */
  target?: string
  /** The invocation token; default `OPNGW_INVOCATION_TOKEN`, `invocations.token` or a random one. */
  token?: string
  /** Default the real clock. */
  clock?: DevClock
  /** Where the RPC listens; default 127.0.0.1 on a free port (0.0.0.0 serves containers). */
  host?: string
  port?: number
}

export interface QueueDelivery {
  messages: number
  acked: number
  retried: number
  error?: string
}

interface Bound {
  name: string
  config: DevBinding
  sqlite?: LocalSqliteExecutor
  engine?: WorkflowTestEngine
  mailbox?: DevMailbox
  vectors?: DevVectorIndex
  instances: Map<string, WorkflowTestInstance>
  settings: QueueSettings
}

const WIRE_STATUS: Record<string, string> = { retrying: "running", sleeping: "waiting" }
const KINDS: Record<string, string> = {
  sqlite: "sqlite",
  buckets: "bucket",
  postgres: "postgres",
  service: "service",
  kv: "kv",
  queue: "queue",
  workflow: "workflow",
  email: "email",
  vectorize: "vectorize",
  images: "images",
  analytics_engine: "analytics_engine",
}

function parseExact(text: string): unknown {
  return JSON.parse(text, (_k, value: unknown, context?: { source?: string }) =>
    typeof value === "number" &&
    !Number.isSafeInteger(value) &&
    context?.source !== undefined &&
    /^-?\d+$/.test(context.source)
      ? new WireBigInt(BigInt(context.source))
      : value,
  )
}

async function readBody(req: IncomingMessage): Promise<Uint8Array> {
  const chunks: Buffer[] = []
  for await (const chunk of req) chunks.push(chunk as Buffer)
  return new Uint8Array(Buffer.concat(chunks))
}

type Answer = { status: number; headers?: Record<string, string>; body?: Uint8Array | string }

const json = (status: number, value: unknown, headers: Record<string, string> = {}): Answer => ({
  status,
  headers: { "content-type": "application/json", ...headers },
  body: JSON.stringify(value),
})

/** A local opngw: bindings, queues, workflows and cron behind a bindings RPC server. */
export class DevRuntime<E = unknown> {
  readonly clock: DevClock
  readonly token: string
  url = ""
  private readonly state: State
  private readonly bound = new Map<string, Bound>()
  private readonly crons: Cron[]
  private readonly fired = new Map<string, number>()
  private server: ReturnType<typeof createServer> | undefined
  private timer: ReturnType<typeof setInterval> | undefined

  constructor(private readonly options: DevRuntimeOptions<E>) {
    this.clock = options.clock ?? new DevClock()
    this.crons = (options.crons ?? []).map((c) => new Cron(c))
    this.token =
      options.token ??
      process.env[TOKEN_VARIABLE] ??
      options.invocations?.token ??
      randomBytes(24).toString("hex")
    this.state = new State(options.dir && join(options.dir, "state.sqlite"), () => this.clock.now())
    for (const name of Object.keys(options.bindings).sort()) this.add(name, options.bindings[name]!)
  }

  private add(name: string, config: DevBinding): void {
    const c = config.consumer
    const bound: Bound = {
      name,
      config,
      instances: new Map(),
      settings: {
        retries: c?.retries ?? 3,
        retryDelay: c?.retryDelay ?? 0,
        deadLetter: c?.deadLetter,
        deliveryDelay: config.deliveryDelay ?? 0,
      },
    }
    if (config.kind === "sqlite") {
      const file =
        config.file ?? (this.options.dir ? join(this.options.dir, `${name}.sqlite`) : ":memory:")
      bound.sqlite = new LocalSqliteExecutor(file)
    } else if (config.kind === "workflow") bound.engine = this.engine(name, config)
    else if (config.kind === "email") {
      checkEmailPolicy(name, config)
      bound.mailbox = new DevMailbox(name, config, this.options.dir, () => this.clock.now())
    } else if (config.kind === "vectorize") {
      bound.vectors = new DevVectorIndex(
        name,
        {
          dimensions: config.dimensions,
          metric: config.metric,
          metadataIndexes: config.metadataIndexes,
        },
        () => this.clock.now(),
      )
    } else if (
      ![
        "bucket",
        "kv",
        "queue",
        "service",
        "postgres",
        "images",
        "browser",
        "stream",
        "media",
        "realtime",
        "analytics_engine",
      ].includes(config.kind)
    ) {
      throw new Error(
        `binding ${name}: kind ${config.kind as string} is not served by the dev runtime`,
      )
    }
    if (c && config.kind !== "queue")
      throw new Error(`binding ${name}: only a queue has a consumer`)
    this.bound.set(name, bound)
  }

  private engine(name: string, config: DevBinding): WorkflowTestEngine {
    const workflow = config.workflow ?? name
    const common = { name: workflow, retries: config.retries ?? 3, clock: this.clock }
    const classes = this.options.invocations?.workflows
    const Class = typeof classes === "function" ? classes : classes?.[workflow]
    if (Class) {
      const ctx = { waitUntil: () => undefined, passThroughOnException: () => undefined }
      const instance = new Class(ctx, this.options.invocations?.env ?? (undefined as E))
      return new WorkflowTestEngine({ ...common, workflow: instance })
    }
    return new WorkflowTestEngine({
      ...common,
      workflow: async (body) => {
        const res = await this.invoke(WORKFLOW_PATH, body)
        return { status: res.status, body: await res.json().catch(() => null) }
      },
    })
  }

  /** Starts the RPC server. */
  async listen(): Promise<this> {
    this.server = createServer((req, res) => void this.serve(req, res))
    const host = this.options.host ?? "127.0.0.1"
    await new Promise<void>((resolve) => this.server!.listen(this.options.port ?? 0, host, resolve))
    const { port } = this.server.address() as AddressInfo
    this.url = `http://${host === "0.0.0.0" ? "127.0.0.1" : host}:${port}`
    return this
  }

  private discovery(): Record<string, Record<string, unknown>> {
    const out: Record<string, Record<string, unknown>> = {}
    for (const [name, b] of this.bound) {
      out[name] = { kind: b.config.kind }
      if (b.engine) out[name].workflow = b.engine.name
      if (b.vectors) {
        out[name].dimensions = b.config.dimensions ?? null
        out[name].metric = b.config.metric ?? "cosine"
      }
      if (b.config.kind === "analytics_engine") out[name].dataset = b.config.dataset || name
    }
    return out
  }

  /** The value for `OPNGW_BINDINGS`. */
  bindingsJson(): string {
    return JSON.stringify(this.discovery())
  }

  /** `OPNGW_BINDINGS_URL`, `OPNGW_BINDINGS` and `OPNGW_INVOCATION_TOKEN` for another process. */
  environ(): Record<string, string> {
    return {
      OPNGW_BINDINGS_URL: this.url,
      OPNGW_BINDINGS: this.bindingsJson(),
      [TOKEN_VARIABLE]: this.token,
    }
  }

  /** This SDK's environment on the runtime's bindings. */
  env<T = Env>(): T {
    const bindings: Record<string, BindingConfig> = {}
    for (const [name, b] of this.bound) {
      bindings[name] =
        b.config.kind === "postgres" && b.config.connectionString
          ? { kind: "postgres", connectionString: b.config.connectionString }
          : ({ kind: b.config.kind } as BindingConfig)
    }
    return createEnv({ url: this.url, bindings, vars: {} }) as T
  }

  /** The engine of a workflow binding. */
  workflow(name: string): WorkflowTestEngine {
    const engine = this.bound.get(name)?.engine
    if (!engine) throw new Error(`${name} is not a workflow binding`)
    return engine
  }

  private async invoke(path: string, body: unknown): Promise<Response> {
    const request = new Request(`${this.options.target ?? "http://component"}${path}`, {
      method: "POST",
      headers: { "content-type": "application/json", authorization: `Bearer ${this.token}` },
      body: JSON.stringify(body),
    })
    if (this.options.invocations) {
      const res = await handleOpngw(request, { ...this.options.invocations, token: this.token })
      return res ?? new Response(null, { status: 404 })
    }
    if (!this.options.target) throw new Error("no invocations target (invocations or target)")
    return fetch(request)
  }

  /** Fires a cron trigger now (`POST /.opngw/v1/scheduled`). */
  async scheduled(
    cron: string,
    at = Math.floor(this.clock.now() / 60_000) * 60_000,
  ): Promise<void> {
    const res = await this.invoke(SCHEDULED_PATH, { cron, scheduled_time: at })
    if (res.status !== 200)
      throw new Error(`cron ${cron}: status ${res.status}: ${await res.text()}`)
  }

  /**
   * Hands one batch of a queue with a consumer to the invocations target with opngw's
   * semantics: undecided messages are acknowledged, any answer but 200 retries the batch, a
   * message retried after its last attempt moves to the dead-letter queue.
   */
  async deliverQueue(name: string): Promise<QueueDelivery> {
    const b = this.bound.get(name)
    if (!b?.config.consumer) throw new Error(`queue ${name} has no consumer`)
    const size = Math.min(Math.max(b.config.consumer.batchSize ?? 10, 1), 100)
    const pulled = this.state.queuePull(name, size, 15 * 60_000, b.settings)
    if (!pulled.length) return { messages: 0, acked: 0, retried: 0 }
    const leases = new Map(pulled.map((m) => [m.id, m.lease_id]))
    const messages = pulled.map((m) => ({ ...m, lease_id: undefined }))
    const delivery: QueueDelivery = { messages: pulled.length, acked: 0, retried: 0 }
    let answer:
      | { ack?: string[]; retry?: { id: string; delay_seconds?: number }[]; error?: string }
      | undefined
    try {
      const res = await this.invoke(QUEUE_PATH, { version: 1, queue: name, messages })
      if (res.status === 200) answer = (await res.json()) as typeof answer
      else delivery.error = `status ${res.status}: ${await res.text()}`
    } catch (error) {
      delivery.error = error instanceof Error ? error.message : String(error)
    }
    const acks: string[] = []
    const retries: { lease_id: string; delay_seconds?: number | null }[] = []
    if (!answer) for (const lease of leases.values()) retries.push({ lease_id: lease })
    else {
      if (answer.error) delivery.error = answer.error
      const retried = new Set<string>()
      for (const r of answer.retry ?? []) {
        const lease = leases.get(r.id)
        if (lease && !retried.has(r.id)) {
          retried.add(r.id)
          retries.push({ lease_id: lease, delay_seconds: r.delay_seconds ?? null })
        }
      }
      for (const [id, lease] of leases) if (!retried.has(id)) acks.push(lease)
    }
    Object.assign(delivery, this.state.queueAck(name, acks, retries, b.settings))
    return delivery
  }

  /**
   * Does what is due at the runtime's time once: cron fires of the current minute, one batch per
   * queue with a consumer, a call of every due workflow instance. Returns whether it did anything.
   */
  async tick(): Promise<boolean> {
    let did = false
    const minute = Math.floor(this.clock.now() / 60_000) * 60_000
    for (const c of this.crons) {
      const last = this.fired.get(c.expression)
      this.fired.set(c.expression, minute)
      if (last === undefined) continue
      for (let t = last + 60_000; t <= minute; t += 60_000) {
        if (minute - t <= 5 * 60_000 && c.matches(new Date(t))) {
          did = true
          await this.scheduled(c.expression, t).catch((error: unknown) =>
            console.error("opngw dev:", error),
          )
        }
      }
    }
    for (const name of [...this.bound.keys()].sort()) {
      const b = this.bound.get(name)!
      if (b.config.consumer) did = (await this.deliverQueue(name)).messages > 0 || did
      for (const instance of b.instances.values()) {
        if (instance.due) {
          did = true
          await instance.call()
        }
      }
    }
    return did
  }

  private nextDue(): number | undefined {
    let next: number | undefined
    const consider = (t: number | undefined) => {
      if (t !== undefined && (next === undefined || t < next)) next = t
    }
    for (const [name, b] of this.bound) {
      if (b.config.consumer) consider(this.state.queueNext(name))
      for (const i of b.instances.values()) {
        if (!i.ended && i.status !== "paused" && i.status !== "waiting") consider(i.nextAt)
      }
    }
    return next
  }

  /**
   * Does all work until nothing is left but waits for events and future cron fires; on a
   * virtual clock it moves the clock to the next delayed message, retry or sleep.
   */
  async drain(maxTicks = 10_000): Promise<void> {
    for (let n = 0; n < maxTicks; n++) {
      if (await this.tick()) continue
      const next = this.nextDue()
      if (next === undefined || !this.clock.virtual || next <= this.clock.now()) return
      this.clock.set(next)
    }
    throw new Error(`drain did not settle within ${maxTicks} ticks`)
  }

  /** Ticks every 250 ms on the real clock, as opngw's control plane and runners do. */
  start(): () => void {
    let running = false
    this.timer = setInterval(() => {
      if (running) return
      running = true
      this.tick()
        .catch((error: unknown) => console.error("opngw dev:", error))
        .finally(() => (running = false))
    }, 250)
    this.timer.unref()
    return () => clearInterval(this.timer)
  }

  async close(): Promise<void> {
    if (this.timer) clearInterval(this.timer)
    if (this.server) {
      this.server.closeAllConnections()
      await new Promise<void>((resolve) => this.server!.close(() => resolve()))
    }
    for (const b of this.bound.values()) await b.sqlite?.close()
    this.state.close()
  }

  // --- the bindings RPC ---------------------------------------------------------------------

  private async serve(req: IncomingMessage, res: ServerResponse): Promise<void> {
    let answer: Answer
    try {
      answer = await this.route(req)
    } catch (err) {
      const head = req.method === "HEAD"
      if (err instanceof RpcFailure && err.status === 304)
        answer = { status: 304, headers: err.headers }
      else if (err instanceof RpcFailure || err instanceof OpngwError) {
        const status = err instanceof RpcFailure ? err.status : err.status || 400
        const headers = {
          ...(err instanceof RpcFailure ? err.headers : {}),
          "x-opngw-error": err.code,
        }
        answer = head
          ? { status, headers }
          : json(status, { error: { code: err.code, message: err.message } }, headers)
      } else {
        const message = err instanceof Error ? err.message : String(err)
        answer = json(
          502,
          { error: { code: "unavailable", message } },
          { "x-opngw-error": "unavailable" },
        )
      }
    }
    const body =
      typeof answer.body === "string" ? new TextEncoder().encode(answer.body) : answer.body
    const headers = { ...answer.headers }
    if (body && !("content-length" in headers)) headers["content-length"] = String(body.length)
    res.writeHead(answer.status, headers)
    res.end(
      req.method === "HEAD" || answer.status === 204 || answer.status === 304 ? undefined : body,
    )
  }

  private lookup(name: string, kind: string): Bound {
    const b = this.bound.get(name)
    if (!b) throw new RpcFailure(404, "binding_not_found", `no binding ${name}`)
    if (b.config.kind !== kind)
      throw new RpcFailure(409, "wrong_kind", `${name} is a ${b.config.kind} binding`)
    return b
  }

  private async route(req: IncomingMessage): Promise<Answer> {
    const url = new URL(req.url ?? "/", "http://opngw-bindings")
    const method = req.method ?? "GET"
    const allow = (allowed: string) => {
      if (!allowed.split(", ").includes(method)) {
        throw new RpcFailure(405, "method_not_allowed", `use ${allowed}`, { allow: allowed })
      }
    }
    const unknown = () => new RpcFailure(404, "unknown_call", "no such call")
    const raw = (req.url ?? "/").split("?")[0]!
    if (raw === "/v1/bindings") {
      allow("GET")
      return json(200, { version: 1, bindings: this.discovery() })
    }
    const parts = raw.split("/")
    if (parts[1] === "v1" && parts[2] === "browser") {
      // Browsers run on opngw runners only (ADR-0130).
      throw new RpcFailure(
        501,
        "unsupported_in_dev",
        "browsers run on opngw runners (ADR-0130); use a deployed environment",
      )
    }
    if (parts[1] === "v1" && parts[2] === "realtime") {
      // TURN, the SFU and meetings run on opngw's edges, media nodes and control plane (ADR-0156).
      throw new RpcFailure(
        501,
        "unsupported_in_dev",
        "realtime bindings run on opngw (ADR-0156); use a deployed environment",
      )
    }
    if (parts[1] === "v1" && (parts[2] === "stream" || parts[2] === "media")) {
      // Videos and media jobs live on opngw's control plane (ADR-0131 §7): low fidelity.
      throw new RpcFailure(
        501,
        "unsupported_in_dev",
        `${parts[2]} bindings run on opngw's control plane (ADR-0131); use a deployed environment`,
      )
    }
    if (parts[1] !== "v1" || !parts[3] || !KINDS[parts[2]!]) throw unknown()
    const b = this.lookup(decodeURIComponent(parts[3]), KINDS[parts[2]!]!)
    const tail = parts.length > 4 ? parts.slice(4).join("/") : undefined
    const q = url.searchParams
    const limit = () => {
      const text = q.get("limit")
      if (!text) return 1000
      const n = Number(text)
      if (!Number.isInteger(n) || n < 1 || n > 1000) throw invalid("limit must be 1-1000")
      return n
    }
    const body = async () => {
      try {
        return (parseExact(new TextDecoder().decode(await readBody(req)) || "{}") ?? {}) as Record<
          string,
          unknown
        >
      } catch {
        throw invalid("the body is not valid JSON")
      }
    }
    const header = (name: string) => {
      const v = req.headers[name]
      return Array.isArray(v) ? v.join(", ") : v
    }

    switch (b.config.kind) {
      case "sqlite": {
        if (tail !== "query") throw unknown()
        allow("POST")
        const data = await body()
        const raw = Array.isArray(data.batch) ? (data.batch as Record<string, unknown>[]) : [data]
        if (raw.length < 1 || raw.length > 100) throw invalid("1 to 100 statements")
        const statements: WireStatement[] = raw.map((s) => {
          if (typeof s.sql !== "string" || !s.sql.trim()) throw invalid("sql is missing")
          return {
            sql: s.sql,
            params: (Array.isArray(s.params) ? s.params : []) as WireStatement["params"],
          }
        })
        const session = header("x-opngw-session")
        return json(200, await b.sqlite!.query(statements, session ?? undefined))
      }
      case "bucket": {
        if (tail === "objects" || tail === "versions") {
          allow("GET")
          const prefix = q.get("prefix") ?? ""
          const cursor = q.get("cursor") ?? ""
          return json(
            200,
            tail === "objects"
              ? this.state.bucketList(b.name, prefix, q.get("delimiter") ?? "", cursor, limit())
              : this.state.bucketVersions(b.name, prefix, cursor, limit()),
          )
        }
        if (!tail?.startsWith("objects/")) throw unknown()
        let key: string
        try {
          key = decodeURIComponent(tail.slice("objects/".length))
        } catch {
          throw invalid("the key is not UTF-8")
        }
        if (!key || new TextEncoder().encode(key).length > 1024)
          throw invalid("a key has 1 to 1024 bytes")
        const versionId = q.has("version_id") ? q.get("version_id")! : undefined
        if (versionId !== undefined && (!versionId || versionId.length > 1024)) {
          throw invalid("version_id is 1 to 1024 bytes")
        }
        const versioned = b.config.versioning ?? false
        const conditions: Conditions = {}
        for (const h of [
          "if-match",
          "if-none-match",
          "if-unmodified-since",
          "if-modified-since",
        ] as const) {
          const v = header(h)
          if (v) conditions[h] = v
        }
        if (method === "GET" || method === "HEAD") {
          const got = this.state.bucketGet(b.name, key, versionId, header("range"), conditions)
          const o = got.object
          const headers: Record<string, string> = {
            etag: `"${o.etag}"`,
            "last-modified": httpDate(o.uploaded),
            "content-length": String(got.body.length),
            "accept-ranges": "bytes",
            ...o.http,
          }
          for (const [k, v] of Object.entries(o.custom)) headers[`x-opngw-meta-${k}`] = v
          if (versioned || o.version !== null) headers["x-opngw-version-id"] = versionIdOf(o)
          if (got.part) headers["content-range"] = `bytes ${got.part[0]}-${got.part[1]}/${o.size}`
          return { status: got.part ? 206 : 200, headers, body: got.body }
        }
        if (method === "PUT") {
          const http: Record<string, string> = {}
          for (const h of [
            "content-type",
            "content-language",
            "content-disposition",
            "content-encoding",
            "cache-control",
          ]) {
            const v = header(h)
            if (v) http[h] = v
          }
          const custom: Record<string, string> = {}
          let size = 0
          for (const [k, v] of Object.entries(req.headers)) {
            if (k.startsWith("x-opngw-meta-") && typeof v === "string") {
              if (!/^[\x20-\x7e\t]*$/.test(v)) throw invalid("metadata values are ASCII")
              custom[k.slice("x-opngw-meta-".length)] = v
              size += k.length - "x-opngw-meta-".length + v.length
            }
          }
          if (size > 2048)
            throw new RpcFailure(413, "too_large", "custom metadata has at most 2 KiB")
          const stored = this.state.bucketPut(
            b.name,
            key,
            await readBody(req),
            http,
            custom,
            conditions,
            versioned,
          )
          return json(
            200,
            stored,
            stored.version_id ? { "x-opngw-version-id": stored.version_id } : {},
          )
        }
        if (method === "DELETE") {
          const { version, marker } = this.state.bucketDelete(b.name, key, versionId, versioned)
          const headers: Record<string, string> = {}
          if (version) headers["x-opngw-version-id"] = version
          if (marker) headers["x-opngw-delete-marker"] = "true"
          return { status: 204, headers }
        }
        allow("GET, HEAD, PUT, DELETE")
        throw unknown()
      }
      case "kv": {
        if (tail === "keys") {
          allow("GET")
          return json(
            200,
            this.state.kvList(b.name, q.get("prefix") ?? "", q.get("cursor") ?? "", limit()),
          )
        }
        if (!tail?.startsWith("values/")) throw unknown()
        const key = decodeURIComponent(tail.slice("values/".length))
        if (!key || new TextEncoder().encode(key).length > 512 || key.includes("\0")) {
          throw invalid("a key has 1 to 512 bytes of UTF-8 and no NUL")
        }
        if (method === "GET") {
          const entry = this.state.kvGet(b.name, key)
          const headers: Record<string, string> = { "content-type": "application/octet-stream" }
          if (entry.metadata !== null)
            headers["x-opngw-kv-metadata"] = encodeURIComponent(entry.metadata)
          if (entry.expiration !== null) headers["x-opngw-kv-expiration"] = String(entry.expiration)
          return { status: 200, headers, body: entry.value }
        }
        if (method === "PUT") {
          const expiration = Number(q.get("expiration") ?? 0)
          const ttl = Number(q.get("expiration_ttl") ?? 0)
          if (!Number.isInteger(expiration) || !Number.isInteger(ttl))
            throw invalid("expiration is seconds")
          const meta = header("x-opngw-kv-metadata")
          this.state.kvPut(
            b.name,
            key,
            await readBody(req),
            meta ? decodeURIComponent(meta) : undefined,
            expiration,
            ttl,
          )
          return { status: 204 }
        }
        if (method === "DELETE") {
          this.state.kvDelete(b.name, key)
          return { status: 204 }
        }
        allow("GET, PUT, DELETE")
        throw unknown()
      }
      case "queue": {
        allow("POST")
        const data = await body()
        if (tail === "messages") {
          const messages = Array.isArray(data.messages) ? data.messages : []
          return json(200, { ids: this.state.queueSend(b.name, messages as never, b.settings) })
        }
        if (tail === "pull") {
          const size = (data.batch_size as number | undefined) ?? 10
          const visibility = (data.visibility_timeout_ms as number | undefined) ?? 30_000
          if (!Number.isInteger(size) || size < 1 || size > 100)
            throw invalid("batch_size is 1 to 100")
          if (!Number.isInteger(visibility) || visibility < 1 || visibility > 12 * 3_600_000) {
            throw invalid("visibility_timeout_ms is at most 12 hours")
          }
          return json(200, { messages: this.state.queuePull(b.name, size, visibility, b.settings) })
        }
        if (tail === "ack") {
          const acks = Array.isArray(data.acks) ? (data.acks as string[]) : []
          const retries = Array.isArray(data.retries) ? (data.retries as never[]) : []
          return json(200, this.state.queueAck(b.name, acks, retries, b.settings))
        }
        throw unknown()
      }
      case "workflow":
        return this.routeWorkflow(b, method, tail, body, allow)
      case "email": {
        const mailbox = b.mailbox!
        if (tail === "send" || tail === "send_raw") {
          allow("POST")
          const body = await readBody(req)
          const key = header("idempotency-key")
          const sent =
            tail === "send" ? mailbox.sendBuilder(body, key) : mailbox.sendMime(body, key)
          return json(sent.status, sent.answer, sent.headers)
        }
        if (tail === "messages") {
          allow("POST")
          const sent = mailbox.send(await readBody(req), header("idempotency-key"))
          return json(sent.status, sent.view, sent.headers)
        }
        if (!tail?.startsWith("messages/") || tail.split("/").length !== 2) throw unknown()
        allow("GET")
        return json(200, mailbox.status(decodeURIComponent(tail.slice("messages/".length))))
      }
      case "vectorize": {
        const index = b.vectors!
        if (tail === undefined) {
          allow("GET")
          return json(200, index.describe())
        }
        allow("POST")
        switch (tail) {
          case "insert":
            return json(200, index.insert(await body()))
          case "upsert":
            return json(200, index.upsert(await body()))
          case "query":
            return json(200, index.query(await body()))
          case "get_by_ids":
            return json(200, index.getByIds(await body()))
          case "delete_by_ids":
            return json(200, index.deleteByIds(await body()))
          default:
            throw unknown()
        }
      }
      case "analytics_engine": {
        if (tail !== "write") throw unknown()
        allow("POST")
        writeDataPoints(this.state.db, b.config.dataset || b.name, this.clock.now(), await body())
        return { status: 204 }
      }
      case "images": {
        // Low fidelity (ADR-0131 §2): headers read, images passed through.
        allow("POST")
        if (tail === "info") return json(200, devImagesInfo(await readBody(req)))
        if (tail !== "transform") throw unknown()
        const out = await devImagesTransform(await readBody(req), header("content-type"))
        return { status: 200, headers: out.headers, body: out.body }
      }
      case "postgres": {
        if (tail !== undefined) throw unknown()
        allow("GET")
        const role = q.get("role") ?? "app"
        if (role !== "app" && role !== "owner") throw invalid("role is app or owner")
        const text =
          role === "owner"
            ? (b.config.ownerConnectionString ?? b.config.connectionString)
            : b.config.connectionString
        if (!text) throw new RpcFailure(502, "unavailable", "the binding has no connection string")
        const info = parseConnectionString(text)
        return json(200, {
          connection_string: text,
          host: info.host,
          port: info.port,
          database: info.database,
          user: info.user,
          password: info.password,
        })
      }
      case "browser":
      case "stream":
      case "media":
      case "realtime":
        // Answered above: unsupported_in_dev.
        throw unknown()
      case "service": {
        const path = `/${tail ?? ""}${url.search}`
        const headers = new Headers()
        for (const [k, v] of Object.entries(req.headers)) {
          if (
            typeof v === "string" &&
            !["host", "connection", "content-length", "transfer-encoding"].includes(k)
          ) {
            headers.set(k, v)
          }
        }
        headers.set("x-opngw-caller", "dev/local")
        const data = method === "GET" || method === "HEAD" ? undefined : await readBody(req)
        const init: RequestInit = {
          method,
          headers,
          redirect: "manual",
          ...(data ? { body: data as BodyInit } : {}),
        }
        let res: Response
        if (b.config.fetch) res = await b.config.fetch(new Request(`http://${b.name}${path}`, init))
        else if (b.config.target) {
          try {
            res = await fetch(`${b.config.target.replace(/\/$/, "")}${path}`, init)
          } catch (error) {
            throw new RpcFailure(
              503,
              "unavailable",
              error instanceof Error ? error.message : String(error),
            )
          }
        } else throw new RpcFailure(503, "unavailable", "the service binding has no target")
        const out: Record<string, string> = {}
        res.headers.forEach((v, k) => {
          if (
            !["content-length", "content-encoding", "transfer-encoding", "connection"].includes(k)
          )
            out[k] = v
        })
        return { status: res.status, headers: out, body: new Uint8Array(await res.arrayBuffer()) }
      }
    }
  }

  private async routeWorkflow(
    b: Bound,
    method: string,
    tail: string | undefined,
    body: () => Promise<Record<string, unknown>>,
    allow: (allowed: string) => void,
  ): Promise<Answer> {
    const parts = (tail ?? "").split("/")
    if (parts[0] !== "instances") throw new RpcFailure(404, "unknown_call", "no such call")
    const engine = b.engine!
    if (parts.length === 1) {
      allow("POST")
      const data = await body()
      const id = typeof data.id === "string" ? data.id : undefined
      if (id !== undefined && !/^[A-Za-z0-9_][A-Za-z0-9_-]{0,99}$/.test(id))
        throw invalid(`${id} is not an instance id`)
      if (id !== undefined && b.instances.has(id))
        throw new RpcFailure(409, "instance_exists", `instance ${id} exists`)
      if (JSON.stringify(data.params ?? null).length > 1 << 20)
        throw new RpcFailure(413, "too_large", "params have at most 1 MiB")
      const instance = engine.create(data.params ?? null, id === undefined ? {} : { id })
      b.instances.set(instance.id, instance)
      return json(201, { id: instance.id, status: "queued" })
    }
    const id = decodeURIComponent(parts[1]!)
    const instance = b.instances.get(id)
    if (!instance) throw new RpcFailure(404, "instance_not_found", `no instance ${id}`)
    const status = () => WIRE_STATUS[instance.status] ?? instance.status
    if (parts.length === 2) {
      allow("GET")
      return json(200, {
        id,
        status: status(),
        ...(instance.status === "complete" ? { output: instance.output ?? null } : {}),
        ...(instance.status === "errored"
          ? { error: { name: "Error", message: instance.error ?? "failed" } }
          : {}),
      })
    }
    allow("POST")
    const action = parts[2]
    const finished = () => new RpcFailure(409, "instance_finished", `instance ${id} has ended`)
    if (action === "events") {
      const data = await body()
      if (typeof data.type !== "string" || !data.type || data.type.length > 256)
        throw invalid("type has 1 to 256 characters")
      if (instance.ended) throw finished()
      instance.sendEvent(data.type, data.payload ?? null)
      return { status: 204 }
    }
    if (action === "restart") {
      if (instance.busy) throw new RpcFailure(409, "busy", `instance ${id} is busy`)
      instance.restart()
    } else if (action === "pause" || action === "resume" || action === "terminate") {
      if (instance.ended) throw finished()
      instance[action]()
    } else throw new RpcFailure(404, "unknown_call", "no such call")
    return json(200, { id, status: status() })
  }
}

/** Starts a dev runtime and its bindings RPC server. */
export async function startDevRuntime<E = unknown>(
  options: DevRuntimeOptions<E>,
): Promise<DevRuntime<E>> {
  return new DevRuntime(options).listen()
}
