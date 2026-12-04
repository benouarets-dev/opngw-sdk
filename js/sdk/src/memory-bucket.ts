import type { BucketBackend, BucketListOptions } from "./bucket.js"
import {
  InvalidRequestError,
  NotModifiedError,
  PreconditionFailedError,
  RangeNotSatisfiableError,
} from "./errors.js"
import type { HttpMetadata, WireConditions, WireListing, WireVersionListing } from "./transport.js"

interface Stored {
  bytes: Uint8Array
  etag: string
  uploaded: Date
  httpMetadata: HttpMetadata
  customMetadata: Record<string, string>
}

/** Whether an `if-match` / `if-none-match` list (`*`, `"a", W/"b"`) names this entity tag. */
export function etagListMatches(list: string, etag: string): boolean {
  return list
    .split(",")
    .map((t) => t.trim())
    .some((t) => t === "*" || t.replace(/^W\//, "").replace(/"/g, "") === etag)
}

async function digest(bytes: Uint8Array): Promise<string> {
  const hash = await crypto.subtle.digest("SHA-256", bytes as Uint8Array<ArrayBuffer>)
  return Array.from(new Uint8Array(hash).subarray(0, 16), (b) =>
    b.toString(16).padStart(2, "0"),
  ).join("")
}

function seconds(header: string, name: string): number {
  const ms = Date.parse(header)
  if (!/GMT$/.test(header.trim()) || Number.isNaN(ms)) {
    throw new InvalidRequestError(
      "invalid",
      `${name} is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)`,
      400,
    )
  }
  return Math.floor(ms / 1000)
}

/**
 * Evaluates conditions like the bindings proxy (opngw ADR-0083's addendum): `0` when they hold,
 * else `412`, or `304` for `if-none-match` / `if-modified-since` on a read. Dates count to the
 * second, a date condition needs an object, and each yields to the entity tag condition of its
 * side (RFC 9110).
 */
export function evaluateConditions(
  c: WireConditions,
  current: { etag: string; uploaded: Date } | undefined,
  write: boolean,
): 0 | 304 | 412 {
  const unmodifiedSince =
    c.ifUnmodifiedSince !== undefined
      ? seconds(c.ifUnmodifiedSince, "if-unmodified-since")
      : undefined
  const modifiedSince =
    c.ifModifiedSince !== undefined ? seconds(c.ifModifiedSince, "if-modified-since") : undefined
  const uploaded = current ? Math.floor(current.uploaded.getTime() / 1000) : 0
  if (c.ifMatch) {
    if (!current || !etagListMatches(c.ifMatch, current.etag)) return 412
  } else if (unmodifiedSince !== undefined && (!current || uploaded > unmodifiedSince)) {
    return 412
  }
  const notModified = write ? 412 : 304
  if (c.ifNoneMatch) {
    if (current && etagListMatches(c.ifNoneMatch, current.etag)) return notModified
  } else if (modifiedSince !== undefined && (!current || uploaded <= modifiedSince)) {
    return notModified
  }
  return 0
}

/** Parses `bytes=a-b`, `bytes=a-` or `bytes=-n` against a size; `null` when unsatisfiable. */
export function parseRange(header: string, size: number): { start: number; end: number } | null {
  const m = /^bytes=(\d*)-(\d*)$/.exec(header.trim())
  if (!m || (m[1] === "" && m[2] === "")) return null
  let start: number
  let end: number
  if (m[1] === "") {
    const suffix = Number(m[2])
    start = Math.max(0, size - suffix)
    end = size - 1
  } else {
    start = Number(m[1])
    end = m[2] === "" ? size - 1 : Math.min(Number(m[2]), size - 1)
  }
  if (start >= size || end < start) return null
  return { start, end }
}

/** Lists keys like the RPC does: sorted, prefix, delimiter roll-up, opaque cursor = last key. */
export function listKeys(
  keys: string[],
  options: BucketListOptions,
): { keys: string[]; prefixes: string[]; truncated: boolean; cursor: string | undefined } {
  const limit = options.limit ?? 1000
  const prefix = options.prefix ?? ""
  const sorted = keys.filter((k) => k.startsWith(prefix)).sort()
  const out: string[] = []
  const prefixes: string[] = []
  let last: string | undefined
  let truncated = false
  for (const key of sorted) {
    if (options.cursor !== undefined && key <= options.cursor) continue
    let entry = key
    let isPrefix = false
    if (options.delimiter) {
      const at = key.indexOf(options.delimiter, prefix.length)
      if (at !== -1) {
        entry = key.slice(0, at + options.delimiter.length)
        isPrefix = true
      }
    }
    if (isPrefix && prefixes.includes(entry)) {
      last = key
      continue
    }
    if (out.length + prefixes.length >= limit) {
      truncated = true
      break
    }
    if (isPrefix) prefixes.push(entry)
    else out.push(entry)
    last = key
  }
  return { keys: out, prefixes, truncated, cursor: truncated ? last : undefined }
}

/** An in-memory bucket for tests and local development. */
export function memoryBucketBackend(): BucketBackend {
  const objects = new Map<string, Stored>()
  return {
    // eslint-disable-next-line @typescript-eslint/require-await -- async, so errors reject
    async get(key, options) {
      // Unversioned: the only version is "null" (as the storage node lists it).
      const found =
        options.versionId === undefined || options.versionId === "null"
          ? objects.get(key)
          : undefined
      if (!found) return null
      // As the storage node: the conditions (412 or 304), then the range.
      const verdict = evaluateConditions(options, found, false)
      if (verdict === 412) {
        throw new PreconditionFailedError(
          "precondition_failed",
          `${key}: a condition does not hold`,
          412,
        )
      }
      if (verdict === 304) {
        throw new NotModifiedError("not_modified", `${key}: not modified`, 304)
      }
      let bytes = found.bytes
      let range: { offset: number; length: number } | undefined
      if (options.range) {
        const r = parseRange(options.range, found.bytes.length)
        if (!r) {
          throw new RangeNotSatisfiableError(
            "range_not_satisfiable",
            `${key}: range ${options.range} is not satisfiable`,
            416,
            { size: found.bytes.length },
          )
        }
        bytes = found.bytes.subarray(r.start, r.end + 1)
        range = { offset: r.start, length: bytes.length }
      }
      const copy = bytes.slice()
      return {
        object: {
          key,
          size: found.bytes.length,
          etag: found.etag,
          uploaded: found.uploaded,
          httpMetadata: { ...found.httpMetadata },
          customMetadata: { ...found.customMetadata },
          range,
        },
        body: options.head
          ? null
          : new ReadableStream<Uint8Array>({
              start(controller) {
                controller.enqueue(copy)
                controller.close()
              },
            }),
      }
    },
    async put(key, body, options) {
      const fail = () =>
        new PreconditionFailedError(
          "precondition_failed",
          `${key}: a condition of the upload does not hold`,
          412,
        )
      const pinned = objects.get(key)?.etag
      if (
        options.conditions &&
        evaluateConditions(options.conditions, objects.get(key), true) !== 0
      ) {
        throw fail()
      }
      const bytes = new Uint8Array(await new Response(body).arrayBuffer())
      const etag = await digest(bytes)
      // As the proxy, pinned to the object the conditions saw.
      if (options.conditions && objects.get(key)?.etag !== pinned) throw fail()
      objects.set(key, {
        bytes,
        etag,
        uploaded: new Date(),
        httpMetadata: { ...(options.httpMetadata ?? {}) },
        customMetadata: { ...(options.customMetadata ?? {}) },
      })
      return { key, size: bytes.length, etag }
    },
    delete(key, versionId) {
      if (versionId === undefined || versionId === "null") objects.delete(key)
      return Promise.resolve()
    },
    listVersions(options): Promise<WireVersionListing> {
      const page = listKeys([...objects.keys()], { ...options })
      return Promise.resolve({
        versions: page.keys.map((key) => {
          const o = objects.get(key)!
          return {
            key,
            versionId: "null",
            latest: true,
            deleteMarker: false,
            size: o.bytes.length,
            etag: o.etag,
            uploaded: o.uploaded,
          }
        }),
        truncated: page.truncated,
        cursor: page.cursor,
      })
    },
    list(options): Promise<WireListing> {
      const page = listKeys([...objects.keys()], options)
      return Promise.resolve({
        objects: page.keys.map((key) => {
          const o = objects.get(key)!
          return { key, size: o.bytes.length, etag: o.etag, uploaded: o.uploaded }
        }),
        prefixes: page.prefixes,
        truncated: page.truncated,
        cursor: page.cursor,
      })
    },
  }
}
