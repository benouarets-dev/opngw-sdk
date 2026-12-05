package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.internal.SqlSplit;
import com.opngw.sdk.internal.SqlValues;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SQLiteTest {
  static String result(String columns, String rows, String meta) {
    return "{\"columns\": "
        + columns
        + ", \"rows\": "
        + rows
        + ", \"meta\": {\"changes\": 0, \"duration_ms\": 0.5"
        + (meta.isEmpty() ? "" : ", " + meta)
        + "}}";
  }

  static String empty() {
    return result("[]", "[]", "");
  }

  @Test
  void valuesOnTheWire() {
    assertEquals("1", SqlValues.encode(true).toString());
    assertEquals("0", SqlValues.encode(false).toString());
    assertEquals("9223372036854775807", SqlValues.encode(Long.MAX_VALUE).toString());
    assertEquals("-9223372036854775808", SqlValues.encode(Long.MIN_VALUE).toString());
    assertEquals(
        "9223372036854775807", SqlValues.encode(BigInteger.valueOf(Long.MAX_VALUE)).toString());
    IllegalArgumentException big =
        assertThrows(
            IllegalArgumentException.class, () -> SqlValues.encode(BigInteger.ONE.shiftLeft(63)));
    assertTrue(big.getMessage().contains("64 bits"));
    assertEquals("3.0", SqlValues.encode(3.0).toString());
    assertEquals("7", SqlValues.encode(7).toString());
    assertThrows(IllegalArgumentException.class, () -> SqlValues.encode(Double.NaN));
    assertThrows(IllegalArgumentException.class, () -> SqlValues.encode(Float.POSITIVE_INFINITY));
    assertEquals("{\"blob\":\"AP8=\"}", SqlValues.encode(new byte[] {0, (byte) 0xff}).toString());
    assertEquals(
        "{\"blob\":\"YQ==\"}", SqlValues.encode(ByteBuffer.wrap(new byte[] {'a'})).toString());
    assertEquals("null", SqlValues.encode(null).toString());
    assertEquals(
        "\"2026-01-02T03:04:05Z\"",
        SqlValues.encode(OffsetDateTime.of(2026, 1, 2, 5, 4, 5, 0, ZoneOffset.ofHours(2)))
            .toString());
    assertEquals(
        "\"2026-01-02T03:04:05.000500Z\"",
        SqlValues.encode(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 500_000)).toString());
    assertEquals(
        "\"2026-01-02T03:04:05Z\"",
        SqlValues.encode(Instant.parse("2026-01-02T03:04:05Z")).toString());
    assertEquals("\"2026-01-02\"", SqlValues.encode(LocalDate.of(2026, 1, 2)).toString());
    assertThrows(IllegalArgumentException.class, () -> SqlValues.encode(new Object()));
    assertEquals(1L, SqlValues.decode(Json.parse("true")));
    assertArrayEquals(
        new byte[] {0, (byte) 0xff}, (byte[]) SqlValues.decode(Json.parse("{\"blob\":\"AP8=\"}")));
    assertEquals("9223372036854775807", SqlValues.decode(Json.parse("\"9223372036854775807\"")));
    assertEquals(3.0, SqlValues.decode(Json.parse("3.0")));
    assertEquals(3L, SqlValues.decode(Json.parse("3")));
    IllegalArgumentException unexpected =
        assertThrows(IllegalArgumentException.class, () -> SqlValues.decode(Json.parse("[1]")));
    assertTrue(unexpected.getMessage().contains("unexpected"));
  }

  @Test
  void statements() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/sqlite/cache/query",
          r -> {
            JsonValue body = r.json();
            if (body.get("batch") != null) {
              List<String> results = new ArrayList<>();
              for (int i = 0; i < body.get("batch").asArray().size(); i++) {
                results.add(empty());
              }
              return Answer.json("{\"results\": [" + String.join(",", results) + "]}");
            }
            return Answer.json(
                "{\"results\": ["
                    + result(
                        "[\"id\", \"big\", \"flag\", \"data\"]",
                        "[[1, \"9223372036854775807\", true, {\"blob\": \"AP8=\"}], [2, null, 0,"
                            + " null]]",
                        "\"changes\": 1, \"last_row_id\": \"9223372036854775807\"")
                    + "]}");
          });
      Env env = proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}");
      SQLite db = env.sqlite("cache");
      assertEquals("cache", db.name());
      Statement stmt = db.prepare("select * from t where id = ? and flag = ?");
      Statement bound = stmt.bind(1, true);
      assertEquals(List.of(), stmt.params());
      Result res = bound.all();
      assertEquals(
          Json.parse(
              "{\"sql\": \"select * from t where id = ? and flag = ?\", \"params\": [1, 1]}"),
          proxy.last().json());
      assertEquals("application/json", proxy.last().header("content-type"));
      assertNull(proxy.last().header("x-opngw-session"));
      assertEquals(List.of("id", "big", "flag", "data"), res.columns());
      Row first = res.rows().get(0);
      assertEquals(1L, first.get("id"));
      assertEquals("9223372036854775807", first.get("big"));
      assertEquals(1L, first.get("flag"));
      assertArrayEquals(new byte[] {0, (byte) 0xff}, (byte[]) first.get("data"));
      assertEquals(Long.MAX_VALUE, first.getLong("big"));
      assertEquals(new BigInteger("9223372036854775807"), first.getBigInteger("big"));
      Map<String, Object> second = res.results().get(1);
      assertEquals(2L, second.get("id"));
      assertNull(second.get("big"));
      assertEquals(0L, second.get("flag"));
      assertTrue(second.containsKey("data"));
      assertEquals(new Meta(1, Long.MAX_VALUE, 0.5, null), res.meta());
      assertEquals(Optional.of(first), bound.first());
      assertEquals("9223372036854775807", bound.first("big"));
      assertThrows(InvalidRequestException.class, () -> bound.first("nope"));
      assertEquals(Arrays.asList(2L, null, 0L, null), bound.raw().get(1));
      assertEquals(1, bound.run().meta().changes());
      List<Result> results = db.batch(db.prepare("insert 1"), db.prepare("update 2").bind("x"));
      assertEquals(2, results.size());
      assertEquals(
          Json.parse(
              "{\"batch\": [{\"sql\": \"insert 1\", \"params\": []}, {\"sql\": \"update 2\","
                  + " \"params\": [\"x\"]}]}"),
          proxy.last().json());
      assertEquals(List.of(), db.batch(List.of()));
      ExecResult ex = db.exec("create table a (x); -- comment\n insert into a values (';'); ;");
      assertEquals(2, ex.count());
      assertEquals(1.0, ex.durationMs());
      List<String> sqls = new ArrayList<>();
      for (JsonValue s : proxy.last().json().get("batch").asArray()) {
        sqls.add(s.get("sql").asString());
      }
      assertEquals(List.of("create table a (x)", "-- comment\n insert into a values (';')"), sqls);
      assertEquals(new ExecResult(0, 0.0), db.exec(" ; -- nothing"));
      InvalidRequestException param =
          assertThrows(
              InvalidRequestException.class, () -> db.prepare("select ?").bind(new Object()).all());
      assertTrue(param.getMessage().contains("parameter 1"), param.getMessage());
      SQLite other = proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}").sqlite("cache");
      InvalidRequestException belongs =
          assertThrows(InvalidRequestException.class, () -> db.batch(other.prepare("select 1")));
      assertTrue(belongs.getMessage().contains("belongs to"));
    }
  }

  record Item(long id, BigInteger big, boolean flag, byte[] data, Optional<String> note) {}

  record Missing(long id, String nope) {}

  @Test
  void rowsMapToRecords() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/sqlite/cache/query",
          Answer.json(
              "{\"results\": ["
                  + result(
                      "[\"id\", \"big\", \"flag\", \"data\", \"at\", \"doc\"]",
                      "[[1, \"18446744073709551616\", 1, {\"blob\": \"AP8=\"},"
                          + " \"2026-01-02T03:04:05Z\", \"{\\\"a\\\": [1]}\"],"
                          + " [2, 3, 0, null, null, null]]",
                      "")
                  + "]}"));
      SQLite db = proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}").sqlite("cache");
      List<Item> items = db.prepare("select").allAs(Item.class);
      assertEquals(2, items.size());
      assertEquals(new BigInteger("18446744073709551616"), items.get(0).big());
      assertTrue(items.get(0).flag());
      assertArrayEquals(new byte[] {0, (byte) 0xff}, items.get(0).data());
      assertEquals(Optional.empty(), items.get(0).note());
      assertEquals(BigInteger.valueOf(3), items.get(1).big());
      assertNull(items.get(1).data());
      assertEquals(2L, db.prepare("select").firstAs(Item.class).orElseThrow().id() + 1);
      Row row = db.prepare("select").first().orElseThrow();
      assertEquals(Instant.parse("2026-01-02T03:04:05Z"), row.get("at", Instant.class));
      assertEquals(Json.parse("{\"a\":[1]}"), row.get("doc", JsonObject.class));
      assertEquals(Integer.valueOf(1), row.get("id", Integer.class));
      assertEquals("1", row.getString("id"));
      assertEquals(Boolean.TRUE, row.getBoolean("flag"));
      assertThrows(IllegalArgumentException.class, () -> row.getLong("big"));
      assertThrows(IllegalArgumentException.class, () -> row.get("nope"));
      assertThrows(IllegalArgumentException.class, () -> row.getString("data"));
      IllegalArgumentException missing =
          assertThrows(IllegalArgumentException.class, () -> row.to(Missing.class));
      assertTrue(missing.getMessage().contains("no column nope"), missing.getMessage());
    }
  }

  @Test
  void emptyResultsAndErrors() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/sqlite/cache/query",
          Answer.json("{\"results\": [" + result("[\"n\"]", "[]", "") + "]}"));
      proxy.on("POST", "/v1/sqlite/bad/query", FakeProxy.error(400, "sql", "no such table: x"));
      proxy.on("POST", "/v1/sqlite/short/query", Answer.json("{\"results\": []}"));
      proxy.on(
          "POST",
          "/v1/sqlite/broken/query",
          Answer.json("{\"results\": [{\"columns\": [\"a\"], \"rows\": [[[1]]]}]}"));
      Env env =
          proxy.env(
              "{\"cache\": {\"kind\": \"sqlite\"}, \"bad\": {\"kind\": \"sqlite\"}, \"short\":"
                  + " {\"kind\": \"sqlite\"}, \"broken\": {\"kind\": \"sqlite\"}}");
      assertEquals(Optional.empty(), env.sqlite("cache").prepare("select 1").first());
      assertNull(env.sqlite("cache").prepare("select 1").first("n"));
      SQLiteException sql =
          assertThrows(
              SQLiteException.class, () -> env.sqlite("bad").prepare("select * from x").all());
      assertEquals("sql", sql.code());
      assertEquals("no such table: x", sql.message());
      assertEquals(400, sql.status());
      assertEquals("bad", sql.binding());
      assertThrows(UnavailableException.class, () -> env.sqlite("short").prepare("select 1").all());
      assertThrows(
          UnavailableException.class, () -> env.sqlite("broken").prepare("select 1").all());
    }
  }

  @Test
  void theQueryApiDirectly() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST", "/query", Answer.json("{\"results\": [" + result("[\"x\"]", "[[1]]", "") + "]}"));
      Env env =
          Env.builder()
              .environment(Map.of())
              .binding(
                  "local",
                  BindingConfig.builder(Kind.SQLITE)
                      .queryUrl(proxy.url + "/query")
                      .token("s3")
                      .build())
              .build();
      assertEquals(1L, env.sqlite("local").prepare("select 1 as x").first("x"));
      assertEquals("Bearer s3", proxy.last().header("authorization"));
      assertEquals("/query", proxy.last().path());
    }
  }

  @Test
  void bindingNamesAreEscapedInThePath() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST", "/v1/sqlite/a%20b%2Fc/query", Answer.json("{\"results\": [" + empty() + "]}"));
      Env env = proxy.env("{\"a b/c\": {\"kind\": \"sqlite\"}}");
      env.sqlite("a b/c").prepare("select 1").run();
      assertEquals("/v1/sqlite/a%20b%2Fc/query", proxy.last().path());
    }
  }

  @Test
  void splitStatements() {
    assertEquals(List.of(), SqlSplit.statements(""));
    assertEquals(List.of(), SqlSplit.statements(" ; -- x\n ; /* y; */"));
    assertEquals(List.of("a", "b"), SqlSplit.statements("a; b"));
    assertEquals(
        List.of("select 'a;b'", "select \"c;d\"", "select `e;f`", "select [g;h]"),
        SqlSplit.statements("select 'a;b'; select \"c;d\"; select `e;f`; select [g;h]"));
    assertEquals(List.of("select 'it''s;'", "x"), SqlSplit.statements("select 'it''s;'; x"));
    assertEquals(
        List.of("do $fn$ a; b $fn$", "select $$c;d$$", "e"),
        SqlSplit.statements("do $fn$ a; b $fn$; select $$c;d$$; e"));
    assertEquals(List.of("select 'open"), SqlSplit.statements("select 'open"));
  }

  @Test
  void sessionsSendTheLargestBookmark() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      List<String> sessions = new ArrayList<>();
      List<String> bookmarks =
          new ArrayList<>(
              Arrays.asList(
                  "0000000000000001-0000000000000005", "0000000000000001-0000000000000003", null));
      List<Boolean> primary = new ArrayList<>(List.of(true, false, true));
      proxy.on(
          "POST",
          "/v1/sqlite/cache/query",
          r -> {
            sessions.add(r.header("x-opngw-session"));
            String bookmark = bookmarks.remove(0);
            return Answer.json(
                "{\"results\": ["
                    + result("[]", "[]", "\"served_by_primary\": " + primary.remove(0))
                    + "]"
                    + (bookmark == null ? "" : ", \"bookmark\": \"" + bookmark + "\"")
                    + "}");
          });
      SQLite db = proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}").sqlite("cache");
      assertEquals(Boolean.TRUE, db.prepare("select 1").run().meta().servedByPrimary());
      SQLiteSession session = db.withSession();
      assertEquals(Optional.empty(), session.bookmark());
      assertEquals(
          Boolean.FALSE, session.prepare("select ?").bind(1).all().meta().servedByPrimary());
      assertEquals(Optional.of("0000000000000001-0000000000000003"), session.bookmark());
      session.batch(session.prepare("select 2"));
      assertEquals(Optional.of("0000000000000001-0000000000000003"), session.bookmark());
      assertEquals(
          Arrays.asList(null, "first-unconstrained", "0000000000000001-0000000000000003"),
          sessions);
    }
  }

  @Test
  void sessionsFromABookmarkOnOldServers() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      List<String> sessions = new ArrayList<>();
      proxy.on(
          "POST",
          "/v1/sqlite/cache/query",
          r -> {
            sessions.add(r.header("x-opngw-session"));
            return Answer.json("{\"results\": [" + empty() + "]}");
          });
      SQLite db = proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}").sqlite("cache");
      Result first = db.withSession(SQLite.FIRST_PRIMARY).prepare("select 1").run();
      assertNull(first.meta().servedByPrimary());
      SQLiteSession later = db.withSession("00000000000000aa-0000000000000001");
      later.prepare("select 1").first();
      later.prepare("select 1").raw();
      assertEquals(Optional.empty(), later.bookmark());
      assertEquals(
          List.of(
              "first-primary",
              "00000000000000aa-0000000000000001",
              "00000000000000aa-0000000000000001"),
          sessions);
    }
  }

  @Test
  void sessionsAreSafeForConcurrentUse() throws Exception {
    try (FakeProxy proxy = new FakeProxy()) {
      AtomicInteger count = new AtomicInteger();
      proxy.on(
          "POST",
          "/v1/sqlite/cache/query",
          r ->
              Answer.json(
                  "{\"results\": ["
                      + empty()
                      + "], \"bookmark\": \""
                      + String.format("%016x-%016x", 0, count.incrementAndGet())
                      + "\"}"));
      SQLiteSession session =
          proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}").sqlite("cache").withSession();
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        for (int i = 0; i < 16; i++) {
          pool.submit(() -> session.prepare("select 1").run());
        }
      }
      assertEquals(Optional.of(String.format("%016x-%016x", 0, 16)), session.bookmark());
    }
  }

  @Test
  void resultsAreValues() {
    Row a = new Row(List.of("x"), List.<Object>of(new byte[] {1}));
    Row b = new Row(List.of("x"), List.<Object>of(new byte[] {1}));
    assertEquals(a, b);
    assertEquals(a.hashCode(), b.hashCode());
    assertEquals("Row{x=<1 bytes>}", a.toString());
    Result r = new Result(List.of("x"), List.of(a), new Meta(0, 0, 0, null));
    assertEquals(1, r.raw().size());
    assertEquals(List.of(Map.of("x", a.get(0))), r.results());
    assertThrows(
        IllegalArgumentException.class, () -> new Row(List.of("x", "y"), List.<Object>of(1L)));
    assertEquals(JsonArray.EMPTY, Json.parse("[]"));
  }
}
