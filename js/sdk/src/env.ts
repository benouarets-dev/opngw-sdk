import { BucketBinding, rpcBucketBackend } from "./bucket.js"
import {
  DurableObjectClient,
  isDurableObjectNamespace,
  type DurableObjectNamespace,
} from "./durable-objects.js"
import { BindingNotFoundError, ConfigurationError, WrongKindError } from "./errors.js"
import { LocalSqliteExecutor } from "./local-sqlite.js"
import { memoryBucketBackend } from "./memory-bucket.js"
import {
  connectionInfo,
  parseConnectionString,
  passwordVariable,
  PostgresBinding,
} from "./postgres.js"
import { KvNamespace, memoryKvBackend } from "./kv.js"
import { memoryQueueBackend, QueueBinding } from "./queue.js"
import { ServiceBinding } from "./service.js"
import { SqliteBinding, type SqliteExecutor } from "./sqlite.js"
import { BindingsRpc, postSqliteQuery, type FetchLike, type PostgresRole } from "./transport.js"
import { WorkflowBinding } from "./workflow-binding.js"
import { EmailBinding } from "./email-binding.js"
import { VectorizeIndex } from "./vectorize.js"
import { ImagesBinding } from "./images.js"
import { Browser } from "./browser.js"
import { StreamBinding } from "./stream.js"
import { MediaBinding } from "./media.js"
import { RealtimeBinding } from "./realtime.js"
import { AnalyticsEngineDataset } from "./analytics-engine.js"

/**
 * How one binding is reached. `{ kind }` alone uses the bindings RPC (what the runner injects);
 * the other forms are for local development and tests.
 */
export type BindingConfig =
  /** SQLite over the bindings RPC; `url` overrides `OPNGW_BINDINGS_URL` for this binding. */
  | { kind: "sqlite"; url?: string }
  /** SQLite through a database node's query API directly (`<r>-url`, `<r>-token`; ADR-0064). */
  | { kind: "sqlite"; queryUrl: string; token: string }
  /** A local SQLite file with `node:sqlite` (`":memory:"` for an in-memory database). */
  | { kind: "sqlite"; file: string }
  | { kind: "bucket"; url?: string }
  /** An in-memory bucket. */
  | { kind: "bucket"; memory: true }
  /**
   * PostgreSQL over the bindings RPC; `role` picks the role the sync getters use. With `host`,
   * `database`, `user` (as the runner puts them into `OPNGW_BINDINGS`) and a password
   * (`password`, else `OPNGW_BINDING_<NAME>_PASSWORD`) the application role needs no call; an
   * application's own instance is described only this way.
   */
  | {
      kind: "postgres"
      url?: string
      role?: PostgresRole
      host?: string
      port?: number
      database?: string
      user?: string
      password?: string
    }
  /** A PostgreSQL server reached directly, e.g. a local container. */
  | { kind: "postgres"; connectionString: string }
  /** A service binding (another application's component) over the bindings RPC. */
  | { kind: "service"; url?: string }
  /** A service binding to a local server: the request's path and query are appended to `target`. */
  | { kind: "service"; target: string }
  /** A KV namespace over the bindings RPC (ADR-0090). */
  | { kind: "kv"; url?: string }
  /** A KV namespace in memory. */
  | { kind: "kv"; memory: true }
  /** A queue over the bindings RPC (ADR-0090). */
  | { kind: "queue"; url?: string }
  /** A queue in memory (send and pull; nothing pushes to a consumer). */
  | { kind: "queue"; memory: true }
  /** A workflow of the same application and environment over the bindings RPC (ADR-0091). */
  | { kind: "workflow"; url?: string }
  /** An email binding over the bindings RPC (ADR-0117): Cloudflare's `send_email`. */
  | { kind: "email"; url?: string }
  /** A vector index over the bindings RPC (ADR-0126), like Cloudflare Vectorize. */
  | { kind: "vectorize"; url?: string; dimensions?: number | null; metric?: string }
  /** Image transformations over the bindings RPC (ADR-0131), like Cloudflare's `images`. */
  | { kind: "images"; url?: string }
  /** A headless browser over the bindings RPC (ADR-0130), like Cloudflare Browser Rendering. */
  | { kind: "browser"; url?: string }
  /** Video streaming over the bindings RPC (ADR-0131 §7), like Cloudflare's `stream` binding. */
  | { kind: "stream"; url?: string }
  /** Media transformations over the bindings RPC (ADR-0131 §7), like Cloudflare's `media`. */
  | { kind: "media"; url?: string }
  /** Realtime over the bindings RPC (ADR-0156 §4): TURN credentials, SFU calls and meetings. */
  | { kind: "realtime"; url?: string }
  /**
   * An Analytics Engine dataset over the bindings RPC (ADR-0140), like Cloudflare's
   * `analytics_engine_datasets`; `dataset` defaults to the binding's name.
   */
  | { kind: "analytics_engine"; url?: string; dataset?: string }
  /**
   * A Durable Object namespace (ADR-0091, ADR-0121): in isolates workerd's own binding for its
   * classes, handed out unchanged; elsewhere a {@link DurableObjectClient} over the bindings RPC.
   */
  | {
      kind: "durable_object"
      class_name?: string
      component?: string
      runtime?: string
      unique_key?: string
      url?: string
    }

