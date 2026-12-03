import { ConfigurationError } from "./errors.js"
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
