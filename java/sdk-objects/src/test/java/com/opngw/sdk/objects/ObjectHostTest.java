package com.opngw.sdk.objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.Env;
import com.opngw.sdk.InvocationResponse;
import com.opngw.sdk.Invocations;
import com.opngw.sdk.ObjectException;
import com.opngw.sdk.Sdk;
import com.opngw.sdk.TooLargeException;
import com.opngw.sdk.UnsupportedException;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import com.opngw.sdk.objects.FakeProxy.Answer;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Durable Object classes in a class host (opngw ADR-0121), ported from python/tests/test_objects.py
 * and objects/objects_test.go.
 */
class ObjectHostTest {
  static final String UK = "app1-production-C";
  static final String LOBBY = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";
  static final String BINDINGS =
      """
      {"counters": {"kind": "durable_object", "class_name": "Counter", "component": "api",
                    "runtime": "container", "unique_key": "app1-production-C"},
       "slow": {"kind": "durable_object", "class_name": "Slow", "component": "api",
                "runtime": "container", "unique_key": "app1-production-S"}}
      """;

  static final AtomicInteger CONSTRUCTED = new AtomicInteger();
  static final AtomicInteger ALARMS = new AtomicInteger();
  static final AtomicBoolean SLOW_FAILS = new AtomicBoolean();

  /** The class of most tests. */
  public static class Counter extends DurableObject {
    public Counter(State ctx, Env env) {
      super(ctx, env);
      CONSTRUCTED.incrementAndGet();
    }

    public long increment(long by) {
      Long n = ctx.storage().get("count", Long.class);
      long next = (n == null ? 0 : n) + by;
      ctx.storage().put("count", next);
      return next;
    }

    public List<Object> echo(Object... args) {
      return Arrays.asList(args);
    }

    public void fail() {
      throw new ObjectException("RangeError", "nope");
    }

    public String name() {
      return ctx.id().name();
    }

    public Object call(String other) {
      return env.durableObject("counters").getByName(other).call("increment", 1);
    }

    public void setAlarmAt(long ms) {
      ctx.storage().setAlarm(ms);
    }

    @Override
    public Response fetch(Request request) {
      if ("websocket".equals(request.header("upgrade"))) {
        WebSocket ws = ctx.acceptWebSocket(request, "room", "a");
        ws.serializeAttachment(Map.of("user", "ann"));
        return new Response(299, Map.of(), null);
      }
      ctx.storage().setAlarm(1800000000000L);
      Map<String, Object> got = new LinkedHashMap<>();
      got.put("url", request.url());
      got.put("method", request.method());
      got.put("authorization", request.header("authorization"));
      got.put("headers", new ArrayList<>(request.headers().map().keySet()));
      got.put("body", request.text());
      return Response.json(got, 201);
    }

    @Override
    public void alarm(AlarmInfo info) {
      ALARMS.incrementAndGet();
      if (info.retryCount() == 9) {
        throw new IllegalStateException("alarm failed");
      }
    }

    @Override
    public void webSocketMessage(WebSocket ws, String message) {
      @SuppressWarnings("unchecked")
      Map<String, Object> att = (Map<String, Object>) ws.deserializeAttachment();
      ws.send(message + " from " + att.get("user") + " " + String.join(",", ws.tags()));
    }

    @Override
    public void webSocketClose(WebSocket ws, int code, String reason, boolean wasClean) {
      ws.close(code, reason);
    }
  }

  /** A class whose constructor holds its first event. */
  public static class Slow extends DurableObject {
    public Slow(State ctx, Env env) {
      super(ctx, env);
      try {
        ctx.blockConcurrencyWhile(
            () -> {
              if (SLOW_FAILS.get()) {
                throw new IllegalStateException("setup failed");
              }
              return null;
            });
      } catch (Exception e) {
        // the event fails anyway
      }
    }

    public String ping() {
      return "pong";
    }
  }

  @TempDir Path dir;
  FakeProxy proxy;
  Env env;
  ObjectHost host;
  Invocations invocations;