export type Binding =
  | SqliteBinding
  | BucketBinding
  | PostgresBinding
  | ServiceBinding
  | KvNamespace
  | QueueBinding
  | WorkflowBinding
  | EmailBinding
  | VectorizeIndex
  | ImagesBinding
  | Browser
  | StreamBinding
  | MediaBinding
  | RealtimeBinding
  | AnalyticsEngineDataset
  | DurableObjectNamespace

/**
 * Augment this interface to type `env`:
 *
 * ```ts
 * declare module "@opngw/sdk" {
 *   interface Bindings { cache: SqliteBinding; files: BucketBinding; db: PostgresBinding }
 * }
 * ```
 */
// eslint-disable-next-line @typescript-eslint/no-empty-object-type
export interface Bindings {}

/** The bindings of the environment: `Bindings` when augmented, otherwise any name. */
export type Env = keyof Bindings extends never
  ? Readonly<Record<string, Binding>>
  : // eslint-disable-next-line @typescript-eslint/no-generated-empty-object-type -- the augmented case
    Readonly<Bindings>

export interface EnvOptions {
  /** The bindings RPC endpoint; default `OPNGW_BINDINGS_URL`. */
  url?: string
  /** Bindings in addition to (and overriding) `OPNGW_BINDINGS`. */
  bindings?: Record<string, BindingConfig>
  /** Variables to read `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` from; default `process.env`. */
  vars?: Record<string, unknown>
  /** A `fetch` implementation; default the global one. */
  fetch?: FetchLike
}

const KINDS = new Set([
  "sqlite",
  "bucket",
  "postgres",
  "service",
  "kv",
  "queue",
  "workflow",
  "email",
  "vectorize",
  "images",
  "browser",
  "stream",
  "media",
  "realtime",
  "analytics_engine",
  "durable_object",
])

/** Whether a value is a binding object (from this SDK or another copy of it, e.g. workerd's). */
function isBinding(value: unknown): value is Binding {
  if (typeof value !== "object" || value === null) return false
  const kind = (value as { kind?: unknown }).kind
  return (
    typeof kind === "string" &&
    KINDS.has(kind) &&
    typeof (value as { name?: unknown }).name === "string"
  )
}

/** A binding's kind; workerd's native Durable Object namespaces have no `kind` property. */
function kindOf(binding: Binding): string {
  if ("kind" in binding && typeof binding.kind === "string") return binding.kind
  return "durable_object"
}

/** Whether a configuration points somewhere else than the runtime's own bindings. */
function hasLocalTarget(config: BindingConfig | undefined): boolean {
  if (!config) return false
  return (
    "file" in config ||
    "memory" in config ||
    "connectionString" in config ||
    "queryUrl" in config ||
    "target" in config ||
    ("url" in config && config.url !== undefined)
  )
}

function processVars(): Record<string, unknown> {
  const proc = (globalThis as { process?: { env?: Record<string, unknown> } }).process
  return proc?.env ?? {}
}

/** Parses `OPNGW_BINDINGS` (`{"<name>": {"kind": …}, …}`). */
export function parseBindings(text: string): Record<string, BindingConfig> {
  let parsed: unknown
  try {
    parsed = JSON.parse(text)
  } catch {
    throw new ConfigurationError("invalid", "OPNGW_BINDINGS is not valid JSON")
  }
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    throw new ConfigurationError("invalid", "OPNGW_BINDINGS must be a JSON object")
  }
  const out: Record<string, BindingConfig> = {}
  for (const [name, value] of Object.entries(parsed as Record<string, unknown>)) {
    if (
      typeof value !== "object" ||
      value === null ||
      typeof (value as { kind?: unknown }).kind !== "string"
    ) {
      throw new ConfigurationError("invalid", `OPNGW_BINDINGS: binding ${name} has no kind`)
    }
    out[name] = value as BindingConfig
  }
  return out
}

