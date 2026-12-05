package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Buckets against a fake proxy (python/tests/test_bucket_postgres.py, bucket_test.go). */
class BucketTest {
  @Test
  void keysAreEncodedPerSegment() {
    assertEquals("a/b%20c/%C3%BC%3F%23%25.txt", Bucket.encodeKey("a/b c/ü?#%.txt"));
    assertEquals("a/./b/../c~_-", Bucket.encodeKey("a/./b/../c~_-"));
    assertEquals("%281%29%21%2A%27%2B%26%3D", Bucket.encodeKey("(1)!*'+&="));
    assertEquals("trail/", Bucket.encodeKey("trail/"));
    assertEquals("a//b", Bucket.encodeKey("a//b"));
  }

  @Test
  void getHeadAndConditions() throws IOException {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("content-type", "text/plain");
    headers.put("content-language", "de");
    headers.put("cache-control", "max-age=60");
    headers.put("etag", "\"abc\"");
    headers.put("last-modified", "Fri, 04 Dec 2026 10:00:00 GMT");
    headers.put("x-opngw-meta-owner", "ada");
    headers.put("content-range", "bytes 6-10/11");
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "GET",
          "/v1/buckets/files/objects/",
          new Answer(206, "world".getBytes(StandardCharsets.UTF_8), headers));
      Map<String, String> headHeaders = new LinkedHashMap<>(headers);
      headHeaders.remove("content-range");
      headHeaders.put("content-length", "11");
      proxy.on("HEAD", "/v1/buckets/files/objects/", Answer.status(200, headHeaders));
      proxy.on(
          "GET", "/v1/buckets/files/objects/missing", FakeProxy.error(404, "object_not_found"));
      proxy.on(
          "GET", "/v1/buckets/files/objects/stale", FakeProxy.error(412, "precondition_failed"));
      proxy.on(
          "GET", "/v1/buckets/files/objects/same", Answer.status(304, Map.of("etag", "\"abc\"")));
      proxy.on(
          "GET",
          "/v1/buckets/files/objects/far",
          new Answer(
              416,
              Json.parse("{\"error\": {\"code\": \"range_not_satisfiable\", \"message\": \"no\"}}"),
              Map.of("content-range", "bytes */11")));
      Bucket files = proxy.env("{\"files\": {\"kind\": \"bucket\"}}").bucket("files");
      Instant before =
          OffsetDateTime.of(2026, 12, 4, 11, 0, 0, 0, ZoneOffset.ofHours(1)).toInstant();
      BucketObjectBody obj;
      try (BucketObjectBody o =
          files.get(
              "a b.txt",
              BucketGetOptions.defaults()
                  .withRange(BucketRange.of(6, 5))
                  .withIfMatch("abc")
                  .withIfNoneMatch("W/\"old\"")
                  .withUploadedBefore(before)
                  .withUploadedAfter(Instant.parse("2026-01-01T00:00:00Z")))) {
        assertEquals("world", o.text());
        obj = o;
      }
      FakeProxy.Request sent = proxy.last();
      assertEquals("/v1/buckets/files/objects/a%20b.txt", sent.path());
      assertEquals("bytes=6-10", sent.header("range"));
      assertEquals("\"abc\"", sent.header("if-match"));
      assertEquals("W/\"old\"", sent.header("if-none-match"));
      assertEquals("Fri, 04 Dec 2026 10:00:00 GMT", sent.header("if-unmodified-since"));
      assertEquals("Thu, 01 Jan 2026 00:00:00 GMT", sent.header("if-modified-since"));
      assertEquals("identity", sent.header("accept-encoding"));
      assertEquals(11, obj.size());
      assertEquals(new ObjectRange(6, 5), obj.range());
      assertEquals("abc", obj.etag());
      assertEquals("\"abc\"", obj.httpEtag());
      assertEquals(Instant.parse("2026-12-04T10:00:00Z"), obj.uploaded());
      assertEquals("de", obj.httpMetadata().contentLanguage());
      assertEquals(
          Map.of(
              "Content-Type",
              "text/plain",
              "Content-Language",
              "de",
              "Cache-Control",
              "max-age=60"),
          obj.httpMetadata().headers());
      assertEquals(Map.of("owner", "ada"), obj.customMetadata());
      assertNull(obj.versionId());

