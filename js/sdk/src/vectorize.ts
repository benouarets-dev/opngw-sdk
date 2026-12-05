/**
 * Vector indexes (opngw ADR-0126), shaped exactly like Cloudflare's `Vectorize` binding:
 * `describe`, `query`, `queryById`, `insert`, `upsert`, `deleteByIds` and `getByIds`. The index
 * lives in a PostgreSQL resource of the application (pgvector); the runner's bindings proxy runs
 * the calls. Mutations are synchronous on opngw: a mutation is visible to the next query.
 */
import { InvalidRequestError, TooLargeError } from "./errors.js"

/** Most dimensions of an index. */
export const VECTORIZE_MAX_DIMENSIONS = 1536
/** Most vectors per `insert` or `upsert`. */
export const VECTORIZE_MAX_BATCH = 1000
/** Most ids per `getByIds` or `deleteByIds`. */
export const VECTORIZE_MAX_IDS = 1000
/** Longest id and namespace in bytes. */
export const VECTORIZE_MAX_ID = 64
/** Largest metadata of one vector (compact JSON, bytes). */
export const VECTORIZE_MAX_METADATA = 10 << 10
/** Most matches; with `returnValues` or `returnMetadata: "all"` at most 50. */
export const VECTORIZE_MAX_TOP_K = 100
export const VECTORIZE_MAX_TOP_K_WITH_DATA = 50

export type VectorizeDistanceMetric = "euclidean" | "cosine" | "dot-product"
export type VectorizeMetadataRetrievalLevel = "all" | "indexed" | "none"
export type VectorizeVectorMetadataValue = string | number | boolean | string[]
export type VectorizeVectorMetadata =
  VectorizeVectorMetadataValue | Record<string, VectorizeVectorMetadataValue>
type VectorFloatArray = Float32Array | Float64Array

/** A scalar a filter compares with. */
type VectorizeFilterValue = string | number | boolean | null

/**
 * A metadata filter: keys are property paths (`a.b` for nested values), combined with AND; a
 * plain value means `$eq`. Cloudflare's operators: `$eq`, `$ne`, `$in`, `$nin`, `$lt`, `$lte`,
 * `$gt`, `$gte`.
 */
export type VectorizeMetadataFilter = Record<
  string,
  | VectorizeFilterValue
  | {
      $eq?: VectorizeFilterValue
      $ne?: VectorizeFilterValue
      $in?: VectorizeFilterValue[]
      $nin?: VectorizeFilterValue[]
      $lt?: string | number
      $lte?: string | number
      $gt?: string | number
      $gte?: string | number
    }
>

export interface VectorizeQueryOptions {
  /** 1–100, default 5; at most 50 with `returnValues` or `returnMetadata: "all"`. */
  topK?: number
  namespace?: string
  returnValues?: boolean
  returnMetadata?: boolean | VectorizeMetadataRetrievalLevel
  filter?: VectorizeMetadataFilter
}

export interface VectorizeVector {
  /** 1–64 bytes, unique within the index. */
  id: string
  values: VectorFloatArray | number[]
  namespace?: string
  metadata?: Record<string, VectorizeVectorMetadata>
}

export type VectorizeMatch = Pick<Partial<VectorizeVector>, "values"> &
  Omit<VectorizeVector, "values"> & {
    score: number
  }

export interface VectorizeMatches {
  matches: VectorizeMatch[]
  count: number
}

/** Cloudflare's mutation result, plus what opngw knows at once: the ids processed. */
export interface VectorizeAsyncMutation {
  /** The index's mutation counter after this mutation, as text. */
  mutationId: string
  /** opngw: the ids inserted, replaced or deleted. */
  ids?: string[]
  /** opngw: their number. */
  count?: number
}

export interface VectorizeIndexInfo {
  vectorCount: number
  dimensions: number
  /** Unix milliseconds of the last mutation. */
  processedUpToDatetime: number
  processedUpToMutation: number
  /** opngw: the index's metric. */
  metric?: VectorizeDistanceMetric
}

/** The calls behind an index: the bindings RPC, or the dev runtime. Bodies are the RPC's JSON. */
export interface VectorizeBackend {
  /** `POST /v1/vectorize/{name}/{op}`. */
  call(
    op: "insert" | "upsert" | "query" | "get_by_ids" | "delete_by_ids",
    body: Record<string, unknown>,
  ): Promise<unknown>
  /** `GET /v1/vectorize/{name}`. */
  describe(): Promise<unknown>
}

