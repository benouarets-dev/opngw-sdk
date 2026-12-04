// The dev runtime's store of buckets (every version of every object), KV namespaces and queues:
// one SQLite database (node:sqlite), in memory or in <dir>/state.sqlite. The same tables in every
// SDK's dev runtime, so one state file serves them all.
import { createHash, randomBytes, randomUUID } from "node:crypto"
import { mkdirSync } from "node:fs"
import { dirname } from "node:path"
import { DatabaseSync } from "node:sqlite"

import { encodeBase64, decodeBase64 } from "../base64.js"
import { etagListMatches, parseRange } from "../memory-bucket.js"

const SCHEMA = `
CREATE TABLE IF NOT EXISTS objects (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  bucket TEXT NOT NULL, key TEXT NOT NULL, version_id TEXT,
  latest INTEGER NOT NULL, delete_marker INTEGER NOT NULL,
  body BLOB, size INTEGER NOT NULL, etag TEXT NOT NULL, uploaded INTEGER NOT NULL,
  http_metadata TEXT NOT NULL, custom_metadata TEXT NOT NULL);
CREATE INDEX IF NOT EXISTS objects_key ON objects (bucket, key, seq);
CREATE TABLE IF NOT EXISTS kv (
  namespace TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, metadata TEXT,
  expiration INTEGER, PRIMARY KEY (namespace, key));
CREATE TABLE IF NOT EXISTS messages (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, queue TEXT NOT NULL, id TEXT NOT NULL UNIQUE,
  body BLOB NOT NULL, content_type TEXT NOT NULL, attempts INTEGER NOT NULL,
  enqueued_at INTEGER NOT NULL, visible_at INTEGER NOT NULL, lease TEXT, lease_until INTEGER);
CREATE INDEX IF NOT EXISTS messages_queue ON messages (queue, visible_at, seq);
`

/** An answer of the bindings RPC that is not a success. */
export class RpcFailure extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly headers: Record<string, string> = {},
  ) {
    super(message)
  }
}

export const invalid = (message: string) => new RpcFailure(400, "invalid", message)

export function openDatabase(file: string | undefined): DatabaseSync {
  const path = file && file !== ":memory:" ? file : ":memory:"
  if (path !== ":memory:") mkdirSync(dirname(path), { recursive: true })
  const db = new DatabaseSync(path)
  db.exec("PRAGMA foreign_keys = ON")
  if (path !== ":memory:") db.exec("PRAGMA journal_mode = WAL; PRAGMA busy_timeout = 5000")
  return db
}

export const randomId = () => randomBytes(16).toString("hex")

/** The first 16 bytes of the body's SHA-256 in hex (every SDK's dev runtime computes it so). */
export const etagOf = (body: Uint8Array) =>
  createHash("sha256").update(body).digest().subarray(0, 16).toString("hex")

export function httpDate(ms: number): string {
  return new Date(ms).toUTCString()
}

export function isoDate(ms: number): string {
  return new Date(ms).toISOString()
}

interface Row {
  seq: number
  key: string
  version_id: string | null
  latest: number
  delete_marker: number
  body: Uint8Array | null
  size: number
  etag: string
  uploaded: number
  http_metadata: string
  custom_metadata: string
}

export interface StoredObject {
  key: string
  version: string | null
  latest: boolean
  marker: boolean
  body: Uint8Array
  size: number
  etag: string
  uploaded: number
  http: Record<string, string>
  custom: Record<string, string>
}

const objectOf = (r: Row): StoredObject => ({
  key: r.key,
  version: r.version_id,
  latest: r.latest === 1,
  marker: r.delete_marker === 1,
  body: r.body ?? new Uint8Array(),
  size: r.size,
  etag: r.etag,
  uploaded: r.uploaded,
  http: JSON.parse(r.http_metadata) as Record<string, string>,
  custom: JSON.parse(r.custom_metadata) as Record<string, string>,
})

export const versionIdOf = (o: StoredObject) => o.version ?? "null"

export type Conditions = Partial<
  Record<"if-match" | "if-none-match" | "if-unmodified-since" | "if-modified-since", string>
>

function seconds(value: string, name: string): number {
  const ms = Date.parse(value)
  if (!/GMT$/.test(value.trim()) || Number.isNaN(ms)) {
    throw invalid(`${name} is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)`)
  }
  return Math.floor(ms / 1000)
}

