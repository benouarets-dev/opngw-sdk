/**
 * A mock of the bindings proxy's RPC (ADR-0083, version 1) for tests and local development:
 * SQLite bindings on in-memory `node:sqlite` databases, buckets in memory, PostgreSQL bindings
 * that answer with a configured connection string. Node only.
 */
import { createServer, type IncomingMessage, type ServerResponse } from "node:http"
import type { AddressInfo } from "node:net"
import type { BucketBackend } from "../bucket.js"
import { OpngwError } from "../errors.js"
import { LocalSqliteExecutor } from "../local-sqlite.js"
import { memoryBucketBackend } from "../memory-bucket.js"
import { parseConnectionString } from "../postgres.js"
import type { WireStatement } from "../transport.js"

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

function fail(res: ServerResponse, status: number, code: string, message: string) {
  send(res, status, { error: { code, message } })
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
      fail(res, 404, "not_found", `binding ${name} not found`)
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
    if (url.pathname === "/v1/bindings" && req.method === "GET") {
      const out: Record<string, { kind: string }> = {}
      for (const [n, b] of Object.entries(bindings)) out[n] = { kind: b.kind }
      send(res, 200, { version: 1, bindings: out })
      return
    }
    if (parts[1] !== "v1" || !parts[3]) return fail(res, 404, "not_found", "no such endpoint")
    const name = decodeURIComponent(parts[3])

    if (parts[2] === "sqlite" && parts[4] === "query" && req.method === "POST") {
      if (!binding(res, name, "sqlite")) return
      let body: { sql?: unknown; params?: unknown; batch?: unknown }
      try {
        body = JSON.parse(new TextDecoder().decode(await readBody(req))) as typeof body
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
        send(res, 200, { results: await sqlite.get(name)!.query(statements) })
      } catch (err) {
        fail(
          res,
          400,
          err instanceof OpngwError ? err.code : "sql_error",
          err instanceof Error ? err.message : String(err),
        )
      }
      return
    }

    if (parts[2] === "buckets" && parts[4] === "objects") {
      if (!binding(res, name, "bucket")) return
      const store = buckets.get(name)!
      if (parts.length === 5 || (parts.length === 6 && parts[5] === "")) {
        if (req.method !== "GET") return fail(res, 400, "invalid", "method not allowed")
        const limit = url.searchParams.get("limit")
        if (limit !== null && (Number(limit) < 1 || Number(limit) > 1000)) {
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
      const key = parts.slice(5).map(decodeURIComponent).join("/")
      switch (req.method) {
        case "GET":
        case "HEAD": {
          const range = req.headers.range
          let found
          try {
            found = await store.get(key, { head: req.method === "HEAD", range })
          } catch (err) {
            return fail(res, 416, "invalid", err instanceof Error ? err.message : "bad range")
          }
          if (!found)
            return req.method === "HEAD"
              ? send(res, 404)
              : fail(res, 404, "not_found", `object ${key} not found`)
          const o = found.object
          const headers: Record<string, string> = {
            etag: `"${o.etag}"`,
            "last-modified": o.uploaded.toUTCString(),
            "content-length": String(o.range ? o.range.length : o.size),
          }
          if (o.contentType) headers["content-type"] = o.contentType
          if (o.range)
            headers["content-range"] =
              `bytes ${o.range.offset}-${o.range.offset + o.range.length - 1}/${o.size}`
          for (const [k, v] of Object.entries(o.customMetadata)) headers[`x-opngw-meta-${k}`] = v
          res.writeHead(o.range ? 206 : 200, headers)
          if (found.body) {
            for await (const chunk of found.body) res.write(chunk)
          }
          res.end()
          return
        }
        case "PUT": {
          const customMetadata: Record<string, string> = {}
          for (const [k, v] of Object.entries(req.headers)) {
            if (k.startsWith("x-opngw-meta-") && typeof v === "string")
              customMetadata[k.slice(13)] = v
          }
          const body = await readBody(req)
          const ct = req.headers["content-type"]
          const stored = await store.put(key, body as BodyInit, {
            ...(ct ? { contentType: ct } : {}),
            customMetadata,
          })
          send(res, 200, stored)
          return
        }
        case "DELETE":
          await store.delete(key)
          send(res, 204)
          return
      }
      return fail(res, 400, "invalid", "method not allowed")
    }

    if (parts[2] === "postgres" && req.method === "GET" && parts.length === 4) {
      if (!binding(res, name, "postgres")) return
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
    fail(res, 404, "not_found", "no such endpoint")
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