const encoder = new TextEncoder()
const bytes = (text: string) => encoder.encode(text).length

function invalid(name: string, message: string): InvalidRequestError {
  return new InvalidRequestError("invalid", `vectorize ${name}: ${message}`)
}

/** A vector's values as numbers: 1–1536 finite numbers. */
function values(name: string, input: unknown, what: string): number[] {
  const list =
    input instanceof Float32Array || input instanceof Float64Array
      ? Array.from(input)
      : Array.isArray(input)
        ? (input as unknown[])
        : undefined
  if (!list) throw invalid(name, `${what} are a list of numbers`)
  if (list.length === 0 || list.length > VECTORIZE_MAX_DIMENSIONS)
    throw invalid(name, `${what}: 1–${VECTORIZE_MAX_DIMENSIONS} values`)
  for (const v of list) {
    if (typeof v !== "number" || !Number.isFinite(v))
      throw invalid(name, `${what} are finite numbers`)
  }
  return list as number[]
}

function checkId(name: string, id: unknown): string {
  if (typeof id !== "string" || id.length === 0 || bytes(id) > VECTORIZE_MAX_ID)
    throw invalid(name, "an id is 1–64 bytes of text")
  return id
}

function wireVector(name: string, v: VectorizeVector, i: number): Record<string, unknown> {
  if (typeof v !== "object" || v === null) throw invalid(name, `vectors[${i}] is an object`)
  const out: Record<string, unknown> = {
    id: checkId(name, v.id),
    values: values(name, v.values, `vectors[${i}].values`),
  }
  if (v.namespace !== undefined && v.namespace !== null) {
    if (typeof v.namespace !== "string" || bytes(v.namespace) > VECTORIZE_MAX_ID)
      throw invalid(name, `vectors[${i}].namespace is text of at most 64 bytes`)
    out.namespace = v.namespace
  }
  if (v.metadata !== undefined && v.metadata !== null) {
    if (typeof v.metadata !== "object" || Array.isArray(v.metadata))
      throw invalid(name, `vectors[${i}].metadata is an object`)
    if (bytes(JSON.stringify(v.metadata)) > VECTORIZE_MAX_METADATA)
      throw invalid(name, `vectors[${i}].metadata is at most 10 KiB`)
    out.metadata = v.metadata
  }
  return out
}

function checkIds(name: string, ids: string[]): string[] {
  if (!Array.isArray(ids)) throw invalid(name, "ids is a list of ids")
  if (ids.length > VECTORIZE_MAX_IDS)
    throw new TooLargeError("too_large", `vectorize ${name}: at most ${VECTORIZE_MAX_IDS} ids`)
  return ids.map((id) => checkId(name, id))
}

function wireOptions(name: string, options: VectorizeQueryOptions = {}): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  const data =
    options.returnValues === true ||
    options.returnMetadata === true ||
    options.returnMetadata === "all"
  const max = data ? VECTORIZE_MAX_TOP_K_WITH_DATA : VECTORIZE_MAX_TOP_K
  if (options.topK !== undefined) {
    if (!Number.isInteger(options.topK) || options.topK < 1 || options.topK > max)
      throw invalid(
        name,
        `topK is 1–${max}${data ? " with returnValues or returnMetadata: all" : ""}`,
      )
    out.topK = options.topK
  }
  if (options.namespace !== undefined) {
    if (typeof options.namespace !== "string" || bytes(options.namespace) > VECTORIZE_MAX_ID)
      throw invalid(name, "namespace is text of at most 64 bytes")
    out.namespace = options.namespace
  }
  if (options.returnValues !== undefined) out.returnValues = options.returnValues
  if (options.returnMetadata !== undefined) out.returnMetadata = options.returnMetadata
  if (options.filter !== undefined) {
    const compact = JSON.stringify(options.filter)
    if (Object.keys(options.filter).length === 0 || bytes(compact) >= 2048)
      throw invalid(name, "a filter is non-empty and under 2048 bytes")
    out.filter = options.filter
  }
  return out
}

interface WireVector {
  id: string
  values?: number[]
  namespace?: string
  metadata?: Record<string, VectorizeVectorMetadata>
  score?: number
}