  @BeforeEach
  void setUp() throws Exception {
    proxy = new FakeProxy();
    env = proxy.env(BINDINGS);
    host = hostWith(Duration.ofSeconds(10));
    proxy.on("*", "/v1/objects/counters/", r -> Answer.status(204, Map.of()));
    proxy.on(
        "POST",
        "/v1/objects/counters/",
        r -> {
          if (!r.path().contains("/rpc/")) {
            return Answer.status(204, Map.of());
          }
          String[] parts = r.path().split("/");
          Map<String, String> h = new LinkedHashMap<>(Map.of("x-opngw-object-namespace", UK));
          if (r.header("x-opngw-object-name") != null) {
            h.put("x-opngw-object-name", r.header("x-opngw-object-name"));
          }
          InvocationResponse answer =
              call(
                  "POST",
                  "/.opngw/v1/objects/Counter/" + parts[4] + "/rpc/" + parts[6],
                  r.text(),
                  h);
          Map<String, String> headers = new LinkedHashMap<>();
          answer.headers().forEach((k, v) -> headers.put(k, v.get(0)));
          return new Answer(answer.status(), answer.body(), headers);
        });
    proxy.on(
        "GET",
        "/v1/objects/counters/" + LOBBY + "/websockets?",
        Answer.json(
            "{\"websockets\": [{\"id\": \"ws2\", \"tags\": [\"room\"],"
                + " \"attachment\": {\"$opngw\": \"bytes\", \"v\": \"AQ==\"}}]}"));
    proxy.on(
        "GET",
        "/v1/objects/counters/" + LOBBY + "/websockets/ws2/auto",
        Answer.json("{\"time\": 1800000000000}"));
  }

  ObjectHost hostWith(Duration evictAfter) {
    if (host != null) {
      host.close();
    }
    host =
        ObjectHost.builder(env)
            .register(Counter.class, Counter::new)
            .register(Slow.class, Slow::new)
            .directory(dir)
            .evictAfter(evictAfter)
            .build();
    invocations = Invocations.builder().objectHost(host).token("token").build();
    return host;
  }

  @AfterEach
  void tearDown() {
    host.close();
    proxy.close();
  }

  InvocationResponse call(String method, String path, String body, Map<String, String> headers) {
    Map<String, List<String>> h = new LinkedHashMap<>();
    h.put("authorization", List.of("Bearer token"));
    headers.forEach((k, v) -> h.put(k, List.of(v)));
    InvocationResponse answer =
        invocations.handle(method, path, h, body.getBytes(StandardCharsets.UTF_8));
    assertNotNull(answer);
    return answer;
  }

  InvocationResponse call(String method, String path, String body) {
    return call(method, path, body, Map.of("x-opngw-object-namespace", UK));
  }

  List<String> log() {
    List<String> out = new ArrayList<>();
    for (FakeProxy.Request r : proxy.requests) {
      out.add(
          r.method()
              + " "
              + r.path()
              + " "
              + nz(r.header("content-type"))
              + " "
              + nz(r.header("x-opngw-object-chain"))
              + " "
              + r.text());
    }
    return out;
  }

  static String nz(String s) {
    return s == null ? "" : s;
  }

  @Test
  void registryAndErrors() {
    InvocationResponse res = call("GET", "/.opngw/v1/objects", "", Map.of());
    assertEquals(
        Json.parse(
            "{\"sdk\": {\"language\": \"java\", \"version\": \""
                + Sdk.VERSION
                + "\"}, \"classes\": [\"Counter\", \"Slow\"]}"),
        res.json());
    res = call("POST", "/.opngw/v1/objects/Nope/" + LOBBY + "/rpc/x", "{\"args\":[]}");
    assertEquals(404, res.status());
    assertEquals("class_not_found", res.json().get("error").get("code").asString());
    res = call("POST", "/.opngw/v1/objects/Counter/ABC/rpc/x", "{\"args\":[]}");
    assertEquals(400, res.status());
    assertEquals("invalid", res.json().get("error").get("code").asString());
    assertNull(
        invocations.handle(
            "GET", "/.opngw/v1/objects", Map.of("authorization", List.of("Bearer x")), null));
    assertEquals(List.of("Counter", "Slow"), host.classNames());
  }

