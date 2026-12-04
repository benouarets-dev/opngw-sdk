/**
 * `@opngw/sdk/objects`: Durable Object classes in TypeScript on Node (opngw ADR-0121), run in a
 * class host (the component's program, run once more with `OPNGW_OBJECT_HOST=1`).
 *
 * ```ts
 * import { DurableObject } from "@opngw/sdk/objects"
 * import { opngwMiddleware } from "@opngw/sdk"
 *
 * export class Counter extends DurableObject {
 *   async increment(by: number): Promise<number> {
 *     const n = ((await this.ctx.storage.get<number>("count")) ?? 0) + by
 *     await this.ctx.storage.put("count", n)
 *     return n
 *   }
 * }
 *
 * app.use(opngwMiddleware({ objects: { Counter } }))
 * ```
 *
 * Storage is workerd's shape on `node:sqlite` (Node ≥ 22.13): one SQLite file per object in
 * workerd's layout under `OPNGW_OBJECTS_DIR` or `/var/lib/opngw-objects`; the key-value calls
 * return promises that are already settled, `sql.exec` and `transactionSync` are synchronous.
 * WebSockets use hibernation only: `this.ctx.acceptWebSocket(request, tags)` in `fetch`, the
 * sockets live in the bindings proxy and their calls go to it.
 */
import { AsyncLocalStorage } from "node:async_hooks"
import { mkdirSync, existsSync } from "node:fs"
import { request as httpRequest, type IncomingMessage } from "node:http"
import { join } from "node:path"
import type { Duplex } from "node:stream"
import { DatabaseSync, type SQLInputValue, type StatementSync } from "node:sqlite"
import {
  DurableObjectClient,
  OBJECT_CHAIN,
  STUB_TARGET,
  type DurableObjectId,
  type DurableObjectListOptions,
  type DurableObjectStub,
  ObjectId,
} from "./durable-objects.js"
import { bindingNames, durableObject, env as defaultEnv, type Env } from "./env.js"
import { TooLargeError } from "./errors.js"
import { decodeValue, encodeValue } from "./rpc-value.js"
import { VERSION } from "./index.js"

/** Where the runner mounts the environment's objects directory. */
export const DEFAULT_OBJECTS_DIR = "/var/lib/opngw-objects"
/** The root of the object protocol (ADR-0121 §4). */
export const OBJECTS_PATH = "/.opngw/v1/objects"

/** Timings of instances, as workerd's (changeable for tests). */
export const timings = { evictAfterMs: 10_000, blockTimeoutMs: 30_000 }

const MAX_KEY = 2048
const MAX_VALUE = 2 << 20
const MAX_ATTACHMENT = 2048

interface EventContext {
  chain: string | undefined
  pending: Promise<unknown>[]
}

const events = new AsyncLocalStorage<EventContext>()
;(globalThis as Record<symbol, unknown>)[OBJECT_CHAIN] = () => events.getStore()?.chain

/** Whether this process is a class host (`OPNGW_OBJECT_HOST=1`). */
export function isObjectHost(): boolean {
  return process.env.OPNGW_OBJECT_HOST === "1"
}

/** The `alarm()` handler's argument. */
export interface AlarmInfo {
  readonly retryCount: number
  readonly isRetry: boolean
}

/**
 * The base class of a Durable Object in a class host: `ctx` ({@link ObjectState}) and `env`;
 * optional `fetch`, `alarm` and the WebSocket handlers. Its other methods are RPC methods.
 */
export abstract class DurableObject<E = Env> {
  constructor(
    protected readonly ctx: ObjectState,
    protected readonly env: E,
  ) {}
  fetch?(request: Request): Response | Promise<Response>
  alarm?(info: AlarmInfo): unknown
  webSocketMessage?(ws: ObjectWebSocket, message: string | ArrayBuffer): unknown
  webSocketClose?(ws: ObjectWebSocket, code: number, reason: string, wasClean: boolean): unknown
  webSocketError?(ws: ObjectWebSocket, error: unknown): unknown
}

/** A class to register: `objects: { Counter }`. */
export type ObjectClass = new (ctx: ObjectState, env: never) => object

/** The handlers of the platform, which are no RPC methods. */
const HANDLERS = new Set([
  "constructor",
  "fetch",
  "alarm",
  "webSocketMessage",
  "webSocketClose",
  "webSocketError",
])

function exceptionOf(error: unknown): { name: string; message: string } {
  if (error instanceof Error) return { name: error.name || "Error", message: error.message }
  return { name: "Error", message: String(error) }
}

function objectError(name: string, message: string): Error {
  const error = new Error(message)
  error.name = name
  return error
}

// --- SQL --------------------------------------------------------------------------------------

/**
 * Refuses what `sql.exec` does not run (ADR-0121 §5): a second statement, and names of the
 * SDK's own tables (`_cf_…`, SQLITE_AUTH as workerd). Strings, comments and quoted names are read
 * as SQLite reads them; every SDK does the same.
 */
export function checkStatement(query: string): void {
  let ended = false
  let i = 0
  const n = query.length
  const isStart = (c: string): boolean => /[A-Za-z_\u0080-￿]/.test(c)
  const isPart = (c: string): boolean => /[A-Za-z0-9_$\u0080-￿]/.test(c)
  const skipQuoted = (start: number, closer: string): number => {
    let j = start + 1
    while (j < n) {
      if (query[j] === closer) {
        if (closer !== "]" && query[j + 1] === closer) {
          j += 2
          continue
        }
        return j + 1
      }
      j++
    }
    return j
  }
  const checkName = (name: string): void => {
    if (name.toLowerCase().startsWith("_cf_")) {
      throw objectError("Error", `not authorized: access to ${name} is prohibited: SQLITE_AUTH`)
    }
  }
  while (i < n) {
    const c = query[i]!
    if (/\s/.test(c)) {
      i++
      continue
    }
    if (c === "-" && query[i + 1] === "-") {
      while (i < n && query[i] !== "\n") i++
      continue
    }
    if (c === "/" && query[i + 1] === "*") {
      const end = query.indexOf("*/", i + 2)
      i = end < 0 ? n : end + 2
      continue
    }
    if (ended) {
      if (c === ";") {
        i++
        continue
      }
      throw objectError("Error", "sql.exec runs one statement per call")
    }
    if (c === ";") {
      ended = true
      i++
    } else if (c === "'") {
      i = skipQuoted(i, "'")
    } else if (c === '"' || c === "`" || c === "[") {
      const closer = c === "[" ? "]" : c
      const end = skipQuoted(i, closer)
      checkName(query.slice(i + 1, Math.max(i + 1, end - 1)).replaceAll(closer + closer, closer))
      i = end
    } else if (isStart(c)) {
      const start = i
      while (i < n && isPart(query[i]!)) i++
      checkName(query.slice(start, i))
    } else {
      i++
    }
  }
}

