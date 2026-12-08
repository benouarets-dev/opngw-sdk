/**
 * Caller tokens between the components of an application (opngw ADR-0162, addendum 2026-12-08).
 *
 * A component signs a short-lived token for one target with the key of its identity
 * (`OPNGW_IDENTITY_DIR`), and the target verifies it against the installation root and its
 * `OPNGW_CALLERS`:
 *
 * ```ts
 * await fetch(`${component("pay").url}/charge`, {
 *   headers: { authorization: callerAuthorization(callerToken("pay")) },
 * })
 * // in pay:
 * const caller = verifyCaller(parseCallerAuthorization(req.headers.authorization) ?? "")
 * ```
 *
 * Node.js only (files and `node:crypto`), loaded lazily so the SDK still runs in isolates.
 */
import { decodeBase64, encodeBase64 } from "./base64.js"
import type { ConnectionOptions, Server, TlsOptions, TLSSocket } from "node:tls"
import type { Agent as HttpsAgent } from "node:https"
import { ConfigurationError, RejectedError } from "./errors.js"
import {
  type MtlsMode,
  clientTlsOptions,
  httpsAgent,
  identityMtlsMode,
  identityPeerCaller,
  secureServer,
  serverTlsOptions,
} from "./mtls.js"

/** The `Authorization` scheme of a caller token on HTTP: `Authorization: Opngw-Identity <token>`. */
export const CALLER_AUTHORIZATION_SCHEME = "Opngw-Identity"
/** The gRPC metadata key of a caller token. */
export const CALLER_METADATA_KEY = "opngw-identity"

const DEFAULT_DIR = "/etc/opngw-identity"
const CALLERS = "OPNGW_CALLERS"
const PREFIX = "spiffe://opngw/component/"
const WORKLOAD_CA = "opngw workload CA"
const LIFETIME = 300
const SKEW = 60
const REPLAY_CAPACITY = 100_000

/** A component that called with a verified token, named by its SPIFFE ID. */
export interface Caller {
  /** `spiffe://opngw/component/<application>/<environment>/<component>`. */
  readonly id: string
  /** The application's id. */
  readonly application: string
  /** The environment's name. */
  readonly environment: string
  /** The component's name. */
  readonly component: string
  /**
   * `true` for one of the tenant's gateways, as {@link CallerIdentity.peerCaller} returns it:
   * `id` is `spiffe://opngw/gateway/<node>` or `spiffe://opngw/edge/<node>`, and `application`,
   * `environment` and `component` are empty. Absent for components.
   */
  readonly isGateway?: boolean
}

/** Options of a {@link CallerIdentity}; every field defaults to the process environment. */
export interface CallerIdentityOptions {
  /** Holds `tls.crt`, `tls.key` and `ca.pem`; default `OPNGW_IDENTITY_DIR`, else `/etc/opngw-identity`. */
  readonly dir?: string
  /** The clock; default `() => new Date()`. */
  readonly now?: () => Date
  /** `OPNGW_CALLERS`, `OPNGW_APPLICATION`, `OPNGW_ENVIRONMENT`; default `process.env`. */
  readonly env?: Readonly<Record<string, string | undefined>>
}

type Crypto = typeof import("node:crypto")
type Fs = typeof import("node:fs")
/** @internal */
export type X509 = import("node:crypto").X509Certificate
/** @internal */
export type KeyObject = import("node:crypto").KeyObject

/** @internal */
export function builtin<T>(name: string): T {
  const proc = (globalThis as { process?: { getBuiltinModule?: (id: string) => unknown } }).process
  const mod = proc?.getBuiltinModule?.(name)
  if (mod === undefined) {
    throw new ConfigurationError("unsupported", `caller tokens need Node.js (${name})`)
  }
  return mod as T
}

/** @internal */
export function processEnv(): Record<string, string | undefined> {
  const proc = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process
  return proc?.env ?? {}
}