class EnvState {
  private readonly cache = new Map<string, Binding>()
  readonly configs: Record<string, BindingConfig>
  private readonly url: string | undefined
  private readonly fetch: FetchLike | undefined
  private readonly vars: Record<string, unknown>
  private readonly rpcs = new Map<string, BindingsRpc>()
  /** Bindings already built by the runtime (workerd's `env` in an isolate host, ADR-0086). */
  private readonly given = new Map<string, Binding>()

  constructor(options: EnvOptions) {
    const vars = options.vars ?? processVars()
    this.vars = vars
    const fromVars =
      typeof vars.OPNGW_BINDINGS === "string" && vars.OPNGW_BINDINGS.trim()
        ? parseBindings(vars.OPNGW_BINDINGS)
        : {}
    this.configs = { ...fromVars, ...(options.bindings ?? {}) }
    for (const [name, value] of Object.entries(vars)) {
      if (isBinding(value)) this.given.set(name, value)
      // workerd's Durable Object namespaces (ADR-0091) are its own objects without `kind`: taken
      // as they are where OPNGW_BINDINGS says so, or where they look like one.
      else if (
        typeof value === "object" &&
        value !== null &&
        ((Object.hasOwn(this.configs, name) && this.configs[name]?.kind === "durable_object") ||
          isDurableObjectNamespace(value))
      )
        this.given.set(name, value as DurableObjectNamespace)
    }
    const url = options.url ?? vars.OPNGW_BINDINGS_URL
    this.url = typeof url === "string" && url ? url : undefined
    this.fetch = options.fetch
  }

  names(): string[] {
    return [...new Set([...Object.keys(this.configs), ...this.given.keys()])]
  }

  rpc(name: string, override: string | undefined): BindingsRpc {
    const url = override ?? this.url
    if (!url) {
      throw new ConfigurationError(
        "not_configured",
        `binding ${name}: OPNGW_BINDINGS_URL is not set. Outside opngw, configure the binding locally (createEnv({ bindings }) or OPNGW_BINDINGS with a file, connectionString or memory entry).`,
      )
    }
    let rpc = this.rpcs.get(url)
    if (!rpc) {
      rpc = new BindingsRpc(url, this.fetch)
      this.rpcs.set(url, rpc)
    }
    return rpc
  }

  get(name: string): Binding {
    const cached = this.cache.get(name)
    if (cached) return cached
    // A binding the runtime built wins unless the configuration points elsewhere (local file,
    // memory, another endpoint).
    const built = this.given.get(name)
    const configured = Object.hasOwn(this.configs, name) ? this.configs[name] : undefined
    if (
      built &&
      (!configured || (configured.kind === kindOf(built) && !hasLocalTarget(configured)))
    )
      return built
    const config = Object.hasOwn(this.configs, name) ? this.configs[name] : undefined
    if (!config) {
      const known = this.names()
      throw new BindingNotFoundError(
        "binding_not_found",
        known.length
          ? `no binding named ${name}; this environment has ${known.join(", ")}`
          : `no binding named ${name}; this environment has no bindings (OPNGW_BINDINGS is not set)`,
      )
    }
    const binding = this.create(name, config)
    this.cache.set(name, binding)
    return binding
  }