/** A value of a SQLite column, as workerd returns it. */
export type SqlValue = ArrayBuffer | string | number | null

function sqlInput(value: unknown): SQLInputValue {
  if (value === undefined || value === null) return null
  if (typeof value === "boolean") return value ? 1 : 0
  if (typeof value === "number" || typeof value === "bigint" || typeof value === "string")
    return value
  if (value instanceof ArrayBuffer) return new Uint8Array(value)
  if (ArrayBuffer.isView(value))
    return new Uint8Array(value.buffer, value.byteOffset, value.byteLength)
  throw new TypeError(`sql.exec cannot bind a value of type ${typeof value}`)
}

function sqlOutput(value: unknown): SqlValue {
  if (value instanceof Uint8Array) {
    return value.buffer.slice(value.byteOffset, value.byteOffset + value.byteLength) as ArrayBuffer
  }
  if (typeof value === "bigint") return Number(value)
  return value as SqlValue
}

/** The rows of one statement, read at once; `toArray`, `raw`, `next` consume what is left. */
export class ObjectSqlCursor<
  T extends Record<string, SqlValue> = Record<string, SqlValue>,
> implements Iterable<T> {
  private position = 0

  constructor(
    readonly columnNames: string[],
    private readonly rows: SqlValue[][],
    readonly rowsRead: number,
    readonly rowsWritten: number,
  ) {}

  private object(row: SqlValue[]): T {
    const out: Record<string, SqlValue> = {}
    this.columnNames.forEach((c, i) => (out[c] = row[i] ?? null))
    return out as T
  }

  next(): IteratorResult<T> {
    if (this.position >= this.rows.length) return { done: true, value: undefined }
    return { done: false, value: this.object(this.rows[this.position++]!) }
  }

  [Symbol.iterator](): Iterator<T> {
    return { next: () => this.next() }
  }

  toArray(): T[] {
    const out: T[] = []
    for (let r = this.next(); !r.done; r = this.next()) out.push(r.value)
    return out
  }

  /** The only row; throws unless the statement returned exactly one. */
  one(): T {
    const rest = this.toArray()
    if (rest.length === 1) return rest[0]!
    throw objectError(
      "Error",
      rest.length === 0
        ? "Expected exactly one result from SQL query, but got no results."
        : "Expected exactly one result from SQL query, but got multiple results.",
    )
  }

  /** The rows not read yet as arrays in column order. */
  raw<U extends SqlValue[] = SqlValue[]>(): IterableIterator<U> {
    const rest = this.rows.slice(this.position) as U[]
    this.position = this.rows.length
    return rest[Symbol.iterator]()
  }
}

/** The object's own SQLite database (`ctx.storage.sql`). */
export class ObjectSql {
  constructor(private readonly db: DatabaseSync) {}

  /** Runs one statement with its bindings; `_cf_` tables are refused. */
  exec<T extends Record<string, SqlValue> = Record<string, SqlValue>>(
    query: string,
    ...bindings: unknown[]
  ): ObjectSqlCursor<T> {
    checkStatement(query)
    const total = this.db.prepare("SELECT total_changes() AS n")
    const before = Number((total.get() as { n: number | bigint }).n)
    const statement: StatementSync = this.db.prepare(query)
    const rows = statement.all(...bindings.map(sqlInput)) as Record<string, unknown>[]
    const after = Number((total.get() as { n: number | bigint }).n)
    const columns =
      typeof statement.columns === "function"
        ? statement.columns().map((c) => c.name)
        : Object.keys(rows[0] ?? {})
    const values = rows.map((row) => columns.map((c) => sqlOutput(row[c])))
    return new ObjectSqlCursor<T>(columns, values, values.length, after - before)
  }

  /** The database's size in bytes. */
  get databaseSize(): number {
    const pages = this.db.prepare("PRAGMA page_count").get() as { page_count: number }
    const size = this.db.prepare("PRAGMA page_size").get() as { page_size: number }
    return pages.page_count * size.page_size
  }
}

// --- storage ----------------------------------------------------------------------------------

function openSqlite(path: string): DatabaseSync {
  const db = new DatabaseSync(path)
  db.exec("PRAGMA busy_timeout = 5000")
  db.exec("PRAGMA journal_mode = WAL")
  db.exec("PRAGMA synchronous = NORMAL")
  return db
}

function settled<T>(fn: () => T): Promise<T> {
  try {
    return Promise.resolve(fn())
  } catch (error) {
    return Promise.reject(error instanceof Error ? error : new Error(String(error)))
  }
}

function checkKey(key: string): void {
  if (typeof key !== "string") throw new TypeError("a key is a string")
  if (Buffer.byteLength(key) > MAX_KEY) {
    throw new TooLargeError("too_large", "a key has at most 2048 bytes")
  }
}

/**
 * An object's storage (ADR-0121 §5): the key-value API in `_cf_KV`, `sql`, transactions and the
 * alarm in `metadata.sqlite`. The key-value calls do their work at once and return settled
 * promises; every write is committed when the call returns.
 */
export class ObjectStorage {
  readonly sql: ObjectSql
  private depth = 0

