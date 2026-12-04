/**
 * KV namespaces (opngw ADR-0090), shaped like Workers KV's `KVNamespace`: `get`,
 * `getWithMetadata`, `put`, `delete` and `list`. Reads are strongly consistent on opngw (one
 * database per namespace); `cacheTtl` lets the runner's proxy keep a value for that long.
 */
import { InvalidRequestError, TooLargeError } from "./errors.js"

/** Longest key in bytes. */
export const KV_MAX_KEY = 512
/** Largest value in bytes. */
export const KV_MAX_VALUE = 2 << 20
/** Largest metadata, serialized as JSON. */
export const KV_MAX_METADATA = 1024

/** A stored value as the backend returns it. */
export interface KvEntry {
  value: Uint8Array
  metadata: unknown
  /** Seconds since the epoch. */
  expiration?: number
}

export interface KvPutOptions {
  /** Seconds since the epoch; at least 60 s ahead. */
  expiration?: number
  /** Seconds from now; at least 60. */
  expirationTtl?: number
  /** Any JSON value, at most 1024 bytes serialized. */
  metadata?: unknown
}

export interface KvListOptions {
  prefix?: string | null
  /** 1–1000, default 1000. */
  limit?: number
  cursor?: string | null
}

export interface KvListKey<M = unknown> {
  name: string
  expiration?: number
  metadata?: M
}

/** Workers KV's list result: `cursor` only while the list is not complete. */
export type KvListResult<M = unknown> =
  | { keys: KvListKey<M>[]; list_complete: false; cursor: string; cacheStatus: null }
  | { keys: KvListKey<M>[]; list_complete: true; cacheStatus: null }

/** The calls behind a namespace: the bindings RPC, or memory for tests. */
export interface KvBackend {
  get(key: string, cacheTtl?: number): Promise<KvEntry | null>
  put(key: string, value: Uint8Array, options: KvPutOptions): Promise<void>
  delete(key: string): Promise<void>
  list(options: KvListOptions): Promise<{ keys: KvListKey[]; complete: boolean; cursor?: string }>
}

export type KvValueType = "text" | "json" | "arrayBuffer" | "stream"

export interface KvGetOptions<T extends KvValueType = KvValueType> {
  type?: T
  /** Seconds (at least 30) the runner may serve this value from its cache. */
  cacheTtl?: number
}

type KvValue<T extends KvValueType, J> = T extends "text"
  ? string
  : T extends "json"
    ? J
    : T extends "arrayBuffer"
      ? ArrayBuffer
      : ReadableStream<Uint8Array>

export interface KvValueWithMetadata<V, M> {
  value: V | null
  metadata: M | null
  cacheStatus: null
}

export type KvPutValue = string | ArrayBuffer | ArrayBufferView | ReadableStream<Uint8Array>

const encoder = new TextEncoder()
const decoder = new TextDecoder()

function checkKey(key: string): void {
  if (typeof key !== "string" || key === "") {
    throw new InvalidRequestError("invalid", "a key is a non-empty string")
  }
  if (encoder.encode(key).length > KV_MAX_KEY) {
    throw new TooLargeError("too_large", `a key has at most ${KV_MAX_KEY} bytes`)
  }
}

function convert<J>(bytes: Uint8Array, type: KvValueType): unknown {
  switch (type) {
    case "text":
      return decoder.decode(bytes)
    case "json":
      return JSON.parse(decoder.decode(bytes)) as J
    case "arrayBuffer":
      return bytes.slice().buffer
    case "stream":
      return new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(bytes)
          controller.close()
        },
      })
  }
}

async function bytesOf(value: KvPutValue): Promise<Uint8Array> {
  if (typeof value === "string") return encoder.encode(value)
  if (value instanceof ArrayBuffer) return new Uint8Array(value)
  if (ArrayBuffer.isView(value)) {
    return new Uint8Array(value.buffer, value.byteOffset, value.byteLength)
  }
  if (value instanceof ReadableStream) {
    return new Uint8Array(await new Response(value).arrayBuffer())
  }
  throw new InvalidRequestError(
    "invalid",
    "a value is a string, ArrayBuffer, ArrayBufferView or ReadableStream",
  )
}

