/**
 * The dev runtime's vector indexes (opngw ADR-0126): vectors in memory, searched exhaustively
 * with the scores, filters and limits of the bindings proxy, which keeps them in PostgreSQL with
 * pgvector. Calls and answers are the bindings RPC's JSON.
 */
import { invalid, RpcFailure } from "./state.js"

const MAX_DIMENSIONS = 1536
const MAX_BATCH = 1000
const MAX_IDS = 1000
const MAX_ID = 64
const MAX_METADATA = 10 << 10
const MAX_TOP_K = 100
const MAX_TOP_K_WITH_DATA = 50
const MAX_FILTER = 2048
const MAX_KEY = 512
const INDEXED_STRING = 64

type Json = null | boolean | number | string | Json[] | { [key: string]: Json }
type Metric = "cosine" | "euclidean" | "dot-product"

interface Stored {
  id: string
  namespace: string | null
  values: number[]
  metadata: Record<string, Json> | null
}

export interface DevVectorIndexOptions {
  /** Fixed dimensions; without, the first write fixes them. */
  dimensions?: number | null
  metric?: string
  /** Properties with a metadata index (what `returnMetadata: "indexed"` returns). */
  metadataIndexes?: Record<string, string>
}

const encoder = new TextEncoder()
const bytes = (text: string) => encoder.encode(text).length
const tooLarge = (message: string) => new RpcFailure(413, "too_large", message)

function values(input: unknown, what: string): number[] {
  if (!Array.isArray(input)) throw invalid(`${what} are a list of numbers`)
  if (input.length === 0 || input.length > MAX_DIMENSIONS)
    throw invalid(`${what}: 1–${MAX_DIMENSIONS} values`)
  // Stored as 32-bit floats, as pgvector does.
  return input.map((v) => {
    if (typeof v !== "number" || !Number.isFinite(v)) throw invalid(`${what} are finite numbers`)
    return Math.fround(v)
  })
}

const validId = (id: unknown): id is string =>
  typeof id === "string" && id.length > 0 && bytes(id) <= MAX_ID

function ids(body: Record<string, unknown>): string[] {
  const list = body.ids
  if (!Array.isArray(list)) throw invalid("ids is a list of ids")
  if (list.length > MAX_IDS) throw tooLarge(`at most ${MAX_IDS} ids per call`)
  return list.map((id) => {
    if (!validId(id)) throw invalid("an id is 1–64 bytes of text")
    return id
  })
}

/** Compares JSON values as PostgreSQL's `jsonb =` does (numbers by value). */
function same(a: Json | undefined, b: Json): boolean {
  return JSON.stringify(a) === JSON.stringify(b)
}

function lookup(metadata: Record<string, Json> | null, path: string[]): Json | undefined {
  let value: Json | undefined = metadata ?? undefined
  for (const part of path) {
    if (value === null || typeof value !== "object" || Array.isArray(value)) return undefined
    value = value[part]
  }
  return value
}

function validKey(key: string): boolean {
  return (
    key.length > 0 &&
    key.length <= MAX_KEY &&
    !key.startsWith("$") &&
    !key.includes('"') &&
    !key.includes("|") &&
    key.split(".").every((p) => p.length > 0)
  )
}

const scalar = (v: unknown) =>
  v === null || typeof v === "string" || typeof v === "number" || typeof v === "boolean"

type Test = (metadata: Record<string, Json> | null) => boolean

