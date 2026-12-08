/**
 * mTLS between the components of an application (opngw ADR-0162 §3, addendum 2026-12-08).
 *
 * A component with `components.<c>.mtls` gets `OPNGW_MTLS=optional|required`; its server presents
 * the identity of `OPNGW_IDENTITY_DIR` and checks client certificates against `ca.pem`. Its
 * siblings see `tls: true` in `OPNGW_COMPONENTS` and call it with their own certificate:
 *
 * ```ts
 * // in pay:
 * const server = secureMtlsServer(https.createServer(mtlsServerOptions(), (req, res) => {
 *   const caller = peerCaller(req.socket as tls.TLSSocket) // undefined without a certificate
 *   res.end(caller?.isGateway ? "gateway" : caller?.component)
 * }))
 * // in api:
 * https.get(`${component("pay").url}/charge`, { agent: mtlsAgent("pay") }, onResponse)
 * ```
 *
 * The files are re-read for new handshakes when they change, so a renewed certificate never
 * drops an established connection: the server through {@link secureMtlsServer}, the agent of
 * {@link mtlsAgent} for every new connection. The server accepts a client certificate only with
 * clientAuth in its extended key usage, the client a server certificate only with serverAuth.
 * Node.js only (`node:tls`, `node:https`).
 *
 * gRPC (`@grpc/grpc-js`): `credentials.createSsl(ca, key, cert, { checkServerIdentity })` with the
 * fields of {@link mtlsClientOptions}; HTTP/2: `http2.connect(url, mtlsClientOptions("pay"))` and
 * `http2.createSecureServer(mtlsServerOptions())` passed to {@link secureMtlsServer}. `fetch`
 * (undici) takes the same fields as `new Agent({ connect: mtlsClientOptions("pay") })`; that agent
 * keeps the certificate it was made with, so make a new one after a renewal.
 */
import type { ConnectionOptions, SecureContext, Server, TlsOptions, TLSSocket } from "node:tls"
import type { Agent as HttpsAgent } from "node:https"
import {
  type Caller,
  CallerIdentity,
  type Loaded,
  type X509,
  allowed,
  builtin,
  commonName,
  componentOf,
  identityNow,
  identityVar,
  loadIdentity,
  parseCallers,
  safeVerify,
  validAt,
} from "./caller-identity.js"
import { ConfigurationError, RejectedError } from "./errors.js"

/** `OPNGW_MTLS`: `optional` asks for a client certificate, `required` refuses a handshake without one. */
export type MtlsMode = "optional" | "required"

const MTLS = "OPNGW_MTLS"
const WORKLOAD_CA = "opngw workload CA"
const TENANT_CA = "opngw tenant mtls"
const GATEWAY_PREFIXES = ["spiffe://opngw/gateway/", "spiffe://opngw/edge/"]
const SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
const CLIENT_AUTH = "1.3.6.1.5.5.7.3.2"

type Tls = typeof import("node:tls")
type Https = typeof import("node:https")
type Crypto = typeof import("node:crypto")

interface PeerCertificate {
  readonly raw?: Uint8Array
  readonly issuerCertificate?: PeerCertificate
}

function refused(reason: string): RejectedError {
  return new RejectedError("unauthorized", `mtls: ${reason}`)
}

/** The mode of `OPNGW_MTLS` in `env`; `undefined` when unset. */
function modeOf(value: string | undefined): MtlsMode | undefined {
  const v = (value ?? "").trim()
  if (v === "") return undefined
  if (v === "optional" || v === "required") return v
  throw new ConfigurationError("invalid", `${MTLS}: must be optional or required, not ${value}`)
}

interface Pems {
  readonly key: string
  readonly cert: string
  readonly ca: string
}

const pemCache = new WeakMap<Loaded, Pems>()
const contextCache = new WeakMap<Loaded, SecureContext>()

/** The identity as PEM text for node:tls; tls.key must belong to tls.crt. */
function pems(loaded: Loaded): Pems {
  let p = pemCache.get(loaded)
  if (p !== undefined) return p
  if (loaded.key === undefined)
    throw loaded.keyError ?? new ConfigurationError("identity_unavailable", "identity: no key")
  const crypto = builtin<Crypto>("node:crypto")
  if (!loaded.leaf.publicKey.equals(crypto.createPublicKey(loaded.key))) {
    throw new ConfigurationError(
      "identity_unavailable",
      "identity: tls.key does not belong to tls.crt",
    )
  }
  p = {
    key: loaded.key.export({ format: "pem", type: "pkcs8" }),
    cert: loaded.chain.map((der) => new crypto.X509Certificate(der).toString()).join(""),
    ca: loaded.roots.map((root) => root.toString()).join(""),
  }
  pemCache.set(loaded, p)
  return p
}

function secureContext(loaded: Loaded): SecureContext {
  let ctx = contextCache.get(loaded)
  if (ctx === undefined) {
    const p = pems(loaded)
    ctx = builtin<Tls>("node:tls").createSecureContext({
      key: p.key,
      cert: p.cert,
      ca: p.ca,
      minVersion: "TLSv1.2",
    })
    contextCache.set(loaded, ctx)
  }
  return ctx
}