  constructor(
    private readonly db: DatabaseSync,
    private readonly meta: DatabaseSync,
    private readonly id: string,
    private readonly name: string | undefined,
  ) {
    this.sql = new ObjectSql(db)
    db.exec("CREATE TABLE IF NOT EXISTS _cf_KV (key TEXT PRIMARY KEY, value BLOB) WITHOUT ROWID")
  }

  private getOne(key: string): unknown {
    checkKey(key)
    const row = this.db.prepare("SELECT value FROM _cf_KV WHERE key = ?").get(key) as
      { value: Uint8Array | string } | undefined
    if (!row) return undefined
    const text = typeof row.value === "string" ? row.value : Buffer.from(row.value).toString()
    return decodeValue(JSON.parse(text))
  }

  private putOne(key: string, value: unknown): void {
    checkKey(key)
    const data = Buffer.from(JSON.stringify(encodeValue(value)))
    if (data.length > MAX_VALUE) throw new TooLargeError("too_large", "a value has at most 2 MiB")
    this.db.prepare("INSERT OR REPLACE INTO _cf_KV (key, value) VALUES (?, ?)").run(key, data)
  }

  private deleteOne(key: string): boolean {
    checkKey(key)
    return Number(this.db.prepare("DELETE FROM _cf_KV WHERE key = ?").run(key).changes) > 0
  }

  get<T = unknown>(key: string): Promise<T | undefined>
  get<T = unknown>(keys: string[]): Promise<Map<string, T>>
  get(keys: string | string[]): Promise<unknown> {
    return settled(() => {
      if (!Array.isArray(keys)) return this.getOne(keys)
      if (keys.length > 128) throw new RangeError("at most 128 keys")
      const out = new Map<string, unknown>()
      for (const k of keys) {
        const v = this.getOne(k)
        if (v !== undefined) out.set(k, v)
      }
      return out
    })
  }

  put(key: string, value: unknown): Promise<void>
  put(entries: Record<string, unknown>): Promise<void>
  put(keyOrEntries: string | Record<string, unknown>, value?: unknown): Promise<void> {
    return settled(() => {
      if (typeof keyOrEntries === "string") {
        this.putOne(keyOrEntries, value)
        return
      }
      const entries = Object.entries(keyOrEntries)
      if (entries.length > 128) throw new RangeError("at most 128 entries")
      this.transactionSync(() => {
        for (const [k, v] of entries) this.putOne(k, v)
      })
    })
  }

  delete(key: string): Promise<boolean>
  delete(keys: string[]): Promise<number>
  delete(keys: string | string[]): Promise<boolean | number> {
    return settled(() => {
      if (!Array.isArray(keys)) return this.deleteOne(keys)
      if (keys.length > 128) throw new RangeError("at most 128 keys")
      return this.transactionSync(() => keys.filter((k) => this.deleteOne(k)).length)
    })
  }

  /** Removes every key and every table of the object's own; the alarm stays. */
  deleteAll(): Promise<void> {
    return settled(() => {
      this.transactionSync(() => {
        const rows = this.db
          .prepare(
            "SELECT type, name FROM sqlite_master WHERE name NOT LIKE '\\_cf\\_%' ESCAPE '\\' AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' AND type IN ('table', 'view', 'trigger')",
          )
          .all() as { type: string; name: string }[]
        for (const { type, name } of rows) {
          this.db.exec(`DROP ${type.toUpperCase()} IF EXISTS "${name.replaceAll('"', '""')}"`)
        }
        this.db.exec("DELETE FROM _cf_KV")
      })
    })
  }

  list<T = unknown>(options: DurableObjectListOptions = {}): Promise<Map<string, T>> {
    return settled(() => {
      const where: string[] = []
      const args: string[] = []
      if (options.start !== undefined) {
        where.push("key >= ?")
        args.push(options.start)
      }
      if (options.startAfter !== undefined) {
        where.push("key > ?")
        args.push(options.startAfter)
      }
      if (options.end !== undefined) {
        where.push("key < ?")
        args.push(options.end)
      }
      if (options.prefix !== undefined && options.prefix !== "") {
        where.push("substr(key, 1, length(?)) = ?")
        args.push(options.prefix, options.prefix)
      }
      let query = "SELECT key, value FROM _cf_KV"
      if (where.length) query += ` WHERE ${where.join(" AND ")}`
      query += options.reverse ? " ORDER BY key DESC" : " ORDER BY key"
      if (options.limit !== undefined && options.limit > 0)
        query += ` LIMIT ${Math.floor(options.limit)}`
      const rows = this.db.prepare(query).all(...args) as {
        key: string
        value: Uint8Array | string
      }[]
      const out = new Map<string, T>()
      for (const row of rows) {
        const text = typeof row.value === "string" ? row.value : Buffer.from(row.value).toString()
        out.set(row.key, decodeValue(JSON.parse(text)) as T)
      }
      return out
    })
  }

  /** Runs `fn` in a transaction, rolled back when it throws. Transactions nest. */
  transactionSync<T>(fn: () => T): T {
    const name = `opngw_tx_${++this.depth}`
    this.db.exec(`SAVEPOINT ${name}`)
    try {
      const result = fn()
      this.db.exec(`RELEASE ${name}`)
      return result
    } catch (error) {
      this.db.exec(`ROLLBACK TO ${name}`)
      this.db.exec(`RELEASE ${name}`)
      throw error
    } finally {
      this.depth--
    }
  }

  /** Runs `fn` in a transaction across its awaits, rolled back when it rejects. */
  async transaction<T>(fn: (txn: ObjectStorage) => Promise<T>): Promise<T> {
    const name = `opngw_tx_${++this.depth}`
    this.db.exec(`SAVEPOINT ${name}`)
    try {
      const result = await fn(this)
      this.db.exec(`RELEASE ${name}`)
      return result
    } catch (error) {
      this.db.exec(`ROLLBACK TO ${name}`)
      this.db.exec(`RELEASE ${name}`)
      throw error
    } finally {
      this.depth--
    }
  }