function refused(reason: string): RejectedError {
  return new RejectedError("unauthorized", `caller token: ${reason}`)
}

function unavailable(message: string): ConfigurationError {
  return new ConfigurationError("identity_unavailable", `identity: ${message}`)
}

function invalid(message: string): ConfigurationError {
  return new ConfigurationError("invalid", message)
}

function parseComponentId(id: string): Caller | undefined {
  if (!id.startsWith(PREFIX)) return undefined
  const parts = id.slice(PREFIX.length).split("/")
  if (parts.length !== 3 || parts.some((p) => p === "")) return undefined
  const [application, environment, component] = parts as [string, string, string]
  return { id, application, environment, component }
}

/** The `Authorization` header value for a caller token. */
export function callerAuthorization(token: string): string {
  return `${CALLER_AUTHORIZATION_SCHEME} ${token}`
}

/** The token of an `Opngw-Identity <token>` `Authorization` value (scheme in any case); else `undefined`. */
export function parseCallerAuthorization(value: string | null | undefined): string | undefined {
  if (typeof value !== "string") return undefined
  const match = /^\s*(\S+)[ \t]+(\S+)\s*$/.exec(value)
  if (match === null || match[1]!.toLowerCase() !== CALLER_AUTHORIZATION_SCHEME.toLowerCase()) {
    return undefined
  }
  return match[2]
}

/**
 * Parses `OPNGW_CALLERS`: `{"version": 1, "callers": ["spiffe://…/", …]}`. A pattern ending in
 * `/` matches every ID it prefixes, any other pattern one ID. Missing or empty text is
 * `undefined` (no callers); malformed JSON and a version newer than 1 throw a
 * {@link ConfigurationError} with the code `invalid`.
 */
export function parseCallers(text: string | undefined): string[] | undefined {
  if (text === undefined || text.trim() === "") return undefined
  let doc: unknown
  try {
    doc = JSON.parse(text)
  } catch {
    throw invalid(`${CALLERS}: not a valid JSON object`)
  }
  if (typeof doc !== "object" || doc === null || Array.isArray(doc)) {
    throw invalid(`${CALLERS}: not a valid JSON object`)
  }
  const { version, callers } = doc as { version?: unknown; callers?: unknown }
  if (version !== undefined && version !== null) {
    if (typeof version !== "number" || !Number.isInteger(version)) {
      throw invalid(`${CALLERS}: version must be an integer`)
    }
    if (version > 1) {
      throw invalid(`${CALLERS}: version ${version} is newer than this SDK understands (1)`)
    }
  }
  if (callers === undefined || callers === null) return []
  if (!Array.isArray(callers) || callers.some((c) => typeof c !== "string")) {
    throw invalid(`${CALLERS}: callers must be an array of strings`)
  }
  return callers as string[]
}

/** @internal */
export function allowed(patterns: readonly string[], id: string): boolean {
  return patterns.some((p) => p === id || (p.endsWith("/") && id.startsWith(p)))
}

function b64url(bytes: Uint8Array): string {
  return encodeBase64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "")
}

function fromB64url(text: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]*$/.test(text)) throw new TypeError("invalid base64url")
  return decodeBase64(text.replace(/-/g, "+").replace(/_/g, "/"))
}

function jsonSegment(text: string): Record<string, unknown> {
  const value: unknown = JSON.parse(new TextDecoder().decode(fromB64url(text)))
  if (typeof value !== "object" || value === null || Array.isArray(value)) {
    throw new TypeError("not an object")
  }
  return value as Record<string, unknown>
}

/** @internal */
export function pemBlocks(text: string, label: string): Uint8Array[] {
  const out: Uint8Array[] = []
  const re = new RegExp(`-----BEGIN ${label}-----([^-]+)-----END ${label}-----`, "g")
  for (const m of text.matchAll(re)) out.push(decodeBase64(m[1]!))
  return out
}

