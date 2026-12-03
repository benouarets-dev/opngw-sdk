import { InvalidRequestError } from "./errors.js"
import type { BindingsRpc, WireListing, WireObject } from "./transport.js"

/** Object metadata, shaped like R2's `R2Object`. */
export interface BucketObject {
  key: string
  size: number
  etag: string
  /** The etag in quotes, as an HTTP `ETag` header carries it. */
  httpEtag: string
  uploaded: Date
  httpMetadata: { contentType?: string }
  customMetadata: Record<string, string>
  /** The returned byte range of a ranged `get`. */
  range?: { offset: number; length: number }
}

/** An object with its body, shaped like R2's `R2ObjectBody`. The body can be read once. */
export interface BucketObjectBody extends BucketObject {
  readonly body: ReadableStream<Uint8Array>
  readonly bodyUsed: boolean
  arrayBuffer(): Promise<ArrayBuffer>
  bytes(): Promise<Uint8Array>
  text(): Promise<string>
  json<T = unknown>(): Promise<T>
  blob(): Promise<Blob>
}

export type BucketRange = { offset: number; length?: number } | { suffix: number }

export interface BucketGetOptions {
  range?: BucketRange
}

export type BucketPutValue =
  ReadableStream<Uint8Array> | ArrayBuffer | ArrayBufferView | string | Blob | null

export interface BucketPutOptions {
  httpMetadata?: { contentType?: string }
  /** Custom metadata; see docs/contract.md (not part of RPC v1 yet). */
  customMetadata?: Record<string, string>
}

export interface BucketListOptions {
  prefix?: string
  delimiter?: string
  cursor?: string
  /** 1–1000. */
  limit?: number
}

export interface BucketListing {
  objects: BucketObject[]
  delimitedPrefixes: string[]
  truncated: boolean
  cursor?: string
}

/** What a bucket binding runs on: the bindings RPC, or memory for tests and local development. */
export interface BucketBackend {
  get(
    key: string,
    options: { head?: boolean; range?: string },
  ): Promise<{ object: WireObject; body: ReadableStream<Uint8Array> | null } | null>
  put(
    key: string,
    body: BodyInit | null,
    options: { contentType?: string; customMetadata?: Record<string, string> },
  ): Promise<{ key: string; size: number; etag: string }>
  delete(key: string): Promise<void>
  list(options: BucketListOptions): Promise<WireListing>
}

export function rangeHeader(range: BucketRange): string {
  if ("suffix" in range) return `bytes=-${range.suffix}`
  if (range.length === undefined) return `bytes=${range.offset}-`
  return `bytes=${range.offset}-${range.offset + range.length - 1}`
}

function toObject(o: WireObject): BucketObject {
  const obj: BucketObject = {
    key: o.key,
    size: o.size,
    etag: o.etag,
    httpEtag: `"${o.etag}"`,
    uploaded: o.uploaded,
    httpMetadata: o.contentType ? { contentType: o.contentType } : {},
    customMetadata: o.customMetadata,
  }
  if (o.range) obj.range = o.range
  return obj
}

function withBody(object: BucketObject, stream: ReadableStream<Uint8Array>): BucketObjectBody {
  const response = new Response(stream)
  return Object.assign(object, {
    get body() {
      return response.body ?? new ReadableStream<Uint8Array>()
    },
    get bodyUsed() {
      return response.bodyUsed
    },
    arrayBuffer: () => response.arrayBuffer(),
    bytes: async () => new Uint8Array(await response.arrayBuffer()),
    text: () => response.text(),
    json: <T>() => response.json() as Promise<T>,
    blob: () => response.blob(),
  })
}

function validateKey(key: string): void {
  if (!key) throw new InvalidRequestError("invalid", "an object key must not be empty")
}

/** A bucket binding (`kind: bucket`), shaped like Cloudflare R2. */
export class BucketBinding {
  readonly kind = "bucket" as const

  constructor(
    readonly name: string,
    private readonly backend: BucketBackend,
  ) {}

  /** The object with a streamed body, or `null` when it does not exist. */
  async get(key: string, options: BucketGetOptions = {}): Promise<BucketObjectBody | null> {
    validateKey(key)
    const found = await this.backend.get(
      key,
      options.range ? { range: rangeHeader(options.range) } : {},
    )
    if (!found) return null
    return withBody(toObject(found.object), found.body ?? new ReadableStream())
  }

  /** Metadata only, or `null` when the object does not exist. */
  async head(key: string): Promise<BucketObject | null> {
    validateKey(key)
    const found = await this.backend.get(key, { head: true })
    return found ? toObject(found.object) : null
  }

  /** Stores an object; streams are sent as they are read (≤ 5 GiB). */
  async put(
    key: string,
    value: BucketPutValue,
    options: BucketPutOptions = {},
  ): Promise<BucketObject> {
    validateKey(key)
    let body: BodyInit | null
    let contentType = options.httpMetadata?.contentType
    if (value === null || typeof value === "string" || value instanceof ReadableStream) {
      body = value
    } else if (value instanceof Blob) {
      body = value
      contentType ??= value.type || undefined
    } else if (value instanceof ArrayBuffer) {
      body = value
    } else {
      body = new Uint8Array(value.buffer, value.byteOffset, value.byteLength) as BodyInit
    }
    const put: { contentType?: string; customMetadata?: Record<string, string> } = {}
    if (contentType) put.contentType = contentType
    if (options.customMetadata) put.customMetadata = options.customMetadata
    const stored = await this.backend.put(key, body, put)
    return {
      key: stored.key,
      size: stored.size,
      etag: stored.etag,
      httpEtag: `"${stored.etag}"`,
      uploaded: new Date(),
      httpMetadata: contentType ? { contentType } : {},
      customMetadata: options.customMetadata ?? {},
    }
  }

  /** Deletes one or more objects; missing objects are not an error. */
  async delete(keys: string | string[]): Promise<void> {
    const list = Array.isArray(keys) ? keys : [keys]
    list.forEach(validateKey)
    await Promise.all(list.map((k) => this.backend.delete(k)))
  }

  /** One page of objects; pass `cursor` to continue while `truncated` is true. */
  async list(options: BucketListOptions = {}): Promise<BucketListing> {
    if (options.limit !== undefined && (options.limit < 1 || options.limit > 1000)) {
      throw new InvalidRequestError("invalid", "limit must be between 1 and 1000")
    }
    const page = await this.backend.list(options)
    const listing: BucketListing = {
      objects: page.objects.map((o) => ({
        key: o.key,
        size: o.size,
        etag: o.etag,
        httpEtag: `"${o.etag}"`,
        uploaded: o.uploaded,
        httpMetadata: {},
        customMetadata: {},
      })),
      delimitedPrefixes: page.prefixes,
      truncated: page.truncated,
    }
    if (page.cursor !== undefined) listing.cursor = page.cursor
    return listing
  }
}

/** The bucket backend over the bindings RPC. */
export function rpcBucketBackend(rpc: BindingsRpc, name: string): BucketBackend {
  return {
    get: (key, options) => rpc.bucketGet(name, key, options),
    put: (key, body, options) => rpc.bucketPut(name, key, body, options),
    delete: (key) => rpc.bucketDelete(name, key),
    list: (options) => rpc.bucketList(name, options),
  }
}