  /** @internal the alarm in nanoseconds, or undefined. */
  alarmNanos(): bigint | undefined {
    const statement = this.meta.prepare("SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?")
    statement.setReadBigInts(true)
    const row = statement.get(this.id) as { scheduled_time: bigint } | undefined
    return row?.scheduled_time
  }

  /** The alarm's time in milliseconds since the epoch, or `null`. */
  getAlarm(): Promise<number | null> {
    return settled(() => {
      const ns = this.alarmNanos()
      return ns === undefined ? null : Number(ns / 1_000_000n)
    })
  }

  /** Sets the object's alarm (one per object, millisecond precision). */
  setAlarm(scheduledTime: number | Date): Promise<void> {
    return settled(() => {
      const ms = typeof scheduledTime === "number" ? scheduledTime : scheduledTime.getTime()
      if (!Number.isFinite(ms)) throw new TypeError("an alarm's time is a number or a Date")
      this.meta
        .prepare(
          "INSERT OR REPLACE INTO _cf_ALARM (actor_id, scheduled_time, actor_name) VALUES (?, ?, ?)",
        )
        .run(this.id, BigInt(Math.trunc(ms)) * 1_000_000n, this.name ?? null)
    })
  }

  deleteAlarm(): Promise<void> {
    return settled(() => {
      this.meta.prepare("DELETE FROM _cf_ALARM WHERE actor_id = ?").run(this.id)
    })
  }

  /** Resolves at once: writes are committed when they return. */
  sync(): Promise<void> {
    return Promise.resolve()
  }

  /** @internal */
  close(): void {
    if (this.db.isOpen) this.db.close()
  }
}

// --- WebSockets -------------------------------------------------------------------------------

/**
 * A hibernatable WebSocket the object accepted (ADR-0121 §7). The socket lives in the bindings
 * proxy; `send`, `close` and `serializeAttachment` call it and return promises the event waits
 * for before it answers.
 */
export class ObjectWebSocket {
  /** @internal accepted in the current fetch event, not answered yet */
  pending = false

  constructor(
    private readonly state: ObjectState,
    readonly id: string,
    readonly tags: string[],
    /** @internal */
    public attachment: unknown,
  ) {}

  private track<T>(promise: Promise<T>): Promise<T> {
    events.getStore()?.pending.push(promise.catch(() => undefined))
    return promise
  }

  /** Sends a text (string) or binary (ArrayBuffer, typed array) message. */
  send(message: string | ArrayBuffer | ArrayBufferView): Promise<void> {
    const text = typeof message === "string"
    let body: string | Uint8Array<ArrayBuffer>
    if (typeof message === "string") body = message
    else if (message instanceof ArrayBuffer) body = new Uint8Array(message)
    else {
      body = new Uint8Array(message.byteLength)
      body.set(new Uint8Array(message.buffer, message.byteOffset, message.byteLength))
    }
    return this.track(
      this.state.callback(`/websockets/${encodeURIComponent(this.id)}/send`, {
        method: "POST",
        headers: {
          "content-type": text ? "text/plain; charset=utf-8" : "application/octet-stream",
        },
        body,
      }),
    )
  }

  close(code = 1000, reason = ""): Promise<void> {
    return this.track(
      this.state.callback(`/websockets/${encodeURIComponent(this.id)}/close`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ code, reason }),
      }),
    )
  }

  /** Keeps a value (at most 2 KiB of ADR-0121 §4's JSON) with the socket, across evictions. */
  serializeAttachment(value: unknown): Promise<void> {
    const wire = encodeValue(value)
    const text = JSON.stringify(wire)
    if (Buffer.byteLength(text) > MAX_ATTACHMENT) {
      throw new RangeError("a WebSocket attachment has at most 2 KiB")
    }
    this.attachment = wire
    if (this.pending) return Promise.resolve()
    return this.track(
      this.state.callback(`/websockets/${encodeURIComponent(this.id)}/attachment`, {
        method: "PUT",
        headers: { "content-type": "application/json" },
        body: text,
      }),
    )
  }

  deserializeAttachment(): unknown {
    return this.attachment === undefined || this.attachment === null
      ? null
      : decodeValue(this.attachment)
  }
}

// --- state ------------------------------------------------------------------------------------

/** The request of a fetch event: its WebSocket id, and the socket once accepted. */
interface FetchEvent {
  websocketId: string | undefined
  accepted: ObjectWebSocket | undefined
}
const fetchEvents = new WeakMap<Request, FetchEvent>()

/** An object's `ctx`: id, storage, blockConcurrencyWhile, waitUntil, the WebSocket calls. */
export class ObjectState {
  /** @internal */
  failed: unknown = undefined

  constructor(
    /** @internal */ readonly instance: Instance,
    readonly id: DurableObjectId,
    readonly storage: ObjectStorage,
    private readonly binding: DurableObjectClient | undefined,
  ) {}

  /**
   * Runs `fn` and delivers no other event to the object until it settles, re-entrant calls
   * included. When it rejects or runs longer than 30 s, the object is reset and the event fails.
   */
  async blockConcurrencyWhile<T>(fn: () => Promise<T> | T): Promise<T> {
    const instance = this.instance
    if (instance.gate) return fn()
    let release!: () => void
    instance.gate = new Promise<void>((resolve) => (release = resolve))
    let timer: NodeJS.Timeout | undefined
    try {
      const timeout = new Promise<never>((_, reject) => {
        timer = setTimeout(() => {
          reject(
            objectError(
              "Error",
              "blockConcurrencyWhile() did not finish within 30 s; the object was reset",
            ),
          )
        }, timings.blockTimeoutMs)
      })
      return await Promise.race([Promise.resolve().then(fn), timeout])
    } catch (error) {
      this.failed = error ?? new Error("blockConcurrencyWhile() failed")
      instance.reset()
      throw error
    } finally {
      clearTimeout(timer)
      instance.gate = undefined
      release()
    }
  }