function optionsOf<T extends KvValueType>(
  options: T | KvGetOptions<T> | undefined,
): { type: KvValueType; cacheTtl?: number } {
  if (options === undefined) return { type: "text" }
  if (typeof options === "string") return { type: options }
  return {
    type: options.type ?? "text",
    ...(options.cacheTtl !== undefined ? { cacheTtl: options.cacheTtl } : {}),
  }
}

/** A KV namespace binding (`kind: kv`), like Workers KV's `KVNamespace`. */
export class KvNamespace {
  readonly kind = "kv" as const
  readonly name: string
  private readonly backend: KvBackend

  constructor(name: string, backend: KvBackend) {
    this.name = name
    this.backend = backend
  }

  /** The value of `key` (text by default), or `null`; with an array of keys, a `Map`. */
  get(key: string, options?: "text" | KvGetOptions<"text">): Promise<string | null>
  get<J = unknown>(key: string, options: "json" | KvGetOptions<"json">): Promise<J | null>
  get(
    key: string,
    options: "arrayBuffer" | KvGetOptions<"arrayBuffer">,
  ): Promise<ArrayBuffer | null>
  get(
    key: string,
    options: "stream" | KvGetOptions<"stream">,
  ): Promise<ReadableStream<Uint8Array> | null>
  get(
    keys: string[],
    options?: "text" | "json" | KvGetOptions<"text" | "json">,
  ): Promise<Map<string, unknown>>
  async get(key: string | string[], options?: KvValueType | KvGetOptions): Promise<unknown> {
    if (Array.isArray(key)) {
      const result = await this.getWithMetadata(key, options as "text")
      return new Map([...result].map(([k, v]) => [k, v.value]))
    }
    return (await this.getWithMetadata(key, options as "text")).value
  }

  /** The value and its metadata; with an array of keys (at most 100), a `Map` of both. */
  getWithMetadata<M = unknown>(
    key: string,
    options?: "text" | KvGetOptions<"text">,
  ): Promise<KvValueWithMetadata<string, M>>
  getWithMetadata<J = unknown, M = unknown>(
    key: string,
    options: "json" | KvGetOptions<"json">,
  ): Promise<KvValueWithMetadata<J, M>>
  getWithMetadata<M = unknown>(
    key: string,
    options: "arrayBuffer" | KvGetOptions<"arrayBuffer">,
  ): Promise<KvValueWithMetadata<ArrayBuffer, M>>
  getWithMetadata<M = unknown>(
    key: string,
    options: "stream" | KvGetOptions<"stream">,
  ): Promise<KvValueWithMetadata<ReadableStream<Uint8Array>, M>>
  getWithMetadata<M = unknown>(
    keys: string[],
    options?: "text" | "json" | KvGetOptions<"text" | "json">,
  ): Promise<Map<string, KvValueWithMetadata<unknown, M>>>
  async getWithMetadata(
    key: string | string[],
    options?: KvValueType | KvGetOptions,
  ): Promise<unknown> {
    const { type, cacheTtl } = optionsOf(options)
    if (Array.isArray(key)) {
      if (key.length > 100) {
        throw new InvalidRequestError("invalid", "get takes at most 100 keys at once")
      }
      if (type !== "text" && type !== "json") {
        throw new InvalidRequestError("invalid", "several keys are read as text or json")
      }
      const entries = await Promise.all(
        key.map(async (k) => [k, await this.one(k, type, cacheTtl)] as const),
      )
      return new Map(entries)
    }
    return this.one(key, type, cacheTtl)
  }

  private async one(
    key: string,
    type: KvValueType,
    cacheTtl: number | undefined,
  ): Promise<KvValueWithMetadata<unknown, unknown>> {
    checkKey(key)
    if (cacheTtl !== undefined && !(Number.isInteger(cacheTtl) && cacheTtl >= 30)) {
      throw new InvalidRequestError("invalid", "cacheTtl is a whole number of at least 30 seconds")
    }
    const entry = await this.backend.get(key, cacheTtl)
    if (!entry) return { value: null, metadata: null, cacheStatus: null }
    return {
      value: convert(entry.value, type),
      metadata: entry.metadata ?? null,
      cacheStatus: null,
    }
  }

