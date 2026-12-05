/**
 * A mock of the bindings proxy's RPC (ADR-0083, version 1) for tests and local development:
 * SQLite bindings on in-memory `node:sqlite` databases, buckets in memory, PostgreSQL bindings
 * that answer with a configured connection string. Node only.
 */
import { createServer, type IncomingMessage, type ServerResponse } from "node:http"
import type { AddressInfo } from "node:net"
import { MAX_CUSTOM_METADATA_BYTES, MAX_KEY_BYTES, type BucketBackend } from "../bucket.js"
import {
  InvalidRequestError,
  NotModifiedError,
  OpngwError,
  PreconditionFailedError,
  RangeNotSatisfiableError,
} from "../errors.js"
import { LocalSqliteExecutor } from "../local-sqlite.js"
import { memoryBucketBackend } from "../memory-bucket.js"
import { WireBigInt } from "../values.js"
import { parseConnectionString } from "../postgres.js"
import {
  CONDITION_HEADERS,
  ERROR_HEADER,
  HTTP_METADATA_HEADERS,
  META_PREFIX,
  type HttpMetadata,
  type WireConditions,
  type WireStatement,
} from "../transport.js"

export type MockBinding =
  | { kind: "sqlite"; file?: string }
  | { kind: "bucket" }
  | { kind: "postgres"; connectionString: string; ownerConnectionString?: string }

export interface MockRequest {
  method: string
  path: string
  headers: Record<string, string | string[] | undefined>
}

export interface MockBindingsServer {
  /** The endpoint, for `OPNGW_BINDINGS_URL`. */
  url: string
  /** The value for `OPNGW_BINDINGS`. */
  bindingsJson: string
  /** Every request the server received. */
  requests: MockRequest[]
  close(): Promise<void>
}

type Handler = (req: IncomingMessage, res: ServerResponse, url: URL) => Promise<void>

function send(
  res: ServerResponse,
  status: number,
  body?: unknown,
  headers: Record<string, string> = {},
) {
  if (body === undefined) {
    res.writeHead(status, headers)
    res.end()
    return
  }
  const text = JSON.stringify(body)
  res.writeHead(status, { "content-type": "application/json", ...headers })
  res.end(text)
}

/** `JSON.parse` that keeps integers beyond ±(2^53 − 1) exact, as the proxy does (64 bits). */
function parseExact(text: string): unknown {
  const reviver = (_key: string, value: unknown, context?: { source?: string }) =>
    typeof value === "number" &&
    !Number.isSafeInteger(value) &&
    context?.source !== undefined &&
    /^-?\d+$/.test(context.source)
      ? new WireBigInt(BigInt(context.source))
      : value
  return JSON.parse(text, reviver)
}

/** An error answer as RPC v1 sends it: JSON body and the code in `x-opngw-error`. */
function fail(
  res: ServerResponse,
  status: number,
  code: string,
  message: string,
  headers: Record<string, string> = {},
) {
  if (res.req.method === "HEAD") {
    send(res, status, undefined, { [ERROR_HEADER]: code, ...headers })
    return
  }
  send(res, status, { error: { code, message } }, { [ERROR_HEADER]: code, ...headers })
}

function methodNotAllowed(res: ServerResponse, allow: string) {
  fail(res, 405, "method_not_allowed", `use ${allow}`, { allow })
}

/** The condition headers of a request. */
function conditionsOf(req: IncomingMessage): WireConditions {
  const out: WireConditions = {}
  for (const [field, name] of CONDITION_HEADERS) {
    const value = header(req, name)
    if (value) out[field] = value
  }
  return out
}

function header(req: IncomingMessage, name: string): string | undefined {
  const value = req.headers[name]
  return Array.isArray(value) ? value.join(", ") : value
}

async function readBody(req: IncomingMessage): Promise<Uint8Array> {
  const chunks: Uint8Array[] = []
  for await (const chunk of req) chunks.push(chunk as Uint8Array)
  const out = new Uint8Array(chunks.reduce((n, c) => n + c.length, 0))
  let o = 0
  for (const c of chunks) {
    out.set(c, o)
    o += c.length
  }
  return out
}