  /** Keeps the object in memory until `promise` settles. */
  waitUntil(promise: Promise<unknown>): void {
    const instance = this.instance
    instance.busy++
    void promise
      .catch(() => undefined)
      .finally(() => {
        instance.busy--
        instance.idle()
      })
  }

  /**
   * Accepts the WebSocket of a fetch event's upgrade request with tags (at most 10 of 256
   * characters). The event then answers 101; what `fetch` returns afterwards is ignored.
   */
  acceptWebSocket(request: Request, tags: string[] = []): ObjectWebSocket {
    const event = fetchEvents.get(request)
    if (!event?.websocketId || request.headers.get("upgrade")?.toLowerCase() !== "websocket") {
      throw new TypeError("acceptWebSocket needs the fetch event's WebSocket upgrade request")
    }
    if (tags.length > 10) throw new RangeError("a WebSocket has at most 10 tags")
    if (tags.some((t) => t.length > 256))
      throw new RangeError("a WebSocket tag has at most 256 characters")
    if (event.accepted) throw new Error("the WebSocket was accepted already")
    const ws = new ObjectWebSocket(this, event.websocketId, [...tags], null)
    ws.pending = true
    event.accepted = ws
    return ws
  }

  getTags(ws: ObjectWebSocket): string[] {
    return [...ws.tags]
  }

  /** The object's open sockets, those with `tag` when given. */
  async getWebSockets(tag?: string): Promise<ObjectWebSocket[]> {
    const res = await this.call(`/websockets${tag ? `?tag=${encodeURIComponent(tag)}` : ""}`, {})
    const body = (await res.json()) as {
      websockets: { id: string; tags?: string[]; attachment?: unknown }[]
    }
    return body.websockets.map((w) => new ObjectWebSocket(this, w.id, w.tags ?? [], w.attachment))
  }

  /** Sets the automatic answer the proxy gives without waking the object, or removes it. */
  async setWebSocketAutoResponse(pair?: { request: string; response: string }): Promise<void> {
    if (!pair) {
      await this.callback("/auto-response", { method: "DELETE" })
      return
    }
    await this.callback("/auto-response", {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ request: pair.request, response: pair.response }),
    })
  }

  /** When the proxy last answered `ws` automatically, or `null`. */
  async getWebSocketAutoResponseTimestamp(ws: ObjectWebSocket): Promise<Date | null> {
    const res = await this.call(
      `/websockets/${encodeURIComponent(ws.id)}/auto-response-timestamp`,
      {},
    )
    const body = (await res.json()) as { time: number | null }
    return body.time === null ? null : new Date(body.time)
  }

  private call(rest: string, init: RequestInit): Promise<Response> {
    if (!this.binding) {
      return Promise.reject(
        new Error(
          "no binding of OPNGW_BINDINGS names this object's namespace; its WebSockets cannot be reached",
        ),
      )
    }
    return this.binding.callback(this.id.toString(), rest, init)
  }

  /** @internal a callback whose answer is 204 */
  async callback(rest: string, init: RequestInit): Promise<void> {
    const res = await this.call(rest, init)
    await res.arrayBuffer()
  }
}

// --- instances --------------------------------------------------------------------------------

/** @internal one live object */
export class Instance {
  object: Record<string, unknown> | undefined
  state: ObjectState | undefined
  error: unknown = undefined
  ready: Promise<void> = Promise.resolve()
  gate: Promise<void> | undefined
  active = 0
  busy = 0
  dead = false
  private timer: NodeJS.Timeout | undefined

  constructor(
    readonly key: string,
    private readonly host: ObjectHost,
  ) {}

  hold(): void {
    this.active++
    clearTimeout(this.timer)
    this.timer = undefined
  }

  release(): void {
    this.active--
    this.idle()
  }

  idle(): void {
    if (this.active > 0 || this.busy > 0) return
    if (this.dead) {
      this.state?.storage.close()
      return
    }
    clearTimeout(this.timer)
    this.timer = setTimeout(() => this.evict(), timings.evictAfterMs)
    this.timer.unref()
  }

  evict(): void {
    if (this.active > 0 || this.busy > 0 || this.dead) return
    this.dead = true
    this.host.drop(this)
    this.state?.storage.close()
  }

  reset(): void {
    this.dead = true
    this.host.drop(this)
  }

  close(): void {
    this.dead = true
    clearTimeout(this.timer)
    this.state?.storage.close()
  }
}

interface ObjectEvent {
  className: string
  cls: ObjectClass
  uniqueKey: string
  binding: DurableObjectClient | undefined
  id: string
  name: string | undefined
  chain: string | undefined
}

function problem(status: number, code: string, message: string): Response {
  return Response.json({ error: { code, message } }, { status })
}

/** Options of {@link ObjectHost}. */
export interface ObjectHostOptions {
  /** The `env` the classes get; default the SDK's `env`. */
  env?: unknown
  /** The SDK env whose `OPNGW_BINDINGS` name the namespaces; default the SDK's `env`. */
  bindings?: Env
  /** The objects directory; default `OPNGW_OBJECTS_DIR`, or `/var/lib/opngw-objects`. */
  dir?: string
}

/**
 * The classes a class host serves and their live objects: the object protocol of ADR-0121 §4.
 * `handleOpngw(request, { objects })` and `opngwMiddleware({ objects })` build one per set of
 * classes; use it directly with {@link ObjectHost.handle} for requests whose token was checked.
 */
export class ObjectHost {
  private readonly classes: Map<string, ObjectClass>
  private readonly live = new Map<string, Instance>()
  private readonly metas = new Map<string, DatabaseSync>()
  private readonly seen = new Set<string>()
  private readonly dir: string
  private readonly bindings: Env
  private readonly env: unknown

  constructor(classes: Record<string, ObjectClass>, options: ObjectHostOptions = {}) {
    this.classes = new Map(Object.entries(classes))
    this.dir = options.dir ?? process.env.OPNGW_OBJECTS_DIR ?? DEFAULT_OBJECTS_DIR
    this.bindings = options.bindings ?? (isSdkEnv(options.env) ? options.env : defaultEnv)
    this.env = options.env ?? defaultEnv
  }