  private create(name: string, config: BindingConfig): Binding {
    if (!KINDS.has(config.kind)) {
      throw new ConfigurationError(
        "unsupported_kind",
        `binding ${name} has kind ${config.kind}, which this version of @opngw/sdk does not support`,
      )
    }
    switch (config.kind) {
      case "sqlite": {
        let executor: SqliteExecutor
        if ("file" in config) {
          executor = new LocalSqliteExecutor(config.file)
        } else if ("queryUrl" in config) {
          const fetchImpl = this.fetch ?? ((i, init) => globalThis.fetch(i, init))
          executor = {
            query: (statements, session) =>
              postSqliteQuery(
                fetchImpl,
                config.queryUrl,
                {
                  authorization: `Bearer ${config.token}`,
                  ...(session === undefined ? {} : { "x-opngw-session": session }),
                },
                statements,
                `sqlite ${name}`,
              ),
          }
        } else {
          const rpcFor = () => this.rpc(name, config.url)
          executor = {
            query: (statements, session) => rpcFor().sqliteQuery(name, statements, session),
          }
        }
        return new SqliteBinding(name, executor)
      }
      case "bucket": {
        if ("memory" in config) return new BucketBinding(name, memoryBucketBackend())
        const rpcFor = () => rpcBucketBackend(this.rpc(name, config.url), name)
        return new BucketBinding(name, {
          get: (k, o) => rpcFor().get(k, o),
          put: (k, b, o) => rpcFor().put(k, b, o),
          delete: (k, v) => rpcFor().delete(k, v),
          list: (o) => rpcFor().list(o),
          listVersions: (o) => rpcFor().listVersions(o),
        })
      }
      case "kv": {
        if ("memory" in config) return new KvNamespace(name, memoryKvBackend())
        const rpcFor = () => this.rpc(name, config.url)
        return new KvNamespace(name, {
          get: (k, ttl) => rpcFor().kvGet(name, k, ttl),
          put: (k, v, o) => rpcFor().kvPut(name, k, v, o),
          delete: (k) => rpcFor().kvDelete(name, k),
          list: (o) => rpcFor().kvList(name, o),
        })
      }
      case "queue": {
        if ("memory" in config) return new QueueBinding(name, memoryQueueBackend())
        const rpcFor = () => this.rpc(name, config.url)
        return new QueueBinding(name, {
          send: (m) => rpcFor().queueSend(name, m),
          pull: (o) => rpcFor().queuePull(name, o),
          ack: (r) => rpcFor().queueAck(name, r),
        })
      }
      case "workflow": {
        const rpcFor = () => this.rpc(name, config.url)
        return new WorkflowBinding(name, {
          create: (b) => rpcFor().workflowCreate(name, b),
          status: (id) => rpcFor().workflowStatus(name, id),
          action: (id, a) => rpcFor().workflowAction(name, id, a),
          event: (id, e) => rpcFor().workflowEvent(name, id, e),
        })
      }
      case "email": {
        const rpcFor = () => this.rpc(name, config.url)
        return new EmailBinding(name, {
          send: (call, b, k) => rpcFor().emailSend(name, call, b, k),
          status: (id) => rpcFor().emailStatus(name, id),
        })
      }
      case "vectorize": {
        const rpcFor = () => this.rpc(name, config.url)
        return new VectorizeIndex(name, {
          call: (op, body) => rpcFor().vectorizeCall(name, op, body),
          describe: () => rpcFor().vectorizeDescribe(name),
        })
      }
      case "images": {
        const rpcFor = () => this.rpc(name, config.url)
        return new ImagesBinding(name, {
          info: (image) => rpcFor().imagesInfo(name, image),
          transform: (options, image, draws) =>
            rpcFor().imagesTransform(name, options, image, draws),
        })
      }
      case "browser": {
        const rpcFor = () => this.rpc(name, config.url)
        return new Browser(name, {
          fetch: (path, init) => rpcFor().browserFetch(name, path, init),
          call: (path, init) => rpcFor().browserCall(name, path, init),
          url: (path) => rpcFor().browserUrl(name, path),
        })
      }
      case "stream": {
        const rpcFor = () => this.rpc(name, config.url)
        return new StreamBinding(name, {
          call: (method, path, body, contentType) =>
            rpcFor().streamCall(name, method, path, body, contentType),
        })
      }
      case "media": {
        const rpcFor = () => this.rpc(name, config.url)
        return new MediaBinding(name, {
          transform: (options, input) => rpcFor().mediaTransform(name, options, input),
        })
      }
      case "realtime": {
        const rpcFor = () => this.rpc(name, config.url)
        return new RealtimeBinding(name, {
          call: (method, path, body) => rpcFor().realtimeCall(name, method, path, body),
        })
      }
      case "analytics_engine": {
        const rpcFor = () => this.rpc(name, config.url)
        return new AnalyticsEngineDataset(name, {
          write: (points) => rpcFor().analyticsEngineWrite(name, points),
        })
      }
      case "durable_object":
        return new DurableObjectClient(name, config, () => this.rpc(name, config.url))
      case "service": {
        if ("target" in config) {
          const base = config.target.replace(/\/+$/, "")
          const fetchImpl = this.fetch ?? ((i, init) => globalThis.fetch(i, init))
          return new ServiceBinding(name, (path, init) => fetchImpl(base + path, init))
        }
        return new ServiceBinding(name, (path, init) =>
          this.rpc(name, config.url).service(name, path, init),
        )
      }
      case "postgres": {
        if ("connectionString" in config) {
          const info = parseConnectionString(config.connectionString)
          return new PostgresBinding(name, () => Promise.resolve(info), info)
        }
        const variable = this.vars[passwordVariable(name)]
        const password = config.password ?? (typeof variable === "string" ? variable : undefined)
        const own =
          config.host && config.database && config.user && password
            ? connectionInfo({
                host: config.host,
                ...(config.port ? { port: config.port } : {}),
                database: config.database,
                user: config.user,
                password,
              })
            : undefined
        return new PostgresBinding(
          name,
          async (role) => {
            if (role === "app" && own) return own
            const answer = await this.rpc(name, config.url).postgres(name, role)
            if (!answer.host || !answer.database || !answer.user) {
              return parseConnectionString(answer.connectionString)
            }
            return connectionInfo(answer, answer.connectionString)
          },
          own,
        )
      }
    }
  }
}