export async function startMockBindingsServer(
  bindings: Record<string, MockBinding>,
): Promise<MockBindingsServer> {
  const sqlite = new Map<string, LocalSqliteExecutor>()
  const buckets = new Map<string, BucketBackend>()
  for (const [name, b] of Object.entries(bindings)) {
    if (b.kind === "sqlite") sqlite.set(name, new LocalSqliteExecutor(b.file ?? ":memory:"))
    if (b.kind === "bucket") buckets.set(name, memoryBucketBackend())
  }
  const requests: MockRequest[] = []

  const binding = (res: ServerResponse, name: string, kind: string) => {
    const b = bindings[name]
    if (!b) {
      fail(res, 404, "binding_not_found", `no binding ${name}`)
      return false
    }
    if (b.kind !== kind) {
      fail(res, 409, "wrong_kind", `binding ${name} is a ${b.kind} binding`)
      return false
    }
    return true
  }

  const handle: Handler = async (req, res, url) => {
    const parts = url.pathname.split("/")
    // ["", "v1", area, name, ...]
    if (url.pathname === "/v1/bindings") {
      if (req.method !== "GET") return methodNotAllowed(res, "GET")
      const out: Record<string, { kind: string }> = {}
      for (const [n, b] of Object.entries(bindings)) out[n] = { kind: b.kind }
      send(res, 200, { version: 1, bindings: out })
      return
    }
    if (parts[1] !== "v1" || !parts[3]) return fail(res, 404, "unknown_call", "no such call")
    const name = decodeURIComponent(parts[3])

    if (parts[2] === "sqlite") {
      if (!binding(res, name, "sqlite")) return
      if (parts[4] !== "query" || parts.length !== 5)
        return fail(res, 404, "unknown_call", "no such call")
      if (req.method !== "POST") return methodNotAllowed(res, "POST")
      let body: { sql?: unknown; params?: unknown; batch?: unknown }
      try {
        body = parseExact(new TextDecoder().decode(await readBody(req))) as typeof body
      } catch {
        return fail(res, 400, "invalid", "body is not JSON")
      }
      const raw = Array.isArray(body.batch) ? (body.batch as (typeof body)[]) : [body]
      if (raw.length === 0 || raw.length > 100) return fail(res, 400, "invalid", "1-100 statements")
      const statements: WireStatement[] = []
      for (const s of raw) {
        if (typeof s.sql !== "string" || !s.sql.trim())
          return fail(res, 400, "invalid", "sql is missing")
        statements.push({
          sql: s.sql,
          params: (Array.isArray(s.params) ? s.params : []) as WireStatement["params"],
        })
      }
      try {
        const session = req.headers["x-opngw-session"]
        send(
          res,
          200,
          await sqlite
            .get(name)!
            .query(statements, typeof session === "string" ? session : undefined),
        )
      } catch (err) {
        fail(
          res,
          400,
          err instanceof OpngwError ? err.code : "sql",
          err instanceof Error ? err.message : String(err),
        )
      }
      return
    }

    if (parts[2] === "buckets") {
      if (!binding(res, name, "bucket")) return
      if (parts[4] !== "objects") return fail(res, 404, "unknown_call", "no such call")
      const store = buckets.get(name)!
      if (parts.length === 5) {
        if (req.method !== "GET") return methodNotAllowed(res, "GET")
        const limit = url.searchParams.get("limit")
        if (limit !== null && !(Number(limit) >= 1 && Number(limit) <= 1000)) {
          return fail(res, 400, "invalid", "limit must be 1-1000")
        }
        const listing = await store.list({
          prefix: url.searchParams.get("prefix") ?? undefined,
          delimiter: url.searchParams.get("delimiter") || undefined,
          cursor: url.searchParams.get("cursor") || undefined,
          limit: limit === null ? undefined : Number(limit),
        })
        send(res, 200, {
          objects: listing.objects.map((o) => ({ ...o, uploaded: o.uploaded.toISOString() })),
          prefixes: listing.prefixes,
          truncated: listing.truncated,
          cursor: listing.cursor ?? null,
        })
        return
      }
      // The proxy decodes the whole rest of the path, so %2F is a separator too.
      const raw = (req.url ?? "").split("?")[0]!.split("/").slice(5).join("/")
      let key: string
      try {
        key = decodeURIComponent(raw)
      } catch {
        return fail(res, 400, "invalid", "the key is not UTF-8")
      }
      if (!key || new TextEncoder().encode(key).length > MAX_KEY_BYTES)
        return fail(res, 400, "invalid", "a key has 1 to 1024 bytes")
      switch (req.method) {
        case "GET":
        case "HEAD": {
          let found
          try {
            found = await store.get(key, {
              head: req.method === "HEAD",
              ...(header(req, "range") ? { range: header(req, "range")! } : {}),
              ...conditionsOf(req),
            })
          } catch (err) {
            if (err instanceof InvalidRequestError) return fail(res, 400, err.code, err.message)
            if (err instanceof RangeNotSatisfiableError)
              return fail(res, 416, err.code, err.message, {
                "content-range": `bytes */${err.size ?? 0}`,
              })
            if (err instanceof PreconditionFailedError) return fail(res, 412, err.code, err.message)
            if (err instanceof NotModifiedError) {
              // As the storage node: etag and last-modified only.
              const meta = await store.get(key, { head: true })
              return send(res, 304, undefined, {
                etag: `"${meta?.object.etag ?? ""}"`,
                "last-modified": (meta?.object.uploaded ?? new Date(0)).toUTCString(),
              })
            }
            throw err
          }
          if (!found) return fail(res, 404, "object_not_found", `no object ${key}`)
          const o = found.object
          const headers: Record<string, string> = {
            etag: `"${o.etag}"`,
            "last-modified": o.uploaded.toUTCString(),
            "content-length": String(o.range ? o.range.length : o.size),
          }
          for (const [field, h] of HTTP_METADATA_HEADERS) {
            const value = o.httpMetadata[field]
            if (value) headers[h] = value
          }
          if (o.range)
            headers["content-range"] =
              `bytes ${o.range.offset}-${o.range.offset + o.range.length - 1}/${o.size}`
          for (const [k, v] of Object.entries(o.customMetadata)) headers[META_PREFIX + k] = v
          res.writeHead(o.range ? 206 : 200, headers)
          if (found.body) {
            for await (const chunk of found.body) res.write(chunk)
          }
          res.end()
          return
        }
        case "PUT": {
          const customMetadata: Record<string, string> = {}
          let metaBytes = 0
          for (const [k, v] of Object.entries(req.headers)) {
            if (k.startsWith(META_PREFIX) && typeof v === "string") {
              if (!/^[\x20-\x7e\t]*$/.test(v))
                return fail(res, 400, "invalid", "metadata values must be ASCII")
              customMetadata[k.slice(META_PREFIX.length)] = v
              metaBytes += k.length - META_PREFIX.length + v.length
            }
          }
          if (metaBytes > MAX_CUSTOM_METADATA_BYTES)
            return fail(res, 413, "too_large", "custom metadata has at most 2 KiB")
          const httpMetadata: HttpMetadata = {}
          for (const [field, h] of HTTP_METADATA_HEADERS) {
            const value = header(req, h)
            if (value) httpMetadata[field] = value
          }
          const body = await readBody(req)
          let stored
          try {
            const conditions = conditionsOf(req)
            stored = await store.put(key, body as BodyInit, {
              httpMetadata,
              customMetadata,
              ...(Object.keys(conditions).length ? { conditions } : {}),
            })
          } catch (err) {
            if (err instanceof OpngwError) return fail(res, err.status, err.code, err.message)
            throw err
          }
          send(res, 200, stored)
          return
        }
        case "DELETE":
          await store.delete(key)
          send(res, 204)
          return
      }
      return methodNotAllowed(res, "GET, HEAD, PUT, DELETE")
    }

    if (parts[2] === "postgres") {
      if (!binding(res, name, "postgres")) return
      if (parts.length !== 4) return fail(res, 404, "unknown_call", "no such call")
      if (req.method !== "GET") return methodNotAllowed(res, "GET")
      const b = bindings[name] as Extract<MockBinding, { kind: "postgres" }>
      const role = url.searchParams.get("role") ?? "app"
      if (role !== "app" && role !== "owner")
        return fail(res, 400, "invalid", "role is app or owner")
      const info = parseConnectionString(
        role === "owner" ? (b.ownerConnectionString ?? b.connectionString) : b.connectionString,
      )
      send(res, 200, {
        connection_string: info.connectionString,
        host: info.host,
        port: info.port,
        database: info.database,
        user: info.user,
        password: info.password,
      })
      return
    }
    fail(res, 404, "unknown_call", "no such call")
  }

  const server = createServer((req, res) => {
    const url = new URL(req.url ?? "/", "http://opngw-bindings")
    requests.push({
      method: req.method ?? "GET",
      path: url.pathname + url.search,
      headers: req.headers,
    })
    handle(req, res, url).catch((err: unknown) => {
      if (!res.headersSent)
        fail(res, 502, "unavailable", err instanceof Error ? err.message : String(err))
      else res.destroy()
    })
  })
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve))
  const { port } = server.address() as AddressInfo
  const json: Record<string, { kind: string }> = {}
  for (const [n, b] of Object.entries(bindings)) json[n] = { kind: b.kind }
  return {
    url: `http://127.0.0.1:${port}`,
    bindingsJson: JSON.stringify(json),
    requests,
    close: async () => {
      server.closeAllConnections()
      await new Promise<void>((resolve) => server.close(() => resolve()))
      await Promise.all([...sqlite.values()].map((s) => s.close()))
    },
  }
}

export {
  WorkflowTestEngine,
  WorkflowTestInstance,
  type TestWorkflowStep,
  type WorkflowCaller,
  type WorkflowInstanceStatus,
  type WorkflowTestEngineOptions,
} from "./workflow-engine.js"
