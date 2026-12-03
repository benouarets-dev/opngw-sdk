/**
 * The bindings RPC, version 1 (ADR-0083, "SDK endpoint"). Every path, header, body and error
 * shape of the contract lives in this file, so a change of the contract is a change here.
 */
import {
  BindingNotFoundError,
  InvalidRequestError,
  NotFoundError,
  OpngwError,
  SqliteError,
  TimeoutError,
  TooLargeError,
  UnavailableError,
  WrongKindError,
} from "./errors.js"
import { toJson, type WireBigInt, type WireValue } from "./values.js"

export type FetchLike = (input: string, init?: RequestInit) => Promise<Response>

export type BindingKind = "sqlite" | "bucket" | "postgres"

/** `GET /v1/bindings`. */
export interface BindingsListing {
  version: number
  bindings: Record<string, { kind: string }>
}

export interface WireStatement {
  sql: string
  params: (WireValue | WireBigInt)[]
}

/** One statement's result of the SQLite query API. */
export interface WireResult {
  columns: string[]
  rows: unknown[][]
  meta: { changes: number; last_row_id: number; duration_ms: number }
}

/** Object metadata as the bucket endpoints return it in headers or listings. */
export interface WireObject {
  key: string
  size: number
  etag: string
  uploaded: Date
  contentType: string | undefined
  customMetadata: Record<string, string>
  range: { offset: number; length: number } | undefined
}

