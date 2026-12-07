/**
 * The bindings module of opngw's isolate hosts (opngw ADR-0086). The runner loads this file's
 * self-contained build (`dist/workerd-bindings.js`) into workerd as the internal module
 * `opngw:bindings`; each binding of an isolate is a wrapped binding whose entrypoint is the
 * binding's kind. workerd passes the environment's bindings socket as `rpc` and the binding's
 * name, and the isolate's `env.<name>` is what the entrypoint returns: the same objects the SDK
 * builds in a container, so `env.cache.prepare(…)` (D1-like) and `env.files.get(…)` (R2-like)
 * work without importing anything.
 */
import { BucketBinding, rpcBucketBackend } from "./bucket.js"
import { DurableObjectClient } from "./durable-objects.js"
import { ConfigurationError, UnsupportedError } from "./errors.js"
import { KvNamespace } from "./kv.js"
import { VectorizeIndex } from "./vectorize.js"
import { ImagesBinding } from "./images.js"
import { StreamBinding } from "./stream.js"
import { MediaBinding } from "./media.js"
import { RealtimeBinding } from "./realtime.js"
import { AnalyticsEngineDataset } from "./analytics-engine.js"
import { PostgresBinding, type PostgresConnectionInfo } from "./postgres.js"
import { QueueBinding } from "./queue.js"
import { ServiceBinding } from "./service.js"
import { SqliteBinding } from "./sqlite.js"
import { BindingsRpc, errorFromResponse } from "./transport.js"
import { WorkflowBinding } from "./workflow-binding.js"

/** The inner bindings workerd hands to an entrypoint. */
export interface WrappedEnv {
  /** The environment's socket of the bindings proxy (a service binding). */
  rpc: { fetch(input: string, init?: RequestInit): Promise<Response> }
  /** The binding's name. */
  name: string
}

/** The SDK endpoint's base URL; the socket ignores the host, the proxy expects this name. */
const BASE = "http://opngw-bindings"

function rpcOf(env: WrappedEnv): BindingsRpc {
  return new BindingsRpc(BASE, (input, init) => env.rpc.fetch(input, init))
}

/** `kind: sqlite`. */
export function sqlite(env: WrappedEnv): SqliteBinding {
  const rpc = rpcOf(env)
  return new SqliteBinding(env.name, {
    query: (statements, session) => rpc.sqliteQuery(env.name, statements, session),
  })
}

/** `kind: bucket`. */
export function bucket(env: WrappedEnv): BucketBinding {
  return new BucketBinding(env.name, rpcBucketBackend(rpcOf(env), env.name))
}

/** `kind: service` (opngw ADR-0087): `env.<name>.fetch(request)` to another application. */
export function service(env: WrappedEnv): ServiceBinding {
  const rpc = rpcOf(env)
  return new ServiceBinding(env.name, (path, init) => rpc.service(env.name, path, init))
}

/** `kind: kv` (opngw ADR-0090): `env.<name>.get(key)` like Workers KV. */
export function kv(env: WrappedEnv): KvNamespace {
  const rpc = rpcOf(env)
  return new KvNamespace(env.name, {
    get: (k, ttl) => rpc.kvGet(env.name, k, ttl),
    put: (k, v, o) => rpc.kvPut(env.name, k, v, o),
    delete: (k) => rpc.kvDelete(env.name, k),
    list: (o) => rpc.kvList(env.name, o),
  })
}

/** `kind: vectorize` (opngw ADR-0126): `env.<name>.query(vector)` like Cloudflare Vectorize. */
export function vectorize(env: WrappedEnv): VectorizeIndex {
  const rpc = rpcOf(env)
  return new VectorizeIndex(env.name, {
    call: (op, body) => rpc.vectorizeCall(env.name, op, body),
    describe: () => rpc.vectorizeDescribe(env.name),
  })
}

