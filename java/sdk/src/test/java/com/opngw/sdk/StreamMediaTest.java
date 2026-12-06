package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Stream and media bindings against a fake proxy (js/sdk/test/stream.test.ts). */
class StreamMediaTest {
  static final String BINDINGS =
      "{\"STREAM\": {\"kind\": \"stream\"}, \"MEDIA\": {\"kind\": \"media\"}, \"cache\":"
          + " {\"kind\": \"sqlite\"}}";
  static final String VIDEO =
      "{\"id\": \"v1\", \"creator\": null, \"meta\": {\"name\": \"talk\"}, \"allowedOrigins\": [],"
          + " \"requireSignedURLs\": false, \"readyToStream\": true, \"status\": {\"state\":"
          + " \"ready\", \"pctComplete\": \"100\", \"errorReasonCode\": \"\", \"errorReasonText\":"
          + " \"\"}, \"duration\": 12.5, \"size\": 1000, \"input\": {\"width\": 640, \"height\":"
          + " 360}, \"maxDurationSeconds\": -1, \"watermark\": {\"id\": \"w1\"}}";

  static Answer failure(int status, String code, int number) {
    JsonObject body =
        JsonObject.builder()
            .put(
                "error",
                JsonObject.builder()
                    .put("code", code)
                    .put("message", code + " happened")
                    .put("status", number)
                    .build())
            .build();
    return new Answer(status, body, Map.of("x-opngw-error", code));
  }

