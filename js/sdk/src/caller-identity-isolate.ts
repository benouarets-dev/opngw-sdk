// Caller tokens from an isolate (workerd), opngw ADR-0162 addendum 2026-12-08: isolates have no
// /etc/opngw-identity; the runner gives each worker its identity as the text bindings
// OPNGW_IDENTITY_CERT, OPNGW_IDENTITY_KEY and OPNGW_IDENTITY_CA. Signing uses WebCrypto only, so
// this module runs in workerd as well as in Node.js. The token is the same as
// CallerIdentity.token's; receivers verify it with verifyCaller.

import { ConfigurationError } from "./errors.js"

/** The bindings an isolate's identity arrives in (and the optional naming variables). */
export interface IsolateIdentityEnv {
  readonly OPNGW_IDENTITY_CERT?: string
  readonly OPNGW_IDENTITY_KEY?: string
  readonly OPNGW_IDENTITY_CA?: string
  readonly OPNGW_APPLICATION?: string
  readonly OPNGW_ENVIRONMENT?: string
}

const PREFIX = "spiffe://opngw/component/"
const LIFETIME = 300

function unavailable(message: string): ConfigurationError {
  return new ConfigurationError("identity_unavailable", `identity: ${message}`)
}

function invalid(message: string): ConfigurationError {
  return new ConfigurationError("invalid", `caller token: ${message}`)
}

function pemBlocks(text: string, label: string): Uint8Array<ArrayBuffer>[] {
  const re = new RegExp(`-----BEGIN ${label}-----([\\s\\S]*?)-----END ${label}-----`, "g")
  return [...text.matchAll(re)].map((m) => decodeBase64(m[1]!.replace(/\s+/g, "")))
}

function decodeBase64(text: string): Uint8Array<ArrayBuffer> {
  const raw = atob(text)
  const out = new Uint8Array(raw.length)
  for (let i = 0; i < raw.length; i++) out[i] = raw.charCodeAt(i)
  return out
}

function encodeBase64(bytes: Uint8Array): string {
  let raw = ""
  for (const b of bytes) raw += String.fromCharCode(b)
  return btoa(raw)
}

function b64url(bytes: Uint8Array): string {
  return encodeBase64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "")
}

/** One DER element: tag, content start and end. */
interface Element {
  readonly tag: number
  readonly start: number
  readonly end: number
}

function element(der: Uint8Array, at: number): Element {
  const tag = der[at]
  let len = der[at + 1]
  if (tag === undefined || len === undefined) throw new Error("truncated DER")
  let start = at + 2
  if (len & 0x80) {
    const count = len & 0x7f
    if (count < 1 || count > 4) throw new Error("unsupported DER length")
    len = 0
    for (let i = 0; i < count; i++) len = len * 256 + (der[start + i] ?? 0)
    start += count
  }
  const end = start + len
  if (end > der.length) throw new Error("truncated DER")
  return { tag, start, end }
}

function children(der: Uint8Array, parent: Element): Element[] {
  const out: Element[] = []
  for (let at = parent.start; at < parent.end;) {
    const e = element(der, at)
    out.push(e)
    at = e.end
  }
  return out
}

function time(der: Uint8Array, e: Element): number {
  const text = new TextDecoder().decode(der.subarray(e.start, e.end))
  // UTCTime YYMMDDHHMMSSZ or GeneralizedTime YYYYMMDDHHMMSSZ.
  const full = e.tag === 0x17 ? `${Number(text.slice(0, 2)) >= 50 ? "19" : "20"}${text}` : text
  const m = /^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})Z$/.exec(full)
  if (m === null) throw new Error("unsupported certificate time")
  return Date.UTC(+m[1]!, +m[2]! - 1, +m[3]!, +m[4]!, +m[5]!, +m[6]!)
}

