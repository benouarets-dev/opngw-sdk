package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Service and PostgreSQL bindings against a fake proxy (python/tests, service_test.go,
 * postgres_test.go).
 */
class ServicePostgresTest {
  static Answer echo(FakeProxy.Request r) {
    return new Answer(
        201,
        JsonObject.builder()
            .put("path", r.path())
            .put("method", r.method())
            .put("body", r.text())
            .putIfNotNull("type", r.header("content-type"))
            .put("chunked", r.chunked())
            .build(),
        Map.of("x-echo", "1"));
  }

  @Test
  void service() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("*", "/v1/service/payments/", ServicePostgresTest::echo);
      proxy.on(
          "*",
          "/v1/service/teapot",
          new Answer(
              418,
              "short and stout".getBytes(StandardCharsets.UTF_8),
              Map.of("x-opngw-error", "teapot")));
      proxy.on("GET", "/v1/service/down/", FakeProxy.error(503, "unavailable"));
      proxy.on("GET", "/local/", ServicePostgresTest::echo);
      Env env =
          proxy.env(
              "{\"payments\": {\"kind\": \"service\"}, \"teapot\": {\"kind\": \"service\"},"
                  + " \"down\": {\"kind\": \"service\"}, \"local\": {\"kind\": \"service\","
                  + " \"target\": \""
                  + proxy.url
                  + "/local/\"}, \"files\": {\"kind\": \"bucket\"}}");
      Service payments = env.service("payments");
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://payments/charges/7%2F8?currency=EUR"))
              .method("post", HttpRequest.BodyPublishers.ofString("{\"amount\":7}"))
              .header("content-type", "application/json")
              .build();
      try (ServiceResponse res = payments.fetch(request)) {
        assertEquals(201, res.status());
        assertEquals("1", res.header("X-Echo"));
        JsonObject body = (JsonObject) res.json();
        assertEquals("/v1/service/payments/charges/7%2F8?currency=EUR", body.getString("path"));
        assertEquals("POST", body.getString("method"));
        assertEquals("{\"amount\":7}", body.getString("body"));
        assertEquals("application/json", body.getString("type"));
      }
      ServiceResponse upload =
          payments.fetch(
              "PUT",
              "/upload",
              RequestBody.of(new ByteArrayInputStream("ab".getBytes(StandardCharsets.UTF_8))),
              Map.of("x-trace", List.of("1", "2"), "Host", List.of("ignored")));
      JsonObject uploaded = (JsonObject) upload.json();
      assertEquals("ab", uploaded.getString("body"));
      assertEquals(Boolean.TRUE, uploaded.getBoolean("chunked"));
      assertEquals("/v1/service/payments/upload", uploaded.getString("path"));
      assertEquals("1, 2", proxy.last().header("x-trace"));
      // The target's own error answers are answers, also with an x-opngw-error of its own.
      ServiceResponse teapot = env.service("teapot").fetch("http://teapot/");
      assertEquals(418, teapot.status());
      assertEquals("short and stout", teapot.text());
      UnavailableException down =
          assertThrows(UnavailableException.class, () -> env.service("down").fetch("http://down/"));
      assertEquals(503, down.status());
      ServiceResponse local = env.service("local").fetch("http://whatever/x?y=1");
      assertEquals("/local/x?y=1", ((JsonObject) local.json()).getString("path"));
      assertThrows(WrongKindException.class, () -> env.service("files"));
      Env bad =
          Env.builder()
              .environment(Map.of())
              .binding("s", BindingConfig.builder(Kind.SERVICE).target("nope").build())
              .build();
      ConfigurationException notUrl =
          assertThrows(ConfigurationException.class, () -> bad.service("s"));
      assertEquals("invalid", notUrl.code());
    }
  }

  static JsonObject proxyAnswer(String role) {
    return role.equals("app")
        ? (JsonObject)
            Json.parse(
                "{\"connection_string\": \"postgres://u:p%20w@h:6432/d?sslmode=disable&x=1\","
                    + " \"host\": \"h\", \"port\": 6432, \"database\": \"d\", \"user\": \"u\","
                    + " \"password\": \"p w\"}")
        : (JsonObject)
            Json.parse(
                "{\"connection_string\": \"postgres://o:a p@h/d\", \"host\": \"h\", \"port\": 5432,"
                    + " \"database\": \"d\", \"user\": \"o\", \"password\": \"a p@/\"}");
  }

  @Test
  void postgres() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "GET",
          "/v1/postgres/standalone",
          r -> Answer.json(proxyAnswer(r.path().endsWith("role=app") ? "app" : "owner")));
      Env env =
          Env.builder()
              .environment(
                  Map.of(
                      "OPNGW_BINDINGS_URL",
                      proxy.url,
                      "OPNGW_BINDINGS",
                      "{\"own\": {\"kind\": \"postgres\", \"host\": \"db\", \"port\": 5432,"
                          + " \"database\": \"shop\", \"user\": \"shop_app\"}, \"standalone\":"
                          + " {\"kind\": \"postgres\"}, \"local\": {\"kind\": \"postgres\","
                          + " \"connectionString\": \"postgresql://me:pw@localhost:5433/dev\"},"
                          + " \"bad\": {\"kind\": \"postgres\", \"connectionString\":"
                          + " \"mysql://x\"}}",
                      "OPNGW_BINDING_OWN_PASSWORD",
                      "app p@ss/word"))
              .build();
      ConnInfo own = env.postgres("own").info();
      assertEquals(
          "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable",
          own.connectionString());
      assertEquals("app p@ss/word", own.password());
      assertTrue(proxy.requests.isEmpty());
      assertEquals(
          "jdbc:postgresql://db:5432/shop?sslmode=disable&prepareThreshold=0", own.jdbcUrl());
      assertEquals("shop_app", own.jdbcProperties().getProperty("user"));
      assertFalse(own.toString().contains("app p@ss"));

      Postgres standalone = env.postgres("standalone");
      String given = "postgres://u:p%20w@h:6432/d?sslmode=disable&x=1";
      assertEquals(given, standalone.connectionString());
      assertEquals(given, standalone.connectionString(Postgres.Role.APP));
      assertEquals(1, proxy.requests.size());
      ConnInfo owner = standalone.info(Postgres.Role.OWNER);
      // The proxy's string does not read back to its values: an escaped one is built.
      assertEquals("postgres://o:a%20p%40%2F@h:5432/d?sslmode=disable", owner.connectionString());
      assertEquals("a p@/", ConnInfo.parse(owner.connectionString()).password());
      assertThrows(InvalidRequestException.class, () -> standalone.info(null));

      ConnInfo local = env.postgres("local").info(Postgres.Role.OWNER);
      assertEquals(
          List.of("localhost", 5433, "me", "dev", "pw"),
          List.of(local.host(), local.port(), local.user(), local.database(), local.password()));
      assertEquals("postgresql://me:pw@localhost:5433/dev", local.connectionString());
      ConfigurationException bad =
          assertThrows(ConfigurationException.class, () -> env.postgres("bad"));
      assertEquals("invalid", bad.code());
      assertThrows(InvalidRequestException.class, () -> ConnInfo.parse("mysql://x"));
      assertThrows(InvalidRequestException.class, () -> ConnInfo.parse("postgres://h:port/d"));
      ConnInfo v6 = ConnInfo.parse("postgres://[::1]/d");
      assertEquals(List.of("::1", 5432), List.of(v6.host(), v6.port()));
      assertEquals(
          "postgres://u:p@[::1]:5432/d?sslmode=disable",
          ConnInfo.of("::1", 5432, "d", "u", "p", null).connectionString());
    }
  }

  @Test
  void postgresErrorsAreNotKept() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      int[] status = {502};
      proxy.on(
          "GET",
          "/v1/postgres/db",
          r ->
              status[0] != 200
                  ? FakeProxy.error(status[0], "unavailable", "the database is not reachable")
                  : Answer.json(proxyAnswer(r.path().endsWith("role=app") ? "app" : "owner")));
      proxy.on("GET", "/v1/postgres/gone", FakeProxy.error(404, "binding_not_found"));
      proxy.on("GET", "/v1/postgres/files", FakeProxy.error(409, "wrong_kind"));
      Env env =
          proxy.env(
              "{\"db\": {\"kind\": \"postgres\"}, \"gone\": {\"kind\": \"postgres\"}, \"files\":"
                  + " {\"kind\": \"postgres\"}}");
      Postgres db = env.postgres("db");
      assertThrows(UnavailableException.class, db::connectionString);
      status[0] = 200;
      assertFalse(db.connectionString().isEmpty());
      assertThrows(BindingNotFoundException.class, () -> env.postgres("gone").info());
      assertThrows(WrongKindException.class, () -> env.postgres("files").info());
      assertThrows(WrongKindException.class, () -> env.sqlite("db"));
    }
  }

  /** A JDBC driver that records the URLs and properties it was given. */
  static final class RecordingDriver implements Driver {
    final List<String> urls = new CopyOnWriteArrayList<>();
    final List<Properties> props = new CopyOnWriteArrayList<>();

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
      if (!acceptsURL(url)) {
        return null;
      }
      urls.add(url);
      props.add(info);
      throw new SQLException("recording only");
    }

    @Override
    public boolean acceptsURL(String url) {
      return url.startsWith("jdbc:postgresql:");
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
      return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
      return 0;
    }

    @Override
    public int getMinorVersion() {
      return 0;
    }

    @Override
    public boolean jdbcCompliant() {
      return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }
  }

  @Test
  void postgresConnect() throws Exception {
    RecordingDriver driver = new RecordingDriver();
    DriverManager.registerDriver(driver);
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "GET",
          "/v1/postgres/db",
          r -> Answer.json(proxyAnswer(r.path().endsWith("role=app") ? "app" : "owner")));
      Postgres db = proxy.env("{\"db\": {\"kind\": \"postgres\"}}").postgres("db");
      SQLException e = assertThrows(SQLException.class, () -> db.connect(Postgres.Role.OWNER));
      assertEquals("recording only", e.getMessage());
      assertEquals(
          List.of("jdbc:postgresql://h:5432/d?sslmode=disable&prepareThreshold=0"), driver.urls);
      assertEquals("o", driver.props.get(0).getProperty("user"));
      assertEquals("a p@/", driver.props.get(0).getProperty("password"));
    } finally {
      DriverManager.deregisterDriver(driver);
    }
  }
}