  /** The registered class names, sorted. */
  classNames(): string[] {
    return [...this.classes.keys()].sort()
  }

  /** Evicts every object and closes the namespaces' metadata databases. */
  close(): void {
    for (const instance of this.live.values()) instance.close()
    this.live.clear()
    for (const db of this.metas.values()) db.close()
    this.metas.clear()
  }

  /** @internal */
  drop(instance: Instance): void {
    if (this.live.get(instance.key) === instance) this.live.delete(instance.key)
  }

  private namespaces(): DurableObjectClient[] {
    const out: DurableObjectClient[] = []
    for (const name of bindingNames(this.bindings)) {
      try {
        const ns: unknown = durableObject(name, this.bindings)
        if (ns instanceof DurableObjectClient) out.push(ns as DurableObjectClient)
      } catch {
        // another kind, or no unique key
      }
    }
    return out
  }

  private namespaceOf(
    className: string,
    uniqueKey: string | null,
  ): { uniqueKey: string; binding: DurableObjectClient | undefined } {
    const component = process.env.OPNGW_COMPONENT
    let byClass: DurableObjectClient | undefined
    for (const ns of this.namespaces()) {
      if (uniqueKey && ns.uniqueKey === uniqueKey) return { uniqueKey, binding: ns }
      if (
        ns.className === className &&
        ns.runtime === "container" &&
        (!component || ns.component === component)
      )
        byClass = ns
    }
    const key = uniqueKey || byClass?.uniqueKey
    if (!key || key === "." || key === ".." || /[/\\\0]/.test(key)) {
      throw new Error("the event names no valid namespace (x-opngw-object-namespace)")
    }
    return { uniqueKey: key, binding: byClass }
  }

  private meta(uniqueKey: string): DatabaseSync {
    let db = this.metas.get(uniqueKey)
    if (!db) {
      mkdirSync(join(this.dir, uniqueKey), { recursive: true, mode: 0o700 })
      db = openSqlite(join(this.dir, uniqueKey, "metadata.sqlite"))
      db.exec(
        "CREATE TABLE IF NOT EXISTS _cf_ALARM (actor_id TEXT PRIMARY KEY, scheduled_time INTEGER, actor_name TEXT) WITHOUT ROWID",
      )
      this.metas.set(uniqueKey, db)
    }
    return db
  }

  /** @internal opens an object's storage */
  openStorage(uniqueKey: string, id: string, name: string | undefined): ObjectStorage {
    const meta = this.meta(uniqueKey)
    const db = openSqlite(join(this.dir, uniqueKey, `${id}.sqlite`))
    return new ObjectStorage(db, meta, id, name)
  }

  /** @internal the live instance of an event, constructed on its first event */
  async acquire(ev: ObjectEvent): Promise<Instance> {
    const key = `${ev.uniqueKey}/${ev.id}`
    for (;;) {
      this.seen.add(ev.uniqueKey)
      let instance = this.live.get(key)
      if (!instance) {
        instance = new Instance(key, this)
        this.live.set(key, instance)
        instance.ready = this.construct(instance, ev)
      }
      await instance.ready
      if (instance.error !== undefined) {
        this.drop(instance)
        throw instance.error as Error
      }
      while (instance.gate && !instance.dead) await instance.gate
      if (instance.dead) continue
      instance.hold()
      return instance
    }
  }

  private async construct(instance: Instance, ev: ObjectEvent): Promise<void> {
    let storage: ObjectStorage | undefined
    try {
      storage = this.openStorage(ev.uniqueKey, ev.id, ev.name)
      const state = new ObjectState(instance, new ObjectId(ev.id, ev.name), storage, ev.binding)
      instance.state = state
      instance.object = new ev.cls(state, this.env as never) as Record<string, unknown>
      if (instance.gate) await instance.gate.catch(() => undefined)
      if (state.failed !== undefined) throw state.failed as Error
    } catch (error) {
      instance.error = error ?? new Error("the constructor failed")
      storage?.close()
    }
  }

  /** Answers a request of the object protocol; its token is checked by the caller. */
  async handle(request: Request): Promise<Response> {
    const url = new URL(request.url)
    const rest = url.pathname.slice(OBJECTS_PATH.length)
    if (rest === "" || rest === "/") {
      if (request.method !== "GET") return problem(405, "method_not_allowed", "GET only")
      return Response.json({
        sdk: { language: "typescript", version: VERSION },
        classes: this.classNames(),
      })
    }
    if (rest === "/alarms") {
      if (request.method !== "GET") return problem(405, "method_not_allowed", "GET only")
      return Response.json({ alarms: this.alarms() })
    }
    const parts = rest.slice(1).split("/")
    if (parts.length < 3 || parts.length > 4) {
      return problem(404, "unknown_call", "not an object protocol path")
    }
    const className = decodeURIComponent(parts[0]!)
    const id = parts[1]!
    const kind = parts[2]!
    const method = parts[3] === undefined ? "" : decodeURIComponent(parts[3])
    const cls = this.classes.get(className)
    if (!cls) {
      return problem(
        404,
        "class_not_found",
        `class ${className} is not registered (registered: ${this.classNames().join(", ")})`,
      )
    }
    if (!/^[0-9a-f]{64}$/.test(id)) {
      return problem(400, "invalid", "an object id is 64 lowercase hex digits")
    }
    const post = request.method === "POST"
    const known =
      (kind === "fetch" && !method) ||
      (kind === "rpc" && method && post) ||
      (kind === "alarm" && !method && post) ||
      (kind === "websocket" && ["message", "close", "error"].includes(method) && post)
    if (!known) return problem(404, "unknown_call", "not an object protocol path")
    let ns: { uniqueKey: string; binding: DurableObjectClient | undefined }
    try {
      ns = this.namespaceOf(className, request.headers.get("x-opngw-object-namespace"))
    } catch (error) {
      return problem(400, "invalid", exceptionOf(error).message)
    }
    const rawName = request.headers.get("x-opngw-object-name")
    let name: string | undefined
    if (rawName !== null) {
      try {
        name = decodeURIComponent(rawName)
      } catch {
        name = undefined
      }
    }
    const ev: ObjectEvent = {
      className,
      cls,
      ...ns,
      id,
      name,
      chain: request.headers.get("x-opngw-object-chain") ?? undefined,
    }
    let instance: Instance
    try {
      instance = await this.acquire(ev)
    } catch (error) {
      return Response.json({ exception: exceptionOf(error) }, { status: 500 })
    }
    const context: EventContext = { chain: ev.chain, pending: [] }
    try {
      return await events.run(context, () => this.deliver(request, instance, kind, method, context))
    } finally {
      instance.release()
    }
  }

