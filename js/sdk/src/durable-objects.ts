/**
 * Durable Objects (opngw ADR-0091, ADR-0121): typings compatible with Cloudflare's, and the
 * client of a namespace for every runtime.
 *
 * A namespace's class runs in workerd (`runtime: isolate`) or in a class host
 * (`runtime: container`, ADR-0121). Isolates keep workerd's native binding for their own
 * runtime's classes; everywhere else `env.<name>` is a {@link DurableObjectClient}: ids computed
 * from the namespace's `unique_key` as workerd computes them, stubs whose `fetch` and RPC calls go
 * through the bindings proxy (`/v1/objects/{binding}/{id}/…`), RPC values as ADR-0121 §4.
 *
 * Nothing here imports `cloudflare:workers` or Node modules, so the main entry keeps working in
 * Node and in workerd (the wrapped binding `durable_object` of `opngw:bindings`).
 */
import { ConfigurationError, InvalidRequestError } from "./errors.js"
import { decodeValue, encodeValue } from "./rpc-value.js"
import { hmacSha256, sha256, toHex } from "./sha256.js"
import type { BindingsRpc } from "./transport.js"

/** A jurisdiction (accepted and ignored by opngw: one runner holds an environment's objects). */
export type DurableObjectJurisdiction = "eu" | "fedramp" | "fedramp-high"

/** A location hint (accepted and ignored by opngw). */
export type DurableObjectLocationHint =
  "wnam" | "enam" | "sam" | "weur" | "eeur" | "apac" | "oc" | "afr" | "me"

/** An object's id: from `idFromName`, `newUniqueId` or `idFromString`. */
export interface DurableObjectId {
  /** The id as 64 hex digits, for `idFromString`. */
  toString(): string
  equals(other: DurableObjectId): boolean
  /** The name it was derived from (`idFromName`, `getByName`), if any. */
  readonly name?: string
}

export interface DurableObjectNamespaceNewUniqueIdOptions {
  jurisdiction?: DurableObjectJurisdiction
}

export interface DurableObjectNamespaceGetDurableObjectOptions {
  locationHint?: DurableObjectLocationHint
}

/** Methods every stub has and RPC never reaches (handlers workerd calls itself). */
type ReservedMethods =
  "fetch" | "connect" | "alarm" | "webSocketMessage" | "webSocketClose" | "webSocketError"

/**
 * The JS RPC methods of a stub: the object's public methods and properties, each returning a
 * promise of its result.
 */
export type DurableObjectRpc<T> = {
  [K in Exclude<keyof T, ReservedMethods | symbol>]: T[K] extends (...args: infer A) => infer R
    ? (...args: A) => Promise<Awaited<R>>
    : Promise<Awaited<T[K]>>
}

/** A stub of one object: `fetch` and, when typed with the class, its RPC methods. */
export type DurableObjectStub<T = undefined> = ([T] extends [undefined]
  ? unknown
  : DurableObjectRpc<T>) & {
  readonly id: DurableObjectId
  readonly name?: string
  fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response>
}

/**
 * A Durable Object namespace binding (`env.rooms`), as workerd builds it in isolates. Type it with
 * the class to get its RPC methods on stubs: `DurableObjectNamespace<ChatRoom>`.
 */
export interface DurableObjectNamespace<T = undefined> {
  newUniqueId(options?: DurableObjectNamespaceNewUniqueIdOptions): DurableObjectId
  idFromName(name: string): DurableObjectId
  idFromString(id: string): DurableObjectId
  get(
    id: DurableObjectId,
    options?: DurableObjectNamespaceGetDurableObjectOptions,
  ): DurableObjectStub<T>
  getByName(
    name: string,
    options?: DurableObjectNamespaceGetDurableObjectOptions,
  ): DurableObjectStub<T>
  jurisdiction(jurisdiction: DurableObjectJurisdiction): DurableObjectNamespace<T>
}

/** What the SDK knows of a `kind: durable_object` binding besides the namespace's calls. */
export interface DurableObjectBinding {
  readonly kind: "durable_object"
  readonly name: string
  /** The class the namespace runs (`class_name` of the resource). */
  readonly className: string | undefined
  /** The component whose class it is. */
  readonly component: string | undefined
  /** Where the class runs: `isolate` (workerd) or `container` (a class host). */
  readonly runtime: string | undefined
  /** The namespace's storage key, from which ids are computed. */
  readonly uniqueKey: string | undefined
}

/** A value of a SQLite column. */
export type SqlStorageValue = ArrayBuffer | string | number | null

/** The rows of `ctx.storage.sql.exec(…)`, iterable once. */
export interface SqlStorageCursor<T extends Record<string, SqlStorageValue>> extends Iterable<T> {
  next(): IteratorResult<T>
  toArray(): T[]
  /** The single row; throws unless there is exactly one. */
  one(): T
  raw<U extends SqlStorageValue[]>(): IterableIterator<U>
  readonly columnNames: string[]
  readonly rowsRead: number
  readonly rowsWritten: number
}