  @Test
  void rpcAndStorageFile() throws Exception {
    String path = "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/";
    Map<String, String> named =
        Map.of("x-opngw-object-namespace", UK, "x-opngw-object-name", "lobby");
    for (String want : List.of("{\"result\":2}", "{\"result\":4}")) {
      InvocationResponse res = call("POST", path + "increment", "{\"args\":[2]}", named);
      assertEquals(200, res.status());
      assertEquals(want, res.text());
      assertEquals("none", res.header("x-opngw-alarm"));
    }
    InvocationResponse res =
        call(
            "POST",
            path + "echo",
            "{\"args\":[{\"$opngw\":\"bytes\",\"v\":\"AQ==\"},"
                + "{\"$opngw\":\"bigint\",\"v\":\"18446744073709551616\"},null]}");
    assertEquals(
        "{\"result\":[{\"$opngw\":\"bytes\",\"v\":\"AQ==\"},"
            + "{\"$opngw\":\"bigint\",\"v\":\"18446744073709551616\"},null]}",
        res.text());
    res = call("POST", path + "name", "{\"args\":[]}", named);
    assertEquals("{\"result\":\"lobby\"}", res.text());
    res = call("POST", path + "setAlarmAt", "{\"args\":[1800000000000]}", named);
    assertEquals("{\"result\":{\"$opngw\":\"undefined\"}}", res.text());
    Map<String, String> cases = new LinkedHashMap<>();
    cases.put("fail", "{\"exception\":{\"name\":\"RangeError\",\"message\":\"nope\"}}");
    for (String m : List.of("missing", "fetch", "constructor", "wait", "hashCode")) {
      cases.put(
          m,
          "{\"exception\":{\"name\":\"TypeError\",\"message\":"
              + "\"The RPC receiver does not implement the method \\\""
              + m
              + "\\\".\"}}");
    }
    for (Map.Entry<String, String> c : cases.entrySet()) {
      res = call("POST", path + c.getKey(), "{\"args\":[]}");
      assertEquals(200, res.status(), c.getKey());
      assertEquals(Json.parse(c.getValue()), res.json(), c.getKey());
    }
    try (Connection db = sqlite(dir.resolve(UK).resolve(LOBBY + ".sqlite"));
        Statement s = db.createStatement()) {
      try (ResultSet rs = s.executeQuery("SELECT value FROM _cf_KV WHERE key = 'count'")) {
        assertTrue(rs.next());
        assertArrayEquals("4".getBytes(StandardCharsets.UTF_8), rs.getBytes(1));
      }
      try (ResultSet rs = s.executeQuery("PRAGMA journal_mode")) {
        assertTrue(rs.next());
        assertEquals("wal", rs.getString(1));
      }
    }
  }

  @Test
  void rpcArgumentsAndResults() {
    String path = "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/";
    // a missing argument of a primitive parameter is its zero; extra ones are ignored
    assertEquals("{\"result\":0}", call("POST", path + "increment", "{\"args\":[]}").text());
    assertEquals("{\"result\":1}", call("POST", path + "increment", "{\"args\":[1,2]}").text());
    InvocationResponse res = call("POST", path + "increment", "{\"args\":[\"x\"]}");
    assertEquals("TypeError", res.json().get("exception").get("name").asString());
    assertEquals(
        "{\"result\":[1,\"a\"]}", call("POST", path + "echo", "{\"args\":[1,\"a\"]}").text());
  }

  @Test
  void chainOnCallsFromEvents() {
    InvocationResponse res =
        call(
            "POST",
            "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/call",
            "{\"args\":[\"other\"]}",
            Map.of("x-opngw-object-namespace", UK, "x-opngw-object-chain", UK + "/" + LOBBY));
    assertEquals("{\"result\":1}", res.text());
    List<String> log = log();
    assertEquals(1, log.size());
    assertTrue(log.get(0).startsWith("POST /v1/objects/counters/"), log.get(0));
    assertTrue(log.get(0).contains(" application/json " + UK + "/" + LOBBY + " "), log.get(0));
  }