  private async deliver(
    request: Request,
    instance: Instance,
    kind: string,
    method: string,
    context: EventContext,
  ): Promise<Response> {
    const state = instance.state!
    const object = instance.object!
    const answer = async (status: number, body: unknown): Promise<Response> => {
      for (let i = 0; i < context.pending.length; i++) await context.pending[i]
      if (state.failed !== undefined) {
        status = 500
        body = { exception: exceptionOf(state.failed) }
      }
      const headers = new Headers({ "x-opngw-alarm": alarmHeader(state.storage) })
      if (body === null) return new Response(null, { status, headers })
      headers.set("content-type", "application/json")
      return new Response(JSON.stringify(body), { status, headers })
    }
    const call = async (fn: () => unknown): Promise<unknown> => await fn()
    try {
      switch (kind) {
        case "fetch":
          return await this.fetchEvent(request, instance, context)
        case "rpc": {
          const body = (await request.json()) as { args?: unknown[] }
          const args = (body.args ?? []).map((a) => decodeValue(a))
          const fn = HANDLERS.has(method) ? undefined : object[method]
          if (typeof fn !== "function" || Object.hasOwn(Object.prototype, method)) {
            throw objectError(
              "TypeError",
              `The RPC receiver does not implement the method "${method}".`,
            )
          }
          const result = await call(() => (fn as (...a: unknown[]) => unknown).apply(object, args))
          return await answer(200, { result: encodeValue(result) })
        }
        case "alarm": {
          const body = (await request.json().catch(() => ({}))) as {
            retry_count?: number
            is_retry?: boolean
          }
          const before = state.storage.alarmNanos()
          const handler = object.alarm
          if (typeof handler === "function") {
            await call(() =>
              (handler as (i: AlarmInfo) => unknown).call(object, {
                retryCount: body.retry_count ?? 0,
                isRetry: body.is_retry ?? false,
              }),
            )
          }
          const after = state.storage.alarmNanos()
          if (after !== undefined && after === before) await state.storage.deleteAlarm()
          return await answer(204, null)
        }
        default: {
          const body = (await request.json()) as {
            websocket?: { id?: string; tags?: string[]; attachment?: unknown }
            message?: unknown
            code?: number
            reason?: string
            was_clean?: boolean
            error?: string
          }
          if (!body.websocket?.id) {
            return problem(400, "invalid", "the body names no websocket")
          }
          const ws = new ObjectWebSocket(
            state,
            body.websocket.id,
            body.websocket.tags ?? [],
            body.websocket.attachment ?? null,
          )
          if (method === "message" && typeof object.webSocketMessage === "function") {
            let message = decodeValue(body.message)
            if (message instanceof Uint8Array) {
              message = message.buffer.slice(
                message.byteOffset,
                message.byteOffset + message.byteLength,
              )
            } else if (typeof message !== "string") {
              throw new TypeError("a WebSocket message is text or bytes")
            }
            const h = object.webSocketMessage as (w: ObjectWebSocket, m: unknown) => unknown
            await call(() => h.call(object, ws, message))
          } else if (method === "close" && typeof object.webSocketClose === "function") {
            const h = object.webSocketClose as (...a: unknown[]) => unknown
            await call(() =>
              h.call(object, ws, body.code ?? 1005, body.reason ?? "", body.was_clean ?? false),
            )
          } else if (method === "error" && typeof object.webSocketError === "function") {
            const h = object.webSocketError as (...a: unknown[]) => unknown
            await call(() => h.call(object, ws, objectError("Error", body.error ?? "")))
          }
          return await answer(204, null)
        }
      }
    } catch (error) {
      if (kind === "rpc") return answer(200, { exception: exceptionOf(error) })
      return answer(500, { exception: exceptionOf(error) })
    }
  }

  private async fetchEvent(
    request: Request,
    instance: Instance,
    context: EventContext,
  ): Promise<Response> {
    const state = instance.state!
    const object = instance.object!
    const headers = new Headers()
    request.headers.forEach((value, name) => {
      if (name === "authorization" || name.startsWith("x-opngw-")) return
      headers.append(name, value)
    })
    const authorization = request.headers.get("x-opngw-object-authorization")
    if (authorization !== null) headers.set("authorization", authorization)
    let url = request.headers.get("x-opngw-object-url") ?? "http://object/"
    try {
      url = new URL(url).toString()
    } catch {
      url = "http://object/"
    }
    const init: RequestInit & { duplex?: "half" } = { method: request.method, headers }
    if (request.body && request.method !== "GET" && request.method !== "HEAD") {
      init.body = request.body
      init.duplex = "half"
    }
    const inner = new Request(url, init)
    const event: FetchEvent = {
      websocketId: request.headers.get("x-opngw-websocket-id") ?? undefined,
      accepted: undefined,
    }
    fetchEvents.set(inner, event)
    let response: Response | undefined
    let failure: unknown
    try {
      const handler = object.fetch
      if (typeof handler !== "function") {
        throw objectError("TypeError", "the object has no fetch() handler")
      }
      response = await (handler as (r: Request) => Promise<Response>).call(object, inner)
    } catch (error) {
      failure = error
    }
    for (let i = 0; i < context.pending.length; i++) await context.pending[i]
    if (failure === undefined && state.failed !== undefined) failure = state.failed
    const alarm = alarmHeader(state.storage)
    if (failure !== undefined) {
      return Response.json(
        { exception: exceptionOf(failure) },
        { status: 500, headers: { "x-opngw-alarm": alarm } },
      )
    }
    if (event.accepted) {
      const ws = event.accepted
      ws.pending = false
      return new Response(null, {
        status: 200,
        headers: {
          "x-opngw-alarm": alarm,
          "x-opngw-websocket-accept": JSON.stringify({
            tags: ws.tags,
            attachment: ws.attachment ?? null,
          }),
        },
      })
    }
    if (!(response instanceof Response)) {
      return Response.json(
        { exception: { name: "TypeError", message: "fetch() did not return a Response" } },
        { status: 500, headers: { "x-opngw-alarm": alarm } },
      )
    }
    const out = new Headers(response.headers)
    out.set("x-opngw-alarm", alarm)
    return new Response(response.body, {
      status: response.status,
      statusText: response.statusText,
      headers: out,
    })
  }