/** A filter as a predicate, with the proxy's rules (ADR-0126 §6). */
function compile(filter: Record<string, unknown>): Test {
  const tests: Test[] = []
  for (const [key, condition] of Object.entries(filter)) {
    if (!validKey(key))
      throw invalid(
        `filter key ${JSON.stringify(key)}: 1–512 characters, without " or |, not starting with $`,
      )
    const path = key.split(".")
    const ops: [string, unknown][] =
      condition !== null && typeof condition === "object" && !Array.isArray(condition)
        ? Object.entries(condition)
        : [["$eq", condition]]
    if (ops.length === 0) throw invalid(`filter key ${key}: no operator`)
    const names = ops.map(([k]) => k)
    const equality = names.filter((n) => ["$eq", "$ne", "$in", "$nin"].includes(n)).length
    const lower = names.filter((n) => n === "$gt" || n === "$gte").length
    const upper = names.filter((n) => n === "$lt" || n === "$lte").length
    if (equality + lower + upper !== names.length)
      throw invalid(`filter key ${key}: operators are $eq, $ne, $in, $nin, $lt, $lte, $gt and $gte`)
    if ((equality > 0 && names.length > 1) || lower > 1 || upper > 1)
      throw invalid(
        `filter key ${key}: one of $eq, $ne, $in, $nin, or a lower and/or an upper bound`,
      )
    for (const [op, value] of ops) {
      const isNull = (v: Json | undefined) => v === undefined || v === null
      if (op === "$eq" || op === "$ne") {
        if (!scalar(value))
          throw invalid(`filter key ${key}: ${op} takes a string, number, boolean or null`)
        const eq = (m: Record<string, Json> | null) => {
          const v = lookup(m, path)
          return value === null ? isNull(v) : v !== undefined && same(v, value)
        }
        tests.push(op === "$eq" ? eq : (m) => !eq(m))
      } else if (op === "$in" || op === "$nin") {
        if (!Array.isArray(value) || !value.every(scalar))
          throw invalid(
            `filter key ${key}: ${op} takes a list of strings, numbers, booleans or null`,
          )
        const list = value as Json[]
        const within = (m: Record<string, Json> | null) => {
          const v = lookup(m, path)
          if (isNull(v)) return list.some((x) => x === null)
          return list.some((x) => x !== null && same(v, x))
        }
        tests.push(op === "$in" ? within : (m) => !within(m))
      } else {
        const cmp = (a: number | string, b: number | string): number =>
          typeof a === "number"
            ? a - (b as number)
            : // Byte order, as COLLATE "C".
              Buffer.compare(Buffer.from(a), Buffer.from(b as string))
        const ok = (c: number) =>
          op === "$lt" ? c < 0 : op === "$lte" ? c <= 0 : op === "$gt" ? c > 0 : c >= 0
        if (typeof value === "number") {
          tests.push((m) => {
            const v = lookup(m, path)
            return typeof v === "number" && ok(cmp(v, value))
          })
        } else if (typeof value === "string") {
          tests.push((m) => {
            const v = lookup(m, path)
            return typeof v === "string" && ok(cmp(v, value))
          })
        } else {
          throw invalid(`filter key ${key}: ${op} takes a string or a number`)
        }
      }
    }
  }
  return (m) => tests.every((t) => t(m))
}

/** The indexed properties of `metadata`, strings cut to their first 64 bytes. */
function indexed(metadata: Record<string, Json>, properties: string[]): Record<string, Json> {
  const out: Record<string, Json> = {}
  for (const property of properties) {
    const path = property.split(".")
    let value = lookup(metadata, path)
    if (value === undefined) continue
    if (typeof value === "string" && bytes(value) > INDEXED_STRING) {
      let end = INDEXED_STRING
      const raw = encoder.encode(value)
      // A UTF-8 character boundary: not a continuation byte.
      while (end > 0 && (raw[end]! & 0xc0) === 0x80) end -= 1
      value = new TextDecoder().decode(raw.slice(0, end))
    }
    let target = out
    path.forEach((part, i) => {
      if (i + 1 === path.length) target[part] = value!
      else {
        const next = target[part]
        target =
          next !== null && typeof next === "object" && !Array.isArray(next)
            ? next
            : (target[part] = {})
      }
    })
  }
  return out
}

/** One vector index of the dev runtime. */
export class DevVectorIndex {
  private readonly vectors = new Map<string, Stored>()
  private dimensions: number | null
  private readonly metric: Metric
  private mutation = 0
  private processedAt = 0