  @Test
  void fetchEvent() {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("x-opngw-object-namespace", UK);
    h.put("x-opngw-object-url", "https://counters/x?y=1");
    h.put("x-opngw-object-authorization", "Bearer user");
    h.put("x-opngw-object-chain", "a/b");
    h.put("x-custom", "1");
    InvocationResponse res =
        call("PUT", "/.opngw/v1/objects/Counter/" + LOBBY + "/fetch", "hello", h);
    assertEquals(201, res.status());
    JsonValue got = res.json();
    assertEquals("https://counters/x?y=1", got.get("url").asString());
    assertEquals("PUT", got.get("method").asString());
    assertEquals("Bearer user", got.get("authorization").asString());
    assertEquals("hello", got.get("body").asString());
    List<String> names = new ArrayList<>();
    for (JsonValue v : ((com.opngw.sdk.json.JsonArray) got.get("headers")).elements()) {
      names.add(v.asString());
    }
    assertTrue(names.stream().noneMatch(n -> n.startsWith("x-opngw-")), names.toString());
    assertTrue(names.contains("x-custom"), names.toString());
    assertEquals("1800000000000", res.header("x-opngw-alarm"));
  }

  @Test
  void storageApi() throws Exception {
    Storage s = host.openStorage(UK, LOBBY, "lobby");
    try {
      Instant when = Instant.ofEpochMilli(1800000000123L);
      Map<String, Object> entries = new LinkedHashMap<>();
      entries.put("a", 1);
      entries.put("b", "two");
      entries.put("c", new byte[] {3});
      entries.put("d", when);
      entries.put("pre:1", true);
      entries.put("pre:2", null);
      s.put(entries);
      assertEquals("two", s.get("b"));
      assertNull(s.get("zz"));
      Map<String, Object> many = s.get(List.of("a", "c", "d", "zz"));
      assertEquals(List.of("a", "c", "d"), new ArrayList<>(many.keySet()));
      assertEquals(1L, many.get("a"));
      assertArrayEquals(new byte[] {3}, (byte[]) many.get("c"));
      assertEquals(when, many.get("d"));

      assertEquals("a,b,c,d,pre:1,pre:2", keys(s, ListOptions.defaults()));
      assertEquals("pre:1,pre:2", keys(s, ListOptions.defaults().withPrefix("pre:")));
      assertEquals("b,c", keys(s, ListOptions.defaults().withStart("b").withEnd("d")));
      assertEquals("c,d", keys(s, ListOptions.defaults().withStartAfter("b").withLimit(2)));
      assertEquals("pre:2,pre:1,d", keys(s, ListOptions.defaults().withReverse(true).withLimit(3)));
      assertTrue(s.delete("a"));
      assertFalse(s.delete("a"));
      assertEquals(2, s.delete(List.of("b", "c", "zz")));
      assertThrows(TooLargeException.class, () -> s.put("k".repeat(2049), 1));
      assertThrows(UnsupportedException.class, () -> s.put("f", new Object()));

      SqlStorage q = s.sql();
      q.exec("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB, score REAL)");
      Cursor ins =
          q.exec(
              "INSERT INTO t (name, data, score) VALUES (?, ?, ?), (?, ?, ?)",
              "x",
              new byte[] {1},
              1.5,
              "y",
              null,
              2);
      assertEquals(2, ins.rowsWritten());
      Cursor c =
          q.exec("SELECT id, name, data, score FROM t ORDER BY id -- comment; with a semicolon");
      assertEquals(List.of("id", "name", "data", "score"), c.columnNames());
      assertEquals(2, c.rowsRead());
      assertEquals(0, c.rowsWritten());
      Map<String, Object> first = c.next();
      assertEquals(1L, first.get("id"));
      assertEquals("x", first.get("name"));
      assertArrayEquals(new byte[] {1}, (byte[]) first.get("data"));
      assertEquals(1.5, first.get("score"));
      assertEquals(List.of(Arrays.asList(2L, "y", null, 2.0)), c.raw());
      assertEquals(Map.of("n", 2L), q.exec("SELECT count(*) AS n FROM t").one());
      assertThrows(ObjectException.class, () -> q.exec("SELECT * FROM t").one());
      List<Object> names = new ArrayList<>();
      for (Map<String, Object> row : q.exec("SELECT name FROM t ORDER BY id")) {
        names.add(row.get("name"));
      }
      assertEquals(List.of("x", "y"), names);
      for (String bad :
          List.of(
              "SELECT * FROM _cf_KV",
              "select * from \"_CF_kv\"",
              "SELECT 1; SELECT 2",
              "DELETE FROM [_cf_KV]")) {
        assertThrows(ObjectException.class, () -> q.exec(bad), bad);
      }
      assertEquals(Map.of("a", "_cf_KV; x"), q.exec("SELECT '_cf_KV; x' AS a;").one());
      assertTrue(q.databaseSize() > 0);
      assertThrows(IllegalArgumentException.class, () -> q.exec("SELECT ?", new Object()));

      assertThrows(
          IllegalStateException.class,
          () ->
              s.transaction(
                  () -> {
                    q.exec("INSERT INTO t (name) VALUES ('z')");
                    s.put("tx", 1);
                    throw new IllegalStateException("roll back");
                  }));
      assertEquals(Map.of("n", 2L), q.exec("SELECT count(*) AS n FROM t").one());
      assertNull(s.get("tx"));
      assertEquals(
          "done",
          s.transaction(
              () -> {
                s.put("tx", 2);
                return "done";
              }));
      assertEquals(2L, s.get("tx"));

      assertNull(s.getAlarm());
      s.setAlarm(Instant.ofEpochSecond(1800000000L));
      try (Connection meta = sqlite(dir.resolve(UK).resolve("metadata.sqlite"));
          Statement st = meta.createStatement();
          ResultSet rs =
              st.executeQuery(
                  "SELECT scheduled_time, actor_name FROM _cf_ALARM WHERE actor_id = '"
                      + LOBBY
                      + "'")) {
        assertTrue(rs.next());
        assertEquals(1800000000000000000L, rs.getLong(1));
        assertEquals("lobby", rs.getString(2));
      }
      assertEquals(1800000000000L, s.getAlarm());
      s.deleteAll();
      assertEquals(Map.of(), s.list());
      assertThrows(ObjectException.class, () -> q.exec("SELECT * FROM t"));
      assertNotNull(s.getAlarm());
      s.deleteAlarm();
      assertNull(s.getAlarm());
      s.sync();
    } finally {
      s.close();
    }
  }