/** `kind: images` (opngw ADR-0131): `env.<name>.input(stream)` like Cloudflare's images binding. */
export function images(env: WrappedEnv): ImagesBinding {
  const rpc = rpcOf(env)
  return new ImagesBinding(env.name, {
    info: (image) => rpc.imagesInfo(env.name, image),
    transform: (options, image, draws) => rpc.imagesTransform(env.name, options, image, draws),
  })
}

/** A session of {@link browser}'s `connectSession`: its CDP WebSocket behind `webSocket.fetch`. */
export interface WorkerdBrowserSession {
  sessionId: string
  webSocket: { fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> }
}

/** Cloudflare's browser binding as `@cloudflare/puppeteer` and `@cloudflare/playwright` use it. */
export interface WorkerdBrowser {
  fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response>
  acquire(options?: { keepAlive?: number }): Promise<{ sessionId: string }>
  launch(options?: { keepAlive?: number }): Promise<WorkerdBrowserSession>
  connectSession(sessionId: string): Promise<WorkerdBrowserSession>
  listSessions(): Promise<unknown[]>
  getSession(sessionId: string): Promise<unknown>
  closeSession(sessionId: string): Promise<unknown>
  history(): Promise<unknown[]>
  limits(): Promise<unknown>
  quickAction(action: string, body: unknown): Promise<Response>
  getLiveView(
    sessionId: string,
    options?: { targetId?: string; mode?: "view" | "interactive"; liveViewUrlExpiresInMs?: number },
  ): Promise<{ liveViewUrl: string; devtoolsFrontendUrl: string; expiresAt: number }>
  script(...args: unknown[]): never
  readonly devtools: never
}

function unsupportedInOpngw(what: string): UnsupportedError {
  return new UnsupportedError(
    "unsupported_in_opngw",
    `${what} of Cloudflare's browser binding is not available on opngw (ADR-0130)`,
  )
}

/**
 * `kind: browser` (opngw ADR-0130): Cloudflare's browser binding for `@cloudflare/puppeteer` and
 * `@cloudflare/playwright`. `fetch` maps `https://<any host>/<path>?<query>` to the bindings RPC's
 * `/v1/browser/<name>/<path>?<query>` (method, headers with `Upgrade`, body kept; the answer is
 * returned unchanged, so `response.webSocket` works); the RPC-form methods do the same calls.
 * `getLiveView` answers a signed Live View URL (ADR-0130 L2); `script`, `devtools` and the options
 * `recording`, `guardrails` and `outboundByHost` throw `unsupported_in_opngw`.
 */