/** Conditions like the bindings proxy: 0 when they hold, else 412, or 304 on a read. */
function evaluate(c: Conditions, current: StoredObject | undefined, write: boolean): number {
  const unmodified = c["if-unmodified-since"]
    ? seconds(c["if-unmodified-since"], "if-unmodified-since")
    : undefined
  const modified = c["if-modified-since"]
    ? seconds(c["if-modified-since"], "if-modified-since")
    : undefined
  const uploaded = current ? Math.floor(current.uploaded / 1000) : 0
  if (c["if-match"]) {
    if (!current || !etagListMatches(c["if-match"], current.etag)) return 412
  } else if (unmodified !== undefined && (!current || uploaded > unmodified)) return 412
  const notModified = write ? 412 : 304
  if (c["if-none-match"]) {
    if (current && etagListMatches(c["if-none-match"], current.etag)) return notModified
  } else if (modified !== undefined && (!current || uploaded <= modified)) return notModified
  return 0
}

export interface QueueSettings {
  retries: number
  /** Seconds. */
  retryDelay: number
  deadLetter?: string | undefined
  /** Seconds. */
  deliveryDelay: number
}

export interface Pulled {
  id: string
  lease_id: string
  timestamp: number
  attempts: number
  content_type: string
  body: unknown
}

const COLUMNS =
  "seq, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata"

export class State {
  readonly db: DatabaseSync

  constructor(
    file: string | undefined,
    private readonly now: () => number,
  ) {
    this.db = openDatabase(file)
    this.db.exec(SCHEMA)
  }

  private tx<T>(fn: () => T): T {
    this.db.exec("BEGIN")
    try {
      const out = fn()
      this.db.exec("COMMIT")
      return out
    } catch (err) {
      this.db.exec("ROLLBACK")
      throw err
    }
  }

  private one(sql: string, ...params: (string | number | null)[]): StoredObject | undefined {
    const row = this.db.prepare(sql).get(...params) as Row | undefined
    return row ? objectOf(row) : undefined
  }

  private current(bucket: string, key: string): StoredObject | undefined {
    const o = this.one(
      `SELECT ${COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND latest = 1`,
      bucket,
      key,
    )
    return o && !o.marker ? o : undefined
  }

  private version(bucket: string, key: string, id: string): StoredObject | undefined {
    return id === "null"
      ? this.one(
          `SELECT ${COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL`,
          bucket,
          key,
        )
      : this.one(
          `SELECT ${COLUMNS} FROM objects WHERE bucket = ? AND key = ? AND version_id = ?`,
          bucket,
          key,
          id,
        )
  }

  bucketGet(
    bucket: string,
    key: string,
    versionId: string | undefined,
    range: string | undefined,
    c: Conditions,
  ): { object: StoredObject; body: Uint8Array; part?: [number, number] } {
    let o: StoredObject | undefined
    if (versionId !== undefined) {
      o = this.version(bucket, key, versionId)
      if (o?.marker) {
        throw new RpcFailure(
          404,
          "object_not_found",
          `version ${versionId} of ${key} is a delete marker`,
          {
            "x-opngw-delete-marker": "true",
            "x-opngw-version-id": versionId,
          },
        )
      }
    } else o = this.current(bucket, key)
    if (!o) throw new RpcFailure(404, "object_not_found", `no object ${key}`)
    const verdict = evaluate(c, o, false)
    if (verdict === 412)
      throw new RpcFailure(412, "precondition_failed", `${key}: a condition does not hold`)
    if (verdict === 304) {
      throw new RpcFailure(304, "not_modified", "", {
        etag: `"${o.etag}"`,
        "last-modified": httpDate(o.uploaded),
      })
    }
    if (range) {
      const r = parseRange(range, o.size)
      if (!r) {
        throw new RpcFailure(
          416,
          "range_not_satisfiable",
          `${key}: range ${range} is not satisfiable`,
          {
            "content-range": `bytes */${o.size}`,
          },
        )
      }
      return { object: o, body: o.body.subarray(r.start, r.end + 1), part: [r.start, r.end] }
    }
    return { object: o, body: o.body }
  }

