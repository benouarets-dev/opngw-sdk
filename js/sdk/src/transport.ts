/**
 * The bindings RPC, version 1 (ADR-0083, "SDK endpoint"). Every path, header, body and error
 * shape of the contract lives in this file, so a change of the contract is a change here.
 */
import type { AnalyticsEngineWirePoint } from "./analytics-engine.js"
import {
  BindingNotFoundError,
  EmailSendError,
  FullError,
  InstanceBusyError,
  InstanceExistsError,
  InstanceFinishedError,
  InstanceNotFoundError,
  InvalidRequestError,
  MessageNotFoundError,
  MethodNotAllowedError,
  NotModifiedError,
  ObjectNotFoundError,
  OpngwError,
  PreconditionFailedError,
  RangeNotSatisfiableError,
  RateLimitedError,
  RejectedError,
  SqliteError,
  TimeoutError,
  TooLargeError,
  UnavailableError,
  UnsupportedError,
  UnknownCallError,
  WorkflowNotFoundError,
  WrongKindError,
} from "./errors.js"
import type { KvEntry, KvListKey, KvListOptions, KvPutOptions } from "./kv.js"
import type { QueueAckRequest, QueuePullOptions, WireMessage, WirePulled } from "./queue.js"
import { toJson, type WireBigInt, type WireValue } from "./values.js"
import type { WireInstance, WireInstanceStatus, WorkflowAction } from "./workflow-binding.js"
import type { WireEmailSent, WireEmailView } from "./email-binding.js"
import { ImagesError, type ImagesTransformed, type WireImagesOptions } from "./images.js"
import { streamError } from "./stream.js"
import { MediaError, type MediaTransformed, type WireMediaOptions } from "./media.js"

export type FetchLike = (input: string, init?: RequestInit) => Promise<Response>

export type BindingKind =
  | "sqlite"
  | "bucket"
  | "postgres"
  | "service"
  | "kv"
  | "queue"
  | "workflow"
  | "email"
  | "vectorize"
  | "images"
  | "browser"
  | "stream"
  | "media"

/** `GET /v1/bindings`. */
export interface BindingsListing {
  version: number
  bindings: Record<string, { kind: string }>
}

export interface WireStatement {
  sql: string
  params: (WireValue | WireBigInt)[]
}

/**
 * One statement's result of the SQLite query API. Integers outside ±(2^53 − 1), in rows and
 * `last_row_id`, are decimal strings (RPC v1).
 */
export interface WireResult {
  columns: string[]
  rows: unknown[][]
  meta: {
    changes: number
    last_row_id: number | string
    duration_ms: number
    /** Absent from servers before read replicas (opngw ADR-0125). */
    served_by_primary?: boolean
    served_by_region?: string
  }
}

/** The SQLite query API's answer; `bookmark` is absent from servers before read replicas. */
export interface WireAnswer {
  results: WireResult[]
  bookmark?: string
}

/** The HTTP headers stored with an object (R2's `httpMetadata`). */
export interface HttpMetadata {
  contentType?: string
  contentLanguage?: string
  contentDisposition?: string
  contentEncoding?: string
  cacheControl?: string
}

/** Header names of {@link HttpMetadata}, in the order of its fields. */
export const HTTP_METADATA_HEADERS: [keyof HttpMetadata, string][] = [
  ["contentType", "content-type"],
  ["contentLanguage", "content-language"],
  ["contentDisposition", "content-disposition"],
  ["contentEncoding", "content-encoding"],
  ["cacheControl", "cache-control"],
]

/** Object metadata as the bucket endpoints return it in headers or listings. */
export interface WireObject {
  key: string
  size: number
  etag: string
  uploaded: Date
  httpMetadata: HttpMetadata
  customMetadata: Record<string, string>
  range: { offset: number; length: number } | undefined
  /** The version id (`x-opngw-version-id`) once the bucket has had versioning (ADR-0107). */
  version?: string
}

/**
 * Conditions of a read or an upload (opngw ADR-0083's addendum): `if-match` / `if-none-match`
 * (entity tags in quotes, or `*`) and `if-unmodified-since` / `if-modified-since` (IMF-fixdate).
 */
export interface WireConditions {
  ifMatch?: string
  ifNoneMatch?: string
  ifUnmodifiedSince?: string
  ifModifiedSince?: string
}

/** Header names of {@link WireConditions}. */
export const CONDITION_HEADERS: [keyof WireConditions, string][] = [
  ["ifMatch", "if-match"],
  ["ifNoneMatch", "if-none-match"],
  ["ifUnmodifiedSince", "if-unmodified-since"],
  ["ifModifiedSince", "if-modified-since"],
]

/** What a `GET`/`HEAD` of an object sends besides the key. */
export interface WireGetOptions extends WireConditions {
  head?: boolean
  /** A `Range` header value (`bytes=…`). */
  range?: string
  /** That version of the object (`?version_id=`, ADR-0107). */
  versionId?: string
}

export interface WireListing {
  objects: { key: string; size: number; etag: string; uploaded: Date }[]
  prefixes: string[]
  truncated: boolean
  cursor: string | undefined
}

/** One entry of `GET /v1/buckets/{name}/versions` (ADR-0107). */
export interface WireVersion {
  key: string
  versionId: string
  latest: boolean
  deleteMarker: boolean
  size: number
  etag: string | undefined
  uploaded: Date
}

export interface WireVersionListing {
  versions: WireVersion[]
  truncated: boolean
  cursor: string | undefined
}

/** What a stored object's `PUT` answers. */
export interface WireStored {
  key: string
  size: number
  etag: string
  /** `null`/absent when the bucket never had versioning. */
  version?: string
}

export type PostgresRole = "app" | "owner"