  static String keys(Storage s, ListOptions options) {
    return String.join(",", s.list(options).keySet());
  }

  @Test
  void statementGuard() {
    SqlStorage.checkStatement("SELECT \"a\"\"_cf_\" FROM t; ; -- x");
    SqlStorage.checkStatement("SELECT 1 /* ; SELECT 2 */");
    SqlStorage.checkStatement("SELECT [x]] FROM t");
    assertThrows(ObjectException.class, () -> SqlStorage.checkStatement("SELECT `_cf_x`"));
    assertThrows(ObjectException.class, () -> SqlStorage.checkStatement("SELECT 1; x"));
    ObjectException e =
        assertThrows(ObjectException.class, () -> SqlStorage.checkStatement("PRAGMA _cf_KV"));
    assertEquals("Error", e.name());
    assertTrue(e.message().endsWith("SQLITE_AUTH"), e.message());
  }

  @Test
  void alarms() {
    Map<String, String> named =
        Map.of("x-opngw-object-namespace", UK, "x-opngw-object-name", "lobby");
    InvocationResponse res =
        call(
            "POST",
            "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/setAlarmAt",
            "{\"args\":[1800000000000]}",
            named);
    assertEquals("1800000000000", res.header("x-opngw-alarm"));
    assertEquals(
        Json.parse(
            "{\"alarms\": [{\"namespace\": \""
                + UK
                + "\", \"id\": \""
                + LOBBY
                + "\", \"name\": \"lobby\", \"time\": 1800000000000}]}"),
        call("GET", "/.opngw/v1/objects/alarms", "", Map.of()).json());
    int before = ALARMS.get();
    res =
        call(
            "POST",
            "/.opngw/v1/objects/Counter/" + LOBBY + "/alarm",
            "{\"retry_count\": 9, \"is_retry\": true}");
    assertEquals(500, res.status());
    assertTrue(res.text().contains("alarm failed"), res.text());
    assertEquals("1800000000000", res.header("x-opngw-alarm"));
    res =
        call(
            "POST",
            "/.opngw/v1/objects/Counter/" + LOBBY + "/alarm",
            "{\"retry_count\": 0, \"is_retry\": false}");
    assertEquals(204, res.status());
    assertEquals("none", res.header("x-opngw-alarm"));
    assertEquals(before + 2, ALARMS.get());
    assertEquals(
        Json.parse("{\"alarms\": []}"),
        call("GET", "/.opngw/v1/objects/alarms", "", Map.of()).json());
  }

