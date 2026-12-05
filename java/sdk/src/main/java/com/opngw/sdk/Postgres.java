package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.EnumMap;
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

  @Override
  public String toString() {
    return "Postgres(" + name + ")";
  }
}