export interface WirePostgres {
  connectionString: string
  host: string
  port: number
  database: string
  user: string
  password: string
}

/** Custom object metadata travels as `x-opngw-meta-<name>` headers (RPC v1). */
export const META_PREFIX = "x-opngw-meta-"
/** The version id of an object's answer (ADR-0107). */
export const VERSION_HEADER = "x-opngw-version-id"

/** KV metadata (percent-encoded JSON) and expiration (seconds) travel in headers (ADR-0090). */
export const KV_METADATA_HEADER = "x-opngw-kv-metadata"
export const KV_EXPIRATION_HEADER = "x-opngw-kv-expiration"

/** The header that carries an error's code; all a `HEAD` answer has. */
export const ERROR_HEADER = "x-opngw-error"

/** What kind of call an answer belongs to; it decides codes that depend on the call. */
export interface CallKind {
  /** A SQLite call: unknown codes are SQLite errors, `400` without a code is `sql`. */
  sqlite?: boolean
  /** A call on one bucket object: a bare `404` is the object, not the binding. */
  object?: boolean
  /** A call on one KV key: a bare `404` is the key, not the binding. */
  key?: boolean
}

/** The code of an answer that names none (a `HEAD` answer of an older proxy, a bare status). */
function codeOfStatus(status: number, kind: CallKind): string {
  switch (status) {
    case 304:
      return "not_modified"
    case 400:
      return kind.sqlite ? "sql" : "invalid"
    case 404:
      return kind.object ? "object_not_found" : kind.key ? "key_not_found" : "binding_not_found"
    case 405:
      return "method_not_allowed"
    case 409:
      return "wrong_kind"
    case 412:
      return "precondition_failed"
    case 413:
      return "too_large"
    case 429:
      return "rate_limited"
    case 507:
      return "full"
    case 416:
      return "range_not_satisfiable"
    case 502:
    case 503:
      return "unavailable"
    case 408:
    case 504:
      return "timeout"
  }
  return `http_${status}`
}

/**
 * Maps an RPC error answer to a typed error. The code comes from the JSON body, else from the
 * `x-opngw-error` header (a `HEAD` answer has no body), else from the status.
 */
export async function errorFromResponse(
  response: Response,
  context: string,
  kind: CallKind = {},
): Promise<OpngwError> {
  let code = ""
  let message = ""
  try {
    const body = (await response.json()) as { error?: { code?: unknown; message?: unknown } }
    if (typeof body.error?.code === "string") code = body.error.code
    if (typeof body.error?.message === "string") message = body.error.message
  } catch {
    // no body (HEAD, 304) or not a JSON error body
  }
  code ||= response.headers.get(ERROR_HEADER) ?? ""
  code ||= codeOfStatus(response.status, kind)
  message ||= response.statusText || `HTTP ${response.status}`
  const text = `${context}: ${message}`
  const status = response.status
  if (/^E_[A-Z0-9_]+$/.test(code)) {
    // The email service's codes (ADR-0117 §3), as Cloudflare's send_email binding throws them.
    const seconds = Number(response.headers.get("retry-after") ?? "")
    return new EmailSendError(
      code,
      message,
      status,
      response.headers.has("retry-after") && Number.isFinite(seconds) && seconds >= 0
        ? { retryAfter: seconds }
        : {},
    )
  }
  switch (code) {
    case "invalid":
      return new InvalidRequestError(code, text, status)
    case "binding_not_found":
      return new BindingNotFoundError(code, text, status)
    case "object_not_found":
      return new ObjectNotFoundError(code, text, status)
    case "not_found":
      // Proxies before ADR-0083's codes answered not_found for a missing binding and a missing
      // object alike; only object calls have objects.
      return kind.object && !/binding/i.test(message)
        ? new ObjectNotFoundError(code, text, status)
        : new BindingNotFoundError(code, text, status)
    case "unknown_call":
      return new UnknownCallError(code, text, status)
    case "method_not_allowed": {
      const allow = response.headers.get("allow")
      return new MethodNotAllowedError(code, text, status, allow ? { allow } : {})
    }
    case "wrong_kind":
      return new WrongKindError(code, text, status)
    case "precondition_failed":
      return new PreconditionFailedError(code, text, status)
    case "not_modified":
      return new NotModifiedError(code, text, status)
    case "too_large":
      return new TooLargeError(code, text, status)
    case "range_not_satisfiable": {
      const m = /^bytes \*\/(\d+)$/.exec(response.headers.get("content-range") ?? "")
      return new RangeNotSatisfiableError(code, text, status, m ? { size: Number(m[1]) } : {})
    }
    case "full":
      return new FullError(code, text, status)
    case "instance_not_found":
      return new InstanceNotFoundError(code, text, status)
    case "workflow_not_found":
      return new WorkflowNotFoundError(code, text, status)
    case "instance_exists":
      return new InstanceExistsError(code, text, status)
    case "instance_finished":
      return new InstanceFinishedError(code, text, status)
    case "busy":
      return new InstanceBusyError(code, text, status)
    case "message_not_found":
      return new MessageNotFoundError(code, text, status)
    case "from_not_allowed":
    case "destination_not_allowed":
    case "domain_not_verified":
    case "recipient_suppressed":
      return new RejectedError(code, text, status)
    case "rate_limited":
    case "queue_full":
    case "too_many_sessions": {
      const seconds = Number(response.headers.get("retry-after") ?? "")
      return new RateLimitedError(
        code,
        text,
        status,
        response.headers.has("retry-after") && Number.isFinite(seconds) && seconds >= 0
          ? { retryAfter: seconds }
          : {},
      )
    }
    case "unavailable":
    case "overloaded":
      return new UnavailableError(code, text, status)
    case "unsupported_value":
      return new UnsupportedError(code, text, status)
    case "timeout":
      return new TimeoutError(code, text, status)
  }
  return kind.sqlite ? new SqliteError(code, text, status) : new OpngwError(code, text, status)
}