/** @internal */
export function commonName(cert: X509): string | undefined {
  for (const line of cert.subject.split("\n")) {
    if (line.startsWith("CN=")) return line.slice(3)
  }
  return undefined
}

/** @internal */
export function componentOf(cert: X509): Caller | undefined {
  const found: Caller[] = []
  for (const entry of (cert.subjectAltName ?? "").split(", ")) {
    if (!entry.startsWith("URI:")) continue
    const uri = entry.slice(4)
    const c = parseComponentId(uri)
    if (c !== undefined) found.push(c)
    else if (uri.startsWith(PREFIX)) return undefined
  }
  return found.length === 1 ? found[0] : undefined
}

/** @internal */
export function validAt(cert: X509, nowMs: number, skewMs: number): boolean {
  return Date.parse(cert.validFrom) <= nowMs + skewMs && Date.parse(cert.validTo) >= nowMs - skewMs
}

/** @internal */
export interface Loaded {
  readonly leaf: X509
  readonly chain: readonly Uint8Array[]
  readonly key: KeyObject | undefined
  readonly keyError: ConfigurationError | undefined
  readonly roots: readonly X509[]
  readonly own: Caller
}

const FILES = ["tls.crt", "tls.key", "ca.pem"] as const

/** @internal The identity's files as they are now (re-read when they changed). */
export let loadIdentity: (identity: CallerIdentity) => Loaded
/** @internal A variable of the identity's environment. */
export let identityVar: (identity: CallerIdentity, name: string) => string | undefined
/** @internal The identity's clock. */
export let identityNow: (identity: CallerIdentity) => Date

/**
 * Signs and verifies caller tokens with the component's identity. It re-reads the identity's
 * files when they change, and remembers the tokens it accepted until they expire, so a token
 * is accepted once.
 */
export class CallerIdentity {
  static {
    loadIdentity = (identity) => identity.#load()
    identityVar = (identity, name) => identity.#var(name)
    identityNow = (identity) => identity.#now()
  }

  readonly #dir: string
  readonly #now: () => Date
  readonly #env: Readonly<Record<string, string | undefined>> | undefined
  #stamp = ""
  #loaded: Loaded | undefined
  readonly #seen = new Map<string, number>()

  constructor(options: CallerIdentityOptions = {}) {
    this.#env = options.env
    this.#dir = options.dir ?? this.#var("OPNGW_IDENTITY_DIR") ?? DEFAULT_DIR
    if (this.#dir === "") this.#dir = DEFAULT_DIR
    this.#now = options.now ?? (() => new Date())
  }

  #var(name: string): string | undefined {
    return (this.#env ?? processEnv())[name]
  }

  #path(name: string): string {
    return `${this.#dir.replace(/\/+$/, "")}/${name}`
  }