  bucketPut(
    bucket: string,
    key: string,
    body: Uint8Array,
    http: Record<string, string>,
    custom: Record<string, string>,
    c: Conditions,
    versioned: boolean,
  ): { key: string; size: number; etag: string; version_id: string | null } {
    return this.tx(() => {
      const current = this.current(bucket, key)
      if (Object.keys(c).length && evaluate(c, current, true) !== 0) {
        throw new RpcFailure(
          412,
          "precondition_failed",
          `${key}: a condition of the upload does not hold`,
        )
      }
      const version = versioned ? randomId() : null
      if (!versioned) {
        this.db
          .prepare("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL")
          .run(bucket, key)
      }
      this.db.prepare("UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?").run(bucket, key)
      const etag = etagOf(body)
      this.db
        .prepare(
          "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?)",
        )
        .run(
          bucket,
          key,
          version,
          body,
          body.length,
          etag,
          this.now(),
          JSON.stringify(http),
          JSON.stringify(custom),
        )
      return { key, size: body.length, etag, version_id: version }
    })
  }

  bucketDelete(
    bucket: string,
    key: string,
    versionId: string | undefined,
    versioned: boolean,
  ): { version: string | undefined; marker: boolean } {
    const relink = () =>
      this.db
        .prepare(
          "UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects WHERE bucket = ?1 AND key = ?2)) WHERE bucket = ?1 AND key = ?2",
        )
        .run(bucket, key)
    return this.tx(() => {
      if (versionId !== undefined) {
        let marker = false
        if (versionId === "null") {
          this.db
            .prepare("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL")
            .run(bucket, key)
        } else {
          marker = this.version(bucket, key, versionId)?.marker ?? false
          this.db
            .prepare("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id = ?")
            .run(bucket, key, versionId)
        }
        relink()
        return { version: versionId, marker }
      }
      if (versioned) {
        const id = randomId()
        this.db
          .prepare("UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?")
          .run(bucket, key)
        this.db
          .prepare(
            "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 1, NULL, 0, '', ?, '{}', '{}')",
          )
          .run(bucket, key, id, this.now())
        return { version: id, marker: true }
      }
      this.db
        .prepare("DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL")
        .run(bucket, key)
      relink()
      return { version: undefined, marker: false }
    })
  }

  private rows(sql: string, ...params: (string | number)[]): StoredObject[] {
    return (this.db.prepare(sql).all(...params) as unknown as Row[]).map(objectOf)
  }

  bucketList(bucket: string, prefix: string, delimiter: string, cursor: string, limit: number) {
    const rows = this.rows(
      `SELECT ${COLUMNS} FROM objects WHERE bucket = ? AND latest = 1 AND delete_marker = 0 AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key`,
      bucket,
      prefix,
      prefix,
      cursor,
    )
    const objects: { key: string; size: number; etag: string; uploaded: string }[] = []
    const prefixes: string[] = []
    let last = ""
    let truncated = false
    for (const o of rows) {
      let entry = o.key
      let isPrefix = false
      if (delimiter) {
        const at = o.key.indexOf(delimiter, prefix.length)
        if (at >= 0) {
          entry = o.key.slice(0, at + delimiter.length)
          isPrefix = true
        }
      }
      if (isPrefix && prefixes.includes(entry)) {
        last = o.key
        continue
      }
      if (objects.length + prefixes.length >= limit) {
        truncated = true
        break
      }
      if (isPrefix) prefixes.push(entry)
      else objects.push({ key: o.key, size: o.size, etag: o.etag, uploaded: isoDate(o.uploaded) })
      last = o.key
    }
    return { objects, prefixes, truncated, cursor: truncated ? last : null }
  }

  bucketVersions(bucket: string, prefix: string, cursor: string, limit: number) {
    const rows = this.rows(
      `SELECT ${COLUMNS} FROM objects WHERE bucket = ? AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key, seq DESC`,
      bucket,
      prefix,
      prefix,
      cursor,
    )
    const versions: unknown[] = []
    const keys = new Set<string>()
    let truncated = false
    let last = ""
    for (const o of rows) {
      if (!keys.has(o.key)) {
        if (keys.size >= limit) {
          truncated = true
          break
        }
        keys.add(o.key)
      }
      versions.push({
        key: o.key,
        version_id: versionIdOf(o),
        latest: o.latest,
        delete_marker: o.marker,
        size: o.size,
        etag: o.marker ? null : o.etag,
        uploaded: isoDate(o.uploaded),
      })
      last = o.key
    }
    return { versions, truncated, cursor: truncated ? last : null }
  }

