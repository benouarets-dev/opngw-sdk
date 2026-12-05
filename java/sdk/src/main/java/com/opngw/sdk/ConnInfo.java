package com.opngw.sdk;

import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;

/**
 * Everything a PostgreSQL driver needs ({@link Postgres#info}).
 *
 * <pre>{@code
 * ConnInfo info = env.postgres("db").info();
 * Connection conn = DriverManager.getConnection(info.jdbcUrl(), info.jdbcProperties());
 * }</pre>
 *
 * @param connectionString a {@code postgres://} URL (libpq, most drivers outside the JVM)
 * @param host the host
 * @param port the port
 * @param database the database
 * @param user the role
 * @param password the password
 */
public record ConnInfo(
    String connectionString, String host, int port, String database, String user, String password) {
  /** Checks the values. */
  public ConnInfo {
    Objects.requireNonNull(connectionString, "connectionString");
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(user, "user");
    Objects.requireNonNull(password, "password");
  }

  /**
   * Reads a {@code postgres://} (or {@code postgresql://}) URL into its parts; the port defaults to
   * 5432, user, password and database are percent-decoded.
   *
   * @throws InvalidRequestException when it is not one
   */
  public static ConnInfo parse(String connectionString) {
    String s = connectionString == null ? "" : connectionString;
    int colon = s.indexOf("://");
    String scheme = colon < 0 ? "" : s.substring(0, colon).toLowerCase(Locale.ROOT);
    if (!scheme.equals("postgres") && !scheme.equals("postgresql")) {
      throw notOne();
    }
    String rest = s.substring(colon + 3);
    int end = rest.length();
    for (char c : new char[] {'/', '?', '#'}) {
      int i = rest.indexOf(c);
      if (i >= 0 && i < end) {
        end = i;
      }
    }
    String authority = rest.substring(0, end);
    String path = rest.substring(end);
    String user = "";
    String password = "";
    int at = authority.lastIndexOf('@');
    String hostPort = authority;
    if (at >= 0) {
      String userInfo = authority.substring(0, at);
      hostPort = authority.substring(at + 1);
      int sep = userInfo.indexOf(':');
      user = sep < 0 ? userInfo : userInfo.substring(0, sep);
      password = sep < 0 ? "" : userInfo.substring(sep + 1);
    }
    String host;
    String port = "";
    if (hostPort.startsWith("[")) {
      int close = hostPort.indexOf(']');
      if (close < 0) {
        throw notOne();
      }
      host = hostPort.substring(1, close);
      String after = hostPort.substring(close + 1);
      if (after.startsWith(":")) {
        port = after.substring(1);
      } else if (!after.isEmpty()) {
        throw notOne();
      }
    } else {
      int sep = hostPort.lastIndexOf(':');
      host = sep < 0 ? hostPort : hostPort.substring(0, sep);
      port = sep < 0 ? "" : hostPort.substring(sep + 1);
    }
    if (host.isEmpty()) {
      throw notOne();
    }
    int portNumber = 5432;
    if (!port.isEmpty()) {
      try {
        portNumber = Integer.parseInt(port);
      } catch (NumberFormatException e) {
        portNumber = -1;
      }
      if (portNumber < 0 || portNumber > 65535 || !port.chars().allMatch(Character::isDigit)) {
        throw Errors.invalid(null, "the port of the connection string is not a number");
      }
    }
    String database = path.startsWith("/") ? path.substring(1) : "";
    int q = database.indexOf('?');
    database = q < 0 ? database : database.substring(0, q);
    int h = database.indexOf('#');
    database = h < 0 ? database : database.substring(0, h);
    return new ConnInfo(
        connectionString,
        host,
        portNumber,
        Text.percentDecode(database, false),
        Text.percentDecode(user, false),
        Text.percentDecode(password, false));
  }

  /**
   * Values of a binding: keeps {@code given} when it reads back to the same values (it may carry
   * parameters of its own), builds a correctly escaped string otherwise.
   */
  static ConnInfo of(
      String host, int port, String database, String user, String password, String given) {
    if (given != null && !given.isEmpty()) {
      try {
        ConnInfo parsed = parse(given);
        if (parsed.host.equals(host)
            && parsed.database.equals(database)
            && parsed.user.equals(user)
            && parsed.password.equals(password)) {
          return new ConnInfo(given, host, port, database, user, password);
        }
      } catch (InvalidRequestException e) {
        // not one: build it
      }
    }
    String netloc = host.contains(":") ? "[" + host + "]" : host;
    // The environment's network is private; the proxy answers SSLRequest with N.
    String url =
        "postgres://"
            + Transport.segment(user)
            + ":"
            + Transport.segment(password)
            + "@"
            + netloc
            + ":"
            + port
            + "/"
            + Transport.segment(database)
            + "?sslmode=disable";
    return new ConnInfo(url, host, port, database, user, password);
  }

  private static InvalidRequestException notOne() {
    return Errors.invalid(
        null, "not a PostgreSQL connection string (postgres://user:password@host:port/database)");
  }

  /**
   * A JDBC URL for the PostgreSQL JDBC driver ({@code org.postgresql:postgresql}) without the
   * credentials ({@link #jdbcProperties()}): {@code sslmode=disable} (the environment's network is
   * private) and {@code prepareThreshold=0}, so the transaction-pooling proxy can hand the server
   * connection on after every transaction.
   */
  public String jdbcUrl() {
    String netloc = host.contains(":") ? "[" + host + "]" : host;
    return "jdbc:postgresql://"
        + netloc
        + ":"
        + port
        + "/"
        + Transport.segment(database)
        + "?sslmode=disable&prepareThreshold=0";
  }

  /** {@code user} and {@code password} for {@code DriverManager.getConnection(url, props)}. */
  public Properties jdbcProperties() {
    Properties p = new Properties();
    p.setProperty("user", user);
    p.setProperty("password", password);
    return p;
  }

  /** The values without the password and connection string. */
  @Override
  public String toString() {
    return "ConnInfo[host="
        + host
        + ", port="
        + port
        + ", database="
        + database
        + ", user="
        + user
        + ", password=***]";
  }
}
