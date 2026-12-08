import { ConfigurationError } from "./errors.js"

/**
 * One component of the environment's private network (opngw ADR-0162 §1), as the runner names it
 * in `OPNGW_COMPONENTS`. The names resolve only inside that network, never from a browser.
 */
export interface ComponentInfo {
  /** Host name inside the private network, e.g. `api`. */
  readonly host: string
  /** Port the component listens on. */
  readonly port: number
  /** `http`, `http2`, `grpc` or `tcp`. */
  readonly protocol: string
  /** Base URL (`http://api:8080`, `https://api:8080` with TLS); absent for `tcp`. */
  readonly url?: string
  /**
   * `true` when the component serves mTLS (`components.<c>.mtls`, opngw ADR-0162 §3): call it
   * with `mtlsAgent` or `mtlsClientOptions`.
   */
  readonly tls: boolean
  /** `host:port`, e.g. the target of a gRPC channel. */
  readonly address: string
}

const VARIABLE = "OPNGW_COMPONENTS"

function invalid(message: string): ConfigurationError {
  return new ConfigurationError("invalid", `${VARIABLE}: ${message}`)
}

/**
 * Parses `OPNGW_COMPONENTS`: `{"version": 1, "components": {"<name>": {"host", "port",
 * "protocol", "url", "tls"}}}`. Missing or empty text means no components; unknown fields are ignored.
 * Throws a {@link ConfigurationError} on malformed JSON or a version newer than 1.
 */
export function parseComponents(text?: string): Record<string, ComponentInfo> {
  if (text === undefined || text.trim() === "") return {}
  let parsed: unknown
  try {
    parsed = JSON.parse(text)
  } catch {
    throw invalid("not valid JSON")
  }
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    throw invalid("must be a JSON object")
  }
  const doc = parsed as { version?: unknown; components?: unknown }
  if (doc.version !== undefined) {
    if (typeof doc.version !== "number" || !Number.isInteger(doc.version)) {
      throw invalid("version must be an integer")
    }
    if (doc.version > 1) {
      throw invalid(`version ${doc.version} is newer than this SDK understands (1)`)
    }
  }
  if (doc.components === undefined || doc.components === null) return {}
  if (typeof doc.components !== "object" || Array.isArray(doc.components)) {
    throw invalid("components must be a JSON object")
  }
  const out: Record<string, ComponentInfo> = {}
  for (const [name, value] of Object.entries(doc.components as Record<string, unknown>)) {
    if (typeof value !== "object" || value === null || Array.isArray(value)) {
      throw invalid(`component ${name} is not an object`)
    }
    const { host, port, protocol, url, tls } = value as Record<string, unknown>
    if (typeof host !== "string" || host === "") throw invalid(`component ${name} has no host`)
    if (typeof port !== "number" || !Number.isInteger(port) || port < 1 || port > 65535) {
      throw invalid(`component ${name} has no valid port`)
    }
    if (typeof protocol !== "string" || protocol === "") {
      throw invalid(`component ${name} has no protocol`)
    }
    if (url !== undefined && url !== null && typeof url !== "string") {
      throw invalid(`component ${name} has a url that is not a string`)
    }
    if (tls !== undefined && tls !== null && typeof tls !== "boolean") {
      throw invalid(`component ${name} has a tls that is not a boolean`)
    }
    out[name] = {
      host,
      port,
      protocol,
      ...(typeof url === "string" && url !== "" ? { url } : {}),
      tls: tls === true,
      address: `${host}:${port}`,
    }
  }
  return out
}

function processVars(): Record<string, unknown> {
  const proc = (globalThis as { process?: { env?: Record<string, unknown> } }).process
  return proc?.env ?? {}
}

/** The components the runner names in `OPNGW_COMPONENTS` (`process.env`; none where it is unset). */
export function components(): Record<string, ComponentInfo> {
  const text = processVars()[VARIABLE]
  return parseComponents(typeof text === "string" ? text : undefined)
}

/** The component of that name from `OPNGW_COMPONENTS`; throws a {@link ConfigurationError} if unknown. */
export function component(name: string): ComponentInfo {
  const all = components()
  const found = Object.hasOwn(all, name) ? all[name] : undefined
  if (found === undefined) {
    const names = Object.keys(all).sort()
    throw new ConfigurationError(
      "component_not_found",
      `${VARIABLE}: no component ${name}` +
        (names.length > 0
          ? ` (components: ${names.join(", ")})`
          : " (OPNGW_COMPONENTS is not set)"),
    )
  }
  return found
}
