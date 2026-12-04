/**
 * The signed identity header `X-Opngw-Identity` (opngw ADR-0011), verified. On routes that are
 * not public the gateway replaces the caller's credential with a compact JWS (`alg: EdDSA`,
 * `typ: opngw-identity+jwt`) that names the caller, is meant for one target pool (`aud`) and is
 * valid for 60 seconds. Every gateway publishes its public keys at
 * `/.well-known/opngw/jwks.json`. Dependency-free (WebCrypto Ed25519): Node, Deno, Bun, workerd.
 */
import { decodeBase64 } from "./base64.js"

/** The header's name (lower case, as `Headers` normalizes it). */
export const IDENTITY_HEADER = "x-opngw-identity"
const ISSUER = "opngw"
const TOKEN_TYPE = "opngw-identity+jwt"
/** Default clock skew tolerated between the gateway and the target, in seconds. */
export const IDENTITY_LEEWAY = 5

/** The caller as the gateway authenticated it. */
export interface Identity {
  /** `key:<id>` for API keys; the subject in the directory (Zero Trust, OAuth) otherwise. */
  subject: string
  /** `api_key`, `oauth` or `zero_trust`. */
  authMethod: string
  tenant?: string
  /** The directory's issuer (OAuth, Zero Trust); `subject` is unique per issuer only. */
  issuer?: string
  organization?: string
  keyId?: string
  clientId?: string
  /** Granted scopes; on Zero Trust routes the person's groups. */
  scopes: string[]
  /** Permissions; on Zero Trust routes the person's roles. */
  permissions: string[]
  /** `jti`, for replay detection. */
  tokenId?: string
  requestId?: string
}

/** Why a header was rejected; every reason is a 401 for the caller. */
export type IdentityFailure = "missing" | "malformed" | "unknown_key" | "invalid" | "expired"

export class IdentityError extends Error {
  constructor(readonly reason: IdentityFailure) {
    super(`identity header: ${reason}`)
    this.name = "IdentityError"
  }
}

/** A public key of the JWKS (Ed25519: `kty: OKP`, `crv: Ed25519`). */
export interface Jwk {
  kty: string
  crv?: string
  x?: string
  kid?: string
  alg?: string
  use?: string
}

/** The gateway's keys; `refresh` asks for a fresh set (a token named an unknown key). */
export type IdentityKeySource = (refresh: boolean) => Promise<Jwk[]>

export interface VerifyIdentityOptions {
  /** A key source (see {@link remoteIdentityKeys}), a key set, or its keys. */
  keys: IdentityKeySource | { keys: Jwk[] } | Jwk[]
  /** The target pool's id (`${OPNGW_IDENTITY_AUDIENCE}` in opngw.yaml). */
  audience: string
  /** Seconds since the epoch; default now. */
  now?: number
  /** Seconds of clock skew tolerated for `exp`, `nbf` and `iat`; default 5. */
  leeway?: number
}

const decoder = new TextDecoder()

function base64url(part: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]*$/.test(part) || part.length % 4 === 1) throw new IdentityError("malformed")
  const padded = part.replace(/-/g, "+").replace(/_/g, "/")
  return decodeBase64(padded + "=".repeat((4 - (padded.length % 4)) % 4))
}

function json(part: string): Record<string, unknown> {
  let value: unknown
  try {
    value = JSON.parse(decoder.decode(base64url(part)))
  } catch {
    throw new IdentityError("malformed")
  }
  if (value && typeof value === "object" && !Array.isArray(value)) {
    return value as Record<string, unknown>
  }
  throw new IdentityError("malformed")
}

const text = (value: unknown) => (typeof value === "string" ? value : undefined)
const strings = (value: unknown) =>
  Array.isArray(value) ? value.filter((v): v is string => typeof v === "string") : []

const imported = new WeakMap<Jwk, Promise<CryptoKey>>()

function publicKey(jwk: Jwk): Promise<CryptoKey> {
  let key = imported.get(jwk)
  if (!key) {
    key = crypto.subtle.importKey(
      "jwk",
      { kty: jwk.kty, crv: jwk.crv!, x: jwk.x! },
      { name: "Ed25519" },
      false,
      ["verify"],
    )
    imported.set(jwk, key)
  }
  return key
}

function source(keys: VerifyIdentityOptions["keys"]): IdentityKeySource {
  if (typeof keys === "function") return keys
  const list = Array.isArray(keys) ? keys : keys.keys
  return () => Promise.resolve(list)
}

/**
 * Verifies an `X-Opngw-Identity` value: EdDSA and the token type, the signature with the key
 * named by `kid` (a key source fetches its set once more for an unknown `kid`), issuer `opngw`,
 * the audience, and `exp`, `nbf` and `iat` with a small leeway. Throws {@link IdentityError}.
 */