  static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void accessors() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      assertEquals(Optional.of(Kind.STREAM), env.kind("STREAM"));
      assertEquals(Optional.of(Kind.MEDIA), env.kind("MEDIA"));
      assertEquals("STREAM", env.stream("STREAM").name());
      assertEquals("MEDIA", env.media("MEDIA").name());
      assertThrows(WrongKindException.class, () -> env.stream("cache"));
      assertThrows(WrongKindException.class, () -> env.media("STREAM"));
      assertThrows(BindingNotFoundException.class, () -> env.stream("missing"));
      assertTrue(Kind.ALL.containsAll(List.of("stream", "media")));
    }
  }

  @Test
  void streamWire() throws IOException {
    String base = "/v1/stream/STREAM/";
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on("*", base, Answer.json(VIDEO));
      proxy.on("DELETE", base, Answer.json("{}"));
      proxy.on("GET", base + "videos", Answer.json("[" + VIDEO + "]"));
      proxy.on("GET", base + "videos/v%201", Answer.json(VIDEO));
      proxy.on(
          "POST",
          base + "direct_upload",
          Answer.json(
              "{\"uploadURL\": \"https://up\", \"id\": \"v2\", \"watermark\": null,"
                  + " \"scheduledDeletion\": null}"));
      proxy.on("POST", base + "videos/v%201/token", Answer.json("{\"token\": \"tok\"}"));
      proxy.on(
          "*",
          base + "videos/v%201/downloads",
          Answer.json(
              "{\"default\": {\"status\": \"ready\", \"url\": \"u\", \"percentComplete\": 100}}"));
      proxy.on(
          "*",
          base + "videos/v%201/captions",
          r ->
              Answer.json(
                  r.method().equals("GET") && !r.path().contains("/captions/")
                      ? "[{\"language\": \"de\", \"label\": \"de\", \"generated\": false,"
                          + " \"status\": \"ready\"}]"
                      : "{\"language\": \"de\", \"label\": \"de\", \"generated\": false,"
                          + " \"status\": \"ready\"}"));
      proxy.on(
          "GET",
          base + "videos/v%201/captions/de/vtt",
          new Answer(200, utf8("WEBVTT\n"), Map.of("content-type", "text/vtt")));
      proxy.on("*", base + "watermarks", Answer.json("{\"id\": \"w1\", \"opacity\": 0.5}"));
      proxy.on("GET", base + "watermarks", Answer.json("[]"));
      proxy.on("GET", base + "watermarks/", Answer.json("{\"id\": \"w1\"}"));
      StreamBinding s = env.stream("STREAM");

      StreamVideo v =
          s.upload(
              "https://example.com/a.mp4",
              StreamVideoParams.defaults().withCreator("me").withWatermarkId("w1"));
      assertEquals("v1", v.id());
      assertEquals("talk", v.meta().get("name"));
      assertEquals(640L, v.input().width());
      assertEquals("w1", v.watermark().id());
      assertEquals("100", v.status().pctComplete());
      assertEquals(12.5, v.duration());
      assertEquals("POST", proxy.last().method());
      assertEquals(base + "upload", proxy.last().path());
      assertEquals("application/json", proxy.last().header("content-type"));
      assertEquals(
          Json.parse(
              "{\"creator\": \"me\", \"watermarkId\": \"w1\", \"url\":"
                  + " \"https://example.com/a.mp4\"}"),
          proxy.last().json());

      StreamDirectUpload direct =
          s.createDirectUpload(
              StreamVideoParams.defaults().withMaxDurationSeconds(60).withWatermarkId("w1"));
      assertEquals("https://up", direct.uploadURL());
      assertEquals(
          Json.parse("{\"maxDurationSeconds\": 60, \"watermark\": {\"id\": \"w1\"}}"),
          proxy.last().json());
      int count = proxy.requests.size();
      StreamBadRequestException refused =
          assertThrows(
              StreamBadRequestException.class,
              () -> s.createDirectUpload(StreamVideoParams.defaults()));
      assertEquals(10006, refused.streamCode());
      assertEquals(400, refused.statusCode());
      assertEquals("BadRequestError", refused.errorName());

      s.clip("v1", 1, 5);
      assertEquals(
          Json.parse("{\"id\": \"v1\", \"startTimeSeconds\": 1.0, \"endTimeSeconds\": 5.0}"),
          proxy.last().json());

      List<StreamVideo> list =
          s.videos()
              .list(
                  StreamListParams.defaults()
                      .withLimit(2)
                      .withAfter(Instant.parse("2026-01-01T00:00:00Z"), "gt"));
      assertEquals(1, list.size());
      assertEquals(
          base + "videos?limit=2&after=2026-01-01T00%3A00%3A00Z&afterComp=gt", proxy.last().path());
      s.videos().list();
      assertEquals(base + "videos", proxy.last().path());

      StreamVideoHandle h = s.video("v 1");
      assertEquals("v 1", h.id());
      h.details();
      assertEquals(
          "GET " + base + "videos/v%201", proxy.last().method() + " " + proxy.last().path());
      h.update(StreamVideoParams.defaults().withRequireSignedURLs(true));
      assertEquals("POST", proxy.last().method());
      assertEquals(Json.parse("{\"requireSignedURLs\": true}"), proxy.last().json());
      h.delete();
      assertEquals("DELETE", proxy.last().method());

      Instant at = Instant.parse("2026-12-05T10:00:00Z");
      assertEquals(
          "tok",
          h.generateToken(
              StreamTokenOptions.defaults().withExpiresAt(at).withSigningKey("k", "PEM")));
      assertEquals(
          Json.parse(
              "{\"signingKey\": {\"id\": \"k\", \"pem\": \"PEM\"}, \"expiresAt\":"
                  + " \"2026-12-05T10:00:00Z\"}"),
          proxy.last().json());
      assertEquals("tok", h.generateToken());

      StreamDownloads d = h.downloads().generate();
      assertEquals("ready", d.defaultDownload().status());
      assertNull(d.audio());
      assertEquals(Json.parse("{\"type\": \"default\"}"), proxy.last().json());
      h.downloads().get();
      assertEquals("GET", proxy.last().method());
      h.downloads().delete();
      assertEquals("DELETE", proxy.last().method());
      count = proxy.requests.size();
      assertThrows(StreamBadRequestException.class, () -> h.downloads().generate("audio"));
      assertThrows(StreamBadRequestException.class, () -> h.downloads().delete("audio"));

      assertEquals("de", h.captions().upload("de", "WEBVTT\n").language());
      assertEquals("PUT", proxy.last().method());
      assertEquals(base + "videos/v%201/captions/de", proxy.last().path());
      assertEquals("text/vtt", proxy.last().header("content-type"));
      assertEquals("WEBVTT\n", proxy.last().text());
      assertEquals(1, h.captions().list("de").size());
      assertEquals(base + "videos/v%201/captions?language=de", proxy.last().path());
      assertEquals(1, h.captions().list().size());
      assertEquals("WEBVTT\n", h.captions().get("de"));
      h.captions().delete("de");
      assertEquals("DELETE", proxy.last().method());
      h.captions().generate("de");
      assertEquals(base + "videos/v%201/captions/de/generate", proxy.last().path());

      StreamWatermark w =
          s.watermarks()
              .generate(
                  new ByteArrayInputStream(utf8("PNG")),
                  StreamWatermarkParams.defaults().withName("logo").withOpacity(0.5));
      assertEquals("w1", w.id());
      FakeProxy.Request request = proxy.last();
      Map<String, byte[]> parts =
          ImagesBrowserTest.multipart(request.header("content-type"), request.body());
      assertEquals(List.of("file", "name", "opacity"), List.copyOf(parts.keySet()));
      assertArrayEquals(utf8("PNG"), parts.get("file"));
      assertEquals("logo", new String(parts.get("name"), StandardCharsets.UTF_8));
      assertEquals("0.5", new String(parts.get("opacity"), StandardCharsets.UTF_8));
      count = proxy.requests.size();
      assertThrows(
          StreamBadRequestException.class,
          () -> s.watermarks().generate("https://example.com/logo.png", null));
      assertEquals(count, proxy.requests.size());
      assertTrue(s.watermarks().list().isEmpty());
      assertEquals("w1", s.watermarks().get("w1").id());
      assertEquals(base + "watermarks/w1", proxy.last().path());
      s.watermarks().delete("w1");
      assertEquals("DELETE", proxy.last().method());
    }
  }

  @Test
  void streamErrors() throws IOException {
    record Case(Answer answer, Class<? extends StreamException> type, int code, String name) {}
    List<Case> cases =
        List.of(
            new Case(
                failure(400, "stream_bad_request", 10006),
                StreamBadRequestException.class,
                10006,
                "BadRequestError"),
            new Case(
                failure(404, "stream_not_found", 10005),
                StreamNotFoundException.class,
                10005,
                "NotFoundError"),
            new Case(
                FakeProxy.error(404, "binding_not_found"),
                StreamNotFoundException.class,
                404,
                "NotFoundError"),
            new Case(
                FakeProxy.error(404, "unknown_call"),
                StreamNotFoundException.class,
                404,
                "NotFoundError"),
            new Case(
                failure(403, "denied", 10000),
                StreamForbiddenException.class,
                10000,
                "ForbiddenError"),
            new Case(
                failure(429, "stream_rate_limited", 10011),
                StreamRateLimitedException.class,
                10011,
                "RateLimitedError"),
            new Case(
                failure(413, "stream_max_file_size", 10004),
                StreamMaxFileSizeException.class,
                10004,
                "MaxFileSizeError"),
            new Case(
                new Answer(502, utf8("bad gateway"), Map.of()),
                StreamInternalException.class,
                502,
                "InternalError"));
    for (Case c : cases) {
      try (FakeProxy proxy = new FakeProxy();
          Env env = proxy.env(BINDINGS)) {
        proxy.on("*", "/", c.answer());
        StreamException e =
            assertThrows(StreamException.class, () -> env.stream("STREAM").video("v").details());
        assertInstanceOf(c.type(), e);
        assertEquals(c.code(), e.streamCode());
        assertEquals(c.name(), e.errorName());
      }
    }
  }

  @Test
  void mediaWire() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on(
          "POST",
          "/v1/media/MEDIA/transform",
          new Answer(200, utf8("JPEG"), Map.of("content-type", "image/jpeg")));
      MediaBinding m = env.media("MEDIA");
      MediaResult result =
          m.input(new ByteArrayInputStream(utf8("MP4")))
              .transform(MediaTransform.defaults().withWidth(320).withHeight(240).withFit("cover"))
              .output(MediaOutput.of("frame").withTime("2s").withFormat("jpg"));
      assertEquals("image/jpeg", result.contentType());
      assertArrayEquals(utf8("JPEG"), result.bytes());
      assertArrayEquals(utf8("JPEG"), result.media().readAllBytes());
      FakeProxy.Request request = proxy.last();
      Map<String, byte[]> parts =
          ImagesBrowserTest.multipart(request.header("content-type"), request.body());
      assertEquals(List.of("options", "input"), List.copyOf(parts.keySet()));
      assertEquals(
          Json.parse(
              "{\"transform\": {\"width\": 320, \"height\": 240, \"fit\": \"cover\"}, \"output\":"
                  + " {\"mode\": \"frame\", \"time\": \"2s\", \"format\": \"jpg\"}}"),
          Json.parse(parts.get("options")));
      assertArrayEquals(utf8("MP4"), parts.get("input"));
      m.input(utf8("MP4")).output();
      assertEquals(
          Json.parse("{\"transform\": {}, \"output\": {}}"),
          Json.parse(
              ImagesBrowserTest.multipart(proxy.last().header("content-type"), proxy.last().body())
                  .get("options")));
    }
  }

  @Test
  void mediaChecksAndErrors() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on("POST", "/v1/media/MEDIA/transform", failure(422, "media_9523", 9523));
      MediaBinding m = env.media("MEDIA");
      List<Runnable> bad =
          List.of(
              () -> m.input(utf8("x")).transform(MediaTransform.defaults().withWidth(5)).output(),
              () ->
                  m.input(utf8("x")).transform(MediaTransform.defaults().withHeight(2001)).output(),
              () -> m.input(utf8("x")).transform(MediaTransform.defaults().withFit("pad")).output(),
              () -> m.input(utf8("x")).output(MediaOutput.of("gif")),
              () -> m.input(utf8("x")).output(MediaOutput.of("video").withFormat("png")),
              () -> m.input(utf8("x")).output(MediaOutput.of("frame").withFormat("m4a")),
              () -> m.input(utf8("x")).output(MediaOutput.of("audio").withAudio(false)),
              () -> m.input(utf8("x")).output(MediaOutput.of("spritesheet").withImageCount(0)));
      for (Runnable r : bad) {
        assertEquals(9401, assertThrows(MediaException.class, r::run).mediaCode());
      }
      assertTrue(proxy.requests.isEmpty());

      MediaTransformer t = m.input(utf8("x"));
      MediaException failed =
          assertThrows(
              MediaException.class, () -> t.output(MediaOutput.of("audio").withFormat("m4a")));
      assertEquals(9523, failed.mediaCode());
      assertEquals("media_9523", failed.code());
      assertEquals("media_9523 happened", failed.message());
      assertEquals(9401, assertThrows(MediaException.class, t::output).mediaCode());

      proxy.on("POST", "/v1/media/MEDIA/transform", FakeProxy.error(404, "binding_not_found"));
      assertThrows(BindingNotFoundException.class, () -> m.input(utf8("x")).output());

      byte[] big = new byte[MediaTransformer.MAX_INPUT + 1];
      int before = proxy.requests.size();
      assertEquals(
          9402,
          assertThrows(MediaException.class, () -> m.input(new ByteArrayInputStream(big)).output())
              .mediaCode());
      assertEquals(before, proxy.requests.size());
    }
  }
}