  private alarms(): { namespace: string; id: string; name: string | null; time: number }[] {
    const keys = new Set(this.seen)
    const component = process.env.OPNGW_COMPONENT
    for (const ns of this.namespaces()) {
      if (
        ns.runtime === "container" &&
        ns.className !== undefined &&
        this.classes.has(ns.className) &&
        (!component || ns.component === component)
      )
        keys.add(ns.uniqueKey)
    }
    const out: { namespace: string; id: string; name: string | null; time: number }[] = []
    for (const uniqueKey of [...keys].sort()) {
      if (!existsSync(join(this.dir, uniqueKey, "metadata.sqlite"))) continue
      const statement = this.meta(uniqueKey).prepare(
        "SELECT actor_id, scheduled_time, actor_name FROM _cf_ALARM ORDER BY actor_id",
      )
      statement.setReadBigInts(true)
      for (const row of statement.all() as {
        actor_id: string
        scheduled_time: bigint
        actor_name: string | null
      }[]) {
        out.push({
          namespace: uniqueKey,
          id: row.actor_id,
          name: row.actor_name,
          time: Number(row.scheduled_time / 1_000_000n),
        })
      }
    }
    return out
  }
}

function isSdkEnv(value: unknown): value is Env {
  try {
    bindingNames(value as Env)
    return true
  } catch {
    return false
  }
}

function alarmHeader(storage: ObjectStorage): string {
  const ns = storage.alarmNanos()
  return ns === undefined ? "none" : String(ns / 1_000_000n)
}

/** Builds the host of a set of classes (what `handleOpngw(request, { objects })` uses). */
export function objectHost(
  classes: Record<string, ObjectClass>,
  options: ObjectHostOptions = {},
): ObjectHost {
  return new ObjectHost(classes, options)
}

/** `handleOpngw` and `opngwMiddleware` find the host factory here without importing Node modules. */
;(globalThis as Record<symbol, unknown>)[Symbol.for("opngw.objectHost")] = objectHost

// --- passing a client's WebSocket to an object (Node) -----------------------------------------

/**
 * Passes a client's WebSocket upgrade to an object (ADR-0121 §7): call it from a `node:http`
 * server's `upgrade` event. The request goes through the bindings proxy to the object's `fetch`;
 * when the object accepts, both connections are joined until either closes, otherwise its answer
 * is written to the client and the socket ends.
 *
 * ```ts
 * server.on("upgrade", (req, socket, head) => forwardWebSocket(rooms.getByName("lobby"), req, socket, head))
 * ```
 */
export function forwardWebSocket(
  stub: DurableObjectStub<unknown> | DurableObjectStub,
  req: IncomingMessage,
  socket: Duplex,
  head: Buffer,
): void {
  const target = (stub as unknown as Record<symbol, unknown>)[STUB_TARGET] as
    { namespace: DurableObjectClient; id: DurableObjectId } | undefined
  if (!target) {
    socket.end("HTTP/1.1 500 Internal Server Error\r\ncontent-length: 0\r\n\r\n")
    return
  }
  const path = req.url ?? "/"
  const url = `${target.namespace.endpoint(target.id)}/fetch${path.startsWith("/") ? path : `/${path}`}`
  const headers: Record<string, string | string[]> = {}
  for (const [k, v] of Object.entries(req.headers)) {
    if (v !== undefined && k !== "host") headers[k] = v
  }
  headers["x-opngw-object-url"] = `http://${req.headers.host ?? target.namespace.name}${path}`
  Object.assign(headers, target.namespace.headers(target.id))
  const upstream = httpRequest(url, { method: req.method ?? "GET", headers })
  upstream.on("upgrade", (res, proxied, proxiedHead) => {
    let answer = "HTTP/1.1 101 Switching Protocols\r\n"
    for (let i = 0; i < res.rawHeaders.length; i += 2) {
      answer += `${res.rawHeaders[i]}: ${res.rawHeaders[i + 1]}\r\n`
    }
    socket.write(`${answer}\r\n`)
    if (proxiedHead.length) socket.write(proxiedHead)
    if (head.length) proxied.write(head)
    proxied.pipe(socket)
    socket.pipe(proxied)
    proxied.on("error", () => socket.destroy())
    socket.on("error", () => proxied.destroy())
    proxied.on("close", () => socket.destroy())
    socket.on("close", () => proxied.destroy())
  })
  upstream.on("response", (res) => {
    let answer = `HTTP/1.1 ${res.statusCode ?? 502} ${res.statusMessage ?? ""}\r\n`
    for (let i = 0; i < res.rawHeaders.length; i += 2) {
      answer += `${res.rawHeaders[i]}: ${res.rawHeaders[i + 1]}\r\n`
    }
    socket.write(`${answer}\r\n`)
    res.pipe(socket)
  })
  upstream.on("error", () => {
    socket.end("HTTP/1.1 502 Bad Gateway\r\ncontent-length: 0\r\n\r\n")
  })
  upstream.end()
}