  @Test
  void webSockets() {
    String base = "/.opngw/v1/objects/Counter/" + LOBBY;
    Map<String, String> h = new LinkedHashMap<>();
    h.put("x-opngw-object-namespace", UK);
    h.put("upgrade", "websocket");
    h.put("sec-websocket-key", "k");
    h.put("x-opngw-websocket-id", "0123456789abcdef0123456789abcdef");
    h.put("x-opngw-object-url", "http://counters/ws");
    InvocationResponse res = call("GET", base + "/fetch", "", h);
    assertEquals(200, res.status());
    assertEquals(
        Json.parse("{\"tags\": [\"room\", \"a\"], \"attachment\": {\"user\": \"ann\"}}"),
        Json.parse(res.header("x-opngw-websocket-accept")));
    assertEquals(List.of(), log());
    res =
        call(
            "POST",
            base + "/websocket/message",
            "{\"websocket\": {\"id\": \"ws1\", \"tags\": [\"room\"], \"attachment\":"
                + " {\"user\": \"bob\"}}, \"message\": \"hi\"}");
    assertEquals(204, res.status());
    res =
        call(
            "POST",
            base + "/websocket/close",
            "{\"websocket\": {\"id\": \"ws1\", \"tags\": [], \"attachment\": null}, \"code\": 1000,"
                + " \"reason\": \"bye\", \"was_clean\": true}");
    assertEquals(204, res.status());
    res = call("POST", base + "/websocket/message", "{\"message\": \"hi\"}");
    assertEquals(400, res.status());
    String prefix = "/v1/objects/counters/" + LOBBY;
    assertEquals(
        List.of(
            "POST " + prefix + "/websockets/ws1/send text/plain; charset=utf-8  hi from bob room",
            "POST "
                + prefix
                + "/websockets/ws1/close application/json  {\"code\":1000,\"reason\":\"bye\"}"),
        log());
    State state = host.live(UK, LOBBY).state;
    List<WebSocket> sockets = state.getWebSockets("room");
    assertEquals(List.of("ws2"), sockets.stream().map(WebSocket::id).toList());
    assertArrayEquals(new byte[] {1}, (byte[]) sockets.get(0).deserializeAttachment());
    assertEquals(List.of("room"), state.getTags(sockets.get(0)));
    sockets.get(0).serializeAttachment(7);
    sockets.get(0).send(new byte[] {9});
    state.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
    state.setWebSocketAutoResponse(null);
    assertEquals(
        Instant.ofEpochMilli(1800000000000L),
        state.getWebSocketAutoResponseTimestamp(sockets.get(0)));
    assertEquals(
        List.of(
            "GET " + prefix + "/websockets?tag=room   ",
            "PUT " + prefix + "/websockets/ws2/attachment application/json  7",
            "POST " + prefix + "/websockets/ws2/send application/octet-stream  \t",
            "PUT "
                + prefix
                + "/auto-response application/json  {\"request\":\"ping\",\"response\":\"pong\"}",
            "DELETE " + prefix + "/auto-response   ",
            "GET " + prefix + "/websockets/ws2/auto-response-timestamp   "),
        log().subList(2, log().size()));
    assertThrows(
        ObjectException.class,
        () -> state.acceptWebSocket(new Request("GET", "http://x/", Map.of(), null)));
    assertThrows(ObjectException.class, () -> sockets.get(0).serializeAttachment("x".repeat(3000)));
  }

