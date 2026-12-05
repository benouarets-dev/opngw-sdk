package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.Env;
import com.opngw.sdk.ImageInfo;
import com.opngw.sdk.ImageResult;
import com.opngw.sdk.ImagesBinding;
import com.opngw.sdk.ImagesException;
import com.opngw.sdk.Kind;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The dev runtime's low-fidelity images binding (test_images.py, dev/images_test.go). */
class ImagesDevTest {
  /** A PNG's signature and IHDR (enough for the header readers). */
  static byte[] png(int width, int height) {
    ByteBuffer b = ByteBuffer.allocate(33);
    b.put(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 0x0d});
    b.put("IHDR".getBytes(StandardCharsets.US_ASCII));
    b.putInt(width).putInt(height);
    return b.array();
  }

  static byte[] jpeg(int width, int height) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int[] app0 = {
      0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 'J', 'F', 'I', 'F', 0x00, 0x01, 0x01, 0x00, 0x00, 0x01,
      0x00, 0x01, 0x00, 0x00, 0xff, 0xc0, 0x00, 0x11, 0x08
    };
    for (int x : app0) {
      out.write(x);
    }
    out.write(height >> 8);
    out.write(height);
    out.write(width >> 8);
    out.write(width);
    out.write(3);
    out.write(0);
    out.write(0);
    out.write(0);
    return out.toByteArray();
  }

  static Images.Sniffed sniffed(String format, long w, long h) {
    return new Images.Sniffed(format, w, h);
  }

  @Test
  void sniffsHeaders() {
    assertEquals(sniffed("image/png", 640, 480), Images.sniffImage(png(640, 480)));
    assertEquals(sniffed("image/jpeg", 300, 200), Images.sniffImage(jpeg(300, 200)));
    byte[] gif = {'G', 'I', 'F', '8', '9', 'a', 0x0a, 0, 0x05, 0, 0, 0, 0};
    assertEquals(sniffed("image/gif", 10, 5), Images.sniffImage(gif));
    byte[] webp = new byte[30];
    System.arraycopy("RIFF\0\0\0\0WEBPVP8X".getBytes(StandardCharsets.ISO_8859_1), 0, webp, 0, 16);
    byte[] dims = {99, 0, 0, 49, 0, 0};
    System.arraycopy(dims, 0, webp, 24, 6);
    assertEquals(sniffed("image/webp", 100, 50), Images.sniffImage(webp));
    byte[] lossy = new byte[30];
    System.arraycopy("RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1), 0, lossy, 0, 16);
    lossy[26] = 20;
    lossy[28] = 10;
    assertEquals(sniffed("image/webp", 20, 10), Images.sniffImage(lossy));
    byte[] svg =
        "﻿ <?xml version=\"1.0\"?><svg xmlns=\"http://www.w3.org/2000/svg\"/>"
            .getBytes(StandardCharsets.UTF_8);
    assertEquals(sniffed("image/svg+xml", 0, 0), Images.sniffImage(svg));
    assertNull(Images.sniffImage("hello".getBytes(StandardCharsets.UTF_8)));
    assertNull(Images.sniffImage(new byte[] {(byte) 0xff, (byte) 0xd8, 0, 0, 0, 0, 0, 0, 0, 0}));
  }

  @Test
  void multipartParts() {
    byte[] body =
        ("--b\r\nContent-Disposition: form-data; name=\"options\"\r\n\r\n{}\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"image\"\r\n\r\nxy\r\n--b--\r\n")
            .getBytes(StandardCharsets.UTF_8);
    Map<String, byte[]> parts = Images.multipart("multipart/form-data; boundary=\"b\"", body);
    assertArrayEquals("{}".getBytes(StandardCharsets.UTF_8), parts.get("options"));
    assertArrayEquals("xy".getBytes(StandardCharsets.UTF_8), parts.get("image"));
    Fail f = assertThrows(Fail.class, () -> Images.multipart("application/json", body));
    assertEquals("images_9401", f.code);
    Fail broken =
        assertThrows(
            Fail.class,
            () ->
                Images.multipart(
                    "multipart/form-data; boundary=b",
                    "--b\r\nno blank line--b--".getBytes(StandardCharsets.UTF_8)));
    assertEquals(400, broken.status);
  }

  @Test
  void theRuntimesBinding() {
    try (DevRuntime dev =
            DevRuntime.builder().binding("media", DevBinding.of(Kind.IMAGES)).start();
        Env env = dev.env()) {
      ImagesBinding images = env.images("media");
      assertEquals(new ImageInfo("image/png", 33L, 8L, 4L), images.info(png(8, 4)));
      ImageInfo svg = images.info("<svg/>".getBytes(StandardCharsets.UTF_8));
      assertEquals("image/svg+xml", svg.format());
      assertNull(svg.width());
      ImageResult result =
          images.input(png(8, 4)).transform(Map.of("width", 2)).output("image/png");
      assertEquals("image/png", result.contentType());
      assertArrayEquals(png(8, 4), result.bytes());
      ImagesException conversion =
          assertThrows(ImagesException.class, () -> images.input(png(8, 4)).output("avif"));
      assertEquals(9432, conversion.imagesCode());
      assertTrue(conversion.getMessage().contains("needs opngw"), conversion.getMessage());
      ImagesException notImage =
          assertThrows(
              ImagesException.class, () -> images.info("nope".getBytes(StandardCharsets.UTF_8)));
      assertEquals(9412, notImage.imagesCode());
      assertEquals(
          404, dev.answer("POST", "/v1/images/media/resize", Map.of(), new byte[0]).status());
      assertEquals(405, dev.answer("GET", "/v1/images/media/info", Map.of(), new byte[0]).status());
      DevRuntime.Reply jpg =
          dev.answer(
              "POST",
              "/v1/images/media/transform",
              Map.of("content-type", "multipart/form-data; boundary=x"),
              ("--x\r\nContent-Disposition: form-data; name=\"options\"\r\n\r\n"
                      + "{\"output\":{\"format\":\"JPG\"}}\r\n--x\r\n"
                      + "Content-Disposition: form-data; name=\"image\"\r\n\r\n")
                  .getBytes(StandardCharsets.ISO_8859_1));
      assertEquals(415, jpg.status());
      assertEquals("images_9412", jpg.headers().get("x-opngw-error"));
    }
  }
}