function networkError(context: string, cause: unknown): OpngwError {
  const detail = cause instanceof Error ? cause.message : String(cause)
  return new UnavailableError("unavailable", `${context}: ${detail}`, 0, { cause })
}

/** Characters an object key keeps unencoded: RFC 3986's unreserved ones. */
const UNRESERVED = /^[A-Za-z0-9\-._~]$/

/**
 * Percent-encodes an object key: every UTF-8 byte but RFC 3986's unreserved characters, segment
 * by segment, so `/` stays a path separator. A key with a `.` or `..` segment is sent with every
 * `/` as `%2F` instead (the proxy decodes the whole rest of the path), because URL parsers
 * (WHATWG, as in `fetch`) would remove such segments. The keys `.` and `..` cannot be sent.
 */
export function encodeKey(key: string): string {
  let out = ""
  for (const byte of new TextEncoder().encode(key)) {
    const c = String.fromCharCode(byte)
    out +=
      c === "/" || UNRESERVED.test(c) ? c : `%${byte.toString(16).toUpperCase().padStart(2, "0")}`
  }
  const segments = out.split("/")
  return segments.some((s) => s === "." || s === "..") ? segments.join("%2F") : out
}

export class BindingsRpc {
  readonly baseUrl: string
  private readonly fetch: FetchLike

  constructor(baseUrl: string, fetchImpl?: FetchLike) {
    this.baseUrl = baseUrl.replace(/\/+$/, "")
    this.fetch = fetchImpl ?? ((input, init) => globalThis.fetch(input, init))
  }

  private async call(url: string, init: RequestInit, context: string): Promise<Response> {
    let response: Response
    try {
      response = await this.fetch(url, init)
    } catch (cause) {
      throw networkError(context, cause)
    }
    return response
  }

  private async expectOk(
    response: Response,
    context: string,
    kind: CallKind = {},
  ): Promise<Response> {
    if (!response.ok) throw await errorFromResponse(response, context, kind)
    return response
  }

  async listBindings(): Promise<BindingsListing> {
    const ctx = "bindings"
    const res = await this.expectOk(await this.call(`${this.baseUrl}/v1/bindings`, {}, ctx), ctx)
    return (await res.json()) as BindingsListing
  }

  // --- SQLite -------------------------------------------------------------------------------

  sqliteUrl(name: string): string {
    return `${this.baseUrl}/v1/sqlite/${encodeURIComponent(name)}/query`
  }

  /**
   * `POST /v1/sqlite/{name}/query`: one statement, or a batch in one transaction; `session` is
   * the `x-opngw-session` header (none outside a session).
   */
  sqliteQuery(name: string, statements: WireStatement[], session?: string): Promise<WireAnswer> {
    return postSqliteQuery(
      this.fetch,
      this.sqliteUrl(name),
      session === undefined ? {} : { "x-opngw-session": session },
      statements,
      `sqlite ${name}`,
    )
  }

  // --- Buckets ------------------------------------------------------------------------------

  private objectUrl(name: string, key: string, versionId?: string): string {
    const version = versionId === undefined ? "" : `?version_id=${encodeURIComponent(versionId)}`
    return `${this.baseUrl}/v1/buckets/${encodeURIComponent(name)}/objects/${encodeKey(key)}${version}`
  }

  /**
   * `GET`/`HEAD` of an object; `null` for a missing object (`object_not_found`). A missing
   * binding throws `BindingNotFoundError`, also for `HEAD` (by the `x-opngw-error` header); a
   * failed condition throws `PreconditionFailedError` (412) or `NotModifiedError` (304).
   */
  async bucketGet(
    name: string,
    key: string,
    options: WireGetOptions,
  ): Promise<{ object: WireObject; body: ReadableStream<Uint8Array> | null } | null> {
    const ctx = `bucket ${name}`
    const headers: Record<string, string> = {}
    if (options.range) headers.range = options.range
    for (const [field, header] of CONDITION_HEADERS) {
      const value = options[field]
      if (value) headers[header] = value
    }
    const res = await this.call(
      this.objectUrl(name, key, options.versionId),
      { method: options.head ? "HEAD" : "GET", headers },
      ctx,
    )
    if (res.status !== 200 && res.status !== 206) {
      const err = await errorFromResponse(res, ctx, { object: true })
      if (err instanceof ObjectNotFoundError) return null
      throw err
    }
    return { object: objectFromHeaders(key, res.headers), body: options.head ? null : res.body }
  }