export async function verifyIdentity(
  token: string | null | undefined,
  options: VerifyIdentityOptions,
): Promise<Identity> {
  if (!token) throw new IdentityError("missing")
  const parts = token.trim().split(".")
  if (parts.length !== 3) throw new IdentityError("malformed")
  const [head, body, signature] = parts as [string, string, string]
  const header = json(head)
  if (header.alg !== "EdDSA" || header.typ !== TOKEN_TYPE || typeof header.kid !== "string") {
    throw new IdentityError("malformed")
  }
  const claims = json(body)
  const sig = base64url(signature)
  const keys = source(options.keys)
  const find = (list: Jwk[]) =>
    list.find((k) => k.kid === header.kid && k.kty === "OKP" && k.crv === "Ed25519" && k.x)
  const jwk = find(await keys(false)) ?? find(await keys(true))
  if (!jwk) throw new IdentityError("unknown_key")
  let valid: boolean
  try {
    valid = await crypto.subtle.verify(
      { name: "Ed25519" },
      await publicKey(jwk),
      sig as Uint8Array<ArrayBuffer>,
      new TextEncoder().encode(`${head}.${body}`),
    )
  } catch {
    valid = false
  }
  if (!valid) throw new IdentityError("invalid")
  if (claims.iss !== ISSUER || claims.aud !== options.audience) throw new IdentityError("invalid")
  const { iat, exp, nbf } = claims
  const subject = text(claims.sub)
  const authMethod = text(claims.auth_method)
  if (typeof iat !== "number" || typeof exp !== "number" || !subject || !authMethod) {
    throw new IdentityError("malformed")
  }
  const now = options.now ?? Math.floor(Date.now() / 1000)
  const leeway = options.leeway ?? IDENTITY_LEEWAY
  if (now > exp + leeway || iat > now + leeway || (typeof nbf === "number" && nbf > now + leeway)) {
    throw new IdentityError("expired")
  }
  const out: Identity = {
    subject,
    authMethod,
    scopes: strings(claims.scopes),
    permissions: strings(claims.permissions),
  }
  const optional: [keyof Identity, string][] = [
    ["tenant", "tenant"],
    ["issuer", "issuer"],
    ["organization", "organization"],
    ["keyId", "key_id"],
    ["clientId", "client_id"],
    ["tokenId", "jti"],
    ["requestId", "request_id"],
  ]
  for (const [field, claim] of optional) {
    const value = text(claims[claim])
    if (value !== undefined) (out as unknown as Record<string, string>)[field] = value
  }
  return out
}

export interface RemoteIdentityKeysOptions {
  /** A `fetch` implementation; default the global one. */
  fetch?: (input: string, init?: RequestInit) => Promise<Response>
  /** How long a fetched set is used, in ms; default 5 minutes. */
  ttl?: number
  /** The least time between two fetches for an unknown `kid`, in ms; default 30 s. */
  refreshGap?: number
}

/**
 * The key set behind `url` (any gateway's `https://<host>/.well-known/opngw/jwks.json`), kept for
 * `ttl` and fetched again for an unknown `kid` at most every `refreshGap`, so made-up ids cannot
 * flood the gateway. Concurrent requests share one fetch.
 */
export function remoteIdentityKeys(
  url: string,
  options: RemoteIdentityKeysOptions = {},
): IdentityKeySource {
  const ttl = options.ttl ?? 5 * 60_000
  const gap = options.refreshGap ?? 30_000
  let cached: { keys: Jwk[]; at: number } | undefined
  let pending: Promise<Jwk[]> | undefined
  const load = () =>
    (pending ??= (async () => {
      try {
        const response = await (options.fetch ?? fetch)(url, {
          headers: { accept: "application/json" },
        })
        if (!response.ok) throw new Error(`JWKS ${url}: ${response.status}`)
        const body = (await response.json()) as { keys?: unknown }
        const keys = Array.isArray(body.keys) ? (body.keys as Jwk[]) : []
        cached = { keys, at: Date.now() }
        return keys
      } finally {
        pending = undefined
      }
    })())
  return async (refresh) => {
    const age = cached ? Date.now() - cached.at : Infinity
    if (cached && age < (refresh ? gap : ttl)) return cached.keys
    return load()
  }
}

/** The verified caller of a request (its `X-Opngw-Identity` header). */
export function identityOf(
  request: Request | Headers,
  options: VerifyIdentityOptions,
): Promise<Identity> {
  const headers = request instanceof Headers ? request : request.headers
  return verifyIdentity(headers.get(IDENTITY_HEADER), options)
}
