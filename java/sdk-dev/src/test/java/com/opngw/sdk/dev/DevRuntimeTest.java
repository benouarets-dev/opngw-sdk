package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.BindingConfig;
import com.opngw.sdk.Bucket;
import com.opngw.sdk.BucketGetOptions;
import com.opngw.sdk.BucketListOptions;
import com.opngw.sdk.BucketListVersionsOptions;
import com.opngw.sdk.BucketObject;
import com.opngw.sdk.BucketObjectBody;
import com.opngw.sdk.BucketPutOptions;
import com.opngw.sdk.BucketRange;
import com.opngw.sdk.BucketVersionListing;
import com.opngw.sdk.Env;
import com.opngw.sdk.HttpMetadata;
import com.opngw.sdk.InvalidRequestException;
import com.opngw.sdk.Invocations;
import com.opngw.sdk.KeyNotFoundException;
import com.opngw.sdk.Kind;
import com.opngw.sdk.Kv;
import com.opngw.sdk.KvPutOptions;
import com.opngw.sdk.Message;
import com.opngw.sdk.MessageBatch;
import com.opngw.sdk.NotModifiedException;
import com.opngw.sdk.ObjectNotFoundException;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.PreconditionFailedException;
import com.opngw.sdk.QueueMessage;
import com.opngw.sdk.RangeNotSatisfiableException;
import com.opngw.sdk.RequestBody;
import com.opngw.sdk.Result;
import com.opngw.sdk.Row;
import com.opngw.sdk.SQLite;
import com.opngw.sdk.SQLiteException;
import com.opngw.sdk.SQLiteSession;
import com.opngw.sdk.ServiceResponse;
import com.opngw.sdk.WrongKindException;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The dev runtime (python/tests/test_dev.py and dev/dev_test.go). */
class DevRuntimeTest {
  static final Instant START = Instant.parse("2026-12-04T10:00:00Z");

  static DevRuntime.Builder dev() {
    return DevRuntime.builder().clock(DevClock.virtual(START));
  }

  @Test
  void sqliteHasD1Semantics(@TempDir Path dir) {
    try (DevRuntime r =
            dev().dir(dir.toString()).binding("db", DevBinding.of(Kind.SQLITE)).start();
        Env env = r.env()) {
      SQLite db = env.sqlite("db");
      db.exec(
          "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB); INSERT INTO t (id, name)"
              + " VALUES (9007199254740993, 'big')");
      Result run =
          db.prepare("INSERT INTO t (name, data) VALUES (?, ?)").bind("x", new byte[] {1, 2}).run();
      assertEquals(9007199254740994L, run.meta().lastRowId());
      assertEquals(1, run.meta().changes());
      assertEquals(Boolean.TRUE, run.meta().servedByPrimary());
      Row row =
          db.prepare("SELECT id, name, data FROM t WHERE name = ?").bind("x").first().orElseThrow();
      assertEquals(9007199254740994L, row.getLong("id"));
      assertEquals("x", row.getString("name"));
      assertArrayEquals(new byte[] {1, 2}, row.getBytes("data"));
      // A batch is one transaction.
      assertThrows(
          SQLiteException.class,
          () ->
              db.batch(
                  db.prepare("INSERT INTO t (name) VALUES ('a')"),
                  db.prepare("INSERT INTO nope VALUES (1)")));
      assertEquals(2L, ((Number) db.prepare("SELECT count(*) AS n FROM t").first("n")).longValue());
      Row types = db.prepare("SELECT 1.5 AS f, NULL AS z, ? AS t").bind(true).first().orElseThrow();
      assertEquals(1.5, types.getDouble("f").doubleValue());
      assertNull(types.get("z"));
      assertEquals(1L, types.getLong("t"));
    }
    assertTrue(Files.exists(dir.resolve("db.sqlite")));
  }

