package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Contract tests against a real bindings proxy: opngw-agent's test-only RPC server
 * (scripts/bindings-rpc-test-server.sh there) in front of a real storage node and database node,
 * the same cases as python/tests/test_contract.py. Set OPNGW_SDK_TEST_RPC_URL (e.g.
 * http://127.0.0.1:7797); skipped otherwise.
 */
@EnabledIfEnvironmentVariable(named = "OPNGW_SDK_TEST_RPC_URL", matches = ".+")
class ContractTest {
  static final String URL = System.getenv("OPNGW_SDK_TEST_RPC_URL");
  static final String RUN = "java-" + System.nanoTime();

  /** Bindings in some setups only: an email binding, a vector index, images and a browser. */
  static final Set<String> OPTIONAL = Set.of("mail", "vectors", "images", "browser");

  static Env contractEnv(Map<String, BindingConfig> extra) {
    Env env = Env.builder().url(URL).environment(Map.of()).bindings(extra).build();
    env.discover();
    return env;
  }

  /** A raw call: its status and x-opngw-error. */
  static List<Object> raw(String method, String path) throws IOException, InterruptedException {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      HttpResponse<Void> r =
          client.send(
              HttpRequest.newBuilder(URI.create(URL + path))
                  .method(method, HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      return List.of(r.statusCode(), r.headers().firstValue("x-opngw-error").orElse(""));
    }
  }

  @Test
  void discoveryAndCalls() throws Exception {
    List<String> names = new ArrayList<>(contractEnv(Map.of()).names());
    names.removeAll(OPTIONAL);
    assertEquals(
        List.of(
            "archive",
            "cache",
            "checkout",
            "config",
            "db",
            "down",
            "files",
            "gone",
            "jobs",
            "jobs-dlq",
            "payments"),
        names);
    Object[][] calls = {
      {"GET", "/v1/nope", "unknown_call", 404},
      {"POST", "/v1/bindings", "method_not_allowed", 405},
      {"PATCH", "/v1/buckets/files/objects/x", "method_not_allowed", 405},
      {"GET", "/v1/sqlite/cache/query", "method_not_allowed", 405},
      {"HEAD", "/v1/buckets/nope/objects/x", "binding_not_found", 404},
      {"HEAD", "/v1/buckets/files/objects/" + RUN + "-missing", "object_not_found", 404},
    };
    for (Object[] c : calls) {
      assertEquals(List.of(c[3], c[2]), raw((String) c[0], (String) c[1]), c[0] + " " + c[1]);
    }
    try (Env env = contractEnv(Map.of())) {
      assertEquals(java.util.Optional.of(Kind.SQLITE), env.kind("cache"));
      assertEquals(java.util.Optional.of(Kind.BUCKET), env.kind("files"));
    }
  }

  @Test
  void sqlite() {
    try (Env env = contractEnv(Map.of("nope", BindingConfig.of(Kind.SQLITE)))) {
      SQLite db = env.sqlite("cache");
      String table = "t_" + RUN.replace("-", "_");
      db.exec(
          "CREATE TABLE "
              + table
              + " (id INTEGER PRIMARY KEY, big INTEGER, flag INTEGER, data BLOB, r REAL, t TEXT)");
      try {
        Meta meta =
            db.prepare(
                    "INSERT INTO "
                        + table
                        + " (id, big, flag, data, r, t) VALUES (?, ?, ?, ?, ?, ?)")
                .bind(
                    Long.MAX_VALUE, Long.MIN_VALUE, true, new byte[] {0, (byte) 0xff}, 3.0, "zwölf")
                .run()
                .meta();
        assertEquals(1, meta.changes());
        assertEquals(Long.MAX_VALUE, meta.lastRowId());
        Row row =
            db.prepare("SELECT id, big, flag, data, r, typeof(r) AS tr, t FROM " + table)
                .first()
                .orElseThrow();
        assertEquals("9223372036854775807", row.get("id"));
        assertEquals("-9223372036854775808", row.get("big"));
        assertEquals(1L, row.get("flag"));
        assertTrue(Arrays.equals(new byte[] {0, (byte) 0xff}, (byte[]) row.get("data")));
        assertEquals(3.0, row.get("r"));
        assertEquals("real", row.get("tr"));
        assertEquals("zwölf", row.get("t"));
        assertEquals(Long.MAX_VALUE, row.getLong("id"));
        assertEquals(Long.MIN_VALUE, row.getLong("big"));
        assertEquals(BigInteger.valueOf(Long.MIN_VALUE), row.getBigInteger("big"));
        SQLiteException sql =
            assertThrows(
                SQLiteException.class, () -> db.prepare("SELECT * FROM missing_table").all());
        assertEquals("sql", sql.code());
        assertThrows(
            SQLiteException.class,
            () ->
                db.batch(
                    db.prepare("INSERT INTO " + table + " (id) VALUES (1)"),
                    db.prepare("INSERT INTO nowhere VALUES (1)")));
        assertEquals(1L, db.prepare("SELECT count(*) AS n FROM " + table).first("n"));
        // Sessions (opngw ADR-0125): servers before read replicas send no bookmark.
        SQLiteSession session = db.withSession(SQLite.FIRST_PRIMARY);
        assertEquals(1L, session.prepare("SELECT count(*) AS n FROM " + table).first("n"));
        session.bookmark().ifPresent(b -> assertTrue(b.matches("[0-9a-f]{16}-[0-9a-f]{16}"), b));
        List<Result> results =
            db.batch(
                db.prepare("INSERT INTO " + table + " (id) VALUES (?)").bind(1),
                db.prepare("SELECT id FROM " + table + " ORDER BY id"));
        assertEquals(List.of(List.of(1L), List.of("9223372036854775807")), results.get(1).raw());
        assertEquals(2L, db.prepare("SELECT ? AS n").bind(2).first("n"));
        assertEquals(1L << 40, db.prepare("SELECT ? AS n").bind(1L << 40).first("n"));
        assertEquals(
            String.valueOf(1L << 62), db.prepare("SELECT ? AS big").bind(1L << 62).first("big"));
      } finally {
        db.exec("DROP TABLE " + table);
      }
      assertThrows(
          BindingNotFoundException.class, () -> env.sqlite("nope").prepare("SELECT 1").all());
      assertThrows(UnavailableException.class, () -> env.sqlite("gone").prepare("SELECT 1").all());
    }
    try (Env env = contractEnv(Map.of("files", BindingConfig.of(Kind.SQLITE)))) {
      assertThrows(WrongKindException.class, () -> env.sqlite("files").prepare("SELECT 1").all());
    }
  }
}