  /** Stores `value` under `key`; last write wins. */
  async put(key: string, value: KvPutValue, options: KvPutOptions = {}): Promise<void> {
    checkKey(key)
    const bytes = await bytesOf(value)
    if (bytes.length > KV_MAX_VALUE) {
      throw new TooLargeError("too_large", "a value has at most 2 MiB")
    }
    if (options.metadata !== undefined && options.metadata !== null) {
      const text = JSON.stringify(options.metadata)
      if (encoder.encode(text).length > KV_MAX_METADATA) {
        throw new TooLargeError("too_large", "metadata has at most 1024 bytes as JSON")
      }
    }
    await this.backend.put(key, bytes, options)
  }

  /** Removes `key`; a missing key is no error. */
  async delete(key: string): Promise<void> {
    checkKey(key)
    await this.backend.delete(key)
  }

  /** Keys in the order of their UTF-8 bytes, a page of at most `limit`. */
  async list<M = unknown>(options: KvListOptions = {}): Promise<KvListResult<M>> {
    const limit = options.limit ?? 1000
    if (!Number.isInteger(limit) || limit < 1 || limit > 1000) {
      throw new InvalidRequestError("invalid", "limit is 1 to 1000")
    }
    const page = await this.backend.list({ ...options, limit })
    const keys = page.keys as KvListKey<M>[]
    return page.complete || !page.cursor
      ? { keys, list_complete: true, cacheStatus: null }
      : { keys, list_complete: false, cursor: page.cursor, cacheStatus: null }
  }
}

/** A namespace in memory, for tests and local development. */
export function memoryKvBackend(now: () => number = Date.now): KvBackend {
  const entries = new Map<string, KvEntry>()
  const alive = (e: KvEntry) => e.expiration === undefined || e.expiration * 1000 > now()
  const bytesKey = (k: string) => encoder.encode(k)
  const compare = (a: string, b: string) => {
    const x = bytesKey(a)
    const y = bytesKey(b)
    for (let i = 0; i < Math.min(x.length, y.length); i++) {
      if (x[i] !== y[i]) return (x[i] ?? 0) - (y[i] ?? 0)
    }
    return x.length - y.length
  }
  return {
    get(key) {
      const e = entries.get(key)
      return Promise.resolve(e && alive(e) ? e : null)
    },
    put(key, value, options) {
      const seconds = Math.floor(now() / 1000)
      const expiration =
        options.expiration ??
        (options.expirationTtl !== undefined ? seconds + options.expirationTtl : undefined)
      if (expiration !== undefined && expiration < seconds + 60) {
        return Promise.reject(
          new InvalidRequestError("invalid", "an expiration lies at least 60 seconds ahead"),
        )
      }
      entries.set(key, {
        value: value.slice(),
        metadata: options.metadata === undefined ? null : structuredClone(options.metadata),
        ...(expiration !== undefined ? { expiration } : {}),
      })
      return Promise.resolve()
    },
    delete(key) {
      entries.delete(key)
      return Promise.resolve()
    },
    list({ prefix, limit = 1000, cursor }) {
      const after = cursor
        ? decoder.decode(Uint8Array.from(atob(cursor), (c) => c.charCodeAt(0)))
        : ""
      const names = [...entries.entries()]
        .filter(([k, e]) => alive(e) && k.startsWith(prefix ?? "") && compare(k, after) > 0)
        .map(([k]) => k)
        .sort(compare)
      const page = names.slice(0, limit)
      const complete = names.length <= limit
      const keys = page.map((name) => {
        const e = entries.get(name) as KvEntry
        return {
          name,
          ...(e.expiration !== undefined ? { expiration: e.expiration } : {}),
          ...(e.metadata !== null ? { metadata: e.metadata } : {}),
        }
      })
      const last = page.at(-1)
      return Promise.resolve({
        keys,
        complete,
        ...(!complete && last
          ? { cursor: btoa(String.fromCharCode(...encoder.encode(last))) }
          : {}),
      })
    },
  }
}

export type { KvValue }