/** The object's own SQLite database (`ctx.storage.sql`). */
export interface SqlStorage {
  exec<T extends Record<string, SqlStorageValue>>(
    query: string,
    ...bindings: unknown[]
  ): SqlStorageCursor<T>
  /** The database's size in bytes. */
  readonly databaseSize: number
}

export interface DurableObjectListOptions {
  start?: string
  startAfter?: string
  end?: string
  prefix?: string
  reverse?: boolean
  limit?: number
}

/** The object's storage: the key-value API and `sql` on the same SQLite database, and alarms. */
export interface DurableObjectStorage {
  get<T = unknown>(key: string): Promise<T | undefined>
  get<T = unknown>(keys: string[]): Promise<Map<string, T>>
  put(key: string, value: unknown): Promise<void>
  put(entries: Record<string, unknown>): Promise<void>
  delete(key: string): Promise<boolean>
  delete(keys: string[]): Promise<number>
  deleteAll(): Promise<void>
  list<T = unknown>(options?: DurableObjectListOptions): Promise<Map<string, T>>
  /** The alarm's time in milliseconds since the epoch, or `null`. */
  getAlarm(): Promise<number | null>
  setAlarm(scheduledTime: number | Date): Promise<void>
  deleteAlarm(): Promise<void>
  transactionSync<T>(fn: () => T): T
  readonly sql: SqlStorage
}

/** `ctx` of a Durable Object class. */
export interface DurableObjectState {
  readonly id: DurableObjectId
  readonly storage: DurableObjectStorage
  waitUntil(promise: Promise<unknown>): void
  /** Runs `fn` before any other event reaches the object (e.g. a migration in the constructor). */
  blockConcurrencyWhile<T>(fn: () => Promise<T>): Promise<T>
  /** Accepts a hibernatable WebSocket: the object may leave memory while the socket stays open. */
  acceptWebSocket(ws: WebSocket, tags?: string[]): void
  getWebSockets(tag?: string): WebSocket[]
  getTags(ws: WebSocket): string[]
}

/** The `alarm()` handler's argument. */
export interface AlarmInvocationInfo {
  readonly isRetry: boolean
  readonly retryCount: number
}

/** Whether a value looks like workerd's native namespace binding (it has no `kind`). */
export function isDurableObjectNamespace(value: unknown): value is DurableObjectNamespace {
  if (typeof value !== "object" || value === null) return false
  // Only the class name: a service binding (Fetcher) answers any other property with an RPC stub.
  return (
    (value as { constructor?: { name?: unknown } }).constructor?.name === "DurableObjectNamespace"
  )
}

/** A namespace's entry of `OPNGW_BINDINGS` (or a wrapped binding's inner bindings). */
export interface DurableObjectConfig {
  class_name?: string | undefined
  component?: string | undefined
  runtime?: string | undefined
  unique_key?: string | undefined
}

const utf8 = new TextEncoder()

