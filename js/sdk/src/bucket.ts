import {
  InvalidRequestError,
  NotModifiedError,
  PreconditionFailedError,
  TooLargeError,
} from "./errors.js"
import {
  CONDITION_HEADERS,
  HTTP_METADATA_HEADERS,
  type BindingsRpc,
  type HttpMetadata,
  type WireConditions,
  type WireGetOptions,
  type WireListing,
  type WireObject,
  type WireStored,
  type WireVersionListing,
} from "./transport.js"

export type { HttpMetadata } from "./transport.js"

/** Object metadata, shaped like R2's `R2Object`. */
export interface BucketObject {
  key: string
  size: number
  etag: string
  /** The etag in quotes, as an HTTP `ETag` header carries it. */
  httpEtag: string
  uploaded: Date
  httpMetadata: HttpMetadata
  customMetadata: Record<string, string>
  /** The returned byte range of a ranged `get`. */
  range?: { offset: number; length: number }
  /**
   * The object's version id (R2's `version`; opngw ADR-0107), from `get`, `head` and `put` once
   * the bucket has had versioning; absent otherwise.
   */
  version?: string
  /** Sets the stored HTTP headers (`content-type`, …) and `etag` on `headers`, like R2. */
  writeHttpMetadata(headers: Headers): void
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

/**
 * Conditions of a `get` or `put`, like R2's `R2Conditional`. Dates count to the second
 * (`if-unmodified-since` / `if-modified-since`): `uploadedBefore` holds for an object uploaded at
 * or before it, `uploadedAfter` for one uploaded after it. An entity tag condition takes
 * precedence over the date condition of its side (RFC 9110).
 */
export interface BucketConditional {
  /** The object's etag is this one (`*`: any object). */
  etagMatches?: string
  /** The object's etag is not this one (`*`: no object at all). */
  etagDoesNotMatch?: string
  uploadedBefore?: Date
  uploadedAfter?: Date
  /** Accepted for R2 compatibility; RPC v1 always compares to the second. */
  secondsGranularity?: boolean
}

export interface BucketGetOptions {
  range?: BucketRange
  /**
   * Conditions, or request headers with `if-match`, `if-none-match`, `if-unmodified-since` and
   * `if-modified-since`. When a condition does not hold, `get` returns the object's metadata
   * without a body (as R2 does); test with `"body" in object`.
   */
  onlyIf?: BucketConditional | Headers
  /** Reads that version of the object instead of the current one (opngw ADR-0107). */
  versionId?: string
}

export interface BucketHeadOptions {
  /** That version's metadata; a missing version or a delete marker gives `null`. */
  versionId?: string
}

export interface BucketListVersionsOptions {
  prefix?: string
  cursor?: string
  /** 1–1000 keys: a page ends after a key's last version. */
  limit?: number
}

/** One version of an object, or a delete marker, in {@link BucketBinding.listVersions}. */
export interface BucketObjectVersion {
  key: string
  versionId: string
  /** The current version of its key. */
  latest: boolean
  /** A delete of a versioned bucket: no size, no entity tag. */
  deleteMarker: boolean
  size: number
  etag?: string
  uploaded: Date
}

export interface BucketVersionListing {
  /** By key, newest first within a key. */
  versions: BucketObjectVersion[]
  truncated: boolean
  cursor?: string
}

export type BucketPutValue =
  ReadableStream<Uint8Array> | ArrayBuffer | ArrayBufferView | string | Blob | null

export interface BucketPutOptions {
  /** The HTTP headers stored with the object and returned on `get` and `head`. */
  httpMetadata?: HttpMetadata | Headers
  /**
   * Custom metadata (`x-opngw-meta-<name>`). Names are HTTP tokens and are stored in lower case;
   * values are printable ASCII without leading or trailing spaces; names and values together
   * at most 2 KiB (`TooLargeError` otherwise).
   */
  customMetadata?: Record<string, string>
  /**
   * Conditions on the object the upload replaces (R2's `onlyIf`). When one does not hold, `put`
   * stores nothing and returns `null`, also when the object changes while the upload runs. A
   * date condition does not hold without an object.
   */
  onlyIf?: BucketConditional | Headers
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
  /**
   * `null` for a missing object; a failed condition throws `PreconditionFailedError` or
   * `NotModifiedError`, an unsatisfiable range `RangeNotSatisfiableError`.
   */
  get(
    key: string,
    options: WireGetOptions,
  ): Promise<{ object: WireObject; body: ReadableStream<Uint8Array> | null } | null>
  /** A condition that does not hold throws `PreconditionFailedError` and stores nothing. */
  put(
    key: string,
    body: BodyInit | null,
    options: {
      httpMetadata?: HttpMetadata
      customMetadata?: Record<string, string>
      conditions?: WireConditions
    },
  ): Promise<WireStored>
  /** With `versionId` that version is removed for good (ADR-0107). */
  delete(key: string, versionId?: string): Promise<void>
  list(options: BucketListOptions): Promise<WireListing>
  /** Every version and delete marker (ADR-0107); `limit` counts keys. */
  listVersions(options: BucketListVersionsOptions): Promise<WireVersionListing>
}

/** Longest object key, in UTF-8 bytes. */
export const MAX_KEY_BYTES = 1024
/** Custom metadata names and values together, in bytes. */
export const MAX_CUSTOM_METADATA_BYTES = 2048

function nonNegativeInteger(n: number): boolean {
  return Number.isSafeInteger(n) && n >= 0
}

export function rangeHeader(range: BucketRange): string {
  if ("suffix" in range) {
    if (!nonNegativeInteger(range.suffix) || range.suffix === 0) {
      throw new InvalidRequestError("invalid", "a suffix range needs a positive integer suffix")
    }
    return `bytes=-${range.suffix}`
  }
  if (!nonNegativeInteger(range.offset)) {
    throw new InvalidRequestError("invalid", "a range offset is a non-negative integer")
  }
  if (range.length === undefined) return `bytes=${range.offset}-`
  if (!nonNegativeInteger(range.length) || range.length === 0) {
    throw new InvalidRequestError("invalid", "a range length is a positive integer")
  }
  return `bytes=${range.offset}-${range.offset + range.length - 1}`
}

/** An entity tag as `if-match` / `if-none-match` carry it: quoted, unless `*` or quoted already. */
function quoteEtag(etag: string): string {
  const t = etag.trim()
  return t === "*" || t.startsWith('"') || t.startsWith('W/"') ? t : `"${t}"`
}

function httpDate(date: Date, what: string): string {
  if (!(date instanceof Date) || Number.isNaN(date.getTime())) {
    throw new InvalidRequestError("invalid", `onlyIf: ${what} is not a valid Date`)
  }
  return date.toUTCString()
}

function conditions(onlyIf: BucketConditional | Headers | undefined): WireConditions {
  const out: WireConditions = {}
  if (!onlyIf) return out
  if (onlyIf instanceof Headers) {
    for (const [field, header] of CONDITION_HEADERS) {
      const value = onlyIf.get(header)
      if (value) out[field] = value
    }
    return out
  }
  if (onlyIf.etagMatches) out.ifMatch = quoteEtag(onlyIf.etagMatches)
  if (onlyIf.etagDoesNotMatch) out.ifNoneMatch = quoteEtag(onlyIf.etagDoesNotMatch)
  if (onlyIf.uploadedBefore !== undefined)
    out.ifUnmodifiedSince = httpDate(onlyIf.uploadedBefore, "uploadedBefore")
  if (onlyIf.uploadedAfter !== undefined)
    out.ifModifiedSince = httpDate(onlyIf.uploadedAfter, "uploadedAfter")
  return out
}

function writeHttpMetadata(this: BucketObject, headers: Headers): void {
  for (const [field, header] of HTTP_METADATA_HEADERS) {
    const value = this.httpMetadata[field]
    if (value) headers.set(header, value)
  }
  headers.set("etag", this.httpEtag)
}

function makeObject(o: {
  key: string
  size: number
  etag: string
  uploaded: Date
  httpMetadata?: HttpMetadata
  customMetadata?: Record<string, string>
  range?: { offset: number; length: number } | undefined
  version?: string | undefined
}): BucketObject {
  const obj: BucketObject = {
    key: o.key,
    size: o.size,
    etag: o.etag,
    httpEtag: `"${o.etag}"`,
    uploaded: o.uploaded,
    httpMetadata: o.httpMetadata ?? {},
    customMetadata: o.customMetadata ?? {},
    writeHttpMetadata,
  }
  if (o.range) obj.range = o.range
  if (o.version) obj.version = o.version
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

function versionIdOf(versionId: string): string {
  if (typeof versionId !== "string" || !versionId || versionId.length > 1024) {
    throw new InvalidRequestError("invalid", "a version id has 1 to 1024 characters")
  }
  return versionId
}

const LONE_SURROGATE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/

/** Keys are 1–1024 bytes of UTF-8; `.` and `..` cannot travel in a URL path. */
export function validateKey(key: string): void {
  if (typeof key !== "string" || !key) {
    throw new InvalidRequestError("invalid", "an object key must not be empty")
  }
  if (LONE_SURROGATE.test(key)) {
    throw new InvalidRequestError("invalid", "an object key must be valid Unicode")
  }
  if (new TextEncoder().encode(key).length > MAX_KEY_BYTES) {
    throw new InvalidRequestError("invalid", `an object key has at most ${MAX_KEY_BYTES} bytes`)
  }
  if (key === "." || key === "..") {
    throw new InvalidRequestError("invalid", `the object key ${key} cannot be used in a URL`)
  }
}

const TOKEN = /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/
const PRINTABLE_ASCII = /^[\x20-\x7e]*$/

/**
 * Checks custom metadata against RPC v1 (header names and values, 2 KiB together) and returns
 * it with lower-case names, as the proxy stores and returns them.
 */
export function normalizeCustomMetadata(
  metadata: Record<string, string> | undefined,
): Record<string, string> {
  const out: Record<string, string> = {}
  let bytes = 0
  for (const [name, value] of Object.entries(metadata ?? {})) {
    if (!TOKEN.test(name)) {
      throw new InvalidRequestError(
        "invalid",
        `metadata name ${JSON.stringify(name)} is not an HTTP token`,
      )
    }
    if (typeof value !== "string" || !PRINTABLE_ASCII.test(value) || value.trim() !== value) {
      throw new InvalidRequestError(
        "invalid",
        `metadata ${name}: values are printable ASCII without leading or trailing spaces`,
      )
    }
    const lower = name.toLowerCase()
    if (Object.hasOwn(out, lower)) {
      throw new InvalidRequestError("invalid", `metadata name ${lower} is given twice`)
    }
    out[lower] = value
    bytes += lower.length + value.length
  }
  if (bytes > MAX_CUSTOM_METADATA_BYTES) {
    throw new TooLargeError(
      "too_large",
      `custom metadata has ${bytes} bytes; names and values together have at most ${MAX_CUSTOM_METADATA_BYTES}`,
    )
  }
  return out
}

function httpMetadataOf(given: HttpMetadata | Headers | undefined): HttpMetadata {
  const out: HttpMetadata = {}
  for (const [field, header] of HTTP_METADATA_HEADERS) {
    const value = given instanceof Headers ? given.get(header) : given?.[field]
    if (value) out[field] = value
  }
  return out
}

/** A bucket binding (`kind: bucket`), shaped like Cloudflare R2. */
export class BucketBinding {
  readonly kind = "bucket" as const

  constructor(
    readonly name: string,
    private readonly backend: BucketBackend,
  ) {}

  /**
   * The object with a streamed body, or `null` when it does not exist. With `onlyIf`, a
   * condition that does not hold returns the object's metadata without a body (as R2 does). An
   * unsatisfiable range throws `RangeNotSatisfiableError` (with the object's `size`).
   */
  get(
    key: string,
    options: BucketGetOptions & { onlyIf: BucketConditional | Headers },
  ): Promise<BucketObjectBody | BucketObject | null>
  get(
    key: string,
    options?: Omit<BucketGetOptions, "onlyIf"> & { onlyIf?: undefined },
  ): Promise<BucketObjectBody | null>
  get(key: string, options?: BucketGetOptions): Promise<BucketObjectBody | BucketObject | null>
  async get(
    key: string,
    options: BucketGetOptions = {},
  ): Promise<BucketObjectBody | BucketObject | null> {
    validateKey(key)
    const request: WireGetOptions = conditions(options.onlyIf)
    if (options.range) request.range = rangeHeader(options.range)
    if (options.versionId !== undefined) request.versionId = versionIdOf(options.versionId)
    let found
    try {
      found = await this.backend.get(key, request)
    } catch (err) {
      if (!(err instanceof PreconditionFailedError || err instanceof NotModifiedError)) throw err
      // Neither answer carries the whole metadata (a 304 has etag and last-modified only).
      const meta = await this.backend.get(key, {
        head: true,
        ...(request.versionId !== undefined ? { versionId: request.versionId } : {}),
      })
      return meta ? makeObject(meta.object) : null
    }
    if (!found) return null
    return withBody(makeObject(found.object), found.body ?? new ReadableStream())
  }

  /**
   * Metadata only, or `null` when the object does not exist; with `versionId` that version's
   * (`null` also for a delete marker).
   */
  async head(key: string, options: BucketHeadOptions = {}): Promise<BucketObject | null> {
    validateKey(key)
    const found = await this.backend.get(key, {
      head: true,
      ...(options.versionId !== undefined ? { versionId: versionIdOf(options.versionId) } : {}),
    })
    return found ? makeObject(found.object) : null
  }

  /**
   * Stores an object; streams are sent as they are read (≤ 5 GiB). With `onlyIf`, a condition
   * that does not hold stores nothing and returns `null` (as R2 does).
   */
  put(
    key: string,
    value: BucketPutValue,
    options: BucketPutOptions & { onlyIf: BucketConditional | Headers },
  ): Promise<BucketObject | null>
  put(
    key: string,
    value: BucketPutValue,
    options?: Omit<BucketPutOptions, "onlyIf"> & { onlyIf?: undefined },
  ): Promise<BucketObject>
  put(key: string, value: BucketPutValue, options?: BucketPutOptions): Promise<BucketObject | null>
  async put(
    key: string,
    value: BucketPutValue,
    options: BucketPutOptions = {},
  ): Promise<BucketObject | null> {
    validateKey(key)
    const customMetadata = normalizeCustomMetadata(options.customMetadata)
    const httpMetadata = httpMetadataOf(options.httpMetadata)
    const wire = conditions(options.onlyIf)
    let body: BodyInit | null
    if (value === null || typeof value === "string" || value instanceof ReadableStream) {
      body = value
    } else if (value instanceof Blob) {
      body = value
      if (!httpMetadata.contentType && value.type) httpMetadata.contentType = value.type
    } else if (value instanceof ArrayBuffer) {
      body = value
    } else {
      body = new Uint8Array(value.buffer, value.byteOffset, value.byteLength) as BodyInit
    }
    let stored
    try {
      stored = await this.backend.put(key, body, {
        httpMetadata,
        customMetadata,
        ...(Object.keys(wire).length ? { conditions: wire } : {}),
      })
    } catch (err) {
      if (err instanceof PreconditionFailedError && options.onlyIf) return null
      throw err
    }
    return makeObject({ ...stored, uploaded: new Date(), httpMetadata, customMetadata })
  }

  /** Deletes one or more objects; missing objects are not an error. */
  async delete(keys: string | string[]): Promise<void> {
    const list = Array.isArray(keys) ? keys : [keys]
    list.forEach(validateKey)
    await Promise.all(list.map((k) => this.backend.delete(k)))
  }

  /**
   * Removes one version of an object for good (opngw ADR-0107); the newest remaining version
   * becomes current. A missing version is not an error.
   */
  async deleteVersion(key: string, versionId: string): Promise<void> {
    validateKey(key)
    await this.backend.delete(key, versionIdOf(versionId))
  }

  /**
   * One page of every version and delete marker (opngw ADR-0107); pass `cursor` to continue
   * while `truncated`. A bucket without versioning lists its objects with the version `"null"`.
   */
  async listVersions(options: BucketListVersionsOptions = {}): Promise<BucketVersionListing> {
    if (options.limit !== undefined && (options.limit < 1 || options.limit > 1000)) {
      throw new InvalidRequestError("invalid", "limit must be between 1 and 1000")
    }
    const page = await this.backend.listVersions(options)
    const listing: BucketVersionListing = {
      versions: page.versions.map((v) => {
        const out: BucketObjectVersion = {
          key: v.key,
          versionId: v.versionId,
          latest: v.latest,
          deleteMarker: v.deleteMarker,
          size: v.size,
          uploaded: v.uploaded,
        }
        if (v.etag !== undefined) out.etag = v.etag
        return out
      }),
      truncated: page.truncated,
    }
    if (page.cursor !== undefined) listing.cursor = page.cursor
    return listing
  }

  /** One page of objects; pass `cursor` to continue while `truncated` is true. */
  async list(options: BucketListOptions = {}): Promise<BucketListing> {
    if (options.limit !== undefined && (options.limit < 1 || options.limit > 1000)) {
      throw new InvalidRequestError("invalid", "limit must be between 1 and 1000")
    }
    const page = await this.backend.list(options)
    const listing: BucketListing = {
      objects: page.objects.map((o) => makeObject(o)),
      delimitedPrefixes: page.prefixes,
      truncated: page.truncated,
    }
    if (page.cursor !== undefined) listing.cursor = page.cursor
    return listing
  }

  /**
   * Every object, page by page (`limit` per page), starting at `cursor`: `for await (const o of
   * bucket.listAll({ prefix }))`. Like Go's `Bucket.All` and Python's `list_all`.
   */
  async *listAll(options: BucketListOptions = {}): AsyncGenerator<BucketObject, void, undefined> {
    let cursor = options.cursor
    for (;;) {
      const page = await this.list({ ...options, ...(cursor !== undefined ? { cursor } : {}) })
      yield* page.objects
      if (!page.truncated || page.cursor === undefined) return
      cursor = page.cursor
    }
  }
}

/** The bucket backend over the bindings RPC. */
export function rpcBucketBackend(rpc: BindingsRpc, name: string): BucketBackend {
  return {
    get: (key, options) => rpc.bucketGet(name, key, options),
    put: (key, body, options) => rpc.bucketPut(name, key, body, options),
    delete: (key, versionId) => rpc.bucketDelete(name, key, versionId),
    list: (options) => rpc.bucketList(name, options),
    listVersions: (options) => rpc.bucketVersions(name, options),
  }
}
