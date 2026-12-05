package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A PostgreSQL binding (kind {@code postgres}), like Hyperdrive (opngw ADR-0083). It hands a driver
 * the connection through the pooling bindings proxy; no driver is bundled:
 *
 * <pre>{@code
 * Postgres db = env.postgres("db");
 * try (Connection conn = db.connect()) { // org.postgresql:postgresql on the class path
 *   ...
 * }
 * Connection migrations = db.connect(Postgres.Role.OWNER);
 * }</pre>
 *
 * <p>The proxy pools by transaction: session state ({@code SET} without {@code LOCAL}, {@code
 * LISTEN}, advisory locks across transactions, temporary tables) does not survive between
 * transactions, and a client that prepares named statements keeps its server connection for the
 * rest of its session ({@link ConnInfo#jdbcUrl()} sets {@code prepareThreshold=0}). Safe for
 * concurrent use; answers are kept per role.
 */
public final class Postgres {
  /** A role of the database. */
  public enum Role {
    /** The application role: row-level security applies. */
    APP("app"),
    /** The owner: for migrations. */
    OWNER("owner");

    private final String wire;

    Role(String wire) {
      this.wire = wire;
    }

    /** The role's name on the wire ({@code app}, {@code owner}). */
    public String wire() {
      return wire;
    }
  }

  private final Env env;
  private final String name;
  private final BindingConfig config;
  private final String password;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<Role, ConnInfo> cache = new EnumMap<>(Role.class);

  Postgres(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
    String p = config.password();
    if (p == null || p.isEmpty()) {
      p = env.getenv(BindingConfig.passwordVariable(name));
    }
    this.password = p == null || p.isEmpty() ? null : p;
    if (config.connectionString() != null && !config.connectionString().isEmpty()) {
      ConnInfo info;
      try {
        info = ConnInfo.parse(config.connectionString());
      } catch (InvalidRequestException e) {
        throw Errors.configuration(name, "invalid", e.message());
      }
      cache.put(Role.APP, info);
      cache.put(Role.OWNER, info);
    }
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** The application role's connection values ({@link #info(Role)}). */
  public ConnInfo info() {
    return info(Role.APP);
  }

  /**
   * The connection values of a role. For the application role they come from the environment
   * without a call when {@code OPNGW_BINDINGS} describes the entry and {@code
   * OPNGW_BINDING_<NAME>_PASSWORD} is set (always so for an application's own instance); otherwise,
   * and for the owner role, from the proxy ({@code GET /v1/postgres/{name}?role=}). Answers are
   * kept; errors are not.
   */
  public ConnInfo info(Role role) {
    if (role == null) {
      throw Errors.invalid(name, "role is app or owner");
    }
    lock.lock();
    try {
      ConnInfo cached = cache.get(role);
      if (cached != null) {
        return cached;
      }
    } finally {
      lock.unlock();
    }
    ConnInfo info;
    BindingConfig c = config;
    if (role == Role.APP
        && notEmpty(c.host())
        && notEmpty(c.database())
        && notEmpty(c.user())
        && password != null) {
      info =
          ConnInfo.of(
              c.host(), c.port() == null ? 5432 : c.port(), c.database(), c.user(), password, null);
    } else {
      info = fetch(role);
    }
    lock.lock();
    try {
      cache.putIfAbsent(role, info);
      return cache.get(role);
    } finally {
      lock.unlock();
    }
  }

  /** The application role's connection string. */
  public String connectionString() {
    return info(Role.APP).connectionString();
  }

  /** The role's connection string. */
  public String connectionString(Role role) {
    return info(role).connectionString();
  }

  /** A connection of the application role ({@link #connect(Role)}). */
  public Connection connect() throws SQLException {
    return connect(Role.APP);
  }

  /**
   * A JDBC connection of the role through {@link DriverManager} with {@link ConnInfo#jdbcUrl()}: a
   * PostgreSQL JDBC driver must be on the class path.
   *
   * @throws SQLException from the driver
   */
  public Connection connect(Role role) throws SQLException {
    ConnInfo info = info(role);
    return DriverManager.getConnection(info.jdbcUrl(), info.jdbcProperties());
  }

  private ConnInfo fetch(Role role) {
    String url =
        env.baseUrl(name, config.url())
            + "/v1/postgres/"
            + Transport.segment(name)
            + "?role="
            + role.wire();
    JsonValue answer = env.transport().sendJson(new Call("GET", url).binding(name));
    JsonObject body = answer instanceof JsonObject o ? o : JsonObject.EMPTY;
    String host = body.getString("host");
    String database = body.getString("database");
    String user = body.getString("user");
    String given = body.getString("connection_string");
    if (!notEmpty(host) || !notEmpty(database) || !notEmpty(user)) {
      try {
        return ConnInfo.parse(given == null ? "" : given);
      } catch (InvalidRequestException e) {
        throw Errors.unexpected(name, 200, "the proxy's answer has no usable connection values");
      }
    }
    int port = 5432;
    JsonValue p = body.get("port");
    try {
      if (p instanceof JsonNumber n) {
        port = n.intValue();
      } else if (p instanceof JsonString s && !s.value().isEmpty()) {
        port = Integer.parseInt(s.value());
      }
    } catch (JsonException | NumberFormatException e) {
      port = 5432;
    }
    String pw = body.getString("password");
    return ConnInfo.of(host, port == 0 ? 5432 : port, database, user, pw == null ? "" : pw, given);
  }

  private static boolean notEmpty(String s) {
    return s != null && !s.isEmpty();
  }

  /**
   * The setting that carries the claims for row-level security (opngw ADR-0129): {@code
   * auth.uid()}, {@code auth.role()} and {@code auth.jwt()} read it.
   */
  public static final String CLAIMS_SETTING = "request.jwt.claims";

  /**
   * The claims of an identity {@link Identity#verify} returned: {@code sub}, {@code role:
   * "authenticated"}, {@code auth_method}, {@code scopes}, {@code permissions}, and {@code iss},
   * {@code tenant}, {@code organization}, {@code key_id} and {@code client_id} when the identity
   * has them. Never build claims from the unverified header.
   */
  public static JsonObject identityClaims(Identity identity) {
    JsonObject.Builder claims =
        JsonObject.builder().put("sub", identity.subject()).put("role", "authenticated");
    putIfSet(claims, "iss", identity.issuer());
    claims.put("auth_method", identity.authMethod());
    putIfSet(claims, "tenant", identity.tenant());
    putIfSet(claims, "organization", identity.organization());
    claims.put("scopes", strings(identity.scopes()));
    claims.put("permissions", strings(identity.permissions()));
    putIfSet(claims, "key_id", identity.keyId());
    putIfSet(claims, "client_id", identity.clientId());
    return claims.build();
  }

  /**
   * {@code SELECT set_config('request.jwt.claims', ?, true)} and its parameter, the claims as JSON
   * text: run it first in a transaction, then its queries see the claims (local to the transaction,
   * safe with the proxy's pool).
   *
   * <pre>{@code
   * try (Connection conn = env.postgres("DB").connect()) {
   *   conn.setAutoCommit(false);
   *   Postgres.claimsStatement(Postgres.identityClaims(identity)).execute(conn);
   *   // queries of this transaction see auth.uid() and auth.role()
   *   conn.commit();
   * }
   * }</pre>
   *
   * @param claims the claims, a JSON object
   * @throws InvalidRequestException when {@code claims} is not a JSON object
   */
  public static ClaimsStatement claimsStatement(JsonValue claims) {
    return claimsStatement(claims, "?");
  }

  /**
   * Like {@link #claimsStatement(JsonValue)} with {@code $1} as placeholder, for drivers with
   * numbered parameters (R2DBC, Vert.x).
   *
   * @throws InvalidRequestException when {@code claims} is not a JSON object
   */
  public static ClaimsStatement claimsStatementNumbered(JsonValue claims) {
    return claimsStatement(claims, "$1");
  }

  private static ClaimsStatement claimsStatement(JsonValue claims, String placeholder) {
    if (!(claims instanceof JsonObject)) {
      throw Errors.invalid(null, "claims are a JSON object");
    }
    return new ClaimsStatement(
        "SELECT set_config('" + CLAIMS_SETTING + "', " + placeholder + ", true)",
        Json.write(claims));
  }

  private static void putIfSet(JsonObject.Builder claims, String key, String value) {
    if (value != null && !value.isEmpty()) {
      claims.put(key, value);
    }
  }

  private static JsonArray strings(List<String> values) {
    List<JsonValue> out = new ArrayList<>(values.size());
    for (String v : values) {
      out.add(JsonString.of(v));
    }
    return new JsonArray(out);
  }

  @Override
  public String toString() {
    return "Postgres(" + name + ")";
  }
}
