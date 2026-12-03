import { decodeBase64, encodeBase64 } from "./base64.js"

/** A value as the SQLite query API carries it in JSON (ADR-0064). */
export type WireValue = null | number | string | { blob: string }

/** Values that can be bound to a SQLite statement. */
export type SqliteBindValue =
  null | undefined | number | bigint | string | boolean | Uint8Array | ArrayBuffer

/** Values a SQLite result carries: blobs are `Uint8Array`. */
export type SqliteValue = null | number | string | Uint8Array

/** A bigint outside the safe integer range, written as a bare JSON number by {@link toJson}. */
export class WireBigInt {
  constructor(readonly value: bigint) {}
}

export function encodeValue(value: SqliteBindValue): WireValue | WireBigInt {
  if (value === null || value === undefined) return null
  switch (typeof value) {
    case "number":
      if (!Number.isFinite(value)) throw new TypeError(`cannot bind ${String(value)}`)
      return value
    case "string":
      return value
    case "boolean":
      return value ? 1 : 0
    case "bigint":
      return value >= BigInt(Number.MIN_SAFE_INTEGER) && value <= BigInt(Number.MAX_SAFE_INTEGER)
        ? Number(value)
        : new WireBigInt(value)
  }
  if (value instanceof Uint8Array) return { blob: encodeBase64(value) }
  if (value instanceof ArrayBuffer) return { blob: encodeBase64(new Uint8Array(value)) }
  throw new TypeError(`cannot bind a value of type ${Object.prototype.toString.call(value)}`)
}

export function decodeValue(value: unknown): SqliteValue {
  if (value === null || typeof value === "number" || typeof value === "string") return value
  if (typeof value === "boolean") return value ? 1 : 0
  if (typeof value === "object" && "blob" in value && typeof value.blob === "string") {
    return decodeBase64(value.blob)
  }
  throw new TypeError(`unexpected value in a SQLite result: ${JSON.stringify(value)}`)
}

const BIGINT_MARK = "\u0000opngw-bigint:"

/** `JSON.stringify` that writes 64-bit integers as exact JSON numbers. */
export function toJson(body: unknown): string {
  const text = JSON.stringify(body, (_key, value: unknown) =>
    value instanceof WireBigInt ? BIGINT_MARK + value.value.toString() : value,
  )
  return text.includes(BIGINT_MARK) ? text.replace(/"\\u0000opngw-bigint:(-?\d+)"/g, "$1") : text
}