  @Test
  void sqliteSessionsAndBookmarks(@TempDir Path dir) throws Exception {
    try (DevRuntime r =
            dev().dir(dir.toString()).binding("db", DevBinding.of(Kind.SQLITE)).start();
        Env env = r.env()) {
      SQLite db = env.sqlite("db");
      SQLiteSession s = db.withSession(SQLite.FIRST_PRIMARY);
      s.prepare("CREATE TABLE t (x)").run();
      String first = s.bookmark().orElseThrow();
      Result meta = s.prepare("INSERT INTO t VALUES (1)").run();
      assertEquals(Boolean.TRUE, meta.meta().servedByPrimary());
      String second = s.bookmark().orElseThrow();
      assertEquals("0000000000000000-0000000000000001", first);
      assertTrue(second.compareTo(first) > 0);
      SQLiteSession next = db.withSession(second);
      Row row = next.prepare("SELECT count(*) AS n FROM t").first().orElseThrow();
      assertEquals(1L, row.getLong("n"));
      assertTrue(next.bookmark().orElseThrow().compareTo(second) >= 0);
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      for (String header : List.of("first-replica", "00000000000000AA-0000000000000001", "1-2")) {
        HttpResponse<String> res =
            client.send(
                HttpRequest.newBuilder(URI.create(r.url() + "/v1/sqlite/db/query"))
                    .header("x-opngw-session", header)
                    .POST(
                        HttpRequest.BodyPublishers.ofString("{\"sql\":\"SELECT 1\",\"params\":[]}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, res.statusCode(), header);
        assertTrue(res.body().contains("\"invalid\""), res.body());
      }
    }
  }

  @Test
  void bucketVersionsConditionsRanges() {
    try (DevRuntime r =
            dev()
                .binding("files", DevBinding.of(Kind.BUCKET))
                .binding("archive", DevBinding.builder(Kind.BUCKET).versioning(true).build())
                .start();
        Env env = r.env()) {
      Bucket files = env.bucket("files");
      BucketObject put =
          files.put(
              "a/b.txt",
              RequestBody.of("hello world"),
              BucketPutOptions.defaults()
                  .withHttpMetadata(HttpMetadata.none().withContentType("text/plain"))
                  .withCustomMetadata(Map.of("owner", "ada")));
      assertNull(put.versionId());
      try (BucketObjectBody got =
          files.get("a/b.txt", BucketGetOptions.defaults().withRange(BucketRange.of(6, 5)))) {
        assertEquals("world", got.text());
        assertEquals(11, got.size());
        assertEquals("ada", got.customMetadata().get("owner"));
        assertEquals("text/plain", got.httpMetadata().contentType());
      }
      assertThrows(
          NotModifiedException.class,
          () -> files.get("a/b.txt", BucketGetOptions.defaults().withIfNoneMatch(put.etag())));
      assertThrows(
          PreconditionFailedException.class,
          () ->
              files.put(
                  "a/b.txt", RequestBody.of("x"), BucketPutOptions.defaults().withIfMatch("nope")));
      assertThrows(
          RangeNotSatisfiableException.class,
          () -> files.get("a/b.txt", BucketGetOptions.defaults().withRange(BucketRange.from(50))));
      assertThrows(
          NotModifiedException.class,
          () ->
              files.get(
                  "a/b.txt", BucketGetOptions.defaults().withUploadedAfter(START.plusSeconds(1))));
      assertEquals(
          List.of("a/"),
          files.list(BucketListOptions.defaults().withDelimiter("/")).delimitedPrefixes());
      files.put("top", "x");
      assertEquals(1, files.list(BucketListOptions.defaults().withDelimiter("/")).objects().size());
      files.delete("top");
      assertThrows(ObjectNotFoundException.class, () -> files.head("top"));

      Bucket archive = env.bucket("archive");
      BucketObject v1 = archive.put("doc", "one");
      BucketObject v2 = archive.put("doc", "two");
      assertNotNull(v1.versionId());
      assertNotEquals(v1.versionId(), v2.versionId());
      try (BucketObjectBody old =
          archive.get("doc", BucketGetOptions.defaults().withVersionId(v1.versionId()))) {
        assertEquals("one", old.text());
        assertEquals(v1.versionId(), old.versionId());
      }
      assertEquals(v2.versionId(), archive.head("doc").versionId());
      archive.put("other", "x");
      archive.delete("doc");
      assertThrows(ObjectNotFoundException.class, () -> archive.head("doc"));
      BucketVersionListing page =
          archive.listVersions(BucketListVersionsOptions.defaults().withLimit(1));
      assertTrue(page.truncated());
      assertEquals("doc", page.cursor());
      assertEquals(3, page.versions().size());
      assertTrue(page.versions().get(0).deleteMarker());
      assertTrue(page.versions().get(0).latest());
      String marker = page.versions().get(0).versionId();
      assertThrows(ObjectNotFoundException.class, () -> archive.headVersion("doc", marker));
      BucketVersionListing next =
          archive.listVersions(BucketListVersionsOptions.defaults().withCursor(page.cursor()));
      assertEquals(1, next.versions().size());
      assertEquals("other", next.versions().get(0).key());
      assertFalse(next.truncated());
      // Removing the marker brings the newest version back.
      archive.deleteVersion("doc", marker);
      assertEquals(v2.versionId(), archive.head("doc").versionId());
    }
  }

  @Test
  void conditionsAndRanges() {
    assertEquals(0, new Conditions("", "", "", "").evaluate(null, false));
    State.Obj o =
        new State.Obj(
            1,
            "k",
            null,
            true,
            false,
            new byte[0],
            10,
            "abc",
            START.toEpochMilli(),
            Map.of(),
            Map.of());
    String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(START.atOffset(ZoneOffset.UTC));
    assertEquals(0, new Conditions("W/\"abc\", \"x\"", "", "", "").evaluate(o, false));
    assertEquals(412, new Conditions("\"x\"", "", "", "").evaluate(o, false));
    assertEquals(304, new Conditions("", "*", "", "").evaluate(o, false));
    assertEquals(412, new Conditions("", "*", "", "").evaluate(o, true));
    assertEquals(304, new Conditions("", "", "", date).evaluate(o, false));
    assertEquals(0, new Conditions("", "", date, "").evaluate(o, false));
    assertThrows(Fail.class, () -> new Conditions("", "", "", "yesterday").evaluate(o, false));
    assertArrayEquals(new long[] {6, 9}, Conditions.parseRange("bytes=6-", 10));
    assertArrayEquals(new long[] {7, 9}, Conditions.parseRange("bytes=-3", 10));
    assertArrayEquals(new long[] {0, 9}, Conditions.parseRange("bytes=0-100", 10));
    assertNull(Conditions.parseRange("bytes=10-", 10));
    assertNull(Conditions.parseRange("bytes=-", 10));
    assertNull(Conditions.parseRange("items=0-1", 10));
  }

  @Test
  void kvExpiresOnTheRuntimeClock() {
    try (DevRuntime r = dev().binding("cache", DevBinding.of(Kind.KV)).start();
        Env env = r.env()) {
      Kv kv = env.kv("cache");
      kv.put(
          "k",
          "v",
          KvPutOptions.defaults()
              .withExpirationTtl(Duration.ofMinutes(1))
              .withMetadata(Map.of("n", 1)));
      assertThrows(
          InvalidRequestException.class,
          () ->
              kv.put(
                  "short", "v", KvPutOptions.defaults().withExpirationTtl(Duration.ofSeconds(1))));
      assertThrows(
          InvalidRequestException.class,
          () -> kv.put("soon", "v", KvPutOptions.defaults().withExpiration(START.plusSeconds(59))));
      assertEquals("v", kv.get("k").text());
      assertEquals("{\"n\":1}", Json.write(kv.get("k").metadata()));
      assertEquals(START.plusSeconds(60), kv.get("k").expiration());
      assertEquals(1, kv.list().keys().size());
      r.clock().advance(Duration.ofSeconds(61));
      assertThrows(KeyNotFoundException.class, () -> kv.get("k"));
      assertEquals(0, kv.list().keys().size());
      kv.put("a", "1");
      kv.put("b", "2");
      kv.put("c", "3");
      var page = kv.list(com.opngw.sdk.KvListOptions.defaults().withLimit(2));
      assertFalse(page.listComplete());
      assertEquals("b", page.cursor());
      kv.delete("a");
      assertThrows(KeyNotFoundException.class, () -> kv.get("a"));
    }
  }

  @Test
  void queueConsumerRetriesAndDeadLetter() {
    Map<String, Integer> seen = new ConcurrentHashMap<>();
    List<String> tokens = Collections.synchronizedList(new ArrayList<>());
    InvocationTarget handler =
        (path, headers, body) -> {
          assertEquals(InvocationTarget.QUEUE_PATH, path);
          tokens.add(headers.get("authorization").get(0));
          MessageBatch batch = MessageBatch.fromJson(body);
          for (Message m : batch.messages()) {
            seen.merge(m.text(), 1, Integer::sum);
            if (m.text().equals("bad")) {
              m.retry(); // after the consumer's retry delay
            }
          }
          return new InvocationTarget.Answer(200, Json.writeBytes(batch.answer().toJson()));
        };
    try (DevRuntime r =
            dev()
                .token("secret")
                .invocations(handler)
                .binding(
                    "jobs",
                    DevBinding.builder(Kind.QUEUE)
                        .consumer(
                            DevConsumer.defaults()
                                .withBatchSize(5)
                                .withRetries(1)
                                .withRetryDelay(Duration.ofSeconds(30))
                                .withDeadLetter("jobs-dlq"))
                        .build())
                .binding("jobs-dlq", DevBinding.of(Kind.QUEUE))
                .start();
        Env env = r.env()) {
      env.queue("jobs").send(QueueMessage.text("good"));
      env.queue("jobs").send(QueueMessage.text("bad"));
      r.drain();
      assertEquals(Map.of("good", 1, "bad", 2), seen);
      assertEquals("Bearer secret", tokens.get(0));
      // The retry waited for the consumer's delay on the virtual clock.
      assertEquals(START.plusSeconds(30), r.clock().now());
      List<Message> dead = env.queue("jobs-dlq").pull();
      assertEquals(1, dead.size());
      assertEquals("bad", dead.get(0).text());
      assertEquals(new Delivery(0, 0, 0, null), r.deliverQueue("jobs"));
      assertThrows(IllegalArgumentException.class, () -> r.deliverQueue("jobs-dlq"));
    }
  }

  @Test
  void failedBatchesAreRetriedAndDelayedMessagesWait() {
    List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
    InvocationTarget failing =
        (path, headers, body) -> {
          sizes.add(MessageBatch.fromJson(body).messages().size());
          throw new IllegalStateException("boom");
        };
    try (DevRuntime r =
            dev()
                .invocations(failing)
                .binding(
                    "jobs",
                    DevBinding.builder(Kind.QUEUE)
                        .deliveryDelay(Duration.ofMinutes(1))
                        .consumer(DevConsumer.defaults().withRetries(2))
                        .build())
                .start();
        Env env = r.env()) {
      env.queue("jobs").send(Map.of("n", 1));
      assertFalse(r.tick());
      r.clock().advance(Duration.ofMinutes(1));
      Delivery d = r.deliverQueue("jobs");
      assertEquals(1, d.messages());
      assertEquals(1, d.retried());
      assertEquals("boom", d.error());
      r.drain();
      // Three attempts (two retries), then the message is gone without a dead-letter queue.
      assertEquals(List.of(1, 1, 1), sizes);
      assertTrue(env.queue("jobs").pull().isEmpty());
    }
  }

  @Test
  void pulledMessagesSettleAndExpire() {
    try (DevRuntime r =
            dev()
                .binding(
                    "jobs",
                    DevBinding.builder(Kind.QUEUE)
                        .consumer(DevConsumer.defaults().withRetries(0).withDeadLetter("dlq"))
                        .build())
                .binding("dlq", DevBinding.of(Kind.QUEUE))
                .start();
        Env env = r.env()) {
      var q = env.queue("jobs");
      q.send(QueueMessage.bytes(new byte[] {1, 2, 3}));
      List<Message> got = q.pull();
      assertEquals(1, got.size());
      assertArrayEquals(new byte[] {1, 2, 3}, got.get(0).bytes());
      assertEquals(1, got.get(0).attempts());
      assertTrue(q.pull().isEmpty());
      // The lease runs out after its last attempt: the message is dead.
      r.clock().advance(Duration.ofSeconds(31));
      assertTrue(q.pull().isEmpty());
      List<Message> dead = env.queue("dlq").pull();
      assertEquals(1, dead.size());
      assertEquals(1, env.queue("dlq").ack(List.of(dead.get(0).leaseId())).acked());
    }
  }

  static HttpServer echo(List<String> requests) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          String line =
              ex.getRequestMethod()
                  + " "
                  + ex.getRequestURI()
                  + " "
                  + ex.getRequestHeaders().getFirst("x-opngw-caller");
          requests.add(
              line + " " + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] out = line.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("x-echo", "yes");
          ex.sendResponseHeaders(200, out.length);
          try (OutputStream o = ex.getResponseBody()) {
            o.write(out);
          }
        });
    server.start();
    return server;
  }