  constructor(
    readonly name: string,
    private readonly options: DevVectorIndexOptions = {},
    private readonly now: () => number = () => Date.now(),
  ) {
    this.dimensions = options.dimensions ?? null
    const metric = options.metric ?? "cosine"
    if (metric !== "cosine" && metric !== "euclidean" && metric !== "dot-product")
      throw new Error(`binding ${name}: metric is cosine, euclidean or dot-product`)
    this.metric = metric
  }

  insert(body: Record<string, unknown>): unknown {
    return this.write(body, false)
  }

  upsert(body: Record<string, unknown>): unknown {
    return this.write(body, true)
  }

  query(body: Record<string, unknown>): unknown {
    for (const key of Object.keys(body)) {
      if (
        !["vector", "id", "topK", "namespace", "returnValues", "returnMetadata", "filter"].includes(
          key,
        )
      )
        throw invalid(`unknown field ${key}`)
    }
    const returnValues = body.returnValues ?? false
    if (typeof returnValues !== "boolean") throw invalid("returnValues is true or false")
    const level = body.returnMetadata ?? "none"
    const metadata = level === true ? "all" : level === false ? "none" : (level as string)
    if (!["none", "indexed", "all"].includes(metadata))
      throw invalid("returnMetadata is none, indexed or all")
    const max = returnValues || metadata === "all" ? MAX_TOP_K_WITH_DATA : MAX_TOP_K
    const topK = body.topK ?? 5
    if (!Number.isInteger(topK) || (topK as number) < 1 || (topK as number) > max)
      throw invalid(`topK is 1–${max}`)
    const namespace = body.namespace ?? null
    if (namespace !== null && (typeof namespace !== "string" || bytes(namespace) > MAX_ID))
      throw invalid("namespace is text of at most 64 bytes")
    let test: Test = () => true
    if (body.filter !== undefined && body.filter !== null) {
      const filter = body.filter
      if (typeof filter !== "object" || Array.isArray(filter)) throw invalid("filter is an object")
      if (Object.keys(filter).length === 0 || bytes(JSON.stringify(filter)) >= MAX_FILTER)
        throw invalid("a filter is non-empty and under 2048 bytes")
      test = compile(filter as Record<string, unknown>)
    }
    let query: number[]
    if (body.vector !== undefined && body.id === undefined) {
      query = values(body.vector, "vector")
      if (this.dimensions !== null && query.length !== this.dimensions)
        throw invalid(
          `the index has ${this.dimensions} dimensions, the query vector ${query.length}`,
        )
    } else if (body.id !== undefined && body.vector === undefined) {
      if (!validId(body.id)) throw invalid("id is 1–64 bytes of text")
      const found = this.vectors.get(body.id)
      if (!found) return { count: 0, matches: [] }
      query = found.values
    } else {
      throw invalid("give vector or id")
    }
    const scored = [...this.vectors.values()]
      .filter((v) => (namespace === null || v.namespace === namespace) && test(v.metadata))
      .map((v) => ({ v, distance: this.distance(v.values, query) }))
      .sort((a, b) => a.distance - b.distance)
      .slice(0, topK as number)
    const matches = scored.map(({ v, distance }) => {
      const out: Record<string, unknown> = {
        id: v.id,
        score: this.metric === "cosine" ? 1 - distance : distance,
      }
      if (returnValues) out.values = v.values
      if (v.namespace !== null) out.namespace = v.namespace
      if (metadata === "all" && v.metadata !== null) out.metadata = v.metadata
      if (metadata === "indexed" && v.metadata !== null)
        out.metadata = indexed(v.metadata, Object.keys(this.options.metadataIndexes ?? {}))
      return out
    })
    return { count: matches.length, matches }
  }