  /** `PUT` of an object; a condition that does not hold throws `PreconditionFailedError`. */
  async bucketPut(
    name: string,
    key: string,
    body: BodyInit | null,
    options: {
      httpMetadata?: HttpMetadata
      customMetadata?: Record<string, string>
      conditions?: WireConditions
    },
  ): Promise<WireStored> {
    const ctx = `bucket ${name}`
    const headers: Record<string, string> = {}
    for (const [field, header] of CONDITION_HEADERS) {
      const value = options.conditions?.[field]
      if (value) headers[header] = value
    }
    for (const [field, header] of HTTP_METADATA_HEADERS) {
      const value = options.httpMetadata?.[field]
      if (value) headers[header] = value
    }
    for (const [k, v] of Object.entries(options.customMetadata ?? {})) {
      headers[META_PREFIX + k.toLowerCase()] = v
    }
    const init: RequestInit & { duplex?: "half" } = { method: "PUT", headers, body }
    if (body instanceof ReadableStream) init.duplex = "half"
    // A 404 here is the binding: only GET and HEAD look for an existing object.
    const res = await this.expectOk(await this.call(this.objectUrl(name, key), init, ctx), ctx)
    const stored = (await res.json()) as {
      key?: string
      size: number
      etag: string
      version_id?: string | null
    }
    const out: WireStored = {
      key: stored.key || key,
      size: stored.size,
      etag: stored.etag.replace(/"/g, ""),
    }
    const version = stored.version_id ?? res.headers.get(VERSION_HEADER)
    if (version) out.version = version
    return out
  }

  /**
   * `DELETE` of an object (`204`, also for a missing object); with `versionId` that version is
   * removed for good (ADR-0107).
   */
  async bucketDelete(name: string, key: string, versionId?: string): Promise<void> {
    const ctx = `bucket ${name}`
    const res = await this.call(this.objectUrl(name, key, versionId), { method: "DELETE" }, ctx)
    await this.expectOk(res, ctx)
    await res.body?.cancel()
  }

  /** `GET /v1/buckets/{name}/versions?prefix=&cursor=&limit=` (ADR-0107; limit counts keys). */
  async bucketVersions(
    name: string,
    options: { prefix?: string; cursor?: string; limit?: number },
  ): Promise<WireVersionListing> {
    const ctx = `bucket ${name}`
    const query = new URLSearchParams()
    if (options.prefix !== undefined) query.set("prefix", options.prefix)
    if (options.cursor !== undefined) query.set("cursor", options.cursor)
    if (options.limit !== undefined) query.set("limit", String(options.limit))
    const qs = query.size ? `?${query.toString()}` : ""
    const url = `${this.baseUrl}/v1/buckets/${encodeURIComponent(name)}/versions${qs}`
    const res = await this.expectOk(await this.call(url, {}, ctx), ctx)
    const body = (await res.json()) as {
      versions: {
        key: string
        version_id: string
        latest: boolean
        delete_marker: boolean
        size: number
        etag: string | null
        uploaded: string
      }[]
      truncated: boolean
      cursor?: string | null
    }
    return {
      versions: body.versions.map((v) => ({
        key: v.key,
        versionId: v.version_id,
        latest: v.latest,
        deleteMarker: v.delete_marker,
        size: v.size,
        etag: v.etag === null ? undefined : v.etag.replace(/"/g, ""),
        uploaded: new Date(v.uploaded),
      })),
      truncated: body.truncated,
      cursor: body.cursor ?? undefined,
    }
  }

  /** `GET /v1/buckets/{name}/objects?prefix=&delimiter=&cursor=&limit=`. */
  async bucketList(
    name: string,
    options: { prefix?: string; delimiter?: string; cursor?: string; limit?: number },
  ): Promise<WireListing> {
    const ctx = `bucket ${name}`
    const query = new URLSearchParams()
    if (options.prefix !== undefined) query.set("prefix", options.prefix)
    if (options.delimiter !== undefined) query.set("delimiter", options.delimiter)
    if (options.cursor !== undefined) query.set("cursor", options.cursor)
    if (options.limit !== undefined) query.set("limit", String(options.limit))
    const qs = query.size ? `?${query.toString()}` : ""
    const url = `${this.baseUrl}/v1/buckets/${encodeURIComponent(name)}/objects${qs}`
    const res = await this.expectOk(await this.call(url, {}, ctx), ctx)
    const body = (await res.json()) as {
      objects: { key: string; size: number; etag: string; uploaded: string }[]
      prefixes?: string[]
      truncated: boolean
      cursor?: string | null
    }
    return {
      objects: body.objects.map((o) => ({
        ...o,
        etag: o.etag.replace(/"/g, ""),
        uploaded: new Date(o.uploaded),
      })),
      prefixes: body.prefixes ?? [],
      truncated: body.truncated,
      cursor: body.cursor ?? undefined,
    }
  }

  // --- KV (ADR-0090) ----------------------------------------------------------------------

  private kvUrl(name: string, rest: string): string {
    return `${this.baseUrl}/v1/kv/${encodeURIComponent(name)}/${rest}`
  }

  /** `GET /v1/kv/{name}/values/{key}`: the value and its metadata, `null` for a missing key. */
  async kvGet(name: string, key: string, cacheTtl?: number): Promise<KvEntry | null> {
    const ctx = `kv ${name}`
    const query = cacheTtl !== undefined ? `?cache_ttl=${cacheTtl}` : ""
    const res = await this.call(
      this.kvUrl(name, `values/${encodeURIComponent(key)}${query}`),
      {},
      ctx,
    )
    if (res.status === 404) {
      const error = await errorFromResponse(res, ctx, { key: true })
      if (error.code === "key_not_found") return null
      throw error
    }
    await this.expectOk(res, ctx, { key: true })
    const metadata = res.headers.get(KV_METADATA_HEADER)
    const expiration = res.headers.get(KV_EXPIRATION_HEADER)
    return {
      value: new Uint8Array(await res.arrayBuffer()),
      metadata: metadata === null ? null : (JSON.parse(decodeURIComponent(metadata)) as unknown),
      ...(expiration !== null ? { expiration: Number(expiration) } : {}),
    }
  }

  /** `PUT /v1/kv/{name}/values/{key}`. */
  async kvPut(name: string, key: string, value: Uint8Array, options: KvPutOptions): Promise<void> {
    const ctx = `kv ${name}`
    const params = new URLSearchParams()
    if (options.expiration !== undefined) params.set("expiration", String(options.expiration))
    if (options.expirationTtl !== undefined) {
      params.set("expiration_ttl", String(options.expirationTtl))
    }
    const query = params.size ? `?${params.toString()}` : ""
    const headers: Record<string, string> = { "content-type": "application/octet-stream" }
    if (options.metadata !== undefined && options.metadata !== null) {
      headers[KV_METADATA_HEADER] = encodeURIComponent(JSON.stringify(options.metadata))
    }
    const res = await this.call(
      this.kvUrl(name, `values/${encodeURIComponent(key)}${query}`),
      { method: "PUT", headers, body: value as BodyInit },
      ctx,
    )
    await this.expectOk(res, ctx)
  }

  /** `DELETE /v1/kv/{name}/values/{key}`. */
  async kvDelete(name: string, key: string): Promise<void> {
    const ctx = `kv ${name}`
    const res = await this.call(
      this.kvUrl(name, `values/${encodeURIComponent(key)}`),
      { method: "DELETE" },
      ctx,
    )
    await this.expectOk(res, ctx)
  }

  /** `GET /v1/kv/{name}/keys?prefix=&cursor=&limit=`. */
  async kvList(
    name: string,
    options: KvListOptions,
  ): Promise<{ keys: KvListKey[]; complete: boolean; cursor?: string }> {
    const ctx = `kv ${name}`
    const params = new URLSearchParams()
    if (options.prefix) params.set("prefix", options.prefix)
    if (options.cursor) params.set("cursor", options.cursor)
    if (options.limit !== undefined) params.set("limit", String(options.limit))
    const query = params.size ? `?${params.toString()}` : ""
    const res = await this.expectOk(await this.call(this.kvUrl(name, `keys${query}`), {}, ctx), ctx)
    const body = (await res.json()) as {
      keys: KvListKey[]
      list_complete: boolean
      cursor: string | null
    }
    return {
      keys: body.keys,
      complete: body.list_complete,
      ...(body.cursor ? { cursor: body.cursor } : {}),
    }
  }

  // --- Queues (ADR-0090) ------------------------------------------------------------------

  private async queuePost(name: string, call: string, body: unknown): Promise<unknown> {
    const ctx = `queue ${name}`
    const res = await this.expectOk(
      await this.call(
        `${this.baseUrl}/v1/queue/${encodeURIComponent(name)}/${call}`,
        {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(body),
        },
        ctx,
      ),
      ctx,
    )
    return res.json()
  }

  /** `POST /v1/queue/{name}/messages` → the messages' ids. */
  async queueSend(name: string, messages: WireMessage[]): Promise<string[]> {
    const answer = (await this.queuePost(name, "messages", { messages })) as { ids: string[] }
    return answer.ids
  }

  /** `POST /v1/queue/{name}/pull`. */
  async queuePull(name: string, options: QueuePullOptions): Promise<WirePulled[]> {
    const body: Record<string, number> = {}
    if (options.batchSize !== undefined) body.batch_size = options.batchSize
    if (options.visibilityTimeoutMs !== undefined) {
      body.visibility_timeout_ms = options.visibilityTimeoutMs
    }
    const answer = (await this.queuePost(name, "pull", body)) as { messages: WirePulled[] }
    return answer.messages
  }

  /** `POST /v1/queue/{name}/ack`. */
  async queueAck(
    name: string,
    request: QueueAckRequest,
  ): Promise<{ acked: number; retried: number }> {
    return (await this.queuePost(name, "ack", {
      acks: request.acks ?? [],
      retries: (request.retries ?? []).map((r) =>
        r.delaySeconds === undefined
          ? { lease_id: r.leaseId }
          : { lease_id: r.leaseId, delay_seconds: r.delaySeconds },
      ),
    })) as { acked: number; retried: number }
  }

  // --- Workflows (ADR-0091) ---------------------------------------------------------------

  private async workflowCall(
    name: string,
    method: "GET" | "POST",
    rest: string,
    body?: unknown,
  ): Promise<Response> {
    const ctx = `workflow ${name}`
    const init: RequestInit =
      method === "GET"
        ? {}
        : {
            method,
            headers: { "content-type": "application/json" },
            body: JSON.stringify(body ?? {}),
          }
    const url = `${this.baseUrl}/v1/workflow/${encodeURIComponent(name)}/instances${rest}`
    return this.expectOk(await this.call(url, init, ctx), ctx)
  }

  /** `POST /v1/workflow/{name}/instances` `{"id"?, "params"?}` → `201 {"id", "status"}`. */
  async workflowCreate(
    name: string,
    body: { id?: string; params?: unknown },
  ): Promise<WireInstance> {
    const res = await this.workflowCall(name, "POST", "", body)
    return (await res.json()) as WireInstance
  }

  /** `GET /v1/workflow/{name}/instances/{id}`. */
  async workflowStatus(name: string, id: string): Promise<WireInstanceStatus> {
    const res = await this.workflowCall(name, "GET", `/${encodeURIComponent(id)}`)
    return (await res.json()) as WireInstanceStatus
  }

  /** `POST /v1/workflow/{name}/instances/{id}/{pause|resume|terminate|restart}`. */
  async workflowAction(name: string, id: string, action: WorkflowAction): Promise<WireInstance> {
    const res = await this.workflowCall(name, "POST", `/${encodeURIComponent(id)}/${action}`, {})
    return (await res.json()) as WireInstance
  }

  /** `POST /v1/workflow/{name}/instances/{id}/events` `{"type", "payload"?}` → `204`. */
  async workflowEvent(
    name: string,
    id: string,
    event: { type: string; payload?: unknown },
  ): Promise<void> {
    const res = await this.workflowCall(name, "POST", `/${encodeURIComponent(id)}/events`, event)
    await res.body?.cancel()
  }

  // --- Email (ADR-0108, ADR-0117) ----------------------------------------------------------

  /**
   * `POST /v1/email/{name}/send` (ADR-0117 §1's builder, snake case) or `…/send_raw`
   * (`{"from", "recipients", "mime_message"}`), optional `Idempotency-Key` → `200
   * {"message_id", "queued", "suppressed_recipients"}`. Refusals carry Cloudflare's `E_*` codes
   * and are thrown as {@link EmailSendError}.
   */
  async emailSend(
    name: string,
    call: "send" | "send_raw",
    body: Record<string, unknown>,
    idempotencyKey: string | undefined,
  ): Promise<WireEmailSent> {
    const ctx = `email ${name}`
    const headers: Record<string, string> = { "content-type": "application/json" }
    if (idempotencyKey !== undefined) headers["idempotency-key"] = idempotencyKey
    const res = await this.expectOk(
      await this.call(
        `${this.baseUrl}/v1/email/${encodeURIComponent(name)}/${call}`,
        { method: "POST", headers, body: JSON.stringify(body) },
        ctx,
      ),
      ctx,
    )
    const sent = (await res.json()) as WireEmailSent
    if (typeof sent?.message_id !== "string" || sent.message_id === "") {
      throw new UnavailableError("unavailable", `${ctx}: the answer has no message_id`, res.status)
    }
    return sent
  }

  /** `GET /v1/email/{name}/messages/{id}`: the message and its delivery events. */
  async emailStatus(name: string, id: string): Promise<WireEmailView> {
    const ctx = `email ${name}`
    const url = `${this.baseUrl}/v1/email/${encodeURIComponent(name)}/messages/${encodeURIComponent(id)}`
    const res = await this.expectOk(await this.call(url, {}, ctx), ctx)
    return (await res.json()) as WireEmailView
  }

  // --- Vector indexes (ADR-0126) -----------------------------------------------------------

  /** `POST /v1/vectorize/{name}/{op}` with the call's JSON; the answer's JSON. */
  async vectorizeCall(name: string, op: string, body: Record<string, unknown>): Promise<unknown> {
    const ctx = `vectorize ${name}`
    const res = await this.expectOk(
      await this.call(
        `${this.baseUrl}/v1/vectorize/${encodeURIComponent(name)}/${op}`,
        {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(body),
        },
        ctx,
      ),
      ctx,
    )
    return res.json()
  }

  /** `GET /v1/vectorize/{name}`: dimensions, metric, vector count, last mutation. */
  async vectorizeDescribe(name: string): Promise<unknown> {
    const ctx = `vectorize ${name}`
    const url = `${this.baseUrl}/v1/vectorize/${encodeURIComponent(name)}`
    const res = await this.expectOk(await this.call(url, {}, ctx), ctx)
    return res.json()
  }

  // --- Images (ADR-0131 §2) ----------------------------------------------------------------

  /** An `images_<code>` refusal as Cloudflare's ImagesError, any other as the RPC's error. */
  private async imagesOk(response: Response, context: string): Promise<Response> {
    if (response.ok) return response
    let code = ""
    let message = ""
    try {
      const body = (await response.clone().json()) as {
        error?: { code?: unknown; message?: unknown }
      }
      if (typeof body.error?.code === "string") code = body.error.code
      if (typeof body.error?.message === "string") message = body.error.message
    } catch {
      // not a JSON error body
    }
    code ||= response.headers.get(ERROR_HEADER) ?? ""
    const m = /^images_(\d+)$/.exec(code)
    if (m)
      throw new ImagesError(
        Number(m[1]),
        message || response.statusText || `HTTP ${response.status}`,
      )
    throw await errorFromResponse(response, context)
  }

  /** `POST /v1/images/{name}/info` with the image; format, size and dimensions. */
  async imagesInfo(name: string, image: Uint8Array): Promise<unknown> {
    const ctx = `images ${name}`
    const res = await this.imagesOk(
      await this.call(
        `${this.baseUrl}/v1/images/${encodeURIComponent(name)}/info`,
        {
          method: "POST",
          headers: { "content-type": "application/octet-stream" },
          body: image as Uint8Array<ArrayBuffer>,
        },
        ctx,
      ),
      ctx,
    )
    return res.json()
  }

  /**
   * `POST /v1/images/{name}/transform`, multipart: `options` (JSON), `image` and `draw-<n>`; the
   * transformed image and its content type.
   */
  async imagesTransform(
    name: string,
    options: WireImagesOptions,
    image: Uint8Array,
    draws: Uint8Array[],
  ): Promise<ImagesTransformed> {
    const ctx = `images ${name}`
    const form = new FormData()
    form.append("options", new Blob([JSON.stringify(options)], { type: "application/json" }))
    form.append("image", new Blob([image as Uint8Array<ArrayBuffer>]), "image")
    draws.forEach((d, i) =>
      form.append(`draw-${i}`, new Blob([d as Uint8Array<ArrayBuffer>]), `draw-${i}`),
    )
    const res = await this.imagesOk(
      await this.call(
        `${this.baseUrl}/v1/images/${encodeURIComponent(name)}/transform`,
        { method: "POST", body: form },
        ctx,
      ),
      ctx,
    )
    return {
      body: new Uint8Array(await res.arrayBuffer()),
      contentType: res.headers.get("content-type") ?? options.output.format,
    }
  }

  // --- Browsers (ADR-0130) ------------------------------------------------------------------

  /** The URL of `/v1/browser/{name}{path}`. */
  browserUrl(name: string, path: string): string {
    return `${this.baseUrl}/v1/browser/${encodeURIComponent(name)}${path}`
  }

  /** `ANY /v1/browser/{name}{path}`: the raw answer, whatever its status. */
  browserFetch(name: string, path: string, init: RequestInit = {}): Promise<Response> {
    return this.call(this.browserUrl(name, path), init, `browser ${name}`)
  }

  /** `ANY /v1/browser/{name}{path}` with a JSON answer; a failed call throws its error. */
  async browserCall(name: string, path: string, init: RequestInit = {}): Promise<unknown> {
    const ctx = `browser ${name}`
    const res = await this.expectOk(await this.call(this.browserUrl(name, path), init, ctx), ctx)
    return res.json()
  }

  // --- Stream and media (ADR-0131 §7) -------------------------------------------------------

  /** The RPC's error envelope: `{"error": {"code", "message", "status"}}` (or the header). */
  private async envelope(
    response: Response,
  ): Promise<{ code: string; message: string; number?: number }> {
    let code = ""
    let message = ""
    let number: number | undefined
    try {
      const body = (await response.clone().json()) as {
        error?: { code?: unknown; message?: unknown; status?: unknown }
      }
      if (typeof body.error?.code === "string") code = body.error.code
      if (typeof body.error?.message === "string") message = body.error.message
      if (typeof body.error?.status === "number") number = body.error.status
    } catch {
      // not a JSON error body
    }
    code ||= response.headers.get(ERROR_HEADER) ?? ""
    message ||= response.statusText || `HTTP ${response.status}`
    return { code, message, number }
  }

  /**
   * `method /v1/stream/{name}/{path}`: the successful answer; a failure throws Cloudflare's
   * stream error for its code (see {@link streamError}).
   */
  /** `POST /v1/analytics_engine/{name}/write` with up to 250 data points (ADR-0140); `204`. */
  async analyticsEngineWrite(name: string, points: AnalyticsEngineWirePoint[]): Promise<void> {
    const ctx = `analytics engine ${name}`
    const init: RequestInit = {
      method: "POST",
      body: JSON.stringify({ data_points: points }),
      headers: { "content-type": "application/json" },
    }
    const url = `${this.baseUrl}/v1/analytics_engine/${encodeURIComponent(name)}/write`
    const res = await this.expectOk(await this.call(url, init, ctx), ctx)
    await res.body?.cancel()
  }

  /** `{method} /v1/realtime/{name}/{path}` with the call's JSON; the answer's JSON (ADR-0156). */
  async realtimeCall(name: string, method: string, path: string, body?: unknown): Promise<unknown> {
    const ctx = `realtime ${name}`
    const init: RequestInit = { method }
    if (body !== undefined) {
      init.body = JSON.stringify(body)
      init.headers = { "content-type": "application/json" }
    }
    const res = await this.expectOk(
      await this.call(`${this.baseUrl}/v1/realtime/${encodeURIComponent(name)}/${path}`, init, ctx),
      ctx,
    )
    return await res.json()
  }

  async streamCall(
    name: string,
    method: string,
    path: string,
    body?: BodyInit,
    contentType?: string,
  ): Promise<Response> {
    const ctx = `stream ${name}`
    const init: RequestInit = { method }
    if (body !== undefined) init.body = body
    if (contentType) init.headers = { "content-type": contentType }
    const res = await this.call(
      `${this.baseUrl}/v1/stream/${encodeURIComponent(name)}/${path}`,
      init,
      ctx,
    )
    if (res.ok) return res
    const e = await this.envelope(res)
    throw streamError(res.status, e.code, e.message, e.number)
  }

  /**
   * `POST /v1/media/{name}/transform`, multipart: `options` (JSON `{transform, output}`) and
   * `input`; the output and its content type. `media_<n>` failures are Cloudflare's MediaError.
   */
  async mediaTransform(
    name: string,
    options: WireMediaOptions,
    input: Uint8Array,
  ): Promise<MediaTransformed> {
    const ctx = `media ${name}`
    const form = new FormData()
    form.append("options", new Blob([JSON.stringify(options)], { type: "application/json" }))
    form.append("input", new Blob([input as Uint8Array<ArrayBuffer>]), "input")
    const res = await this.call(
      `${this.baseUrl}/v1/media/${encodeURIComponent(name)}/transform`,
      { method: "POST", body: form },
      ctx,
    )
    if (!res.ok) {
      const e = await this.envelope(res)
      const m = /^media_(\d+)$/.exec(e.code)
      if (m) throw new MediaError(Number(m[1]), e.message)
      throw await errorFromResponse(res, ctx)
    }
    return {
      body: new Uint8Array(await res.arrayBuffer()),
      contentType: res.headers.get("content-type") ?? "application/octet-stream",
    }
  }

  // --- Services -----------------------------------------------------------------------------

  /** `ANY /v1/service/{name}/{path}` (see {@link serviceCall}). */
  service(name: string, pathAndQuery: string, init: RequestInit): Promise<Response> {
    return serviceCall(this.fetch, this.baseUrl, name, pathAndQuery, init)
  }

  // --- Durable Objects (ADR-0121 §6) -------------------------------------------------------

  /** The proxy's URL of one object: `/v1/objects/{binding}/{id}`. */
  durableObjectUrl(name: string, id: string): string {
    return `${this.baseUrl}/v1/objects/${encodeURIComponent(name)}/${id}`
  }

  /** `POST /v1/objects/{name}/{id}/rpc/{method}`: the answer's `result` or `exception`. */
  async objectRpc(
    name: string,
    id: string,
    method: string,
    args: unknown[],
    headers: Record<string, string>,
  ): Promise<{ result?: unknown; exception?: { name?: unknown; message?: unknown } }> {
    const ctx = `durable_object ${name}`
    const url = `${this.durableObjectUrl(name, id)}/rpc/${encodeURIComponent(method)}`
    const init: RequestInit = {
      method: "POST",
      headers: { "content-type": "application/json", ...headers },
      body: JSON.stringify({ args }),
    }
    const res = await this.expectOk(await this.call(url, init, ctx), ctx)
    return (await res.json()) as {
      result?: unknown
      exception?: { name?: unknown; message?: unknown }
    }
  }

  /**
   * `ANY /v1/objects/{name}/{id}/fetch/{rest}`: the proxy's own failures (with `x-opngw-error`)
   * are thrown, every other answer is the object's and returned unchanged.
   */
  async objectFetch(
    name: string,
    id: string,
    pathAndQuery: string,
    init: RequestInit,
  ): Promise<Response> {
    const ctx = `durable_object ${name}`
    const path = pathAndQuery.startsWith("/") ? pathAndQuery : `/${pathAndQuery}`
    let response: Response
    try {
      response = await this.fetch(`${this.durableObjectUrl(name, id)}/fetch${path}`, init)
    } catch (cause) {
      if (init.signal?.aborted) throw cause
      throw networkError(ctx, cause)
    }
    const code = response.headers.get(ERROR_HEADER)
    if (code && OBJECT_FAILURES.has(code)) throw await errorFromResponse(response, ctx)
    return response
  }

  /** A class host's call for its own object's WebSockets (`/v1/objects/{name}/{id}/{rest}`). */
  async objectCallback(
    name: string,
    id: string,
    rest: string,
    init: RequestInit,
  ): Promise<Response> {
    const ctx = `durable_object ${name}`
    return this.expectOk(
      await this.call(`${this.durableObjectUrl(name, id)}${rest}`, init, ctx),
      ctx,
    )
  }

  // --- PostgreSQL ---------------------------------------------------------------------------

  /** `GET /v1/postgres/{name}?role=app|owner`. */
  async postgres(name: string, role: PostgresRole): Promise<WirePostgres> {
    const ctx = `postgres ${name}`
    const url = `${this.baseUrl}/v1/postgres/${encodeURIComponent(name)}?role=${role}`
    const res = await this.expectOk(await this.call(url, {}, ctx), ctx)
    const body = (await res.json()) as {
      connection_string: string
      host: string
      port: number
      database: string
      user: string
      password: string
    }
    return {
      connectionString: body.connection_string,
      host: body.host,
      port: body.port,
      database: body.database,
      user: body.user,
      password: body.password,
    }
  }
}

/** Codes only the proxy answers on an object's fetch; anything else is the object's answer. */
const OBJECT_FAILURES = new Set([
  "binding_not_found",
  "wrong_kind",
  "unknown_call",
  "invalid",
  "unavailable",
  "timeout",
  "overloaded",
])

/** Codes only the proxy answers on a service call; anything else is the target's answer. */
const SERVICE_FAILURES = new Set([
  "binding_not_found",
  "wrong_kind",
  "unknown_call",
  "invalid",
  "unavailable",
  "timeout",
])

/**
 * `ANY /v1/service/{name}/{path}`: the request as it is, to the target of a service binding
 * (ADR-0087). The proxy's own failures carry `x-opngw-error` and are thrown; every other answer
 * is the target's and is returned unchanged.
 */
export async function serviceCall(
  fetchImpl: FetchLike,
  baseUrl: string,
  name: string,
  pathAndQuery: string,
  init: RequestInit,
): Promise<Response> {
  const ctx = `service ${name}`
  const path = pathAndQuery.startsWith("/") ? pathAndQuery : `/${pathAndQuery}`
  const url = `${baseUrl.replace(/\/+$/, "")}/v1/service/${encodeURIComponent(name)}${path}`
  let response: Response
  try {
    response = await fetchImpl(url, init)
  } catch (cause) {
    if (init.signal?.aborted) throw cause
    throw networkError(ctx, cause)
  }
  const code = response.headers.get(ERROR_HEADER)
  if (code && SERVICE_FAILURES.has(code)) throw await errorFromResponse(response, ctx)
  return response
}

/**
 * Posts to a SQLite query endpoint: the RPC's `/v1/sqlite/{name}/query`, or a database node's
 * `/v1/databases/{id}/query` directly (ADR-0064, with a bearer token). Both share the body shape.
 */
export async function postSqliteQuery(
  fetchImpl: FetchLike,
  url: string,
  headers: Record<string, string>,
  statements: WireStatement[],
  context: string,
): Promise<WireAnswer> {
  const body = statements.length === 1 ? statements[0] : { batch: statements }
  let res: Response
  try {
    res = await fetchImpl(url, {
      method: "POST",
      headers: { "content-type": "application/json", ...headers },
      body: toJson(body),
    })
  } catch (cause) {
    throw networkError(context, cause)
  }
  if (!res.ok) throw await errorFromResponse(res, context, { sqlite: true })
  return (await res.json()) as WireAnswer
}

function objectFromHeaders(key: string, headers: Headers): WireObject {
  const customMetadata: Record<string, string> = {}
  headers.forEach((value, name) => {
    if (name.startsWith(META_PREFIX)) customMetadata[name.slice(META_PREFIX.length)] = value
  })
  const httpMetadata: HttpMetadata = {}
  for (const [field, header] of HTTP_METADATA_HEADERS) {
    const value = headers.get(header)
    if (value !== null) httpMetadata[field] = value
  }
  const modified = headers.get("last-modified")
  const contentRange = headers.get("content-range")
  let size = Number(headers.get("content-length") ?? "0")
  let range: WireObject["range"]
  const m = contentRange ? /bytes (\d+)-(\d+)\/(\d+|\*)/.exec(contentRange) : null
  if (m) {
    range = { offset: Number(m[1]), length: Number(m[2]) - Number(m[1]) + 1 }
    if (m[3] !== "*") size = Number(m[3])
  }
  const object: WireObject = {
    key,
    size,
    etag: (headers.get("etag") ?? "").replace(/^W\//, "").replace(/"/g, ""),
    uploaded: modified ? new Date(modified) : new Date(0),
    httpMetadata,
    customMetadata,
    range,
  }
  const version = headers.get(VERSION_HEADER)
  if (version) object.version = version
  return object
}