const STATE = Symbol("opngw.env")

function envProxy(state: () => EnvState): Env {
  const target = {} as Record<string | symbol, unknown>
  return new Proxy(target, {
    get(_t, prop) {
      if (prop === STATE) return state()
      if (typeof prop === "symbol" || prop === "then" || prop === "toJSON") return undefined
      return state().get(prop)
    },
    has(_t, prop) {
      return typeof prop === "string" && state().names().includes(prop)
    },
    ownKeys() {
      return state().names()
    },
    getOwnPropertyDescriptor(_t, prop) {
      if (typeof prop !== "string" || !state().names().includes(prop)) return undefined
      return { enumerable: true, configurable: true, get: () => state().get(prop) }
    },
    set() {
      throw new TypeError("env is read-only")
    },
  }) as Env
}

function stateOf(e: Env): EnvState {
  const s = (e as unknown as Record<symbol, unknown>)[STATE]
  if (!(s instanceof EnvState)) throw new TypeError("not an env created by @opngw/sdk")
  return s
}

/** Builds an `env` from `OPNGW_BINDINGS_URL`/`OPNGW_BINDINGS` and explicit bindings. */
export function createEnv(options: EnvOptions = {}): Env {
  const state = new EnvState(options)
  return envProxy(() => state)
}

/**
 * Like {@link createEnv}, but asks the proxy for the bindings (`GET /v1/bindings`) when
 * `OPNGW_BINDINGS` is missing, and resolves every PostgreSQL binding so its synchronous getters
 * (`env.db.connectionString`) work right away.
 */
export async function loadEnv(options: EnvOptions = {}): Promise<Env> {
  let state = new EnvState(options)
  const vars = options.vars ?? processVars()
  if (typeof vars.OPNGW_BINDINGS !== "string" && (options.url ?? vars.OPNGW_BINDINGS_URL)) {
    const listing = await state.rpc("*", undefined).listBindings()
    const discovered: Record<string, BindingConfig> = {}
    for (const [name, b] of Object.entries(listing.bindings))
      discovered[name] = { ...b } as BindingConfig
    state = new EnvState({ ...options, bindings: { ...discovered, ...(options.bindings ?? {}) } })
  }
  const final = state
  await Promise.all(
    final.names().map(async (name) => {
      const config = final.configs[name]
      if (config?.kind !== "postgres") return
      const binding = final.get(name) as PostgresBinding
      await binding.info("role" in config && config.role ? config.role : "app")
    }),
  )
  return envProxy(() => final)
}

let defaultState: EnvState | undefined

/**
 * The environment's bindings, built lazily from `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` on first
 * access. In workerd, where variables arrive per request, use `createEnv({ vars: env })`.
 */
export const env: Env = envProxy(() => (defaultState ??= new EnvState({})))

/** Names of the bindings an env has. */
export function bindingNames(e: Env = env): string[] {
  return stateOf(e).names()
}

function typed<T extends Binding>(e: Env, name: string, kind: string): T {
  const binding = stateOf(e).get(name)
  const actual = kindOf(binding)
  if (actual !== kind) {
    throw new WrongKindError("wrong_kind", `binding ${name} is a ${actual} binding, not ${kind}`)
  }
  return binding as T
}