export function browser(env: WrappedEnv): WorkerdBrowser {
  const base = `${BASE}/v1/browser/${encodeURIComponent(env.name)}`
  const send = (path: string, init?: RequestInit) => env.rpc.fetch(`${base}${path}`, init)
  const json = async (path: string, init?: RequestInit): Promise<unknown> => {
    const res = await send(path, init)
    if (!res.ok) throw await errorFromResponse(res, `browser ${env.name}`)
    return res.json()
  }
  const session = (id: string) => `/v1/devtools/browser/${encodeURIComponent(id)}`
  const checkOptions = (options: Record<string, unknown> | undefined) => {
    for (const key of ["recording", "guardrails", "outboundByHost"]) {
      if (options?.[key] !== undefined) throw unsupportedInOpngw(`the option ${key}`)
    }
  }
  const acquire = async (options?: { keepAlive?: number }) => {
    checkOptions(options)
    const query = options?.keepAlive !== undefined ? `?keep_alive=${options.keepAlive}` : ""
    return (await json(`/v1/devtools/browser${query}`, { method: "POST" })) as {
      sessionId: string
    }
  }
  const connectSession = (sessionId: string): Promise<WorkerdBrowserSession> =>
    Promise.resolve({
      sessionId,
      webSocket: {
        fetch: (_input: RequestInfo | URL, init?: RequestInit) => {
          const headers = new Headers(init?.headers)
          headers.set("upgrade", "websocket")
          return send(session(sessionId), { ...init, method: "GET", headers, body: null })
        },
      },
    })
  return {
    fetch: (input, init) => {
      const request = new Request(input, init)
      const url = new URL(request.url)
      return env.rpc.fetch(`${base}${url.pathname}${url.search}`, request)
    },
    acquire,
    launch: async (options) => connectSession((await acquire(options)).sessionId),
    connectSession,
    listSessions: async () =>
      ((await json("/v1/sessions")) as { sessions?: unknown[] }).sessions ?? [],
    getSession: async (sessionId) => {
      const res = await send(session(sessionId))
      if (res.status === 404) {
        const error = await errorFromResponse(res, `browser ${env.name}`)
        if (error.code === "binding_not_found") throw error
        return null
      }
      if (!res.ok) throw await errorFromResponse(res, `browser ${env.name}`)
      return (await res.json()) as unknown
    },
    closeSession: (sessionId) => json(session(sessionId), { method: "DELETE" }),
    history: async () => ((await json("/v1/history")) as { history?: unknown[] }).history ?? [],
    limits: () => json("/v1/limits"),
    quickAction: (action, body) =>
      send(`/quick/${encodeURIComponent(action)}`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(body),
      }),
    getLiveView: async (sessionId, options) => {
      const query = new URLSearchParams({ mode: options?.mode ?? "view" })
      if (options?.targetId) query.set("target_id", options.targetId)
      if (options?.liveViewUrlExpiresInMs !== undefined) {
        query.set("expires_in_ms", String(options.liveViewUrlExpiresInMs))
      }
      return (await json(`${session(sessionId)}/live_view?${query}`)) as {
        liveViewUrl: string
        devtoolsFrontendUrl: string
        expiresAt: number
      }
    },
    script: () => {
      throw unsupportedInOpngw("script")
    },
    get devtools(): never {
      throw unsupportedInOpngw("devtools")
    },
  }
}

/**
 * `kind: stream` (opngw ADR-0131 §7): `env.<name>.video(id).details()`, `upload(url)`,
 * `createDirectUpload(…)`, `videos.list()` and `watermarks` like Cloudflare's stream binding.
 */
export function stream(env: WrappedEnv): StreamBinding {
  const rpc = rpcOf(env)
  return new StreamBinding(env.name, {
    call: (method, path, body, contentType) =>
      rpc.streamCall(env.name, method, path, body, contentType),
  })
}

/**
 * `kind: media` (opngw ADR-0131 §7): `env.<name>.input(stream).transform(…).output(…)` like
 * Cloudflare's media binding.
 */
export function media(env: WrappedEnv): MediaBinding {
  const rpc = rpcOf(env)
  return new MediaBinding(env.name, {
    transform: (options, input) => rpc.mediaTransform(env.name, options, input),
  })
}

/**
 * `kind: realtime` (opngw ADR-0156 §4): TURN credentials, SFU calls and meetings for the
 * environment, e.g. `env.<name>.generateIceServers({ttl})`.
 */
export function realtime(env: WrappedEnv): RealtimeBinding {
  const rpc = rpcOf(env)
  return new RealtimeBinding(env.name, {
    call: (method, path, body) => rpc.realtimeCall(env.name, method, path, body),
  })
}

/**
 * `kind: analytics_engine` (opngw ADR-0140): `env.<name>.writeDataPoint({blobs, doubles,
 * indexes})` like Workers Analytics Engine. The isolate's entry module hands every invocation
 * `withContext(ctx)`, whose sends go to `ctx.waitUntil`.
 */
export function analytics_engine(env: WrappedEnv): AnalyticsEngineDataset {
  const rpc = rpcOf(env)
  return new AnalyticsEngineDataset(env.name, {
    write: (points) => rpc.analyticsEngineWrite(env.name, points),
  })
}

/** `kind: queue` (opngw ADR-0090): `env.<name>.send(body)` like Cloudflare Queues. */
export function queue(env: WrappedEnv): QueueBinding {
  const rpc = rpcOf(env)
  return new QueueBinding(env.name, {
    send: (m) => rpc.queueSend(env.name, m),
    pull: (o) => rpc.queuePull(env.name, o),
    ack: (r) => rpc.queueAck(env.name, r),
  })
}