export interface WireListing {
  objects: { key: string; size: number; etag: string; uploaded: Date }[]
  prefixes: string[]
  truncated: boolean
  cursor: string | undefined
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

/**
 * Custom object metadata is not part of RPC v1 yet. The SDK sends it as `x-opngw-meta-<name>`
 * headers and reads them back; a proxy without support ignores them (see docs/contract.md).
 */
const META_PREFIX = "x-opngw-meta-"

/** Maps an RPC error response to a typed error. */
export async function errorFromResponse(response: Response, context: string): Promise<OpngwError> {
  let code = `http_${response.status}`
  let message = response.statusText || `HTTP ${response.status}`
  try {
    const body = (await response.json()) as { error?: { code?: unknown; message?: unknown } }
    if (typeof body.error?.code === "string") code = body.error.code
    if (typeof body.error?.message === "string") message = body.error.message
  } catch {
    // not a JSON error body
  }
  const text = `${context}: ${message}`
  const status = response.status
  switch (code) {
    case "invalid":
      return new InvalidRequestError(code, text, status)
    case "not_found":
      // RPC v1 uses `not_found` for a missing binding and a missing object alike; only bucket
      // calls have objects, so elsewhere it always means the binding.
      return context.startsWith("bucket") && !/binding/i.test(message)
        ? new NotFoundError(code, text, status)
        : new BindingNotFoundError(code, text, status)
    case "wrong_kind":
      return new WrongKindError(code, text, status)
    case "too_large":
      return new TooLargeError(code, text, status)
    case "unavailable":
      return new UnavailableError(code, text, status)
    case "timeout":
      return new TimeoutError(code, text, status)
  }
  return context.includes("sqlite")
    ? new SqliteError(code, text, status)
    : new OpngwError(code, text, status)
}

function networkError(context: string, cause: unknown): OpngwError {
  const detail = cause instanceof Error ? cause.message : String(cause)
  return new UnavailableError("unavailable", `${context}: ${detail}`, 0, { cause })
}

/** Percent-encodes an object key segment by segment; `/` stays a path separator. */
export function encodeKey(key: string): string {
  return key.split("/").map(encodeURIComponent).join("/")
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

  private async expectOk(response: Response, context: string): Promise<Response> {
    if (!response.ok) throw await errorFromResponse(response, context)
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

  /** `POST /v1/sqlite/{name}/query`: one statement, or a batch in one transaction. */
  sqliteQuery(name: string, statements: WireStatement[]): Promise<WireResult[]> {
    return postSqliteQuery(this.fetch, this.sqliteUrl(name), {}, statements, `sqlite ${name}`)
  }

  // --- Buckets ------------------------------------------------------------------------------

  private objectUrl(name: string, key: string): string {
    return `${this.baseUrl}/v1/buckets/${encodeURIComponent(name)}/objects/${encodeKey(key)}`
  }

  /** `GET`/`HEAD` of an object; `null` for a missing object. */
  async bucketGet(
    name: string,
    key: string,
    options: { head?: boolean; range?: string },
  ): Promise<{ object: WireObject; body: ReadableStream<Uint8Array> | null } | null> {
    const ctx = `bucket ${name}`
    const headers: Record<string, string> = {}
    if (options.range) headers.range = options.range
    const res = await this.call(
      this.objectUrl(name, key),
      { method: options.head ? "HEAD" : "GET", headers },
      ctx,
    )
    if (res.status === 404) {
      // A HEAD answer has no body, so a missing binding cannot be told apart from a missing object.
      if (options.head) return null
      const err = await errorFromResponse(res, ctx)
      if (err instanceof BindingNotFoundError) throw err
      return null
    }
    await this.expectOk(res, ctx)
    return { object: objectFromHeaders(key, res.headers), body: options.head ? null : res.body }
  }

  /** `PUT` of an object with a streamed or buffered body. */
  async bucketPut(
    name: string,
    key: string,
    body: BodyInit | null,
    options: { contentType?: string; customMetadata?: Record<string, string> },
  ): Promise<{ key: string; size: number; etag: string }> {
    const ctx = `bucket ${name}`
    const headers: Record<string, string> = {}
    if (options.contentType) headers["content-type"] = options.contentType
    for (const [k, v] of Object.entries(options.customMetadata ?? {})) {
      headers[META_PREFIX + k.toLowerCase()] = v
    }
    const init: RequestInit & { duplex?: "half" } = { method: "PUT", headers, body }
    if (body instanceof ReadableStream) init.duplex = "half"
    const res = await this.expectOk(await this.call(this.objectUrl(name, key), init, ctx), ctx)
    return (await res.json()) as { key: string; size: number; etag: string }
  }

  /** `DELETE` of an object (`204`, also for a missing object). */
  async bucketDelete(name: string, key: string): Promise<void> {
    const ctx = `bucket ${name}`
    const res = await this.call(this.objectUrl(name, key), { method: "DELETE" }, ctx)
    await this.expectOk(res, ctx)
    await res.body?.cancel()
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
      objects: body.objects.map((o) => ({ ...o, uploaded: new Date(o.uploaded) })),
      prefixes: body.prefixes ?? [],
      truncated: body.truncated,
      cursor: body.cursor ?? undefined,
    }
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
): Promise<WireResult[]> {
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
  if (!res.ok) throw await errorFromResponse(res, context)
  const parsed = (await res.json()) as { results: WireResult[] }
  return parsed.results
}

function objectFromHeaders(key: string, headers: Headers): WireObject {
  const customMetadata: Record<string, string> = {}
  headers.forEach((value, name) => {
    if (name.startsWith(META_PREFIX)) customMetadata[name.slice(META_PREFIX.length)] = value
  })
  const modified = headers.get("last-modified")
  const contentRange = headers.get("content-range")
  const length = Number(headers.get("content-length") ?? "0")
  let size = length
  let range: WireObject["range"]
  const m = contentRange ? /bytes (\d+)-(\d+)\/(\d+|\*)/.exec(contentRange) : null
  if (m) {
    range = { offset: Number(m[1]), length: Number(m[2]) - Number(m[1]) + 1 }
    if (m[3] !== "*") size = Number(m[3])
  }
  return {
    key,
    size,
    etag: (headers.get("etag") ?? "").replace(/^W\//, "").replace(/"/g, ""),
    uploaded: modified ? new Date(modified) : new Date(0),
    contentType: headers.get("content-type") ?? undefined,
    customMetadata,
    range,
  }
}
