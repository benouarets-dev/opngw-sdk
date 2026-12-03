import type { BucketBackend, BucketListOptions } from "./bucket.js"
import { InvalidRequestError } from "./errors.js"
import type { WireListing } from "./transport.js"

interface Stored {
  bytes: Uint8Array
  etag: string
  uploaded: Date
  contentType: string | undefined
  customMetadata: Record<string, string>
}

async function digest(bytes: Uint8Array): Promise<string> {
  const hash = await crypto.subtle.digest("SHA-256", bytes as Uint8Array<ArrayBuffer>)
  return Array.from(new Uint8Array(hash).subarray(0, 16), (b) =>
    b.toString(16).padStart(2, "0"),
  ).join("")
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
    get(key, options) {
      const found = objects.get(key)
      if (!found) return Promise.resolve(null)
      let bytes = found.bytes
      let range: { offset: number; length: number } | undefined
      if (options.range) {
        const r = parseRange(options.range, found.bytes.length)
        if (!r)
          throw new InvalidRequestError("invalid", `unsatisfiable range ${options.range}`, 416)
        bytes = found.bytes.subarray(r.start, r.end + 1)
        range = { offset: r.start, length: bytes.length }
      }
      const copy = bytes.slice()
      return Promise.resolve({
        object: {
          key,
          size: found.bytes.length,
          etag: found.etag,
          uploaded: found.uploaded,
          contentType: found.contentType,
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
      })
    },
    async put(key, body, options) {
      const bytes = new Uint8Array(await new Response(body).arrayBuffer())
      const etag = await digest(bytes)
      objects.set(key, {
        bytes,
        etag,
        uploaded: new Date(),
        contentType: options.contentType,
        customMetadata: { ...(options.customMetadata ?? {}) },
      })
      return { key, size: bytes.length, etag }
    },
    delete(key) {
      objects.delete(key)
      return Promise.resolve()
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