/** The DER chain of a peer certificate from `getPeerCertificate(true)`, leaf first. */
function chainOf(cert: PeerCertificate | undefined): Uint8Array[] {
  const out: Uint8Array[] = []
  let c = cert
  while (c?.raw !== undefined && out.length < 2) {
    if (
      out.length > 0 &&
      Buffer.compare(Buffer.from(out[out.length - 1]!), Buffer.from(c.raw)) === 0
    )
      break
    out.push(c.raw)
    c = c.issuerCertificate
  }
  return out
}

function gatewayOf(cert: X509): string | undefined {
  const uris = (cert.subjectAltName ?? "")
    .split(", ")
    .filter((e) => e.startsWith("URI:"))
    .map((e) => e.slice(4))
  if (uris.length !== 1) return undefined
  const uri = uris[0]!
  for (const prefix of GATEWAY_PREFIXES) {
    if (uri.startsWith(prefix)) {
      const node = uri.slice(prefix.length)
      if (node !== "" && !node.includes("/")) return uri
    }
  }
  return undefined
}

/**
 * Checks a presented chain (leaf, then its intermediate) against `ca.pem`: a component through
 * the workload CA; with `client`, also a gateway through the tenant mTLS CA; with a server name,
 * the leaf must carry it as a DNS name. The leaf's extended key usage must contain clientAuth
 * (a client) or serverAuth (a server).
 */
function checkPeer(
  identity: CallerIdentity,
  raw: readonly Uint8Array[],
  client: boolean,
  serverName?: string,
): Caller {
  if (raw.length < 2) throw refused("the peer must present its certificate and the intermediate")
  const crypto = builtin<Crypto>("node:crypto")
  let leaf: X509
  let inter: X509
  try {
    leaf = new crypto.X509Certificate(raw[0]!)
    inter = new crypto.X509Certificate(raw[1]!)
  } catch {
    throw refused("the peer's certificates are not valid")
  }
  const loaded = loadIdentity(identity)
  if (!inter.ca) throw refused("the intermediate is no CA")
  if (!loaded.roots.some((root) => inter.checkIssued(root) && safeVerify(inter, root.publicKey))) {
    throw refused("the chain does not lead to the installation root")
  }
  if (!leaf.checkIssued(inter) || !safeVerify(leaf, inter.publicKey)) {
    throw refused("the certificate is not signed by the intermediate")
  }
  // Gateway leaves carry clientAuth only, server-profile leaves (internal ACME) serverAuth only.
  const usage = leaf.keyUsage ?? [] // node:crypto names the extended key usage OIDs keyUsage
  if (client && !usage.includes(CLIENT_AUTH))
    throw refused("the client's certificate does not allow clientAuth")
  if (!client && !usage.includes(SERVER_AUTH))
    throw refused("the server's certificate does not allow serverAuth")
  const now = identityNow(identity).getTime()
  if (!validAt(leaf, now, 0) || !validAt(inter, now, 0))
    throw refused("a certificate is not valid now")
  const cn = commonName(inter) ?? ""
  if (cn === WORKLOAD_CA) {
    const caller = componentOf(leaf)
    if (caller === undefined) throw refused("the certificate names no component")
    if (serverName !== undefined) {
      const names = (leaf.subjectAltName ?? "")
        .split(", ")
        .filter((e) => e.startsWith("DNS:"))
        .map((e) => e.slice(4))
      if (!names.includes(serverName))
        throw refused(`the server's certificate is not for ${serverName}`)
    }
    return caller
  }
  if (client && cn.toLowerCase().startsWith(TENANT_CA)) {
    const id = gatewayOf(leaf)
    if (id === undefined) throw refused("the tenant certificate names no gateway")
    return { id, application: "", environment: "", component: "", isGateway: true }
  }
  throw refused("the intermediate is neither the workload CA nor the tenant mTLS CA")
}

/** `OPNGW_MTLS` as this identity's environment has it; see {@link mtlsMode}. */
export function identityMtlsMode(identity: CallerIdentity): MtlsMode | undefined {
  return modeOf(identityVar(identity, MTLS))
}

/** See {@link CallerIdentity.serverTlsOptions}. */
export function serverTlsOptions(identity: CallerIdentity, mode: MtlsMode): TlsOptions {
  if (mode !== "optional" && mode !== "required") {
    throw new ConfigurationError("invalid", "mtls: mode must be optional or required")
  }
  const p = pems(loadIdentity(identity))
  return {
    key: p.key,
    cert: p.cert,
    ca: p.ca,
    minVersion: "TLSv1.2",
    requestCert: true,
    rejectUnauthorized: mode === "required",
    SNICallback: (_name, cb) => {
      try {
        cb(null, secureContext(loadIdentity(identity)))
      } catch (e) {
        cb(e instanceof Error ? e : new Error(String(e)))
      }
    },
  }
}

