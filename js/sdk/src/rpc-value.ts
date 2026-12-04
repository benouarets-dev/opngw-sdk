/**
 * The values of Durable Object RPC and storage across languages (opngw ADR-0121 §4): JSON with
 * tagged values, a subset of structured clone every SDK can represent.
 *
 * | value                                  | wire                                     |
 * | -------------------------------------- | ---------------------------------------- |
 * | JSON's own values                      | themselves                               |
 * | `bigint`                               | `{"$opngw": "bigint", "v": "<decimal>"}` |
 * | `Uint8Array`, `ArrayBuffer`, views     | `{"$opngw": "bytes", "v": "<base64>"}`   |
 * | `Date`                                 | `{"$opngw": "date", "v": <unix ms>}`     |
 * | `undefined`                            | `{"$opngw": "undefined"}`                |
 * | `Map`, `Set`                           | `{"$opngw": "map", "v": [[k, v], …]}`, `{"$opngw": "set", "v": […]}` |
 * | `Error`                                | `{"$opngw": "error", "name", "message"}` |
 * | an object with a `$opngw` key          | `{"$opngw": "object", "v": {…}}`         |
 *
 * Functions, symbols, stubs, `RpcTarget`s, streams and instances of other classes are refused
 * with `unsupported_value` before sending.
 */
import { decodeBase64, encodeBase64 } from "./base64.js"
import { UnsupportedError } from "./errors.js"

const TAG = "$opngw"

/** A JSON value as it travels. */
export type WireValue =
  null | boolean | number | string | WireValue[] | { [key: string]: WireValue }

function unsupported(message: string): UnsupportedError {
  return new UnsupportedError("unsupported_value", `${message} (opngw ADR-0121 §4)`)
}

function isPlainObject(value: object): boolean {
  const proto = Object.getPrototypeOf(value) as unknown
  return proto === Object.prototype || proto === null
}

/** Turns a value into the tagged JSON of ADR-0121 §4. */
export function encodeValue(value: unknown, depth = 0): WireValue {
  if (depth > 256) throw unsupported("the value nests deeper than 256 levels")
  switch (typeof value) {
    case "undefined":
      return { [TAG]: "undefined" }
    case "boolean":
    case "string":
      return value
    case "number":
      if (!Number.isFinite(value)) throw unsupported("NaN and infinities have no JSON form")
      return value
    case "bigint":
      return { [TAG]: "bigint", v: value.toString() }
    case "function":
    case "symbol":
      throw unsupported(`a ${typeof value} cannot be sent`)
  }
  if (value === null) return null
  const object = value as object
  if (object instanceof Uint8Array) return { [TAG]: "bytes", v: encodeBase64(object) }
  if (object instanceof ArrayBuffer)
    return { [TAG]: "bytes", v: encodeBase64(new Uint8Array(object)) }
  if (ArrayBuffer.isView(object)) {
    return {
      [TAG]: "bytes",
      v: encodeBase64(new Uint8Array(object.buffer, object.byteOffset, object.byteLength)),
    }
  }
  if (object instanceof Date) return { [TAG]: "date", v: object.getTime() }
  if (object instanceof Map) {
    const entries: WireValue[] = []
    for (const [k, v] of object as Map<unknown, unknown>)
      entries.push([encodeValue(k, depth + 1), encodeValue(v, depth + 1)])
    return { [TAG]: "map", v: entries }
  }
  if (object instanceof Set) {
    const items: WireValue[] = []
    for (const v of object as Set<unknown>) items.push(encodeValue(v, depth + 1))
    return { [TAG]: "set", v: items }
  }
  if (object instanceof Error) return { [TAG]: "error", name: object.name, message: object.message }
  if (Array.isArray(object)) {
    const items: WireValue[] = []
    for (let i = 0; i < object.length; i++) items.push(encodeValue(object[i], depth + 1))
    return items
  }
  if (!isPlainObject(object)) {
    const name = (object as { constructor?: { name?: string } }).constructor?.name ?? "object"
    throw unsupported(`an instance of ${name} cannot be sent`)
  }
  const out: Record<string, WireValue> = {}
  for (const [k, v] of Object.entries(object)) out[k] = encodeValue(v, depth + 1)
  return Object.hasOwn(object, TAG) ? { [TAG]: "object", v: out } : out
}

/** Reads the tagged JSON of ADR-0121 §4 back into a value. */
export function decodeValue(wire: unknown): unknown {
  if (wire === null || typeof wire !== "object") return wire
  if (Array.isArray(wire)) return wire.map((v) => decodeValue(v))
  const object = wire as Record<string, unknown>
  if (!Object.hasOwn(object, TAG)) {
    const out: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(object)) out[k] = decodeValue(v)
    return out
  }
  const tag = object[TAG]
  const v = object.v
  switch (tag) {
    case "bigint":
      if (typeof v !== "string" || !/^-?\d+$/.test(v)) throw unsupported(`bigint ${String(v)}`)
      return BigInt(v)
    case "bytes":
      if (typeof v !== "string") throw unsupported("bytes without base64 text")
      return decodeBase64(v)
    case "date":
      if (typeof v !== "number") throw unsupported("date without a number")
      return new Date(v)
    case "undefined":
      return undefined
    case "map": {
      if (!Array.isArray(v)) throw unsupported("map without entries")
      const map = new Map<unknown, unknown>()
      for (const pair of v as unknown[]) {
        if (!Array.isArray(pair) || pair.length !== 2)
          throw unsupported("a map entry is not a pair")
        map.set(decodeValue(pair[0]), decodeValue(pair[1]))
      }
      return map
    }
    case "set": {
      if (!Array.isArray(v)) throw unsupported("set without items")
      return new Set((v as unknown[]).map((x) => decodeValue(x)))
    }
    case "error": {
      const error = new Error(typeof object.message === "string" ? object.message : "")
      error.name = typeof object.name === "string" ? object.name : "Error"
      return error
    }
    case "object": {
      if (v === null || typeof v !== "object" || Array.isArray(v)) {
        throw unsupported("object tag without an object")
      }
      const out: Record<string, unknown> = {}
      for (const [k, x] of Object.entries(v)) out[k] = decodeValue(x)
      return out
    }
  }
  throw unsupported(`unknown tag ${JSON.stringify(tag)}`)
}
