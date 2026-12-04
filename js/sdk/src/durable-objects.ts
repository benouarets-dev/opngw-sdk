/**
 * Durable Objects (opngw ADR-0091): typings compatible with Cloudflare's, and what a container
 * gets for a `kind: durable_object` binding.
 *
 * Durable Objects are classes of `kind: isolate` components, run by workerd itself. In every
 * isolate of the environment `env.<name>` is workerd's native namespace binding; it is not a
 * binding of the bindings proxy, so this SDK only types it and hands it out unchanged. The types
 * below are structural and kept small; `@cloudflare/workers-types` works just as well.
 *
 * Nothing here imports `cloudflare:workers` (the classes to extend come from
 * `@opngw/sdk/workers`), so the main entry keeps working in Node.
 */
import { ConfigurationError } from "./errors.js"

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

/** What a container gets for a `kind: durable_object` binding: a description and nothing more. */
export interface DurableObjectBinding {
  readonly kind: "durable_object"
  readonly name: string
  /** The class the namespace runs (`class_name` of the resource). */
  readonly className: string | undefined
  /** The isolate component whose main module exports the class. */
  readonly component: string | undefined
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

/**
 * The placeholder a container gets for a `kind: durable_object` binding: `kind`, `name`,
 * `className` and `component` are readable, every other use throws `unsupported_in_containers`.
 */
export function containerDurableObject(
  name: string,
  config: { class_name?: string; component?: string },
): DurableObjectBinding & DurableObjectNamespace {
  const fail = (): never => {
    throw new ConfigurationError(
      "unsupported_in_containers",
      `binding ${name}: Durable Objects are reached through the environment's isolates (opngw ADR-0091), not from containers; call a kind: isolate component${config.component ? ` (${config.component})` : ""} over its route or a service binding`,
    )
  }
  const target: DurableObjectBinding = {
    kind: "durable_object",
    name,
    className: config.class_name,
    component: config.component,
  }
  return new Proxy(target, {
    get(t, prop) {
      if (prop === "kind" || prop === "name" || prop === "className" || prop === "component")
        return t[prop]
      if (typeof prop === "symbol" || prop === "then" || prop === "toJSON") return undefined
      return fail()
    },
  }) as DurableObjectBinding & DurableObjectNamespace
}