  getByIds(body: Record<string, unknown>): unknown {
    const seen = new Set<string>()
    const vectors = ids(body)
      .filter((id) => !seen.has(id) && (seen.add(id), true))
      .map((id) => this.vectors.get(id))
      .filter((v): v is Stored => v !== undefined)
      .map((v) => {
        const out: Record<string, unknown> = { id: v.id, values: v.values }
        if (v.namespace !== null) out.namespace = v.namespace
        if (v.metadata !== null) out.metadata = v.metadata
        return out
      })
    return { vectors }
  }

  deleteByIds(body: Record<string, unknown>): unknown {
    const deleted = ids(body).filter((id) => this.vectors.delete(id))
    return this.mutated([...new Set(deleted)])
  }

  describe(): unknown {
    return {
      dimensions: this.dimensions ?? 0,
      metric: this.metric,
      vectorCount: this.vectors.size,
      processedUpToDatetime: this.processedAt,
      processedUpToMutation: this.mutation,
    }
  }

  private write(body: Record<string, unknown>, upsert: boolean): unknown {
    const list = body.vectors
    if (!Array.isArray(list)) throw invalid("vectors is a list of vectors")
    if (list.length > MAX_BATCH) throw tooLarge(`at most ${MAX_BATCH} vectors per call`)
    const parsed: Stored[] = list.map((raw: unknown, i) => {
      if (raw === null || typeof raw !== "object" || Array.isArray(raw))
        throw invalid(`vectors[${i}]: a vector is an object`)
      const v = raw as Record<string, unknown>
      for (const key of Object.keys(v)) {
        if (!["id", "values", "namespace", "metadata"].includes(key))
          throw invalid(`vectors[${i}]: unknown field ${key}`)
      }
      if (!validId(v.id)) throw invalid(`vectors[${i}]: id is 1–64 bytes of text`)
      const namespace = v.namespace ?? null
      if (namespace !== null && (typeof namespace !== "string" || bytes(namespace) > MAX_ID))
        throw invalid(`vectors[${i}]: namespace is text of at most 64 bytes`)
      const metadata = v.metadata ?? null
      if (metadata !== null) {
        if (typeof metadata !== "object" || Array.isArray(metadata))
          throw invalid(`vectors[${i}]: metadata is an object`)
        if (bytes(JSON.stringify(metadata)) > MAX_METADATA)
          throw invalid(`vectors[${i}]: metadata is at most 10 KiB`)
      }
      return {
        id: v.id,
        namespace,
        values: values(v.values, `vectors[${i}].values`),
        metadata: metadata as Record<string, Json> | null,
      }
    })
    const first = parsed[0]?.values.length
    const other = parsed.find((v) => v.values.length !== first)
    if (other)
      throw invalid(`vector ${other.id} has ${other.values.length} dimensions, the others ${first}`)
    if (first !== undefined && this.dimensions !== null && first !== this.dimensions)
      throw invalid(`the index has ${this.dimensions} dimensions, the vectors ${first}`)
    if (first !== undefined) this.dimensions ??= first
    const done: string[] = []
    for (const v of parsed) {
      if (!upsert && this.vectors.has(v.id)) continue
      if (!done.includes(v.id)) done.push(v.id)
      this.vectors.set(v.id, v)
    }
    return this.mutated(done)
  }

  private mutated(ids: string[]): unknown {
    this.mutation += 1
    this.processedAt = this.now()
    return { mutationId: String(this.mutation), count: ids.length, ids }
  }

  private distance(a: number[], b: number[]): number {
    let dot = 0
    let na = 0
    let nb = 0
    let l2 = 0
    for (let i = 0; i < a.length; i += 1) {
      const x = a[i]!
      const y = b[i]!
      dot += x * y
      na += x * x
      nb += y * y
      l2 += (x - y) * (x - y)
    }
    if (this.metric === "euclidean") return Math.sqrt(l2)
    if (this.metric === "dot-product") return -dot
    // pgvector answers NaN for a zero vector; it sorts last.
    const denominator = Math.sqrt(na) * Math.sqrt(nb)
    return denominator === 0 ? Number.POSITIVE_INFINITY : 1 - dot / denominator
  }
}