  @Test
  void eviction() throws Exception {
    hostWith(Duration.ofMillis(50));
    int start = CONSTRUCTED.get();
    String path = "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/increment";
    call("POST", path, "{\"args\":[1]}");
    call("POST", path, "{\"args\":[1]}");
    assertEquals(start + 1, CONSTRUCTED.get());
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (host.liveCount() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(0, host.liveCount());
    assertEquals("{\"result\":3}", call("POST", path, "{\"args\":[1]}").text());
    assertEquals(start + 2, CONSTRUCTED.get());
  }

  @Test
  void blockConcurrencyWhileFailureResets() {
    String path = "/.opngw/v1/objects/Slow/" + LOBBY + "/rpc/ping";
    Map<String, String> ns = Map.of("x-opngw-object-namespace", "app1-production-S");
    SLOW_FAILS.set(true);
    try {
      InvocationResponse res = call("POST", path, "{\"args\":[]}", ns);
      assertEquals(500, res.status());
      assertTrue(res.text().contains("setup failed"), res.text());
    } finally {
      SLOW_FAILS.set(false);
    }
    assertEquals("{\"result\":\"pong\"}", call("POST", path, "{\"args\":[]}", ns).text());
    assertTrue(Files.exists(dir.resolve("app1-production-S").resolve(LOBBY + ".sqlite")));
  }

  @Test
  void blockConcurrencyWhileHoldsEvents() throws Exception {
    String path = "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/increment";
    call("POST", path, "{\"args\":[0]}");
    State state = host.live(UK, LOBBY).state;
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch started = new CountDownLatch(1);
    Thread blocked =
        Thread.startVirtualThread(
            () -> {
              try {
                state.blockConcurrencyWhile(
                    () -> {
                      started.countDown();
                      release.await();
                      return null;
                    });
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    started.await();
    List<Integer> answered = new CopyOnWriteArrayList<>();
    Thread event =
        Thread.startVirtualThread(
            () -> answered.add(call("POST", path, "{\"args\":[1]}").status()));
    Thread.sleep(100);
    assertEquals(List.of(), answered);
    release.countDown();
    blocked.join();
    event.join();
    assertEquals(List.of(200), answered);
  }

  @Test
  void blockConcurrencyWhileTimesOut() throws Exception {
    host.close();
    host =
        ObjectHost.builder(env)
            .register(Counter.class, Counter::new)
            .directory(dir)
            .blockConcurrencyTimeout(Duration.ofMillis(50))
            .build();
    invocations = Invocations.builder().objectHost(host).token("token").build();
    String path = "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/increment";
    call("POST", path, "{\"args\":[0]}");
    State state = host.live(UK, LOBBY).state;
    ObjectException e =
        assertThrows(
            ObjectException.class,
            () ->
                state.blockConcurrencyWhile(
                    () -> {
                      Thread.sleep(5000);
                      return null;
                    }));
    assertTrue(e.message().contains("the object was reset"), e.message());
    assertNull(host.live(UK, LOBBY));
  }

  @Test
  void waitUntilKeepsTheObject() throws Exception {
    hostWith(Duration.ofMillis(200));
    String path = "/.opngw/v1/objects/Counter/" + LOBBY + "/rpc/increment";
    call("POST", path, "{\"args\":[0]}");
    State state = host.live(UK, LOBBY).state;
    CountDownLatch release = new CountDownLatch(1);
    state.waitUntil(
        () -> {
          try {
            release.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    Thread.sleep(500);
    assertEquals(1, host.liveCount());
    release.countDown();
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (host.liveCount() > 0 && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(0, host.liveCount());
  }

  @Test
  void isObjectHost() {
    assertFalse(ObjectHost.isObjectHost(env));
    Env hosted = Env.builder().environment(Map.of("OPNGW_OBJECT_HOST", "1")).build();
    assertTrue(ObjectHost.isObjectHost(hosted));
  }

  @Test
  void bigIntegersSurviveStorage() throws Exception {
    Storage s = host.openStorage(UK, LOBBY, null);
    try {
      BigInteger big = new BigInteger("18446744073709551616");
      s.put("big", big);
      assertEquals(big, s.get("big"));
      assertEquals(Map.of("big", big), s.list());
    } finally {
      s.close();
    }
  }

  static Connection sqlite(Path path) throws Exception {
    return new org.sqlite.JDBC().connect("jdbc:sqlite:" + path, new Properties());
  }
}