/** See {@link CallerIdentity.secureServer}. */
export function secureServer<S extends Server>(identity: CallerIdentity, server: S): S {
  let current: Loaded | undefined
  server.on("connection", () => {
    try {
      const loaded = loadIdentity(identity)
      if (current === undefined) current = loaded
      else if (loaded !== current) {
        const p = pems(loaded)
        server.setSecureContext({ key: p.key, cert: p.cert, ca: p.ca, minVersion: "TLSv1.2" })
        current = loaded
      }
    } catch {
      // keep serving the certificate already loaded until the files are whole again
    }
  })
  server.prependListener("secureConnection", (socket: TLSSocket) => {
    const cert = socket.getPeerCertificate(true) as PeerCertificate
    if (cert.raw === undefined) return // no certificate: optional (required failed the handshake)
    try {
      checkPeer(identity, chainOf(cert), true)
    } catch {
      socket.destroy()
    }
  })
  return server
}

/** See {@link CallerIdentity.peerCaller}. */
export function identityPeerCaller(
  identity: CallerIdentity,
  socket: TLSSocket,
): Caller | undefined {
  const cert = socket.getPeerCertificate(true) as PeerCertificate
  if (cert.raw === undefined) return undefined
  const caller = checkPeer(identity, chainOf(cert), true)
  if (caller.isGateway === true) return caller
  const patterns = parseCallers(identityVar(identity, "OPNGW_CALLERS"))
  if (patterns === undefined) throw refused("OPNGW_CALLERS is not set")
  if (!allowed(patterns, caller.id)) throw refused(`${caller.id} is not among the callers`)
  return caller
}

/** See {@link CallerIdentity.clientTlsOptions}. */
export function clientTlsOptions(identity: CallerIdentity, component: string): ConnectionOptions {
  if (component === "") throw new ConfigurationError("invalid", "mtls: the component name is empty")
  const loaded = loadIdentity(identity)
  const p = pems(loaded)
  return {
    key: p.key,
    cert: p.cert,
    ca: p.ca,
    // node:tls uses the context and ignores key, cert and ca; they stay for gRPC and undici.
    secureContext: secureContext(loaded),
    servername: component,
    minVersion: "TLSv1.2",
    rejectUnauthorized: true,
    checkServerIdentity: (_host, cert) => {
      try {
        checkPeer(identity, chainOf(cert), false, component)
        return undefined
      } catch (e) {
        return e instanceof Error ? e : new Error(String(e))
      }
    },
  }
}

/**
 * See {@link CallerIdentity.httpsAgent}. Every new connection asks the identity for the files as
 * they are then (a stat of each file; a changed tls.crt, tls.key or ca.pem is read again and gets
 * a new SecureContext, an unchanged one keeps the cached context), so a renewal reaches the next
 * connection while pooled connections stay open with the certificate they were made with. No TLS
 * session is cached for resumption: a resumed session would carry the old certificate.
 */
export function httpsAgent(identity: CallerIdentity, component: string): HttpsAgent {
  clientTlsOptions(identity, component) // fail early on a missing identity
  const https = builtin<Https>("node:https")
  const tls = builtin<Tls>("node:tls")
  class MtlsAgent extends https.Agent {
    override createConnection(options: import("node:https").RequestOptions): TLSSocket {
      return tls.connect({
        ...(options as ConnectionOptions),
        ...clientTlsOptions(identity, component),
      })
    }
  }
  return new MtlsAgent({ keepAlive: true, maxCachedSessions: 0 })
}

let defaultIdentity: CallerIdentity | undefined

function identity(): CallerIdentity {
  defaultIdentity ??= new CallerIdentity()
  return defaultIdentity
}

/** `OPNGW_MTLS`: `optional`, `required`, or `undefined` when unset (plain HTTP); any other value is a {@link ConfigurationError} `invalid`. */
export function mtlsMode(): MtlsMode | undefined {
  return identity().mtlsMode()
}

/**
 * {@link CallerIdentity.serverTlsOptions} for the identity in `OPNGW_IDENTITY_DIR` and the mode in
 * `OPNGW_MTLS`; an unset `OPNGW_MTLS` is a {@link ConfigurationError} `invalid`.
 */
export function mtlsServerOptions(): TlsOptions {
  const mode = mtlsMode()
  if (mode === undefined)
    throw new ConfigurationError("invalid", `${MTLS} is not set: this component serves plain HTTP`)
  return identity().serverTlsOptions(mode)
}

/** {@link CallerIdentity.secureServer} for the identity in `OPNGW_IDENTITY_DIR`. */
export function secureMtlsServer<S extends Server>(server: S): S {
  return identity().secureServer(server)
}

/** {@link CallerIdentity.clientTlsOptions} for the identity in `OPNGW_IDENTITY_DIR`. */
export function mtlsClientOptions(component: string): ConnectionOptions {
  return identity().clientTlsOptions(component)
}

/** {@link CallerIdentity.httpsAgent} for the identity in `OPNGW_IDENTITY_DIR`. */
export function mtlsAgent(component: string): HttpsAgent {
  return identity().httpsAgent(component)
}

/** {@link CallerIdentity.peerCaller} for the identity in `OPNGW_IDENTITY_DIR`. */
export function peerCaller(socket: TLSSocket): Caller | undefined {
  return identity().peerCaller(socket)
}
