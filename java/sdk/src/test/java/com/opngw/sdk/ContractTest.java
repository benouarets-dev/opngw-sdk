package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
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

  /** A stream of {@code size} bytes of {@code b}. */
  static InputStream repeat(int b, long size) {
    return new InputStream() {
      long left = size;

      @Override
      public int read() {
        if (left <= 0) {
          return -1;
        }
        left--;
        return b;
      }

      @Override
      public int read(byte[] buf, int off, int len) {
        if (left <= 0) {
          return -1;
        }
        int n = (int) Math.min(len, left);
        Arrays.fill(buf, off, off + n, (byte) b);
        left -= n;
        return n;
      }
    };
  }

  @Test
  void bucketVersions() {
    try (Env env = contractEnv(Map.of())) {
      Bucket archive = env.bucket("archive");
      String key = RUN + "/versions/doc";
      BucketObject v1 = archive.put(key, "one");
      BucketObject v2 = archive.put(key, "two");
      assertNotNull(v1.versionId());
      assertNotNull(v2.versionId());
      assertNotEquals(v1.versionId(), v2.versionId());
      assertEquals(v2.versionId(), archive.head(key).versionId());
      try (BucketObjectBody old =
          archive.get(key, BucketGetOptions.defaults().withVersionId(v1.versionId()))) {
        assertEquals("one", old.text());
        assertEquals(v1.versionId(), old.versionId());
      }
      assertThrows(
          ObjectNotFoundException.class, () -> archive.headVersion(key, "no-such-version"));
      archive.put(RUN + "/versions/other", "x");
      archive.delete(key);
      assertThrows(ObjectNotFoundException.class, () -> archive.head(key));
      BucketVersionListing page =
          archive.listVersions(
              BucketListVersionsOptions.defaults().withPrefix(RUN + "/versions/").withLimit(1));
      assertTrue(page.truncated());
      assertNotNull(page.cursor());
      assertEquals(
          List.of(List.of(true, true), List.of(false, false), List.of(false, false)),
          page.versions().stream().map(v -> List.of(v.deleteMarker(), v.latest())).toList());
      assertEquals(
          List.of(v2.versionId(), v1.versionId()),
          page.versions().subList(1, 3).stream().map(BucketObjectVersion::versionId).toList());
      String marker = page.versions().get(0).versionId();
      assertThrows(ObjectNotFoundException.class, () -> archive.headVersion(key, marker));
      BucketVersionListing rest =
          archive.listVersions(
              BucketListVersionsOptions.defaults()
                  .withPrefix(RUN + "/versions/")
                  .withCursor(page.cursor()));
      assertEquals(
          List.of(RUN + "/versions/other"),
          rest.versions().stream().map(BucketObjectVersion::key).toList());
      assertFalse(rest.truncated());
      archive.deleteVersion(key, marker);
      assertEquals(v2.versionId(), archive.head(key).versionId());
      archive.deleteVersion(key, v1.versionId());
      assertThrows(
          ObjectNotFoundException.class,
          () -> archive.get(key, BucketGetOptions.defaults().withVersionId(v1.versionId())));
      Bucket files = env.bucket("files");
      assertNull(files.put(RUN + "/plain", "p").versionId());
      assertEquals(
          List.of("null"),
          files
              .listVersions(BucketListVersionsOptions.defaults().withPrefix(RUN + "/plain"))
              .versions()
              .stream()
              .map(BucketObjectVersion::versionId)
              .toList());
    }
  }

  @Test
  void bucket() {
    try (Env env = contractEnv(Map.of("nobucket", BindingConfig.of(Kind.BUCKET)))) {
      Bucket files = env.bucket("files");
      HttpMetadata meta =
          HttpMetadata.none()
              .withContentType("text/plain; charset=utf-8")
              .withContentLanguage("de")
              .withContentDisposition("attachment; filename=\"a.txt\"")
              .withCacheControl("max-age=60");
      Map<String, String> custom = new java.util.LinkedHashMap<>();
      custom.put("Owner", "ada");
      custom.put("trace-id", "1 2 3");
      String a = RUN + "/a.txt";
      BucketObject put =
          files.put(
              a,
              RequestBody.of("hello world"),
              BucketPutOptions.defaults().withHttpMetadata(meta).withCustomMetadata(custom));
      assertEquals(List.of(11L, a), List.of(put.size(), put.key()));
      BucketObject got;
      try (BucketObjectBody body = files.get(a)) {
        assertEquals("hello world", body.text());
        got = body;
      }
      assertEquals(put.etag(), got.etag());
      assertEquals(meta, got.httpMetadata());
      assertEquals(Map.of("owner", "ada", "trace-id", "1 2 3"), got.customMetadata());
      assertNotNull(got.uploaded());
      assertTrue(
          Duration.between(got.uploaded(), Instant.now()).compareTo(Duration.ofMinutes(10)) < 0);
      BucketObject head = files.head(a);
      assertEquals(11, head.size());
      assertEquals(meta, head.httpMetadata());
      try (BucketObjectBody part =
          files.get(a, BucketGetOptions.defaults().withRange(BucketRange.from(6)))) {
        assertEquals("world", part.text());
        assertEquals(11, part.size());
        assertEquals(new ObjectRange(6, 5), part.range());
      }
      RangeNotSatisfiableException unsatisfiable =
          assertThrows(
              RangeNotSatisfiableException.class,
              () -> files.get(a, BucketGetOptions.defaults().withRange(BucketRange.of(50, 2))));
      assertEquals(11, unsatisfiable.size().getAsLong());
      assertEquals(416, unsatisfiable.status());

      // Conditions.
      assertThrows(
          PreconditionFailedException.class,
          () -> files.get(a, BucketGetOptions.defaults().withIfMatch("nope")));
      assertThrows(
          NotModifiedException.class,
          () -> files.get(a, BucketGetOptions.defaults().withIfNoneMatch(put.etag())));
      files
          .get(a, BucketGetOptions.defaults().withIfMatch(put.httpEtag()).withIfNoneMatch("old"))
          .close();
      Instant at = head.uploaded();
      assertNotNull(at);
      Duration second = Duration.ofSeconds(1);
      files.get(a, BucketGetOptions.defaults().withUploadedBefore(at)).close();
      assertThrows(
          PreconditionFailedException.class,
          () -> files.get(a, BucketGetOptions.defaults().withUploadedBefore(at.minus(second))));
      files.get(a, BucketGetOptions.defaults().withUploadedAfter(at.minus(second))).close();
      assertThrows(
          NotModifiedException.class,
          () -> files.get(a, BucketGetOptions.defaults().withUploadedAfter(at)));
      for (BucketPutOptions conditions :
          List.of(
              BucketPutOptions.defaults().withIfNoneMatch("*"),
              BucketPutOptions.defaults().withIfMatch("other"),
              BucketPutOptions.defaults().withIfNoneMatch(put.etag()),
              BucketPutOptions.defaults().withUploadedBefore(at.minus(second)),
              BucketPutOptions.defaults().withUploadedAfter(at))) {
        assertThrows(
            PreconditionFailedException.class,
            () -> files.put(a, RequestBody.of("v2"), conditions),
            conditions.toString());
      }
      assertThrows(
          PreconditionFailedException.class,
          () ->
              files.put(
                  RUN + "/none",
                  RequestBody.of("x"),
                  BucketPutOptions.defaults().withIfMatch("*")));
      BucketObject cond =
          files.put(
              RUN + "/cond",
              RequestBody.of("v1"),
              BucketPutOptions.defaults().withIfNoneMatch("*"));
      assertThrows(
          PreconditionFailedException.class,
          () ->
              files.put(
                  RUN + "/cond",
                  RequestBody.of(repeat(1, 9 << 20)),
                  BucketPutOptions.defaults().withIfMatch("stale")));
      BucketObject big =
          files.put(
              RUN + "/cond",
              RequestBody.of(repeat(1, 9 << 20)),
              BucketPutOptions.defaults().withIfMatch(cond.etag()));
      assertTrue(big.etag().endsWith("-2"), big.etag());

      // Metadata limits.
      Map<String, String> limit = new java.util.LinkedHashMap<>();
      limit.put("a", "x".repeat(1024));
      limit.put("b", "y".repeat(1022));
      files.put(
          RUN + "/m1", RequestBody.of("x"), BucketPutOptions.defaults().withCustomMetadata(limit));
      limit.put("b", "y".repeat(1023));
      assertThrows(
          TooLargeException.class,
          () ->
              files.put(
                  RUN + "/m2",
                  RequestBody.of("x"),
                  BucketPutOptions.defaults().withCustomMetadata(limit)));
      assertThrows(
          InvalidRequestException.class,
          () ->
              files.put(
                  RUN + "/m3",
                  RequestBody.of("x"),
                  BucketPutOptions.defaults().withCustomMetadata(Map.of("a", "ü"))));

      // Keys.
      List<String> keys =
          List.of(
              "ü/ß €.txt",
              "a b+c%20d?e#f&g=h",
              "a/./b",
              "x/../y",
              "../up",
              "trail/",
              "a//b",
              "(1)!*'~",
              "k".repeat(1024 - RUN.length() - 1));
      for (String k : keys) {
        files.put(RUN + "/" + k, k);
        try (BucketObjectBody obj = files.get(RUN + "/" + k)) {
          assertEquals(k, obj.text(), k);
        }
      }
      List<String> listed =
          files
              .listAll(BucketListOptions.defaults().withPrefix(RUN + "/").withLimit(3))
              .map(BucketObject::key)
              .toList();
      for (String k : keys) {
        assertTrue(listed.contains(RUN + "/" + k), k);
      }
      assertThrows(
          InvalidRequestException.class, () -> files.put(RUN + "/" + "k".repeat(1024), "x"));

      // Folders, a streamed body in parts, delete.
      for (String k : List.of("dir/one", "dir/sub/two")) {
        files.put(RUN + "/" + k, k);
      }
      BucketListing page =
          files.list(BucketListOptions.defaults().withPrefix(RUN + "/dir/").withDelimiter("/"));
      assertEquals(
          List.of(RUN + "/dir/one"), page.objects().stream().map(BucketObject::key).toList());
      assertEquals(List.of(RUN + "/dir/sub/"), page.delimitedPrefixes());
      assertFalse(page.truncated());
      assertNull(page.cursor());
      BucketObject stream = files.put(RUN + "/big.bin", RequestBody.of(repeat(9, 9 << 20)));
      assertEquals(9 << 20, stream.size());
      assertTrue(stream.etag().endsWith("-2"), stream.etag());
      try (BucketObjectBody tail =
          files.get(
              RUN + "/big.bin", BucketGetOptions.defaults().withRange(BucketRange.suffix(4)))) {
        assertArrayEquals(new byte[] {9, 9, 9, 9}, tail.bytes());
      }
      files.delete(RUN + "/dir/one", RUN + "/never");
      ObjectNotFoundException gone =
          assertThrows(ObjectNotFoundException.class, () -> files.get(RUN + "/dir/one"));
      assertEquals("object_not_found", gone.code());
      assertThrows(ObjectNotFoundException.class, () -> files.head(RUN + "/dir/one"));

      Bucket missing = env.bucket("nobucket");
      assertThrows(BindingNotFoundException.class, () -> missing.get("x"));
      assertThrows(BindingNotFoundException.class, () -> missing.head("x"));
      assertThrows(BindingNotFoundException.class, () -> missing.put("x", "y"));
      assertThrows(BindingNotFoundException.class, () -> missing.delete("x"));
      assertThrows(BindingNotFoundException.class, missing::list);
    }
  }

  @Test
  void postgresAccessor() throws IOException, InterruptedException {
    try (Env env = contractEnv(Map.of())) {
      Postgres db = env.postgres("db");
      assertEquals(
          new ConnInfo(
              "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable",
              "db", 5432, "shop", "shop_app", "app p@ss/word"),
          db.info());
      ConnInfo owner = db.info(Postgres.Role.OWNER);
      assertEquals(List.of("shop_owner", "owner-secret"), List.of(owner.user(), owner.password()));
      ConnInfo parsed = ConnInfo.parse(owner.connectionString());
      assertEquals(
          List.of("shop_owner", "owner-secret"), List.of(parsed.user(), parsed.password()));
      try (HttpClient client =
          HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
        String answer =
            client
                .send(
                    HttpRequest.newBuilder(URI.create(URL + "/v1/postgres/db?role=app")).build(),
                    HttpResponse.BodyHandlers.ofString())
                .body();
        String cs =
            ((com.opngw.sdk.json.JsonObject) com.opngw.sdk.json.Json.parse(answer))
                .getString("connection_string");
        ConnInfo proxy = ConnInfo.parse(cs);
        assertEquals(
            List.of("shop_app", "app p@ss/word", "shop"),
            List.of(proxy.user(), proxy.password(), proxy.database()));
      }
    }
  }

  @Test
  void service() {
    try (Env env = contractEnv(Map.of())) {
      Service payments = env.service("payments");
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://payments/charges/7?currency=EUR"))
              .POST(HttpRequest.BodyPublishers.ofString("7 EUR"))
              .header("content-type", "text/plain")
              .header("x-opngw-caller", "forged/production")
              .build();
      com.opngw.sdk.json.JsonObject echo;
      try (ServiceResponse res = payments.fetch(request)) {
        assertEquals(200, res.status());
        assertEquals("1", res.header("x-echo"));
        echo = (com.opngw.sdk.json.JsonObject) res.json();
      }
      Map<String, String> want =
          Map.of(
              "method", "POST",
              "path", "/charges/7",
              "query", "currency=EUR",
              "host", "api",
              "caller", "a/production",
              "content_type", "text/plain",
              "body", "7 EUR");
      want.forEach((k, v) -> assertEquals(v, echo.getString(k), k));
      assertEquals(418, payments.fetch("http://payments/status/418").status());
      ServiceResponse upload =
          payments.fetch(
              "PUT", "http://payments/upload", RequestBody.of(repeat(97, 3 << 20)), Map.of());
      assertEquals(
          3L << 20, ((com.opngw.sdk.json.JsonObject) upload.json()).getNumber("size").longValue());
      assertThrows(UnavailableException.class, () -> env.service("down").fetch("http://down/"));
      assertThrows(WrongKindException.class, () -> env.service("files"));
    }
  }

  @Test
  void kv() {
    try (Env env = contractEnv(Map.of())) {
      Kv config = env.kv("config");
      String k = RUN + "/";
      assertThrows(KeyNotFoundException.class, () -> config.get(k + "nothing"));
      config.put(
          k + "user/1 ä",
          new byte[] {0, 1, (byte) 0xff},
          KvPutOptions.defaults()
              .withExpirationTtl(Duration.ofHours(1))
              .withMetadata(Map.of("plan", "proé")));
      KvValue value = config.get(k + "user/1 ä");
      assertArrayEquals(new byte[] {0, 1, (byte) 0xff}, value.bytes());
      assertEquals(Map.of("plan", "proé"), value.metadata(Map.class));
      assertNotNull(value.expiration());
      assertTrue(value.expiration().isAfter(Instant.now()));
      for (String name : List.of("user/2", "user/3")) {
        config.put(k + name, name);
      }
      KvList first = config.list(KvListOptions.defaults().withPrefix(k + "user/").withLimit(2));
      assertFalse(first.listComplete());
      assertEquals(
          List.of(k + "user/1 ä", k + "user/2"), first.keys().stream().map(KvKey::name).toList());
      assertEquals(
          com.opngw.sdk.json.Json.parse("{\"plan\": \"proé\"}"), first.keys().get(0).metadata());
      KvList rest =
          config.list(KvListOptions.defaults().withPrefix(k + "user/").withCursor(first.cursor()));
      assertTrue(rest.listComplete());
      assertNull(rest.cursor());
      assertEquals(List.of(k + "user/3"), rest.keys().stream().map(KvKey::name).toList());
      config.delete(k + "user/3");
      assertThrows(
          KeyNotFoundException.class,
          () ->
              config.get(
                  k + "user/3", KvGetOptions.defaults().withCacheTtl(Duration.ofSeconds(30))));
      assertThrows(
          InvalidRequestException.class,
          () ->
              config.put(
                  k + "x", "v", KvPutOptions.defaults().withExpirationTtl(Duration.ofSeconds(5))));
      Instant at = Instant.ofEpochSecond(Instant.now().getEpochSecond() + 7200);
      config.put(k + "absolute", "a", KvPutOptions.defaults().withExpiration(at));
      assertEquals(at, config.get(k + "absolute").expiration());
      assertEquals(
          at,
          config
              .list(KvListOptions.defaults().withPrefix(k + "absolute"))
              .keys()
              .get(0)
              .expiration());
      assertThrows(
          InvalidRequestException.class,
          () ->
              config.put(
                  k + "x",
                  "v",
                  KvPutOptions.defaults().withExpiration(Instant.now().plusSeconds(10))));
      Map<String, KvValue> many = config.getMany(List.of(k + "absolute", k + "nothing"));
      assertEquals("a", many.get(k + "absolute").text());
      assertNull(many.get(k + "nothing"));
      config.delete(k + "absolute");
    }
  }

  @Test
  void queue() {
    try (Env env = contractEnv(Map.of())) {
      Queue jobs = env.queue("jobs");
      for (List<Message> left = jobs.pull(QueuePullOptions.defaults().withBatchSize(100));
          !left.isEmpty();
          left = jobs.pull(QueuePullOptions.defaults().withBatchSize(100))) {
        jobs.ack(left.stream().map(Message::leaseId).toList()); // leftovers of earlier runs
      }
      jobs.send(Map.of("run", RUN));
      jobs.sendBatch(
          List.of(
              QueueMessage.text("zwei"),
              QueueMessage.of(new byte[] {0, 1}),
              QueueMessage.of(4).withDelay(Duration.ofHours(1))));
      List<Message> pulled =
          jobs.pull(
              QueuePullOptions.defaults()
                  .withBatchSize(10)
                  .withVisibilityTimeout(Duration.ofMillis(1)));
      assertEquals(3, pulled.size());
      assertEquals(Map.of("run", RUN), pulled.get(0).body());
      assertEquals("zwei", pulled.get(1).body());
      assertArrayEquals(new byte[] {0, 1}, (byte[]) pulled.get(2).body());
      assertEquals(1, pulled.get(0).attempts());
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      List<Message> again = jobs.pull();
      assertEquals(3, again.size());
      assertEquals(2, again.get(0).attempts());
      assertEquals(
          new QueueAckResult(2, 1),
          jobs.ack(
              List.of(again.get(0).leaseId(), again.get(1).leaseId()),
              List.of(Retry.of(again.get(2).leaseId()))));
      assertEquals(0, jobs.ack(List.of(pulled.get(0).leaseId())).acked());
      List<Message> last = jobs.pull();
      assertEquals(1, last.size());
      assertEquals(3, last.get(0).attempts());
      jobs.ack(List.of(last.get(0).leaseId()));
      assertThrows(
          TooLargeException.class, () -> jobs.send(QueueMessage.text("x".repeat(140_000))));
      assertThrows(WrongKindException.class, () -> env.queue("config"));
    }
  }

  /** A raw call with a body: its status and x-opngw-error. */
  static List<Object> raw(String method, String path, String body)
      throws IOException, InterruptedException {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      HttpResponse<Void> r =
          client.send(
              HttpRequest.newBuilder(URI.create(URL + path))
                  .method(
                      method,
                      body == null
                          ? HttpRequest.BodyPublishers.noBody()
                          : HttpRequest.BodyPublishers.ofString(body))
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      return List.of(r.statusCode(), r.headers().firstValue("x-opngw-error").orElse(""));
    }
  }

  @Test
  void workflow() throws IOException, InterruptedException {
    try (Env env = contractEnv(Map.of())) {
      WorkflowBinding checkout = env.workflow("checkout");
      String instanceId = RUN + "-order";
      WorkflowInstance instance = checkout.create(instanceId, Map.of("order", 7, "run", RUN));
      assertEquals(instanceId, instance.id());
      InstanceStatus status = instance.status();
      assertEquals("queued", status.status());
      assertNull(status.error());
      assertEquals(RUN, status.output().get("params").get("run").asString());
      assertEquals(JsonArray.EMPTY, status.output().get("events"));
      InstanceExistsException taken =
          assertThrows(InstanceExistsException.class, () -> checkout.create(instanceId));
      assertEquals("instance_exists", taken.code());
      WorkflowInstance generated = checkout.create();
      assertTrue(WorkflowBinding.validInstanceId(generated.id()));
      assertNotEquals(instanceId, generated.id());
      List<WorkflowInstance> batch =
          checkout.createBatch(
              List.of(
                  WorkflowCreateOptions.defaults().withId(instanceId),
                  WorkflowCreateOptions.defaults().withId(RUN + "-second")));
      assertEquals(
          List.of(instanceId, RUN + "-second"), batch.stream().map(WorkflowInstance::id).toList());
      assertEquals(instanceId, checkout.get(instanceId).id());
      assertThrows(InstanceNotFoundException.class, () -> checkout.get(RUN + "-nothing"));

      instance.sendEvent("approved", Map.of("by", "ops"));
      assertEquals(
          Json.parse("[{\"payload\": {\"by\": \"ops\"}, \"type\": \"approved\"}]"),
          instance.status().output().get("events"));
      List<Map.Entry<Runnable, String>> steps =
          List.of(
              Map.entry(instance::pause, "paused"),
              Map.entry(instance::resume, "queued"),
              Map.entry(instance::pause, "paused"),
              Map.entry(instance::restart, "queued"),
              Map.entry(instance::terminate, "terminated"));
      for (Map.Entry<Runnable, String> step : steps) {
        step.getKey().run();
        assertEquals(step.getValue(), instance.status().status());
      }
      assertThrows(InstanceFinishedException.class, instance::pause);
      assertThrows(InstanceFinishedException.class, instance::resume);
      assertThrows(InvalidRequestException.class, () -> checkout.create("-" + RUN));
      Object[][] calls = {
        {"POST", "/v1/workflow/checkout/instances", "{\"id\":\"-" + RUN + "\"}", "invalid", 400},
        {"GET", "/v1/workflow/checkout/instances/-" + RUN, null, "instance_not_found", 404},
        {
          "POST",
          "/v1/workflow/checkout/instances/" + instanceId + "/stop",
          "{}",
          "unknown_call",
          404
        },
        {"GET", "/v1/workflow/checkout/instances", null, "method_not_allowed", 405},
        {"POST", "/v1/workflow/config/instances", "{}", "wrong_kind", 409},
        {"POST", "/v1/workflow/nope/instances", "{}", "binding_not_found", 404},
      };
      for (Object[] c : calls) {
        assertEquals(
            List.of(c[4], c[3]),
            raw((String) c[0], (String) c[1], (String) c[2]),
            c[0] + " " + c[1]);
      }
      assertThrows(WrongKindException.class, () -> env.workflow("config"));
    }
  }

  @Test
  void email() throws IOException, InterruptedException {
    try (Env env = contractEnv(Map.of())) {
      assertThrows(WrongKindException.class, () -> env.email("config"));
      Assumptions.assumeTrue(
          env.kind("mail").equals(Optional.of(Kind.EMAIL)),
          "the test server has no email binding mail");
      EmailBinding mail = env.email("mail");
      assertThrows(
          MessageNotFoundException.class,
          () -> mail.status("00000000-0000-4000-8000-000000000000"));
      assertEquals(List.of(409, "wrong_kind"), raw("POST", "/v1/email/config/messages", "{}"));
      assertEquals(List.of(404, "binding_not_found"), raw("POST", "/v1/email/nope/messages", "{}"));
    }
  }

  /**
   * The vector index calls (ADR-0126) when the test server has a vector index vectors (3
   * dimensions, cosine, a metadata index on genre). Every SDK's suite uses the same index, so this
   * one touches only ids java-…, filters on lang = java and cleans up.
   */
  @Test
  void vectorize() throws IOException, InterruptedException {
    try (Env env = contractEnv(Map.of())) {
      assertThrows(WrongKindException.class, () -> env.vectorize("config"));
      Assumptions.assumeTrue(
          env.kind("vectors").equals(Optional.of(Kind.VECTORIZE)),
          "the test server has no vector index vectors");
      VectorizeIndex index = env.vectorize("vectors");
      Map<String, Object> mine = Map.of("lang", "java");
      List<String> every = List.of("java-1", "java-2", "java-3", "java-4", "java-5");
      try {
        VectorMutation m =
            index.upsert(
                List.of(
                    Vector.of("java-1", 1, 0, 0)
                        .withNamespace("java-a")
                        .withMetadata(Map.of("genre", "doc", "year", 2001, "lang", "java")),
                    Vector.of("java-2", 0.9f, 0.1f, 0)
                        .withMetadata(Map.of("genre", "news", "year", 2005, "lang", "java")),
                    Vector.of("java-3", 0, 1, 0)
                        .withNamespace("java-b")
                        .withMetadata(Map.of("genre", "doc", "year", 1999, "lang", "java")),
                    Vector.of("java-4", 0, 0, 1).withMetadata(mine)));
        assertEquals(4, m.count());
        assertEquals(every.subList(0, 4), m.ids());
        VectorMutation m2 =
            index.insert(
                List.of(
                    Vector.of("java-1", 0, 0, 1),
                    Vector.of("java-5", 0.5f, 0.5f, 0).withMetadata(mine)));
        assertEquals(1, m2.count());
        assertEquals(List.of("java-5"), m2.ids());
        assertTrue(new BigInteger(m2.mutationId()).compareTo(new BigInteger(m.mutationId())) > 0);

        float[] x = {1, 0, 0};
        VectorMatches found = index.query(x, VectorQuery.defaults().withTopK(3).withFilter(mine));
        assertEquals(List.of("java-1", "java-2", "java-5"), ids(found));
        assertEquals(3, found.count());
        VectorMatch best = found.matches().get(0);
        assertEquals(1, best.score(), 1e-5);
        assertTrue(best.score() >= found.matches().get(1).score());
        assertNull(best.values());
        assertNull(best.metadata());
        assertEquals("java-a", best.namespace());

        assertEquals(
            List.of("java-1", "java-3"),
            ids(
                index.query(
                    x,
                    VectorQuery.defaults()
                        .withTopK(10)
                        .withFilter(Map.of("lang", "java", "genre", "doc")))));
        assertEquals(
            List.of("java-1", "java-2"),
            ids(
                index.query(
                    x,
                    VectorQuery.defaults()
                        .withTopK(10)
                        .withFilter(Map.of("lang", "java", "year", Map.of("$gte", 2000))))));
        // java-4 and java-5 have no genre: a missing key matches $ne.
        assertEquals(
            List.of("java-2", "java-5", "java-4"),
            ids(
                index.query(
                    x,
                    VectorQuery.defaults()
                        .withTopK(10)
                        .withFilter(Map.of("lang", "java", "genre", Map.of("$ne", "doc"))))));
        found =
            index.query(
                x,
                VectorQuery.defaults()
                    .withNamespace("java-b")
                    .withReturnValues(true)
                    .withReturnMetadata(VectorQuery.ReturnMetadata.ALL));
        assertEquals(List.of("java-3"), ids(found));
        assertArrayEquals(new float[] {0, 1, 0}, found.matches().get(0).values());
        assertEquals(
            Json.from(Map.of("genre", "doc", "year", 1999, "lang", "java")),
            found.matches().get(0).metadata());
        assertEquals("java-b", found.matches().get(0).namespace());
        found =
            index.query(
                x,
                VectorQuery.defaults()
                    .withTopK(1)
                    .withFilter(mine)
                    .withReturnMetadata(VectorQuery.ReturnMetadata.INDEXED));
        assertEquals("java-1", found.matches().get(0).id());
        assertEquals(Json.from(Map.of("genre", "doc")), found.matches().get(0).metadata());
        found = index.queryById("java-3", VectorQuery.defaults().withTopK(1).withFilter(mine));
        assertEquals(List.of("java-3"), ids(found));
        assertEquals(1, found.matches().get(0).score(), 1e-5);
        assertEquals(0, index.queryById("java-missing").count());

        List<Vector> got = index.getByIds(List.of("java-3", "java-missing", "java-1"));
        assertEquals(List.of("java-3", "java-1"), got.stream().map(Vector::id).toList());
        assertEquals(
            Vector.of("java-1", 1, 0, 0)
                .withNamespace("java-a")
                .withMetadata(Map.of("genre", "doc", "year", 2001, "lang", "java")),
            got.get(1));
        VectorMutation m3 = index.deleteByIds(List.of("java-4", "java-missing"));
        assertEquals(1, m3.count());
        assertEquals(List.of("java-4"), m3.ids());
        VectorIndexInfo info = index.describe();
        assertEquals(3, info.dimensions());
        assertEquals("cosine", info.metric());
        assertTrue(info.vectorCount() >= 4);
        assertTrue(info.processedUpToMutation() >= 3);
        assertTrue(info.processedUpToDatetime() > 0);

        assertThrows(InvalidRequestException.class, () -> index.query(new float[] {1, 0}));
        assertThrows(
            InvalidRequestException.class, () -> index.upsert(List.of(Vector.of("java-1", 1, 0))));
        assertThrows(
            InvalidRequestException.class,
            () ->
                index.query(
                    x,
                    VectorQuery.defaults()
                        .withFilter(Map.of("genre", Map.of("$eq", "a", "$ne", "b")))));
        String body = "{\"vector\":[1,0,0]}";
        assertEquals(List.of(409, "wrong_kind"), raw("POST", "/v1/vectorize/config/query", body));
        assertEquals(
            List.of(404, "binding_not_found"), raw("POST", "/v1/vectorize/nope/query", body));
      } finally {
        index.deleteByIds(every);
      }
    }
  }

  static List<String> ids(VectorMatches found) {
    return found.matches().stream().map(VectorMatch::id).toList();
  }
}