/** The SQLite binding of that name; throws when it is missing or of another kind. */
export function sqlite(name: string, e: Env = env): SqliteBinding {
  return typed<SqliteBinding>(e, name, "sqlite")
}

/** The bucket binding of that name; throws when it is missing or of another kind. */
export function bucket(name: string, e: Env = env): BucketBinding {
  return typed<BucketBinding>(e, name, "bucket")
}

/** The service binding of that name; throws when it is missing or of another kind. */
export function service(name: string, e: Env = env): ServiceBinding {
  return typed<ServiceBinding>(e, name, "service")
}

/** The KV namespace of that name (ADR-0090); throws when it is missing or of another kind. */
export function kv(name: string, e: Env = env): KvNamespace {
  return typed<KvNamespace>(e, name, "kv")
}

/**
 * The vector index of that name (ADR-0126), like Cloudflare's Vectorize binding; throws when it is
 * missing or of another kind.
 */
export function vectorize(name: string, e: Env = env): VectorizeIndex {
  return typed<VectorizeIndex>(e, name, "vectorize")
}

/**
 * The images binding of that name (ADR-0131), like Cloudflare's `images` binding; throws when it
 * is missing or of another kind.
 */
export function images(name: string, e: Env = env): ImagesBinding {
  return typed<ImagesBinding>(e, name, "images")
}

/**
 * The headless browser of that name (ADR-0130), like Cloudflare's browser binding; throws when it
 * is missing or of another kind.
 */
export function browser(name: string, e: Env = env): Browser {
  return typed<Browser>(e, name, "browser")
}

/**
 * The stream binding of that name (ADR-0131 §7), like Cloudflare's `stream` binding; throws when
 * it is missing or of another kind.
 */
export function stream(name: string, e: Env = env): StreamBinding {
  return typed<StreamBinding>(e, name, "stream")
}

/**
 * The media binding of that name (ADR-0131 §7), like Cloudflare's `media` binding; throws when it
 * is missing or of another kind.
 */
export function media(name: string, e: Env = env): MediaBinding {
  return typed<MediaBinding>(e, name, "media")
}

/**
 * The realtime binding of that name (ADR-0156 §4): TURN credentials, SFU calls and meetings;
 * throws when it is missing or of another kind.
 */
export function realtime(name: string, e: Env = env): RealtimeBinding {
  return typed<RealtimeBinding>(e, name, "realtime")
}

/**
 * The Analytics Engine dataset of that name (ADR-0140): `writeDataPoint` sends in the background;
 * throws when it is missing or of another kind.
 */
export function analyticsEngine(name: string, e: Env = env): AnalyticsEngineDataset {
  return typed<AnalyticsEngineDataset>(e, name, "analytics_engine")
}

/** The queue of that name (ADR-0090); throws when it is missing or of another kind. */
export function queue(name: string, e: Env = env): QueueBinding {
  return typed<QueueBinding>(e, name, "queue")
}

/**
 * The workflow binding of that name (ADR-0091), like Cloudflare Workflows' binding; throws when
 * it is missing or of another kind.
 */
export function workflow<P = unknown>(name: string, e: Env = env): WorkflowBinding<P> {
  return typed<WorkflowBinding<P>>(e, name, "workflow")
}

/**
 * The email binding of that name (ADR-0117, Cloudflare's `send_email`): `send`, `sendRaw` and
 * `status`; throws when it is missing or of another kind.
 */
export function email(name: string, e: Env = env): EmailBinding {
  return typed<EmailBinding>(e, name, "email")
}

/**
 * The Durable Object namespace of that name (ADR-0091, ADR-0121); type it with the class for its
 * RPC methods: `durableObject<ChatRoom>("rooms", env)`. In isolates it is workerd's own binding
 * for isolate classes; everywhere else a {@link DurableObjectClient} that reaches the object's
 * host through the bindings proxy. Throws when the binding is missing or of another kind, and a
 * `ConfigurationError` when `OPNGW_BINDINGS` has no `unique_key` for it.
 */
export function durableObject<T = undefined>(
  name: string,
  e: Env = env,
): DurableObjectNamespace<T> {
  return typed<DurableObjectNamespace>(e, name, "durable_object") as DurableObjectNamespace<T>
}

/** The PostgreSQL binding of that name; throws when it is missing or of another kind. */
export function postgres(name: string, e: Env = env): PostgresBinding {
  return typed<PostgresBinding>(e, name, "postgres")
}