  @Test
  void cronServiceAndPostgresBindings() throws IOException {
    List<String> fires = Collections.synchronizedList(new ArrayList<>());
    InvocationTarget handler =
        (path, headers, body) -> {
          JsonValue v = Json.parse(body);
          fires.add(
              v.get("cron").asString()
                  + "@"
                  + Instant.ofEpochMilli(Json.to(v.get("scheduled_time"), Long.class)));
          return new InvocationTarget.Answer(200, new byte[0]);
        };
    HttpServer server = echo(Collections.synchronizedList(new ArrayList<>()));
    String target = "http://127.0.0.1:" + server.getAddress().getPort();
    try (DevRuntime r =
            dev()
                .invocations(handler)
                .cron("*/15 * * * *")
                .binding("payments", DevBinding.builder(Kind.SERVICE).target(target).build())
                .binding(
                    "pg",
                    DevBinding.builder(Kind.POSTGRES)
                        .connectionString("postgres://app:s%40cret@db.local:6543/shop")
                        .ownerConnectionString("postgres://owner:pw@db.local/shop")
                        .build())
                .start();
        Env env = r.env()) {
      // The first tick notes the minute; the next fires the quarters of the last five minutes.
      assertFalse(r.tick());
      r.clock().advance(Duration.ofHours(1));
      assertTrue(r.tick());
      assertEquals(List.of("*/15 * * * *@2026-12-04T11:00:00Z"), fires);
      r.clock().advance(Duration.ofSeconds(30));
      r.scheduled("0 3 * * *");
      assertEquals("0 3 * * *@2026-12-04T11:00:00Z", fires.get(fires.size() - 1));

      try (ServiceResponse res =
          env.service("payments")
              .fetch("POST", "http://payments/pay?x=1", RequestBody.of("hi"), Map.of())) {
        assertEquals("POST /pay?x=1 dev/local", res.text());
        assertEquals("yes", res.header("x-echo"));
      }
      var info = env.postgres("pg").info();
      assertEquals("db.local", info.host());
      assertEquals(6543, info.port());
      assertEquals("app", info.user());
      assertEquals("s@cret", info.password());
      assertEquals("shop", info.database());
      // env() hands the binding its connection string; the RPC answers both roles.
      String owner =
          new String(
              r.answer("GET", "/v1/postgres/pg?role=owner", Map.of(), new byte[0]).body(),
              StandardCharsets.UTF_8);
      assertTrue(owner.contains("\"user\":\"owner\",\"password\":\"pw\""), owner);
      assertTrue(owner.contains("\"port\":5432"), owner);
      assertEquals(
          400, r.answer("GET", "/v1/postgres/pg?role=root", Map.of(), new byte[0]).status());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void theSdksInvocationsInThisProcess() {
    List<String> fires = Collections.synchronizedList(new ArrayList<>());
    List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    Invocations inv =
        Invocations.builder()
            .token("tok")
            .scheduled(c -> fires.add(c.cron() + "@" + c.scheduledTime()))
            .queue(
                batch -> {
                  for (Message m : batch.messages()) {
                    bodies.add(m.text());
                    if (m.attempts() == 1) {
                      m.retry();
                    }
                  }
                })
            .build();
    try (DevRuntime r =
            dev()
                .token("tok")
                .invocations(inv)
                .binding(
                    "jobs", DevBinding.builder(Kind.QUEUE).consumer(DevConsumer.defaults()).build())
                .start();
        Env env = r.env()) {
      r.scheduled("0 * * * *");
      assertEquals(List.of("0 * * * *@2026-12-04T10:00:00Z"), fires);
      env.queue("jobs").send(QueueMessage.text("once more"));
      r.drain();
      assertEquals(List.of("once more", "once more"), bodies);
    }
    // A token the component does not expect: the fire fails, the batch is retried.
    try (DevRuntime r = dev().token("other").invocations(inv).start()) {
      assertThrows(IllegalStateException.class, () -> r.scheduled("0 * * * *"));
    }
  }

  @Test
  void invocationsReachATargetUrl() throws IOException {
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          requests.add(
              ex.getRequestURI().getPath()
                  + " "
                  + ex.getRequestHeaders().getFirst("authorization"));
          byte[] out = new byte[0];
          if (ex.getRequestURI().getPath().equals(InvocationTarget.QUEUE_PATH)) {
            MessageBatch batch = MessageBatch.fromJson(body.getBytes(StandardCharsets.UTF_8));
            batch.messages().get(0).retry(Duration.ofSeconds(5));
            out = Json.writeBytes(batch.answer().toJson());
          }
          if (out.length == 0) {
            ex.sendResponseHeaders(200, -1);
            ex.close();
            return;
          }
          ex.sendResponseHeaders(200, out.length);
          try (OutputStream o = ex.getResponseBody()) {
            o.write(out);
          }
        });
    server.start();
    try (DevRuntime r =
            dev()
                .token("t0")
                .target("http://127.0.0.1:" + server.getAddress().getPort() + "/")
                .binding(
                    "jobs", DevBinding.builder(Kind.QUEUE).consumer(DevConsumer.defaults()).build())
                .start();
        Env env = r.env()) {
      r.scheduled("* * * * *");
      env.queue("jobs").sendBatch(List.of(QueueMessage.json(1), QueueMessage.json(2)));
      Delivery d = r.deliverQueue("jobs");
      assertEquals(new Delivery(2, 1, 1, null), d);
      assertEquals(
          List.of(
              InvocationTarget.SCHEDULED_PATH + " Bearer t0",
              InvocationTarget.QUEUE_PATH + " Bearer t0"),
          requests);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void cronFailuresSurfaceAfterTheTick() {
    InvocationTarget broken =
        (path, headers, body) ->
            new InvocationTarget.Answer(500, "no".getBytes(StandardCharsets.UTF_8));
    try (DevRuntime r = dev().invocations(broken).cron("* * * * *").start()) {
      assertFalse(r.tick());
      r.clock().advance(Duration.ofMinutes(1));
      IllegalStateException e = assertThrows(IllegalStateException.class, r::tick);
      assertTrue(e.getMessage().contains("status 500: no"), e.getMessage());
      assertThrows(IllegalStateException.class, () -> r.scheduled("0 0 * * *"));
    }
    try (DevRuntime r = dev().start()) {
      assertThrows(IllegalStateException.class, () -> r.scheduled("0 0 * * *"));
    }
  }

  @Test
  void cron() {
    Cron weekdays = Cron.parse("0 9 * * 1-5");
    assertEquals(Instant.parse("2026-12-07T09:00:00Z"), weekdays.next(START).orElseThrow());
    Cron both = Cron.parse("0 0 13 * 5");
    assertTrue(both.matches(Instant.parse("2026-12-04T00:00:00Z")));
    assertTrue(both.matches(Instant.parse("2026-12-13T00:00:00Z")));
    assertFalse(both.matches(Instant.parse("2026-12-05T00:00:00Z")));
    assertTrue(Cron.parse("0 0 * * 7").matches(Instant.parse("2026-12-06T00:00:00Z")));
    assertEquals(
        Instant.parse("2026-12-04T10:15:00Z"),
        Cron.parse("*/15 * * * *").next(START).orElseThrow());
    assertEquals(
        Instant.parse("2027-02-28T12:00:00Z"), Cron.parse("0 12 28 2 *").next(START).orElseThrow());
    assertTrue(Cron.parse("0 0 31 2 *").next(START).isEmpty());
    assertEquals("5,10-20/5 * * * *", Cron.parse("5,10-20/5 * * * *").toString());
    for (String bad :
        List.of("* * * *", "60 * * * *", "*/0 * * * *", "MON * * * *", "5-1 * * * *", "")) {
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> Cron.parse(bad), bad);
      assertTrue(e.getMessage().contains("cron"));
    }
  }

  @Test
  void localTargetsAndOtherProcesses(@TempDir Path dir) {
    String file = dir.resolve("app.sqlite").toString();
    try (Env env =
        Env.builder()
            .environment(Map.of())
            .binding("db", BindingConfig.builder(Kind.SQLITE).file(file).build())
            .binding("files", BindingConfig.builder(Kind.BUCKET).memory(true).build())
            .binding("cache", BindingConfig.builder(Kind.KV).memory(true).build())
            .binding("jobs", BindingConfig.builder(Kind.QUEUE).memory(true).build())
            .binding("pg", BindingConfig.builder(Kind.POSTGRES).memory(true).build())
            .build()) {
      env.sqlite("db").prepare("CREATE TABLE x (a)").run();
      env.bucket("files").put("k", "v");
      assertEquals(1, env.bucket("files").head("k").size());
      env.kv("cache").put("k", "v");
      assertEquals("v", env.kv("cache").get("k").text());
      env.queue("jobs").send("x");
      assertEquals(1, env.queue("jobs").pull().size());
      assertThrows(WrongKindException.class, () -> env.postgres("files"));
      OpngwException none = assertThrows(OpngwException.class, () -> env.postgres("pg"));
      assertEquals("unsupported", none.code());
    }
    assertTrue(Files.exists(Path.of(file)));

    // Another process (a container) sees the same bindings through environ().
    try (DevRuntime r = dev().binding("cache", DevBinding.of(Kind.KV)).start();
        Env other = Env.builder().environment(r.environ()).build();
        Env mine = r.env()) {
      Map<String, String> vars = r.environ();
      assertEquals("{\"cache\":{\"kind\":\"kv\"}}", vars.get("OPNGW_BINDINGS"));
      assertEquals(r.url(), vars.get("OPNGW_BINDINGS_URL"));
      assertFalse(vars.get("OPNGW_INVOCATION_TOKEN").isEmpty());
      other.kv("cache").put("shared", "yes");
      assertEquals("yes", mine.kv("cache").get("shared").text());
      other.discover();
    }
  }

  @Test
  void stateSurvivesInItsDirectory(@TempDir Path dir) {
    try (DevRuntime r =
            dev().dir(dir.toString()).binding("files", DevBinding.of(Kind.BUCKET)).start();
        Env env = r.env()) {
      env.bucket("files").put("k", "kept");
    }
    assertTrue(Files.exists(dir.resolve("state.sqlite")));
    try (DevRuntime r =
            dev().dir(dir.toString()).binding("files", DevBinding.of(Kind.BUCKET)).start();
        Env env = r.env();
        BucketObjectBody got = env.bucket("files").get("k")) {
      assertEquals("kept", got.text());
    }
  }

  @Test
  void unservedKindsAnswerUnsupportedInDev() throws Exception {
    try (DevRuntime r =
            dev()
                .binding("web", DevBinding.of(Kind.BROWSER))
                .binding("checkout", DevBinding.of(Kind.WORKFLOW))
                .start();
        Env env = r.env()) {
      assertEquals(Kind.BROWSER, env.kind("web").orElseThrow());
      OpngwException e = assertThrows(OpngwException.class, () -> env.browser("web").acquire());
      assertEquals(501, e.status());
      assertEquals("unsupported_in_dev", e.code());
      OpngwException w =
          assertThrows(OpngwException.class, () -> env.workflow("checkout").create("i-1", null));
      assertEquals("unsupported_in_dev", w.code());
      assertEquals(
          "{\"checkout\":{\"kind\":\"workflow\",\"workflow\":\"checkout\"},\"web\":{\"kind\":\"browser\"}}",
          r.bindingsJson());
      HttpResponse<String> res =
          HttpClient.newBuilder()
              .version(HttpClient.Version.HTTP_1_1)
              .build()
              .send(
                  HttpRequest.newBuilder(URI.create(r.url() + "/v1/kv/nope/keys")).build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(404, res.statusCode());
      assertEquals("binding_not_found", res.headers().firstValue("x-opngw-error").orElseThrow());
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            dev()
                .binding("q", DevBinding.builder(Kind.KV).consumer(DevConsumer.defaults()).build())
                .start());
    assertThrows(
        IllegalArgumentException.class,
        () -> dev().binding("o", DevBinding.of(Kind.DURABLE_OBJECT)).start());
  }

  @Test
  void rpcAnswers() {
    try (DevRuntime r =
        dev()
            .binding("db", DevBinding.of(Kind.SQLITE))
            .binding("q", DevBinding.of(Kind.QUEUE))
            .start()) {
      DevRuntime.Reply bindings = r.answer("GET", "/v1/bindings", Map.of(), new byte[0]);
      assertEquals(200, bindings.status());
      assertEquals(
          "{\"version\":1,\"bindings\":{\"db\":{\"kind\":\"sqlite\"},\"q\":{\"kind\":\"queue\"}}}",
          new String(bindings.body(), StandardCharsets.UTF_8));
      assertEquals(405, r.answer("POST", "/v1/bindings", Map.of(), new byte[0]).status());
      assertEquals(
          "GET", r.answer("POST", "/v1/bindings", Map.of(), new byte[0]).headers().get("allow"));
      assertEquals(404, r.answer("GET", "/v2/bindings", Map.of(), new byte[0]).status());
      assertEquals(409, r.answer("POST", "/v1/queue/db/pull", Map.of(), new byte[0]).status());
      DevRuntime.Reply bad =
          r.answer("POST", "/v1/sqlite/db/query", Map.of(), "{".getBytes(StandardCharsets.UTF_8));
      assertEquals(400, bad.status());
      assertEquals("invalid", bad.headers().get("x-opngw-error"));
      DevRuntime.Reply sql =
          r.answer(
              "POST",
              "/v1/sqlite/db/query",
              Map.of(),
              "{\"sql\":\"SELEC 1\"}".getBytes(StandardCharsets.UTF_8));
      assertEquals(400, sql.status());
      assertEquals("sql", sql.headers().get("x-opngw-error"));
      DevRuntime.Reply big =
          r.answer(
              "POST",
              "/v1/sqlite/db/query",
              Map.of(),
              "{\"sql\":\"SELECT ? AS a, ? AS b\",\"params\":[9007199254740993, {\"blob\":\"AQI=\"}]}"
                  .getBytes(StandardCharsets.UTF_8));
      String text = new String(big.body(), StandardCharsets.UTF_8);
      assertTrue(text.contains("\"rows\":[[\"9007199254740993\",{\"blob\":\"AQI=\"}]]"), text);
      DevRuntime.Reply tooMany =
          r.answer(
              "POST",
              "/v1/queue/q/messages",
              Map.of(),
              "{\"messages\":[{\"body\":1,\"delay_seconds\":43201}]}"
                  .getBytes(StandardCharsets.UTF_8));
      assertEquals(400, tooMany.status());
      DevRuntime.Reply v8 =
          r.answer(
              "POST",
              "/v1/queue/q/messages",
              Map.of(),
              "{\"messages\":[{\"body\":\"x\",\"content_type\":\"v8\"}]}"
                  .getBytes(StandardCharsets.UTF_8));
      assertEquals(400, v8.status());
      assertEquals(
          400,
          r.answer(
                  "POST",
                  "/v1/queue/q/pull",
                  Map.of(),
                  "{\"batch_size\":101}".getBytes(StandardCharsets.UTF_8))
              .status());
    }
  }
}