      BucketObject head = files.head("a b.txt");
      assertEquals(11, head.size());
      assertNull(head.range());
      assertFalse(head instanceof BucketObjectBody);
      assertEquals("HEAD", proxy.last().method());

      ObjectNotFoundException missing =
          assertThrows(ObjectNotFoundException.class, () -> files.get("missing"));
      assertEquals(404, missing.status());
      assertThrows(
          PreconditionFailedException.class,
          () -> files.get("stale", BucketGetOptions.defaults().withIfMatch("x")));
      assertThrows(
          NotModifiedException.class,
          () -> files.get("same", BucketGetOptions.defaults().withIfNoneMatch("abc")));
      RangeNotSatisfiableException far =
          assertThrows(
              RangeNotSatisfiableException.class,
              () -> files.get("far", BucketGetOptions.defaults().withRange(BucketRange.of(50, 2))));
      assertEquals(11, far.size().getAsLong());
      assertEquals(416, far.status());

      for (BucketRange bad :
          List.of(BucketRange.from(-1), new BucketRange(1, null, 3L), BucketRange.of(0, 0))) {
        assertThrows(
            InvalidRequestException.class,
            () -> files.get("x", BucketGetOptions.defaults().withRange(bad)));
      }
      files.get("x", BucketGetOptions.defaults().withRange(BucketRange.suffix(3))).close();
      assertEquals("bytes=-3", proxy.last().header("range"));
      files.get("x", BucketGetOptions.defaults().withRange(BucketRange.from(4))).close();
      assertEquals("bytes=4-", proxy.last().header("range"));
      int count = proxy.requests.size();
      for (String key : List.of("", "k".repeat(1025), "\ud800")) {
        assertThrows(InvalidRequestException.class, () -> files.head(key));
      }
      assertEquals(count, proxy.requests.size());
    }
  }

  @Test
  void put() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "PUT",
          "/v1/buckets/files/objects/",
          r ->
              Answer.json(
                  JsonObject.builder()
                      .put("key", "k")
                      .put("size", r.body().length)
                      .put("etag", "e1")
                      .build()));
      Bucket files = proxy.env("{\"files\": {\"kind\": \"bucket\"}}").bucket("files");
      Map<String, String> custom = new LinkedHashMap<>();
      custom.put("Owner", "ada");
      custom.put("trace-id", "1 2 3");
      BucketObject obj =
          files.put(
              "k",
              RequestBody.of("hallo"),
              BucketPutOptions.defaults()
                  .withHttpMetadata(
                      HttpMetadata.none()
                          .withContentType("text/plain")
                          .withCacheControl("no-store"))
                  .withCustomMetadata(custom)
                  .withIfNoneMatch("*"));
      FakeProxy.Request sent = proxy.last();
      assertEquals("hallo", sent.text());
      assertEquals("5", sent.header("content-length"));
      assertEquals("text/plain", sent.header("content-type"));
      assertEquals("no-store", sent.header("cache-control"));
      assertEquals("ada", sent.header("x-opngw-meta-owner"));
      assertEquals("*", sent.header("if-none-match"));
      assertEquals("100-continue", sent.header("expect").toLowerCase(java.util.Locale.ROOT));
      assertEquals(5, obj.size());
      assertEquals("\"e1\"", obj.httpEtag());
      assertEquals(Map.of("owner", "ada", "trace-id", "1 2 3"), obj.customMetadata());
      assertEquals("text/plain", obj.httpMetadata().contentType());
      assertTrue(obj.uploaded() != null);

      byte[] chunks = new byte[3000];
      for (int i = 0; i < 3000; i++) {
        chunks[i] = (byte) (i / 1000);
      }
      files.put("k", RequestBody.of(new ByteArrayInputStream(chunks)));
      assertTrue(proxy.last().chunked());
      assertArrayEquals(chunks, proxy.last().body());
      assertNull(proxy.last().header("expect"));
      files.put(
          "k",
          RequestBody.of(new ByteArrayInputStream("file".getBytes(StandardCharsets.UTF_8)), 4));
      assertEquals("4", proxy.last().header("content-length"));
      assertFalse(proxy.last().chunked());
      assertEquals("file", proxy.last().text());
      Path tmp = Files.createTempFile("opngw-bucket", ".txt");
      try {
        Files.writeString(tmp, "from a file");
        files.put("k", RequestBody.of(tmp));
        assertEquals("11", proxy.last().header("content-length"));
        assertEquals("from a file", proxy.last().text());
      } finally {
        Files.deleteIfExists(tmp);
      }
      files.put("k", (RequestBody) null, null);
      assertEquals(0, proxy.last().body().length);
      files.put("k", new byte[] {1, 2});
      assertArrayEquals(new byte[] {1, 2}, proxy.last().body());

      int count = proxy.requests.size();
      for (Map<String, String> meta :
          List.of(
              Map.of("bad name", "x"), Map.of("a", "ü"), Map.of("a", " x"), Map.of("a", "x\n"))) {
        assertThrows(
            InvalidRequestException.class,
            () ->
                files.put(
                    "k",
                    RequestBody.empty(),
                    BucketPutOptions.defaults().withCustomMetadata(meta)));
      }
      Map<String, String> tooMuch = new LinkedHashMap<>();
      tooMuch.put("a", "x".repeat(1024));
      tooMuch.put("b", "y".repeat(1023));
      assertThrows(
          TooLargeException.class,
          () ->
              files.put(
                  "k",
                  RequestBody.empty(),
                  BucketPutOptions.defaults().withCustomMetadata(tooMuch)));
      assertThrows(
          InvalidRequestException.class,
          () -> RequestBody.of(new ByteArrayInputStream(new byte[0]), -1));
      assertEquals(count, proxy.requests.size());
      tooMuch.put("b", "y".repeat(1022));
      files.put("k", RequestBody.empty(), BucketPutOptions.defaults().withCustomMetadata(tooMuch));

      proxy.on("PUT", "/v1/buckets/nope/objects/", FakeProxy.error(404, "binding_not_found"));
      proxy.on("DELETE", "/v1/buckets/nope/objects/", Answer.status(404, Map.of()));
      Bucket missing = proxy.env("{\"nope\": {\"kind\": \"bucket\"}}").bucket("nope");
      assertThrows(BindingNotFoundException.class, () -> missing.put("x", "y"));
      assertThrows(BindingNotFoundException.class, () -> missing.delete("x"));
    }
  }

  /** A conditional upload whose condition fails: the proxy answers before it reads the body. */
  @Test
  void conditionalPutAnsweredEarly() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      CompletableFuture<List<String>> seen = new CompletableFuture<>();
      Thread.ofVirtual()
          .start(
              () -> {
                try (Socket s = server.accept()) {
                  BufferedReader in =
                      new BufferedReader(
                          new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                  List<String> lines = new ArrayList<>();
                  for (String line = in.readLine();
                      line != null && !line.isEmpty();
                      line = in.readLine()) {
                    lines.add(line.toLowerCase(java.util.Locale.ROOT));
                  }
                  byte[] body =
                      "{\"error\": {\"code\": \"precondition_failed\", \"message\": \"stale\"}}"
                          .getBytes(StandardCharsets.UTF_8);
                  OutputStream out = s.getOutputStream();
                  out.write(
                      ("HTTP/1.1 412 Precondition Failed\r\ncontent-type: application/json\r\n"
                              + "x-opngw-error: precondition_failed\r\nconnection: close\r\n"
                              + "content-length: "
                              + body.length
                              + "\r\n\r\n")
                          .getBytes(StandardCharsets.ISO_8859_1));
                  out.write(body);
                  out.flush();
                  seen.complete(lines);
                } catch (IOException e) {
                  seen.completeExceptionally(e);
                }
              });
      Env env =
          Env.builder()
              .url("http://127.0.0.1:" + server.getLocalPort())
              .environment(Map.of())
              .binding("files", BindingConfig.of(Kind.BUCKET))
              .build();
      PreconditionFailedException e =
          assertThrows(
              PreconditionFailedException.class,
              () ->
                  env.bucket("files")
                      .put(
                          "k",
                          RequestBody.of(new ByteArrayInputStream(new byte[9 << 20]), 9 << 20),
                          BucketPutOptions.defaults().withIfMatch("stale")));
      assertEquals(412, e.status());
      List<String> lines = seen.get(10, TimeUnit.SECONDS);
      assertTrue(lines.contains("expect: 100-continue"), lines.toString());
      assertTrue(lines.contains("if-match: \"stale\""), lines.toString());
    }
  }

  @Test
  void deleteAndList() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("DELETE", "/v1/buckets/files/objects/", Answer.status(204, Map.of()));
      Map<String, String> pages = new java.util.HashMap<>();
      pages.put(
          "",
          "{\"objects\": [{\"key\": \"a\", \"size\": 1, \"etag\": \"e\", \"uploaded\":"
              + " \"2026-12-04T10:00:00.123Z\"}], \"prefixes\": [\"d/\"], \"truncated\": true,"
              + " \"cursor\": \"c1\"}");
      pages.put(
          "c1",
          "{\"objects\": [{\"key\": \"b\", \"size\": 2, \"etag\": \"\\\"f\\\"\", \"uploaded\":"
              + " null}], \"prefixes\": [], \"truncated\": false, \"cursor\": null}");
      proxy.on(
          "GET",
          "/v1/buckets/files/objects",
          r -> {
            String cursor =
                r.path().contains("cursor=") ? r.path().split("cursor=")[1].split("&")[0] : "";
            return Answer.json(pages.get(cursor));
          });
      Bucket files = proxy.env("{\"files\": {\"kind\": \"bucket\"}}").bucket("files");
      files.delete("x", "y/z");
      assertEquals(
          List.of("/v1/buckets/files/objects/x", "/v1/buckets/files/objects/y/z"),
          proxy.requests.stream().map(FakeProxy.Request::path).toList());
      int count = proxy.requests.size();
      assertThrows(InvalidRequestException.class, () -> files.delete("ok", ""));
      assertEquals(count, proxy.requests.size());

      BucketListing page =
          files.list(BucketListOptions.defaults().withPrefix("p/").withDelimiter("/").withLimit(1));
      assertEquals(
          "/v1/buckets/files/objects?prefix=p%2F&delimiter=%2F&limit=1", proxy.last().path());
      assertTrue(page.truncated());
      assertEquals("c1", page.cursor());
      assertEquals(List.of("d/"), page.delimitedPrefixes());
      assertEquals(Instant.parse("2026-12-04T10:00:00.123Z"), page.objects().get(0).uploaded());
      assertEquals(
          List.of("a", "b"),
          files.listAll(BucketListOptions.defaults().withLimit(1)).map(BucketObject::key).toList());
      BucketListing last = files.list(BucketListOptions.defaults().withCursor("c1"));
      assertEquals("f", last.objects().get(0).etag());
      assertNull(last.objects().get(0).uploaded());
      assertNull(last.cursor());
      assertFalse(last.truncated());
      assertThrows(
          InvalidRequestException.class,
          () -> files.list(BucketListOptions.defaults().withLimit(1001)));
      assertThrows(
          InvalidRequestException.class,
          () -> files.listAll(BucketListOptions.defaults().withLimit(0)));
      // listAll is lazy: nothing is fetched until the stream is read.
      count = proxy.requests.size();
      var lazy = files.listAll();
      assertEquals(count, proxy.requests.size());
      assertEquals("a", lazy.findFirst().orElseThrow().key());
      assertEquals(count + 1, proxy.requests.size());
    }
  }

  @Test
  void versions() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "GET",
          "/v1/buckets/archive/objects/doc?version_id=v1",
          new Answer(
              200,
              "one".getBytes(StandardCharsets.UTF_8),
              Map.of("etag", "\"e1\"", "x-opngw-version-id", "v1")));
      proxy.on(
          "HEAD",
          "/v1/buckets/archive/objects/doc",
          Answer.status(200, Map.of("etag", "\"e2\"", "x-opngw-version-id", "v2")));
      proxy.on(
          "HEAD",
          "/v1/buckets/archive/objects/doc?version_id=marker",
          Answer.status(404, Map.of("x-opngw-delete-marker", "true")));
      proxy.on("DELETE", "/v1/buckets/archive/objects/", Answer.status(204, Map.of()));
      proxy.on(
          "PUT",
          "/v1/buckets/archive/objects/",
          Answer.json("{\"key\": \"doc\", \"size\": 3, \"etag\": \"e3\", \"version_id\": \"v3\"}"));
      proxy.on(
          "PUT",
          "/v1/buckets/archive/objects/plain",
          Answer.json("{\"key\": \"plain\", \"size\": 1, \"etag\": \"e\", \"version_id\": null}"));
      proxy.on(
          "GET",
          "/v1/buckets/archive/versions",
          Answer.json(
              "{\"versions\": [{\"key\": \"doc\", \"version_id\": \"m\", \"latest\": true,"
                  + " \"delete_marker\": true, \"size\": 0, \"etag\": null, \"uploaded\":"
                  + " \"2026-12-04T10:00:00.000Z\"}, {\"key\": \"doc\", \"version_id\": \"v2\","
                  + " \"latest\": false, \"delete_marker\": false, \"size\": 3, \"etag\": \"e2\","
                  + " \"uploaded\": \"2026-12-04T09:00:00.000Z\"}], \"truncated\": true, \"cursor\":"
                  + " \"next\"}"));
      Bucket archive = proxy.env("{\"archive\": {\"kind\": \"bucket\"}}").bucket("archive");
      try (BucketObjectBody old =
          archive.get("doc", BucketGetOptions.defaults().withVersionId("v1"))) {
        assertEquals("one", old.text());
        assertEquals("v1", old.versionId());
      }
      assertEquals("v2", archive.head("doc").versionId());
      ObjectNotFoundException marker =
          assertThrows(ObjectNotFoundException.class, () -> archive.headVersion("doc", "marker"));
      assertEquals("object_not_found", marker.code());
      assertEquals("v3", archive.put("doc", "two").versionId());
      assertNull(archive.put("plain", "p").versionId());
      archive.deleteVersion("doc", "v 1");
      assertEquals("/v1/buckets/archive/objects/doc?version_id=v%201", proxy.last().path());
      assertEquals("DELETE", proxy.last().method());
      int count = proxy.requests.size();
      assertThrows(InvalidRequestException.class, () -> archive.deleteVersion("doc", ""));
      assertThrows(InvalidRequestException.class, () -> archive.headVersion("doc", ""));
      assertThrows(
          InvalidRequestException.class,
          () -> archive.get("doc", BucketGetOptions.defaults().withVersionId("")));
      assertThrows(
          InvalidRequestException.class,
          () -> archive.listVersions(BucketListVersionsOptions.defaults().withLimit(0)));
      assertEquals(count, proxy.requests.size());
      BucketVersionListing page =
          archive.listVersions(
              BucketListVersionsOptions.defaults().withPrefix("d").withCursor("c").withLimit(1));
      assertEquals("/v1/buckets/archive/versions?prefix=d&cursor=c&limit=1", proxy.last().path());
      assertTrue(page.truncated());
      assertEquals("next", page.cursor());
      assertEquals(
          new BucketObjectVersion(
              "doc", "m", true, true, 0, null, Instant.parse("2026-12-04T10:00:00Z")),
          page.versions().get(0));
      assertEquals("e2", page.versions().get(1).etag());
      assertFalse(page.versions().get(1).latest());
    }
  }

  @Test
  void notFoundObjectVersusBindingOfAnOlderProxy() throws IOException {
    // Before ADR-0083's codes: a bare 404 on HEAD, and not_found for objects and bindings alike.
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("*", "/v1/buckets/files/", FakeProxy.error(404, "not_found", "no such object"));
      proxy.on("*", "/v1/buckets/gone/", FakeProxy.error(404, "not_found", "no binding gone"));
      proxy.on("HEAD", "/", Answer.status(404, Map.of()));
      Env env = proxy.env("{\"files\": {\"kind\": \"bucket\"}, \"gone\": {\"kind\": \"bucket\"}}");
      Bucket files = env.bucket("files");
      assertThrows(ObjectNotFoundException.class, () -> files.head("k"));
      assertThrows(ObjectNotFoundException.class, () -> files.get("k"));
      Bucket gone = env.bucket("gone");
      assertThrows(BindingNotFoundException.class, () -> gone.get("k"));
      assertThrows(BindingNotFoundException.class, gone::list);
      // A 404 on PUT or DELETE is the binding, whatever the message says.
      assertThrows(BindingNotFoundException.class, () -> files.put("k", "x"));
      assertThrows(BindingNotFoundException.class, () -> files.delete("k"));
      assertThrows(WrongKindException.class, () -> env.kv("files"));
    }
  }
}