  #load(): Loaded {
    const fs = builtin<Fs>("node:fs")
    const stamp = FILES.map((f) => {
      const s = fs.statSync(this.#path(f), { throwIfNoEntry: false })
      return s === undefined ? "-" : `${s.mtimeMs}:${s.size}`
    }).join("|")
    if (this.#loaded !== undefined && stamp === this.#stamp) return this.#loaded
    this.#loaded = undefined
    const loaded = this.#read(fs)
    this.#loaded = loaded
    this.#stamp = stamp
    return loaded
  }

  #read(fs: Fs): Loaded {
    const crypto = builtin<Crypto>("node:crypto")
    const read = (name: string): string => {
      try {
        return fs.readFileSync(this.#path(name), "utf8")
      } catch (e) {
        throw unavailable(`cannot read ${this.#path(name)} (OPNGW_IDENTITY_DIR): ${String(e)}`)
      }
    }
    const chain = pemBlocks(read("tls.crt"), "CERTIFICATE").slice(0, 2)
    if (chain.length < 2) {
      throw unavailable(`${this.#path("tls.crt")} must hold the certificate and the workload CA`)
    }
    let leaf: X509
    try {
      leaf = new crypto.X509Certificate(chain[0]!)
    } catch {
      throw unavailable(`${this.#path("tls.crt")} holds no valid certificate`)
    }
    const own = componentOf(leaf)
    if (own === undefined) {
      throw unavailable(`${this.#path("tls.crt")} names no component (spiffe://opngw/component/…)`)
    }
    const roots: X509[] = []
    for (const der of pemBlocks(read("ca.pem"), "CERTIFICATE")) {
      try {
        roots.push(new crypto.X509Certificate(der))
      } catch {
        // not a certificate: skipped
      }
    }
    if (roots.length === 0) throw unavailable(`${this.#path("ca.pem")} holds no certificate`)
    // The key is needed only to sign; a receiver may verify without it.
    let key: KeyObject | undefined
    let keyError: ConfigurationError | undefined
    try {
      const der = pemBlocks(fs.readFileSync(this.#path("tls.key"), "utf8"), "PRIVATE KEY")[0]
      if (der === undefined) throw new Error("no PKCS#8 private key")
      key = crypto.createPrivateKey({ key: Buffer.from(der), format: "der", type: "pkcs8" })
      if (key.asymmetricKeyDetails?.namedCurve !== "prime256v1") throw new Error("not a P-256 key")
    } catch (e) {
      key = undefined
      keyError = unavailable(
        `${this.#path("tls.key")}: ${e instanceof Error ? e.message : String(e)}`,
      )
    }
    return { leaf, chain, key, keyError, roots, own }
  }

  /** `OPNGW_MTLS` as this identity's environment has it; see {@link mtlsMode}. */
  mtlsMode(): MtlsMode | undefined {
    return identityMtlsMode(this)
  }

  /**
   * Server options (TLS 1.2 or newer) for `tls.createServer`, `https.createServer` or
   * `http2.createSecureServer`: they present `tls.crt` and `tls.key`, ask for a client certificate
   * (`optional`) or require one (`required`), and pick the files as they are now for every
   * handshake that names a server. Pass the server to {@link secureServer}, which refuses client
   * certificates that lead to `ca.pem` neither through the workload CA (a component) nor through
   * the tenant mTLS CA (a gateway) or whose extended key usage lacks clientAuth, and serves a
   * renewed certificate to clients without SNI too.
   */
  serverTlsOptions(mode: MtlsMode): TlsOptions {
    return serverTlsOptions(this, mode)
  }

  /**
   * Completes a server made with {@link serverTlsOptions}: closes connections whose client
   * certificate is not a component's or a gateway's before any request is read, and switches to
   * renewed files for new connections; established ones keep working. Returns `server`.
   */
  secureServer<S extends Server>(server: S): S {
    return secureServer(this, server)
  }

  /**
   * Who is on the other end of a connection of a {@link secureServer} (`req.socket` of an
   * HTTPS request): `undefined` without a client certificate; a gateway (`isGateway: true`); or a
   * component, admitted by `OPNGW_CALLERS` as in {@link verify}. A component not among the
   * callers is a {@link RejectedError} `unauthorized`.
   */
  peerCaller(socket: TLSSocket): Caller | undefined {
    return identityPeerCaller(this, socket)
  }

  /**
   * Options for `tls.connect`, `https.request` or `http2.connect` to the sibling component of
   * that name: they present `tls.crt`, trust only `ca.pem` and accept the server only with a chain
   * through the workload CA, the component's name among its DNS names and serverAuth in its
   * extended key usage. The files are read when they are made; make new options (or use
   * {@link httpsAgent}, which does) for new connections.
   */
  clientTlsOptions(component: string): ConnectionOptions {
    return clientTlsOptions(this, component)
  }

  /**
   * An `https.Agent` for the sibling component of that name, e.g.
   * `https.get(`${component("pay").url}/v1`, { agent })`; every new connection uses
   * {@link clientTlsOptions} as the files are then, so it follows a renewal (pooled connections
   * keep the certificate they were made with).
   */
  httpsAgent(component: string): HttpsAgent {
    return httpsAgent(this, component)
  }

  /** This component's own SPIFFE ID, from `tls.crt`. */
  id(): string {
    return this.#load().own.id
  }

  /**
   * Signs a token for `audience`, a sibling component's name (in `OPNGW_APPLICATION` and
   * `OPNGW_ENVIRONMENT`, else this component's own) or a full SPIFFE ID; valid for 300 seconds.
   */
  token(audience: string): string {
    const loaded = this.#load()
    if (loaded.key === undefined) throw loaded.keyError ?? unavailable("no key")
    const now = this.#now()
    if (now.getTime() > Date.parse(loaded.leaf.validTo)) {
      throw unavailable(
        `the certificate in ${this.#path("tls.crt")} expired at ${loaded.leaf.validTo}`,
      )
    }
    const target = this.#audience(audience, loaded.own)
    const crypto = builtin<Crypto>("node:crypto")
    const iat = Math.floor(now.getTime() / 1000)
    const header = { alg: "ES256", typ: "JWT", x5c: loaded.chain.map((der) => encodeBase64(der)) }
    const claims = {
      iss: loaded.own.id,
      sub: loaded.own.id,
      aud: target,
      iat,
      exp: iat + LIFETIME,
      jti: b64url(crypto.randomBytes(16)),
    }
    const enc = new TextEncoder()
    const input = `${b64url(enc.encode(JSON.stringify(header)))}.${b64url(enc.encode(JSON.stringify(claims)))}`
    const sig = crypto.sign("sha256", Buffer.from(input), {
      key: loaded.key,
      dsaEncoding: "ieee-p1363",
    })
    return `${input}.${b64url(sig)}`
  }

  #audience(audience: string, own: Caller): string {
    if (audience.startsWith("spiffe://")) {
      if (parseComponentId(audience) === undefined) {
        throw invalid(`caller token: audience ${audience} is not a component's SPIFFE ID`)
      }
      return audience
    }
    if (audience === "" || audience.includes("/")) {
      throw invalid("caller token: audience must be a component name or a SPIFFE ID")
    }
    const app = this.#var("OPNGW_APPLICATION") || own.application
    const env = this.#var("OPNGW_ENVIRONMENT") || own.environment
    return `${PREFIX}${app}/${env}/${audience}`
  }

  /**
   * Verifies a caller token for this component: the chain to the installation root through the
   * workload CA, the signature, `sub` = `iss` = the certificate's SPIFFE ID, `aud` = this
   * component's ID, the lifetime (±60 s), a `jti` not seen before and `OPNGW_CALLERS`. Throws a
   * {@link RejectedError} with the code `unauthorized` for a refused token.
   */
  verify(token: string): Caller {
    const parts = token.split(".")
    if (parts.length !== 3) throw refused("not a compact JWS")
    let header: Record<string, unknown>
    try {
      header = jsonSegment(parts[0]!)
    } catch {
      throw refused("malformed header")
    }
    if (header.alg !== "ES256") throw refused("alg must be ES256")
    const x5c = header.x5c
    if (!Array.isArray(x5c) || x5c.length !== 2 || x5c.some((c) => typeof c !== "string")) {
      throw refused("x5c must hold the certificate and the workload CA")
    }
    const crypto = builtin<Crypto>("node:crypto")
    let leaf: X509
    let inter: X509
    try {
      if (x5c.some((c) => !/^[A-Za-z0-9+/]*={0,2}$/.test(c as string))) throw new Error("base64")
      ;[leaf, inter] = x5c.map((c) => new crypto.X509Certificate(decodeBase64(c as string))) as [
        X509,
        X509,
      ]
    } catch {
      throw refused("x5c holds no valid certificate")
    }
    const loaded = this.#load()
    const nowMs = this.#now().getTime()

    if (commonName(inter) !== WORKLOAD_CA || !inter.ca) {
      throw refused("the intermediate is not the workload CA")
    }
    if (
      !loaded.roots.some((root) => inter.checkIssued(root) && safeVerify(inter, root.publicKey))
    ) {
      throw refused("the chain does not lead to the installation root")
    }
    if (!leaf.checkIssued(inter) || !safeVerify(leaf, inter.publicKey)) {
      throw refused("the certificate is not signed by the workload CA")
    }
    if (!validAt(leaf, nowMs, SKEW * 1000) || !validAt(inter, nowMs, SKEW * 1000)) {
      throw refused("a certificate is not valid now")
    }
    if (leaf.publicKey.asymmetricKeyDetails?.namedCurve !== "prime256v1") {
      throw refused("the certificate's key is not P-256")
    }
    let sig: Uint8Array
    try {
      sig = fromB64url(parts[2]!)
    } catch {
      throw refused("malformed signature")
    }
    if (sig.length !== 64) throw refused("malformed signature")
    const ok = crypto.verify(
      "sha256",
      Buffer.from(`${parts[0]}.${parts[1]}`),
      { key: leaf.publicKey, dsaEncoding: "ieee-p1363" },
      sig,
    )
    if (!ok) throw refused("invalid signature")
    const caller = componentOf(leaf)
    if (caller === undefined) throw refused("the certificate names no component")
    let claims: Record<string, unknown>
    try {
      claims = jsonSegment(parts[1]!)
    } catch {
      throw refused("malformed claims")
    }
    if (claims.sub !== caller.id || claims.iss !== caller.id) {
      throw refused("sub and iss must be the certificate's SPIFFE ID")
    }
    if (claims.aud !== loaded.own.id) throw refused("the token is for another component")
    const { iat, exp, jti } = claims
    if (!Number.isSafeInteger(iat) || !Number.isSafeInteger(exp)) {
      throw refused("iat and exp must be integers")
    }
    const t = Math.floor(nowMs / 1000)
    const i = iat as number
    const e = exp as number
    if (e < i || e - i > LIFETIME) throw refused("the token lives longer than 300 seconds")
    if (i > t + SKEW) throw refused("the token is issued in the future")
    if (e < t - SKEW) throw refused("the token expired")
    if (typeof jti !== "string" || jti === "") throw refused("no jti")
    const patterns = parseCallers(this.#var(CALLERS))
    if (patterns === undefined) throw refused(`${CALLERS} is not set`)
    if (!allowed(patterns, caller.id)) throw refused(`${caller.id} is not among the callers`)
    const forget = this.#seen.get(jti)
    if (forget !== undefined && forget >= t) throw refused("the token was used before")
    if (this.#seen.size >= REPLAY_CAPACITY) {
      for (const [k, f] of this.#seen) if (f < t) this.#seen.delete(k)
      if (this.#seen.size >= REPLAY_CAPACITY) throw refused("too many tokens to remember")
    }
    this.#seen.set(jti, e + SKEW)
    return caller
  }
}

/** @internal */
export function safeVerify(cert: X509, key: KeyObject): boolean {
  try {
    return cert.verify(key)
  } catch {
    return false
  }
}

let defaultIdentity: CallerIdentity | undefined

function identity(): CallerIdentity {
  defaultIdentity ??= new CallerIdentity()
  return defaultIdentity
}

/**
 * Signs a caller token for `audience` (a sibling component's name or a full SPIFFE ID) with the
 * identity in `OPNGW_IDENTITY_DIR`. Send it with {@link callerAuthorization} or under
 * {@link CALLER_METADATA_KEY}.
 */
export function callerToken(audience: string): string {
  return identity().token(audience)
}

/** Verifies a caller token for this component; see {@link CallerIdentity.verify}. */
export function verifyCaller(token: string): Caller {
  return identity().verify(token)
}
