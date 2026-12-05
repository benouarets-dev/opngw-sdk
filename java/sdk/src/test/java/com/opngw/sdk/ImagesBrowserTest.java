package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Images and browser bindings against a fake proxy (python/tests/test_images.py and
 * python/tests/test_browser.py).
 */
class ImagesBrowserTest {
  static final String IMAGES =
      "{\"media\": {\"kind\": \"images\"}, \"cache\": {\"kind\": \"sqlite\"}}";
  static final String BROWSERS =
      "{\"web\": {\"kind\": \"browser\"}, \"busy\": {\"kind\": \"browser\"}, \"cache\":"
          + " {\"kind\": \"sqlite\"}}";

  /** A PNG's signature and IHDR (enough for the header readers). */
  static byte[] png(int width, int height) {
    ByteBuffer b = ByteBuffer.allocate(33);
    b.put(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 0x0d});
    b.put("IHDR".getBytes(StandardCharsets.US_ASCII));
    b.putInt(width).putInt(height);
    return b.array();
  }

  /** The parts of a multipart/form-data body by name. */
  static Map<String, byte[]> multipart(String contentType, byte[] body) {
    Matcher m = Pattern.compile("boundary=(\\S+)").matcher(contentType);
    assertTrue(m.find(), contentType);
    String text = new String(body, StandardCharsets.ISO_8859_1);
    Map<String, byte[]> parts = new LinkedHashMap<>();
    String delimiter = "--" + m.group(1);
    assertTrue(text.endsWith(delimiter + "--\r\n"));
    for (String part : text.split(Pattern.quote(delimiter))) {
      if (part.isEmpty() || part.equals("--\r\n")) {
        continue;
      }
      int head = part.indexOf("\r\n\r\n");
      Matcher name = Pattern.compile("name=\"([^\"]+)\"").matcher(part.substring(0, head));
      assertTrue(name.find());
      String content = part.substring(head + 4, part.length() - 2);
      parts.put(name.group(1), content.getBytes(StandardCharsets.ISO_8859_1));
    }
    return parts;
  }

  @Test
  void imagesAccessor() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(IMAGES)) {
      assertEquals(Optional.of(Kind.IMAGES), env.kind("media"));
      assertThrows(WrongKindException.class, () -> env.images("cache"));
      assertEquals("media", env.images("media").name());
    }
  }

  @Test
  void infoAndTransformWire() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/images/media/info",
          Answer.json(
              "{\"format\": \"image/png\", \"fileSize\": 33, \"width\": 4, \"height\": 2}"));
      proxy.on(
          "POST",
          "/v1/images/media/transform",
          new Answer(
              200, "webp!".getBytes(StandardCharsets.UTF_8), Map.of("content-type", "image/webp")));
      ImagesBinding images = proxy.env(IMAGES).images("media");
      assertEquals(new ImageInfo("image/png", 33L, 4L, 2L), images.info(png(4, 2)));
      assertArrayEquals(png(4, 2), proxy.last().body());
      assertEquals("application/octet-stream", proxy.last().header("content-type"));
      ImageTransformer overlay = images.input(png(1, 1)).transform(Map.of("width", 1));
      overlay.transform(JsonObject.builder().put("rotate", 90).build());
      ImageResult result =
          images
              .input(new ByteArrayInputStream(png(4, 2)))
              .transform(Json.from(Map.of("width", 2)) instanceof JsonObject o ? o : null)
              .draw(overlay, ImageDrawOptions.defaults().withOpacity(0.5).withBottom(1))
              .draw("jpeg".getBytes(StandardCharsets.UTF_8))
              .output(ImageOutput.of("webp").withQuality(80));
      assertEquals("image/webp", result.contentType());
      assertArrayEquals("webp!".getBytes(StandardCharsets.UTF_8), result.bytes());
      assertArrayEquals("webp!".getBytes(StandardCharsets.UTF_8), result.image().readAllBytes());
      FakeProxy.Request request = proxy.last();
      Map<String, byte[]> parts = multipart(request.header("content-type"), request.body());
      assertEquals(List.of("options", "image", "draw-0", "draw-1"), List.copyOf(parts.keySet()));
      assertEquals(
          Json.parse(
              "{\"transforms\": [{\"width\": 2}], \"draws\": [{\"image\": \"draw-0\","
                  + " \"transforms\": [{\"width\": 1}, {\"rotate\": 90}], \"opacity\": 0.5,"
                  + " \"bottom\": 1}, {\"image\": \"draw-1\", \"transforms\": []}], \"output\":"
                  + " {\"format\": \"image/webp\", \"quality\": 80}}"),
          Json.parse(parts.get("options")));
      assertArrayEquals(png(4, 2), parts.get("image"));
      assertArrayEquals(png(1, 1), parts.get("draw-0"));
      assertArrayEquals("jpeg".getBytes(StandardCharsets.UTF_8), parts.get("draw-1"));
      assertTrue(
          new String(request.body(), StandardCharsets.ISO_8859_1)
              .contains("Content-Disposition: form-data; name=\"image\"; filename=\"image\"\r\n"));

      proxy.on("POST", "/v1/images/media/info", Answer.json("{\"format\": \"image/svg+xml\"}"));
      assertEquals(
          new ImageInfo("image/svg+xml", null, null, null),
          images.info(new ByteArrayInputStream("<svg/>".getBytes(StandardCharsets.UTF_8))));
      proxy.on("POST", "/v1/images/media/transform", new Answer(200, new byte[] {1}, Map.of()));
      ImageResult plain =
          images
              .input(png(2, 2))
              .draw(
                  images.input(png(1, 1)).transform(Map.of("blur", 2)),
                  ImageDrawOptions.defaults().withTop(0).withRepeat("x"))
              .output("image/png");
      assertEquals("image/png", plain.contentType());
      Map<String, byte[]> second =
          multipart(proxy.last().header("content-type"), proxy.last().body());
      assertEquals(
          Json.parse(
              "{\"image\": \"draw-0\", \"transforms\": [{\"blur\": 2}], \"repeat\": \"x\","
                  + " \"top\": 0}"),
          Json.parse(second.get("options")).get("draws").get(0));
    }
  }

  @Test
  void imagesErrors() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/images/media/info",
          FakeProxy.error(413, "images_9413", "the image is too large"));
      ImagesBinding images = proxy.env(IMAGES).images("media");
      ImagesException e = assertThrows(ImagesException.class, () -> images.info(png(1, 1)));
      assertEquals(
          List.of(9413, 413, "images_9413"), List.of(e.imagesCode(), e.status(), e.code()));
      assertEquals("IMAGES_TRANSFORM_ERROR 9413: the image is too large", e.getMessage());
      proxy.on("POST", "/v1/images/media/info", FakeProxy.error(409, "wrong_kind", "not images"));
      assertThrows(WrongKindException.class, () -> images.info(png(1, 1)));
      int seen = proxy.requests.size();
      ImagesException text = assertThrows(ImagesException.class, () -> images.text("hi"));
      assertEquals(
          "IMAGES_TRANSFORM_ERROR 9432: text overlays are not supported", text.getMessage());
      for (Object[] c :
          new Object[][] {{"rgba", 9432}, {"RGB", 9432}, {"tiff", 9401}, {"", 9401}}) {
        ImagesException f =
            assertThrows(
                ImagesException.class, () -> images.input(png(1, 1)).output((String) c[0]));
        assertEquals(c[1], f.imagesCode());
      }
      ImagesException composite =
          assertThrows(
              ImagesException.class,
              () ->
                  images
                      .input(png(1, 1))
                      .draw(png(1, 1), ImageDrawOptions.defaults().withComposite("xor"))
                      .output("png"));
      assertEquals(9432, composite.imagesCode());
      ImageTransformer nested = images.input(png(1, 1)).draw(png(1, 1));
      ImagesException n =
          assertThrows(
              ImagesException.class, () -> images.input(png(1, 1)).draw(nested).output("png"));
      assertEquals(9432, n.imagesCode());
      assertEquals(seen, proxy.requests.size());
    }
  }

  @Test
  void browserAccessor() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BROWSERS)) {
      assertEquals(Optional.of(Kind.BROWSER), env.kind("web"));
      assertThrows(WrongKindException.class, () -> env.browser("cache"));
      assertThrows(BindingNotFoundException.class, () -> env.browser("nope"));
    }
  }

  @Test
  void sessions() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST", "/v1/browser/web/v1/devtools/browser", Answer.json("{\"sessionId\": \"s1\"}"));
      proxy.on(
          "GET",
          "/v1/browser/web/v1/devtools/browser/s1",
          Answer.json("{\"sessionId\": \"s1\", \"startTime\": 1000, \"connectionId\": \"c1\"}"));
      proxy.on(
          "GET",
          "/v1/browser/web/v1/devtools/browser/gone",
          FakeProxy.error(404, "session_not_found"));
      proxy.on(
          "DELETE",
          "/v1/browser/web/v1/devtools/browser/s1",
          Answer.json("{\"status\": \"closed\"}"));
      proxy.on(
          "GET",
          "/v1/browser/web/v1/sessions",
          Answer.json("{\"sessions\": [{\"sessionId\": \"s1\", \"startTime\": 1000}]}"));
      proxy.on(
          "GET",
          "/v1/browser/web/v1/history",
          Answer.json(
              "{\"history\": [{\"sessionId\": \"s0\", \"startTime\": 1, \"endTime\": 2,"
                  + " \"closeReason\": 2, \"closeReasonText\": \"BrowserIdle\"}]}"));
      proxy.on(
          "GET",
          "/v1/browser/web/v1/limits",
          Answer.json(
              "{\"activeSessions\": [{\"id\": \"s1\"}], \"maxConcurrentSessions\": 2,"
                  + " \"allowedBrowserAcquisitions\": 1,"
                  + " \"timeUntilNextAllowedBrowserAcquisition\": 1500}"));
      proxy.on(
          "POST",
          "/v1/browser/busy/v1/devtools/browser",
          FakeProxy.error(429, "too_many_sessions", "maxConcurrentSessions reached"));
      Env env = proxy.env(BROWSERS);
      Browser b = env.browser("web");
      assertEquals("s1", b.acquire(30_000));
      assertEquals("/v1/browser/web/v1/devtools/browser?keep_alive=30000", proxy.last().path());
      assertEquals("s1", b.acquire());
      assertEquals("/v1/browser/web/v1/devtools/browser", proxy.last().path());
      int seen = proxy.requests.size();
      assertThrows(InvalidRequestException.class, () -> b.acquire(5));
      assertEquals(seen, proxy.requests.size());
      assertEquals(new BrowserSession("s1", 1000, "c1", null), b.getSession("s1"));
      assertNull(b.getSession("gone"));
      assertEquals("closed", b.closeSession("s1"));
      assertEquals(List.of(new BrowserSession("s1", 1000, null, null)), b.sessions());
      assertEquals(List.of(new BrowserHistoryEntry("s0", 1, 2, 2, "BrowserIdle")), b.history());
      assertEquals(new BrowserLimits(List.of("s1"), 2, 1, 1500), b.limits());
      assertEquals(
          proxy.url.replace("http://", "ws://") + "/v1/browser/web/v1/devtools/browser/s%201",
          b.webSocketUrl("s 1"));
      proxy.on(
          "GET",
          "/v1/browser/web/v1/devtools/browser/s1/live_view",
          Answer.json(
              "{\"liveViewUrl\": \"https://c/l/t\", \"devtoolsFrontendUrl\": \"https://c/l/t\","
                  + " \"expiresAt\": 5}"));
      assertEquals(
          new LiveView("https://c/l/t", "https://c/l/t", 5),
          b.liveViewUrl(
              "s1",
              LiveViewOptions.defaults()
                  .withTargetId("T1")
                  .withMode(LiveViewOptions.INTERACTIVE)
                  .withExpiresInMs(60_000)));
      assertEquals(
          "/v1/browser/web/v1/devtools/browser/s1/live_view"
              + "?mode=interactive&target_id=T1&expires_in_ms=60000",
          proxy.last().path());
      b.liveViewUrl("s1");
      assertEquals(
          "/v1/browser/web/v1/devtools/browser/s1/live_view?mode=view", proxy.last().path());
      int before = proxy.requests.size();
      assertThrows(
          InvalidRequestException.class,
          () -> b.liveViewUrl("s1", LiveViewOptions.defaults().withMode("drive")));
      assertThrows(
          InvalidRequestException.class,
          () -> b.liveViewUrl("s1", LiveViewOptions.defaults().withExpiresInMs(3_600_001)));
      assertEquals(before, proxy.requests.size());
      RateLimitedException busy =
          assertThrows(RateLimitedException.class, () -> env.browser("busy").acquire());
      assertEquals(List.of("too_many_sessions", 429), List.of(busy.code(), busy.status()));
      Env secure =
          Env.builder()
              .environment(
                  Map.of(
                      "OPNGW_BINDINGS_URL",
                      "https://bindings.example/",
                      "OPNGW_BINDINGS",
                      BROWSERS))
              .build();
      assertEquals(
          "wss://bindings.example/v1/browser/web/v1/devtools/browser/s1",
          secure.browser("web").webSocketUrl("s1"));
    }
  }

  @Test
  void quickActions() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/browser/web/quick/content",
          Answer.json("{\"success\": true, \"result\": \"<p>hi</p>\", \"errors\": []}"));
      proxy.on(
          "POST",
          "/v1/browser/web/quick/links",
          Answer.json("{\"success\": true, \"result\": [\"https://a.example/\"]}"));
      proxy.on(
          "POST",
          "/v1/browser/web/quick/scrape",
          Answer.json(
              "{\"success\": true, \"result\": [{\"selector\": \"h1\", \"results\": [{\"text\":"
                  + " \"Hi\", \"html\": \"Hi\", \"attributes\": [{\"name\": \"id\", \"value\":"
                  + " \"t\"}], \"height\": 1, \"width\": 2, \"top\": 3, \"left\": 4}]}]}"));
      proxy.on(
          "POST",
          "/v1/browser/web/quick/snapshot",
          Answer.json("{\"success\": true, \"result\": {\"content\": \"<p/>\"}}"));
      proxy.on(
          "POST",
          "/v1/browser/web/quick/screenshot",
          new Answer(
              200,
              new byte[] {(byte) 0x89, 'P', 'N', 'G'},
              Map.of("content-type", "image/png", "x-browser-ms-used", "42")));
      proxy.on(
          "POST",
          "/v1/browser/web/quick/json",
          new Answer(
              429,
              Json.parse(
                  "{\"success\": false, \"errors\": [{\"code\": 2001, \"message\": \"Rate limit"
                      + " exceeded\"}]}"),
              Map.of("retry-after", "3")));
      proxy.on(
          "POST",
          "/v1/browser/web/quick/pdf",
          new Answer(
              504,
              Json.parse(
                  "{\"success\": false, \"errors\": [{\"code\": \"2002\", \"message\": \"slow\"}]}"),
              Map.of()));
      Browser b = proxy.env(BROWSERS).browser("web");
      assertEquals("<p>hi</p>", b.content(Map.of("url", "https://example.com")));
      assertEquals(Json.parse("{\"url\": \"https://example.com\"}"), proxy.last().json());
      assertEquals(List.of("https://a.example/"), b.links(Map.of("url", "x")));
      List<ScrapeResult> scraped =
          b.scrape(Map.of("url", "x", "elements", List.of(Map.of("selector", "h1"))));
      assertEquals("h1", scraped.get(0).selector());
      assertEquals(
          new ScrapedElement("Hi", "Hi", List.of(new ScrapedAttribute("id", "t")), 1, 2, 3, 4),
          scraped.get(0).results().get(0));
      assertEquals(Json.parse("{\"content\": \"<p/>\"}"), b.snapshot(Map.of("url", "x")));
      assertArrayEquals(new byte[] {(byte) 0x89, 'P', 'N', 'G'}, b.screenshot(Map.of("url", "x")));
      QuickActionResponse raw = b.quickAction("screenshot", Map.of("url", "x"));
      assertEquals(200, raw.status());
      assertEquals(Optional.of("42"), raw.headers().firstValue("x-browser-ms-used"));
      RateLimitedException limited =
          assertThrows(RateLimitedException.class, () -> b.json(Map.of("url", "x", "prompt", "p")));
      assertEquals(List.of("2001", 429), List.of(limited.code(), limited.status()));
      assertEquals(Optional.of(Duration.ofSeconds(3)), limited.retryAfter());
      assertEquals("Rate limit exceeded", limited.message());
      TimeoutException slow = assertThrows(TimeoutException.class, () -> b.pdf(Map.of("url", "x")));
      assertEquals("2002", slow.code());
      OpngwException unknown =
          assertThrows(OpngwException.class, () -> b.markdown(Map.of("url", "x")));
      assertEquals("unknown_call", unknown.code());
      assertTrue(unknown instanceof UnknownCallException);
    }
  }
}
