import { ConfigurationError, InvalidRequestError } from "./errors.js"
import type { Identity } from "./identity.js"
import type { PostgresRole } from "./transport.js"

/** Everything a native PostgreSQL driver needs (node-postgres, postgres.js, …). */
export interface PostgresConnectionInfo {
  connectionString: string
  host: string
  port: number
  database: string
  user: string
  password: string
}

export type PostgresResolver = (role: PostgresRole) => Promise<PostgresConnectionInfo>

/** Parses a `postgres://user:password@host:port/database` URL. */
export function parseConnectionString(connectionString: string): PostgresConnectionInfo {
  let url: URL
  try {
    url = new URL(connectionString)
  } catch {
    throw new ConfigurationError("invalid", "not a PostgreSQL connection string")
  }
  if (url.protocol !== "postgres:" && url.protocol !== "postgresql:") {
    throw new ConfigurationError(
      "invalid",
      "a PostgreSQL connection string starts with postgres://",
    )
  }
  return {
    connectionString,
    host: decodeURIComponent(url.hostname.replace(/^\[(.*)\]$/, "$1")),
    port: url.port ? Number(url.port) : 5432,
    database: decodeURIComponent(url.pathname.replace(/^\//, "")),
    user: decodeURIComponent(url.username),
    password: decodeURIComponent(url.password),
  }
}

/** `OPNGW_BINDING_<NAME>_PASSWORD`: the name in upper case, `-` and `.` as `_`. */
export function passwordVariable(name: string): string {
  return `OPNGW_BINDING_${name.replace(/[-.]/g, "_").toUpperCase()}_PASSWORD`
}

/**
 * Connection values with a connection string: the given one (the proxy's, which may carry
 * parameters of its own) when it parses back to the same values, else a correctly escaped one.
 */
export function connectionInfo(
  values: { host: string; port?: number; database: string; user: string; password: string },
  given?: string,
): PostgresConnectionInfo {
  const port = values.port || 5432
  const info = { ...values, port }
  if (given) {
    try {
      const parsed = parseConnectionString(given)
      if (
        parsed.host === values.host &&
        parsed.database === values.database &&
        parsed.user === values.user &&
        parsed.password === values.password
      ) {
        return { ...info, connectionString: given }
      }
    } catch {
      // not a connection string: build one
    }
  }
  const host = values.host.includes(":") ? `[${values.host}]` : values.host
  // The environment's network is private; the proxy answers SSLRequest with N.
  const connectionString = `postgres://${encodeURIComponent(values.user)}:${encodeURIComponent(values.password)}@${host}:${port}/${encodeURIComponent(values.database)}?sslmode=disable`
  return { ...info, connectionString }
}

/**
 * A PostgreSQL binding (`kind: postgres`), like Hyperdrive: it hands the native driver a
 * connection through the pooling bindings proxy. No driver is bundled.
 *
 * The connection data is fetched once per role (`await binding.info()`); afterwards the
 * synchronous getters (`connectionString`, `host`, …) return the application role's values.
 */
export class PostgresBinding {
  readonly kind = "postgres" as const
  private readonly cache = new Map<PostgresRole, Promise<PostgresConnectionInfo>>()
  private resolved: PostgresConnectionInfo | undefined

  constructor(
    readonly name: string,
    private readonly resolver: PostgresResolver,
    initial?: PostgresConnectionInfo,
  ) {
    if (initial) {
      this.resolved = initial
      this.cache.set("app", Promise.resolve(initial))
    }
  }

  /** Connection data for the application role (default) or the owner role (migrations). */
  info(role: PostgresRole = "app"): Promise<PostgresConnectionInfo> {
    let pending = this.cache.get(role)
    if (!pending) {
      pending = this.resolver(role)
      this.cache.set(role, pending)
      pending.then(
        (info) => {
          if (role === "app") this.resolved = info
        },
        () => this.cache.delete(role),
      )
    }
    return pending
  }

  private current(): PostgresConnectionInfo {
    if (!this.resolved) {
      throw new ConfigurationError(
        "not_ready",
        `postgres binding ${this.name}: call "await env.${this.name}.info()" (or loadEnv()) before reading connection values synchronously`,
      )
    }
    return this.resolved
  }

  get connectionString(): string {
    return this.current().connectionString
  }
  get host(): string {
    return this.current().host
  }
  get port(): number {
    return this.current().port
  }
  get database(): string {
    return this.current().database
  }
  get user(): string {
    return this.current().user
  }
  get password(): string {
    return this.current().password
  }
}

// --- claims for row-level security (opngw ADR-0129) ----------------------------------------------

/** The setting that carries the claims: `auth.uid()`, `auth.role()` and `auth.jwt()` read it. */
export const CLAIMS_SETTING = "request.jwt.claims"

/** The claims object of ADR-0129 §2; any JSON object (only `sub`, `role` and `scopes` matter). */
export type PostgresClaims = Record<string, unknown>

/** The statement that sets the claims for the rest of the transaction, with its parameter. */
export interface ClaimsStatement {
  sql: string
  params: [string]
}

/**
 * The claims of an identity `verifyIdentity` returned: `sub`, `role: "authenticated"`,
 * `auth_method`, `scopes`, `permissions`, and `iss`, `tenant`, `organization`, `key_id` and
 * `client_id` when the identity has them. Never build claims from the unverified header.
 */
export function identityClaims(identity: Identity): PostgresClaims {
  const claims: PostgresClaims = { sub: identity.subject, role: "authenticated" }
  if (identity.issuer) claims.iss = identity.issuer
  claims.auth_method = identity.authMethod
  if (identity.tenant) claims.tenant = identity.tenant
  if (identity.organization) claims.organization = identity.organization
  claims.scopes = [...identity.scopes]
  claims.permissions = [...identity.permissions]
  if (identity.keyId) claims.key_id = identity.keyId
  if (identity.clientId) claims.client_id = identity.clientId
  return claims
}

/**
 * `SELECT set_config('request.jwt.claims', $1, true)` with the claims as JSON text: run it first
 * in a transaction, then its queries see the claims (local to the transaction, safe with the
 * proxy's pool). Throws {@link InvalidRequestError} when `claims` is not a JSON object.
 *
 * ```ts
 * await client.query("BEGIN")
 * const { sql, params } = claimsStatement(identityClaims(identity))
 * await client.query(sql, params)
 * ```
 */
export function claimsStatement(claims: PostgresClaims): ClaimsStatement {
  if (typeof claims !== "object" || claims === null || Array.isArray(claims)) {
    throw new InvalidRequestError("invalid", "claims are a JSON object")
  }
  return {
    sql: `SELECT set_config('${CLAIMS_SETTING}', $1, true)`,
    params: [JSON.stringify(claims)],
  }
}
