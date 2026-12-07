// Analytics Engine in the dev runtime (opngw ADR-0140): the write call with the proxy's checks
// and Cloudflare's messages; rows go to state.sqlite's data_points, the proxy's table, so a local
// query can read them. The SQL API is not served.
import type { DatabaseSync } from "node:sqlite"

import { decodeBase64 } from "../base64.js"
import { invalid } from "./state.js"

const blobs = Array.from({ length: 20 }, (_, i) => `blob${i + 1} TEXT NOT NULL DEFAULT ''`)
const doubles = Array.from({ length: 20 }, (_, i) => `double${i + 1} REAL NOT NULL DEFAULT 0`)

/** The proxy's schema (opngw-agent's bindings_rpc/analytics_engine.rs). */
export const ANALYTICS_ENGINE_SCHEMA = [
  `CREATE TABLE IF NOT EXISTS data_points (dataset TEXT NOT NULL, timestamp INTEGER NOT NULL, index1 TEXT NOT NULL DEFAULT '', ${blobs.join(", ")}, ${doubles.join(", ")})`,
  "CREATE INDEX IF NOT EXISTS data_points_time ON data_points (dataset, timestamp)",
  "CREATE INDEX IF NOT EXISTS data_points_index ON data_points (dataset, index1, timestamp)",
]

const MAX_POINTS = 250

interface Point {
  index: string
  blobs: string[]
  doubles: number[]
}

const utf8 = new TextEncoder()
const lossy = new TextDecoder("utf-8", { fatal: false })

function text(value: unknown, what: string): [string, number] {
  if (value === null) return ["", 0]
  if (typeof value === "string") return [value, utf8.encode(value).length]
  if (typeof value === "object" && typeof (value as { base64?: unknown }).base64 === "string") {
    try {
      const bytes = decodeBase64((value as { base64: string }).base64)
      return [lossy.decode(bytes), bytes.length]
    } catch {
      // Answered below.
    }
  }
  throw invalid(`writeDataPoint(): ${what} is a string, {"base64": …} or null`)
}

/** A wire point checked with Cloudflare's limits and messages. */
export function checkPoint(point: unknown): Point {
  if (typeof point !== "object" || point === null || Array.isArray(point)) {
    throw invalid("writeDataPoint(): a data point is an object")
  }
  const list = (key: string): unknown[] => {
    const v = (point as Record<string, unknown>)[key]
    if (v === undefined || v === null) return []
    if (!Array.isArray(v)) throw invalid(`writeDataPoint(): ${key} is an array`)
    return v
  }
  const [b, d, i] = [list("blobs"), list("doubles"), list("indexes")]
  if (d.length > 20) throw invalid("writeDataPoint(): Maximum of 20 doubles supported.")
  if (b.length > 20) throw invalid("writeDataPoint(): Maximum of 20 blobs supported.")
  if (i.length > 1) throw invalid("writeDataPoint(): Maximum of 1 indexes supported.")
  let size = 0
  const texts = b.map((v) => {
    const [t, n] = text(v, "a blob")
    size += n
    return t
  })
  if (size > 16_000) {
    throw invalid("writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes).")
  }
  let index = ""
  if (i.length > 0) {
    const [t, n] = text(i[0], "an index")
    if (n > 96) throw invalid("writeDataPoint(): Size of indexes[0] exceeds 96 bytes).")
    index = t
  }
  for (const v of d) {
    if (typeof v !== "number" || !Number.isFinite(v)) {
      throw invalid("writeDataPoint(): doubles are finite numbers")
    }
  }
  return { index, blobs: texts, doubles: d as number[] }
}

/** Stores the body's points in one transaction, or none when one breaks a limit. */
export function writeDataPoints(
  db: DatabaseSync,
  dataset: string,
  now: number,
  body: Record<string, unknown>,
): void {
  const points = body.data_points
  if (!Array.isArray(points)) throw invalid('the body is {"data_points": [...]}')
  if (points.length < 1 || points.length > MAX_POINTS) {
    throw invalid(`1 to ${MAX_POINTS} data points per request`)
  }
  const checked = points.map(checkPoint)
  for (const sql of ANALYTICS_ENGINE_SCHEMA) db.exec(sql)
  db.exec("BEGIN")
  try {
    for (const p of checked) {
      const columns = ["dataset", "timestamp", "index1"]
      const params: (string | number)[] = [dataset, now, p.index]
      p.blobs.forEach((v, n) => (columns.push(`blob${n + 1}`), params.push(v)))
      p.doubles.forEach((v, n) => (columns.push(`double${n + 1}`), params.push(v)))
      const marks = columns.map(() => "?").join(", ")
      db.prepare(`INSERT INTO data_points (${columns.join(", ")}) VALUES (${marks})`).run(...params)
    }
    db.exec("COMMIT")
  } catch (err) {
    db.exec("ROLLBACK")
    throw err
  }
}