/** Percent-encodes every UTF-8 byte outside RFC 3986's unreserved characters (`x-opngw-object-name`). */
export function encodeObjectName(name: string): string {
  return encodeURIComponent(name).replace(
    /[!'()*]/g,
    (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`,
  )
}

/** The chain of the object event the current code runs in (set by `@opngw/sdk/objects`). */
export const OBJECT_CHAIN = Symbol.for("opngw.objectChain")

/** A stub's namespace and id, for helpers such as `forwardWebSocket` of `@opngw/sdk/objects`. */
export const STUB_TARGET = Symbol.for("opngw.stubTarget")

function currentChain(): string | undefined {
  const provider = (globalThis as Record<symbol, unknown>)[OBJECT_CHAIN]
  return typeof provider === "function"
    ? ((provider as () => string | undefined)() ?? undefined)
    : undefined
}

/** An object's id: 64 lowercase hex digits, and the name it was made from. */
export class ObjectId implements DurableObjectId {
  constructor(
    private readonly hex: string,
    readonly name?: string,
  ) {}
  toString(): string {
    return this.hex
  }
  equals(other: DurableObjectId): boolean {
    return other.toString() === this.hex
  }
}

/** The error a stub throws for an exception the object's method threw: its remote name and message. */
function remoteError(exception: { name?: unknown; message?: unknown }): Error {
  const error = new Error(typeof exception.message === "string" ? exception.message : "")
  error.name = typeof exception.name === "string" && exception.name ? exception.name : "Error"
  return error
}

/**
 * The client of a Durable Object namespace (ADR-0121 §6), the same for classes in isolates and in
 * class hosts: `idFromName`, `newUniqueId`, `idFromString`, `get`, `getByName`; stubs have `id`,
 * `name`, `fetch` and the object's RPC methods (`await stub.increment(1)`). Location hints and
 * jurisdictions are accepted and ignored.
 */
export class DurableObjectClient<T = undefined>
  implements DurableObjectNamespace<T>, DurableObjectBinding
{
  readonly kind = "durable_object" as const
  readonly className: string | undefined
  readonly component: string | undefined
  readonly runtime: string | undefined
  readonly uniqueKey: string
  private readonly key: Uint8Array

  constructor(
    readonly name: string,
    config: DurableObjectConfig,
    private readonly rpc: () => BindingsRpc,
  ) {
    if (!config.unique_key) {
      throw new ConfigurationError(
        "not_configured",
        `binding ${name}: OPNGW_BINDINGS has no unique_key for this namespace (the runner's agent is older than 0.1.6)`,
      )
    }
    this.className = config.class_name
    this.component = config.component
    this.runtime = config.runtime
    this.uniqueKey = config.unique_key
    this.key = sha256(utf8.encode(config.unique_key))
  }

  private mac(data: Uint8Array): Uint8Array {
    return hmacSha256(this.key, data).subarray(0, 16)
  }

  private idOf(first: Uint8Array, name?: string): ObjectId {
    const raw = new Uint8Array(32)
    raw.set(first)
    raw.set(this.mac(first), 16)
    return new ObjectId(toHex(raw), name)
  }

  idFromName(name: string): DurableObjectId {
    return this.idOf(this.mac(utf8.encode(name)), name)
  }
  newUniqueId(): DurableObjectId {
    return this.idOf(crypto.getRandomValues(new Uint8Array(16)))
  }

  idFromString(id: string): DurableObjectId {
    const hex = id.toLowerCase()
    if (!/^[0-9a-f]{64}$/.test(hex)) {
      throw new InvalidRequestError(
        "invalid",
        `binding ${this.name}: an object id is 64 hex digits`,
      )
    }
    const first = new Uint8Array(16)
    for (let i = 0; i < 16; i++) first[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16)
    if (this.idOf(first).toString() !== hex) {
      throw new InvalidRequestError(
        "invalid",
        `binding ${this.name}: the id does not belong to this namespace`,
      )
    }
    return new ObjectId(hex)
  }
  get(id: DurableObjectId): DurableObjectStub<T> {
    const target = {
      id,
      name: id.name,
      fetch: (input: RequestInfo | URL, init?: RequestInit) => this.fetchObject(id, input, init),
    }
    return new Proxy(target, {
      get: (t, prop) => {
        if (prop === "id" || prop === "name" || prop === "fetch") return t[prop]
        if (prop === STUB_TARGET) return { namespace: this, id }
        if (typeof prop === "symbol" || prop === "then" || prop === "toJSON") return undefined
        return (...args: unknown[]) => this.call(id, prop, args)
      },
    }) as unknown as DurableObjectStub<T>
  }

  getByName(name: string): DurableObjectStub<T> {
    return this.get(this.idFromName(name))
  }

  jurisdiction(): DurableObjectNamespace<T> {
    return this
  }

  /** The proxy's URL of an object, `/v1/objects/{binding}/{id}`: the root of its routes. */
  endpoint(id: DurableObjectId): string {
    return this.rpc().durableObjectUrl(this.name, id.toString())
  }

  /** The headers of a call to an object: its name and the current event's chain. */
  headers(id: DurableObjectId): Record<string, string> {
    const headers: Record<string, string> = {}
    if (id.name !== undefined) headers["x-opngw-object-name"] = encodeObjectName(id.name)
    const chain = currentChain()
    if (chain) headers["x-opngw-object-chain"] = chain
    return headers
  }

  /** An RPC call: the method's decoded result, or its exception thrown with the remote name. */
  async call(id: DurableObjectId, method: string, args: unknown[]): Promise<unknown> {
    const encoded = args.map((a) => encodeValue(a))
    const answer = await this.rpc().objectRpc(
      this.name,
      id.toString(),
      method,
      encoded,
      this.headers(id),
    )
    if (answer.exception) throw remoteError(answer.exception)
    return Object.hasOwn(answer, "result") ? decodeValue(answer.result) : undefined
  }

  /** The object's `fetch`: the request's path and query route it, its whole URL reaches the object. */
  async fetchObject(
    id: DurableObjectId,
    input: RequestInfo | URL,
    init?: RequestInit,
  ): Promise<Response> {
    const request = new Request(input, init)
    const url = new URL(request.url)
    const headers = new Headers(request.headers)
    headers.set("x-opngw-object-url", request.url)
    for (const [k, v] of Object.entries(this.headers(id))) headers.set(k, v)
    const forward: RequestInit & { duplex?: "half" } = {
      method: request.method,
      headers,
      redirect: "manual",
      signal: request.signal,
    }
    if (request.body) {
      forward.body = request.body
      forward.duplex = "half"
    }
    return this.rpc().objectFetch(this.name, id.toString(), url.pathname + url.search, forward)
  }

  /** A class host's call for its object's WebSockets (ADR-0121 §7). */
  callback(id: string, rest: string, init: RequestInit): Promise<Response> {
    return this.rpc().objectCallback(this.name, id, rest, init)
  }
}