/**
 * `kind: workflow` (opngw ADR-0091): `env.<name>.create({ params })` like Cloudflare Workflows'
 * binding, for a workflow of the same application and environment.
 */
export function workflow(env: WrappedEnv): WorkflowBinding {
  const rpc = rpcOf(env)
  return new WorkflowBinding(env.name, {
    create: (b) => rpc.workflowCreate(env.name, b),
    status: (id) => rpc.workflowStatus(env.name, id),
    action: (id, a) => rpc.workflowAction(env.name, id, a),
    event: (id, e) => rpc.workflowEvent(env.name, id, e),
  })
}

/**
 * `kind: durable_object` of a namespace whose class runs in a class host (`runtime: container`,
 * opngw ADR-0121 §6): the same client as in containers, over the environment's socket. Inner
 * bindings: `rpc`, `name`, and the texts `class_name` and `unique_key`. Nothing random and no I/O
 * happens while it is built (workerd runs entrypoints in global scope).
 */
export function durable_object(
  env: WrappedEnv & { class_name?: string; unique_key?: string },
): DurableObjectClient {
  return new DurableObjectClient(
    env.name,
    { class_name: env.class_name, unique_key: env.unique_key, runtime: "container" },
    () => rpcOf(env),
  )
}

/** workerd's hyperdrive binding (open-source workerd, ADR-0121 §11). */
interface Hyperdrive {
  readonly connectionString: string
  readonly host: string
  readonly port: number
  readonly user: string
  readonly password: string
  readonly database: string
  connect(): unknown
}

/**
 * `kind: postgres` (ADR-0121 §11): `info(role)` over the bindings RPC as in containers, and, when
 * the runner gave the binding workerd's `hyperdrive` inner binding, Hyperdrive's
 * `connectionString`, `host`, `port`, `user`, `password`, `database` and `connect()` for the
 * application role, read lazily (workerd forbids random values in global scope, where entrypoints
 * run), and `owner()` with the same values for the owner role. Drivers that use
 * `cloudflare:sockets` (`pg`, `postgres`) connect with the connection string; the proxy pools
 * the connections.
 */
export function postgres(env: WrappedEnv & { hyperdrive?: Hyperdrive }): PostgresBinding & {
  readonly connectionString: string
  readonly host: string
  readonly port: number
  readonly user: string
  readonly password: string
  readonly database: string
  connect(): unknown
  owner(): Promise<PostgresConnectionInfo>
} {
  const rpc = rpcOf(env)
  const binding = new PostgresBinding(env.name, (role) => rpc.postgres(env.name, role))
  const hyperdrive = (): Hyperdrive => {
    if (!env.hyperdrive) {
      throw new ConfigurationError(
        "not_configured",
        `binding ${env.name}: this isolate has no PostgreSQL connection (the runner gave no hyperdrive binding); info() still works`,
      )
    }
    return env.hyperdrive
  }
  return Object.defineProperties(binding, {
    connectionString: { get: () => hyperdrive().connectionString, enumerable: true },
    host: { get: () => hyperdrive().host, enumerable: true },
    port: { get: () => hyperdrive().port, enumerable: true },
    user: { get: () => hyperdrive().user, enumerable: true },
    password: { get: () => hyperdrive().password, enumerable: true },
    database: { get: () => hyperdrive().database, enumerable: true },
    connect: { value: () => hyperdrive().connect() },
    owner: {
      value: async (): Promise<PostgresConnectionInfo> => {
        const h = hyperdrive()
        const owner = await rpc.postgres(env.name, "owner")
        const host = h.host
        const port = h.port
        return {
          connectionString: `postgresql://${encodeURIComponent(owner.user)}:${encodeURIComponent(owner.password)}@${host}:${port}/${encodeURIComponent(owner.database)}?sslmode=disable`,
          host,
          port,
          user: owner.user,
          password: owner.password,
          database: owner.database,
        }
      },
    },
  }) as ReturnType<typeof postgres>
}