/** The leaf's expiry and its spiffe://opngw/component/ URI name. */
function leafFacts(der: Uint8Array): { notAfter: number; id: string } {
  const cert = element(der, 0)
  const tbs = children(der, cert)[0]
  if (tbs === undefined) throw new Error("no TBSCertificate")
  const fields = children(der, tbs)
  const offset = fields[0]?.tag === 0xa0 ? 1 : 0
  const validity = fields[offset + 3]
  if (validity === undefined) throw new Error("no validity")
  const [, notAfter] = children(der, validity)
  if (notAfter === undefined) throw new Error("no notAfter")
  // The URI SAN: context tag [6] holding the ASCII ID.
  const prefix = new TextEncoder().encode(PREFIX)
  for (let at = tbs.start; at + prefix.length < tbs.end; at++) {
    if (der[at] !== 0x86) continue
    const e = element(der, at)
    if (e.end - e.start < prefix.length || e.end > tbs.end) continue
    if (prefix.every((b, i) => der[e.start + i] === b)) {
      return {
        notAfter: time(der, notAfter),
        id: new TextDecoder().decode(der.subarray(e.start, e.end)),
      }
    }
  }
  throw new Error("names no component (spiffe://opngw/component/…)")
}

/**
 * Signs a caller token in an isolate with the identity from its bindings; `audience` is a sibling
 * component's name or a full SPIFFE ID, as for CallerIdentity.token. Valid for 300 seconds.
 */
export async function isolateCallerToken(
  env: IsolateIdentityEnv,
  audience: string,
  now: Date = new Date(),
): Promise<string> {
  const certPem = env.OPNGW_IDENTITY_CERT
  const keyPem = env.OPNGW_IDENTITY_KEY
  if (!certPem || !keyPem) {
    throw unavailable("this isolate has no identity (OPNGW_IDENTITY_CERT, OPNGW_IDENTITY_KEY)")
  }
  const chain = pemBlocks(certPem, "CERTIFICATE").slice(0, 2)
  if (chain.length < 2)
    throw unavailable("OPNGW_IDENTITY_CERT must hold the certificate and the workload CA")
  let facts: { notAfter: number; id: string }
  try {
    facts = leafFacts(chain[0]!)
  } catch (e) {
    throw unavailable(`OPNGW_IDENTITY_CERT: ${e instanceof Error ? e.message : String(e)}`)
  }
  if (now.getTime() > facts.notAfter) {
    throw unavailable(`the identity expired at ${new Date(facts.notAfter).toISOString()}`)
  }
  const [application, environment] = facts.id.slice(PREFIX.length).split("/")
  let target: string
  if (audience.startsWith("spiffe://")) {
    if (!audience.startsWith(PREFIX) || audience.slice(PREFIX.length).split("/").length !== 3) {
      throw invalid(`audience ${audience} is not a component's SPIFFE ID`)
    }
    target = audience
  } else {
    if (audience === "" || audience.includes("/")) {
      throw invalid("audience must be a component name or a SPIFFE ID")
    }
    target = `${PREFIX}${env.OPNGW_APPLICATION || application}/${env.OPNGW_ENVIRONMENT || environment}/${audience}`
  }
  const der = pemBlocks(keyPem, "PRIVATE KEY")[0]
  if (der === undefined) throw unavailable("OPNGW_IDENTITY_KEY holds no PKCS#8 private key")
  let key: CryptoKey
  try {
    key = await crypto.subtle.importKey(
      "pkcs8",
      der,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["sign"],
    )
  } catch (e) {
    throw unavailable(`OPNGW_IDENTITY_KEY: ${e instanceof Error ? e.message : String(e)}`)
  }
  const iat = Math.floor(now.getTime() / 1000)
  const jti = new Uint8Array(16)
  crypto.getRandomValues(jti)
  const header = { alg: "ES256", typ: "JWT", x5c: chain.map((c) => encodeBase64(c)) }
  const claims = {
    iss: facts.id,
    sub: facts.id,
    aud: target,
    iat,
    exp: iat + LIFETIME,
    jti: b64url(jti),
  }
  const enc = new TextEncoder()
  const input = `${b64url(enc.encode(JSON.stringify(header)))}.${b64url(enc.encode(JSON.stringify(claims)))}`
  // WebCrypto's ECDSA signature is already r||s, as JWS wants.
  const sig = new Uint8Array(
    await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, key, enc.encode(input)),
  )
  return `${input}.${b64url(sig)}`
}