  // --- KV ---------------------------------------------------------------------------------

  private nowSeconds(): number {
    return Math.floor(this.now() / 1000)
  }

  kvGet(
    ns: string,
    key: string,
  ): { value: Uint8Array; metadata: string | null; expiration: number | null } {
    const row = this.db
      .prepare(
        "SELECT value, metadata, expiration FROM kv WHERE namespace = ? AND key = ? AND (expiration IS NULL OR expiration > ?)",
      )
      .get(ns, key, this.nowSeconds()) as
      { value: Uint8Array; metadata: string | null; expiration: number | null } | undefined
    if (!row) throw new RpcFailure(404, "key_not_found", `no key ${key}`)
    return row
  }

  kvPut(
    ns: string,
    key: string,
    value: Uint8Array,
    metadata: string | undefined,
    expiration: number,
    ttl: number,
  ): void {
    if (value.length > 2 << 20) throw new RpcFailure(413, "too_large", "a value has at most 2 MiB")
    if (metadata !== undefined) {
      if (new TextEncoder().encode(metadata).length > 1024) {
        throw new RpcFailure(413, "too_large", "metadata has at most 1024 bytes")
      }
      try {
        JSON.parse(metadata)
      } catch {
        throw invalid("metadata is not JSON")
      }
    }
    const now = this.nowSeconds()
    if (ttl) {
      if (ttl < 60) throw invalid("expiration_ttl is at least 60 seconds")
      expiration = now + ttl
    } else if (expiration && expiration < now + 60) {
      throw invalid("expiration is at least 60 seconds ahead")
    }
    this.db
      .prepare(
        "INSERT OR REPLACE INTO kv (namespace, key, value, metadata, expiration) VALUES (?, ?, ?, ?, ?)",
      )
      .run(ns, key, value, metadata ?? null, expiration || null)
  }

  kvDelete(ns: string, key: string): void {
    this.db.prepare("DELETE FROM kv WHERE namespace = ? AND key = ?").run(ns, key)
  }

  kvList(ns: string, prefix: string, cursor: string, limit: number) {
    const rows = this.db
      .prepare(
        "SELECT key, metadata, expiration FROM kv WHERE namespace = ? AND substr(key, 1, length(?)) = ? AND key > ? AND (expiration IS NULL OR expiration > ?) ORDER BY key LIMIT ?",
      )
      .all(ns, prefix, prefix, cursor, this.nowSeconds(), limit + 1) as {
      key: string
      metadata: string | null
      expiration: number | null
    }[]
    const keys = rows.slice(0, limit).map((r) => ({
      name: r.key,
      ...(r.expiration !== null ? { expiration: r.expiration } : {}),
      ...(r.metadata !== null ? { metadata: JSON.parse(r.metadata) as unknown } : {}),
    }))
    const complete = rows.length <= limit
    return { keys, list_complete: complete, cursor: complete ? null : keys.at(-1)!.name }
  }

  // --- queues -----------------------------------------------------------------------------

  queueSend(
    queue: string,
    messages: { body?: unknown; content_type?: string; delay_seconds?: number }[],
    s: QueueSettings,
  ): string[] {
    if (messages.length < 1 || messages.length > 100) throw invalid("1 to 100 messages")
    const prepared = messages.map((m) => {
      const kind = m.content_type ?? "json"
      let data: Uint8Array
      if (kind === "json") data = new TextEncoder().encode(JSON.stringify(m.body ?? null))
      else if (kind === "text" && typeof m.body === "string")
        data = new TextEncoder().encode(m.body)
      else if (kind === "bytes" && typeof m.body === "string") data = decodeBase64(m.body)
      else throw invalid("content_type is json, text or bytes with a matching body")
      if (data.length > 128 << 10)
        throw new RpcFailure(413, "too_large", "a message has at most 128 KiB")
      const delay = m.delay_seconds
      if (delay !== undefined && (delay < 0 || delay > 43200))
        throw invalid("delay_seconds is 0 to 43200")
      return { data, kind, delay }
    })
    if (prepared.reduce((n, p) => n + p.data.length, 0) > 256 << 10) {
      throw new RpcFailure(413, "too_large", "a batch has at most 256 KiB")
    }
    const now = this.now()
    return this.tx(() =>
      prepared.map((p) => {
        const id = randomUUID()
        const wait = (p.delay ?? s.deliveryDelay) * 1000
        this.db
          .prepare(
            "INSERT INTO messages (queue, id, body, content_type, attempts, enqueued_at, visible_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
          )
          .run(queue, id, p.data, p.kind, now, now + Math.round(wait))
        return id
      }),
    )
  }