function vector(v: WireVector): VectorizeVector {
  const out: VectorizeVector = { id: v.id, values: v.values ?? [] }
  if (v.namespace !== undefined && v.namespace !== null) out.namespace = v.namespace
  if (v.metadata !== undefined && v.metadata !== null) out.metadata = v.metadata
  return out
}

function matches(answer: unknown): VectorizeMatches {
  const wire = answer as { count?: number; matches?: WireVector[] }
  const list = (wire.matches ?? []).map((m) => {
    const out: VectorizeMatch = { id: m.id, score: m.score ?? 0 }
    if (m.values !== undefined) out.values = m.values
    if (m.namespace !== undefined && m.namespace !== null) out.namespace = m.namespace
    if (m.metadata !== undefined && m.metadata !== null) out.metadata = m.metadata
    return out
  })
  return { matches: list, count: wire.count ?? list.length }
}

function mutation(answer: unknown): VectorizeAsyncMutation {
  const wire = answer as { mutationId?: string; ids?: string[]; count?: number }
  return { mutationId: wire.mutationId ?? "", ids: wire.ids ?? [], count: wire.count ?? 0 }
}

/** A vector index binding, `env.VECTORIZE` in Cloudflare's words. */
export class VectorizeIndex {
  readonly kind = "vectorize" as const

  constructor(
    readonly name: string,
    private readonly backend: VectorizeBackend,
  ) {}

  /** Dimensions, vector count and the last mutation (Cloudflare's `VectorizeIndexInfo`). */
  async describe(): Promise<VectorizeIndexInfo> {
    const wire = (await this.backend.describe()) as Partial<VectorizeIndexInfo>
    return {
      vectorCount: wire.vectorCount ?? 0,
      dimensions: wire.dimensions ?? 0,
      processedUpToDatetime: wire.processedUpToDatetime ?? 0,
      processedUpToMutation: wire.processedUpToMutation ?? 0,
      ...(wire.metric ? { metric: wire.metric } : {}),
    }
  }

  /** The `topK` nearest vectors to `vector`, best first (scores as Vectorize's for the metric). */
  async query(
    vector: VectorFloatArray | number[],
    options?: VectorizeQueryOptions,
  ): Promise<VectorizeMatches> {
    const body = {
      vector: values(this.name, vector, "the query's values"),
      ...wireOptions(this.name, options),
    }
    return matches(await this.backend.call("query", body))
  }

  /** The nearest vectors to the stored vector `vectorId`; none when it does not exist. */
  async queryById(vectorId: string, options?: VectorizeQueryOptions): Promise<VectorizeMatches> {
    const body = { id: checkId(this.name, vectorId), ...wireOptions(this.name, options) }
    return matches(await this.backend.call("query", body))
  }

  /** Inserts vectors; an id that exists keeps its vector. */
  insert(vectors: VectorizeVector[]): Promise<VectorizeAsyncMutation> {
    return this.write("insert", vectors)
  }

  /** Inserts vectors or replaces existing ones in full (values, namespace and metadata). */
  upsert(vectors: VectorizeVector[]): Promise<VectorizeAsyncMutation> {
    return this.write("upsert", vectors)
  }

  async deleteByIds(ids: string[]): Promise<VectorizeAsyncMutation> {
    return mutation(await this.backend.call("delete_by_ids", { ids: checkIds(this.name, ids) }))
  }

  /** The vectors with these ids, with values, namespace and metadata; unknown ids are left out. */
  async getByIds(ids: string[]): Promise<VectorizeVector[]> {
    const answer = (await this.backend.call("get_by_ids", { ids: checkIds(this.name, ids) })) as {
      vectors?: WireVector[]
    }
    return (answer.vectors ?? []).map(vector)
  }

  private async write(
    op: "insert" | "upsert",
    vectors: VectorizeVector[],
  ): Promise<VectorizeAsyncMutation> {
    if (!Array.isArray(vectors)) throw invalid(this.name, "vectors is a list of vectors")
    if (vectors.length > VECTORIZE_MAX_BATCH)
      throw new TooLargeError(
        "too_large",
        `vectorize ${this.name}: at most ${VECTORIZE_MAX_BATCH} vectors per call`,
      )
    const body = { vectors: vectors.map((v, i) => wireVector(this.name, v, i)) }
    return mutation(await this.backend.call(op, body))
  }
}