  private bury(id: string, s: QueueSettings, now: number): void {
    if (s.deadLetter) {
      this.db
        .prepare(
          "UPDATE messages SET queue = ?, attempts = 0, visible_at = ?, lease = NULL, lease_until = NULL WHERE id = ?",
        )
        .run(s.deadLetter, now, id)
    } else this.db.prepare("DELETE FROM messages WHERE id = ?").run(id)
  }

  queuePull(queue: string, size: number, visibilityMs: number, s: QueueSettings): Pulled[] {
    const now = this.now()
    return this.tx(() => {
      const expired = this.db
        .prepare(
          "SELECT id, attempts FROM messages WHERE queue = ? AND lease IS NOT NULL AND lease_until <= ?",
        )
        .all(queue, now) as { id: string; attempts: number }[]
      for (const m of expired) {
        if (m.attempts >= s.retries + 1) this.bury(m.id, s, now)
        else
          this.db
            .prepare("UPDATE messages SET lease = NULL, lease_until = NULL WHERE id = ?")
            .run(m.id)
      }
      const rows = this.db
        .prepare(
          "SELECT id, body, content_type, attempts, enqueued_at FROM messages WHERE queue = ? AND lease IS NULL AND visible_at <= ? ORDER BY seq LIMIT ?",
        )
        .all(queue, now, size) as {
        id: string
        body: Uint8Array
        content_type: string
        attempts: number
        enqueued_at: number
      }[]
      const out: Pulled[] = []
      let total = 0
      for (const r of rows) {
        if (out.length && total + r.body.length > 640 << 10) break
        total += r.body.length
        const body =
          r.content_type === "text"
            ? new TextDecoder().decode(r.body)
            : r.content_type === "bytes"
              ? encodeBase64(r.body)
              : (JSON.parse(new TextDecoder().decode(r.body)) as unknown)
        const lease = randomId()
        this.db
          .prepare("UPDATE messages SET attempts = ?, lease = ?, lease_until = ? WHERE id = ?")
          .run(r.attempts + 1, lease, now + visibilityMs, r.id)
        out.push({
          id: r.id,
          lease_id: lease,
          timestamp: r.enqueued_at,
          attempts: r.attempts + 1,
          content_type: r.content_type,
          body,
        })
      }
      return out
    })
  }

  queueAck(
    queue: string,
    acks: string[],
    retries: { lease_id: string; delay_seconds?: number | null }[],
    s: QueueSettings,
  ): { acked: number; retried: number } {
    const now = this.now()
    return this.tx(() => {
      let acked = 0
      let retried = 0
      for (const lease of acks) {
        acked += Number(
          this.db
            .prepare("DELETE FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?")
            .run(queue, lease, now).changes,
        )
      }
      for (const r of retries) {
        const row = this.db
          .prepare(
            "SELECT id, attempts FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?",
          )
          .get(queue, r.lease_id, now) as { id: string; attempts: number } | undefined
        if (!row) continue
        retried++
        if (row.attempts >= s.retries + 1) {
          this.bury(row.id, s, now)
          continue
        }
        const wait = (r.delay_seconds ?? s.retryDelay) * 1000
        this.db
          .prepare(
            "UPDATE messages SET lease = NULL, lease_until = NULL, visible_at = ? WHERE id = ?",
          )
          .run(now + Math.round(wait), row.id)
      }
      return { acked, retried }
    })
  }

  /** When the next message of a queue becomes visible (or its lease runs out). */
  queueNext(queue: string): number | undefined {
    const row = this.db
      .prepare(
        "SELECT min(CASE WHEN lease IS NULL THEN visible_at ELSE lease_until END) AS at FROM messages WHERE queue = ?",
      )
      .get(queue) as { at: number | null } | undefined
    return row?.at ?? undefined
  }

  close(): void {
    this.db.close()
  }
}
