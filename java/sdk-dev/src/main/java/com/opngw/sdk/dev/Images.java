package com.opngw.sdk.dev;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The dev runtime's images binding, low fidelity like wrangler dev (opngw ADR-0131 §2): info reads
 * format and dimensions from PNG, JPEG, GIF and WebP headers (SVG: the format only); transform
 * passes the input through in its own format and refuses a conversion with 9432.
 */
final class Images {
  private Images() {}

  private static final Map<String, String> MIME =
      Map.of(
          "avif", "image/avif",
          "webp", "image/webp",
          "jpeg", "image/jpeg",
          "jpg", "image/jpeg",
          "png", "image/png",
          "gif", "image/gif");

  private static final String SVG = "image/svg+xml";
  private static final Pattern BOUNDARY = Pattern.compile("boundary=\"?([^\";]+)\"?");
  private static final Pattern NAME = Pattern.compile("name=\"([^\"]*)\"");

  /** An image's format and dimensions (0 × 0 for SVG). */
  record Sniffed(String format, long width, long height) {}

  static Fail fail(int status, int code, String message) {
    return new Fail(status, "images_" + code, message);
  }

  private static int u8(byte[] b, int i) {
    return b[i] & 0xff;
  }

  private static long be(byte[] b, int from, int n) {
    long v = 0;
    for (int i = 0; i < n; i++) {
      v = (v << 8) | u8(b, from + i);
    }
    return v;
  }

  private static long le(byte[] b, int from, int n) {
    long v = 0;
    for (int i = n - 1; i >= 0; i--) {
      v = (v << 8) | u8(b, from + i);
    }
    return v;
  }

  private static boolean starts(byte[] b, int at, String ascii) {
    byte[] want = ascii.getBytes(StandardCharsets.ISO_8859_1);
    return b.length >= at + want.length
        && Arrays.equals(b, at, at + want.length, want, 0, want.length);
  }

  /** Format, width and height from an image's header; {@code null} for no image. */
  static Sniffed sniffImage(byte[] b) {
    if (b.length >= 24 && starts(b, 0, "\u0089PNG")) {
      return new Sniffed("image/png", be(b, 16, 4), be(b, 20, 4));
    }
    if (b.length >= 10 && (starts(b, 0, "GIF87a") || starts(b, 0, "GIF89a"))) {
      return new Sniffed("image/gif", le(b, 6, 2), le(b, 8, 2));
    }
    if (b.length >= 30 && starts(b, 0, "RIFF") && starts(b, 8, "WEBP")) {
      if (starts(b, 12, "VP8 ")) {
        return new Sniffed("image/webp", le(b, 26, 2) & 0x3fff, le(b, 28, 2) & 0x3fff);
      }
      if (starts(b, 12, "VP8L")) {
        long w = 1 + (((u8(b, 22) & 0x3f) << 8) | u8(b, 21));
        long h = 1 + (((u8(b, 24) & 0x0f) << 10) | (u8(b, 23) << 2) | ((u8(b, 22) & 0xc0) >> 6));
        return new Sniffed("image/webp", w, h);
      }
      if (starts(b, 12, "VP8X")) {
        return new Sniffed("image/webp", 1 + le(b, 24, 3), 1 + le(b, 27, 3));
      }
      return null;
    }
    if (b.length >= 4 && u8(b, 0) == 0xff && u8(b, 1) == 0xd8) {
      int i = 2;
      while (i + 9 <= b.length) {
        if (u8(b, i) != 0xff) {
          return null;
        }
        int marker = u8(b, i + 1);
        if (marker == 0xff) {
          i += 1;
        } else if (marker == 0x01 || (marker >= 0xd0 && marker <= 0xd9)) {
          i += 2;
        } else if (marker >= 0xc0
            && marker <= 0xcf
            && marker != 0xc4
            && marker != 0xc8
            && marker != 0xcc) {
          return new Sniffed("image/jpeg", be(b, i + 7, 2), be(b, i + 5, 2));
        } else {
          i += 2 + (int) be(b, i + 2, 2);
        }
      }
      return null;
    }
    String text =
        new String(b, 0, Math.min(b.length, 1024), StandardCharsets.UTF_8)
            .replaceFirst("^﻿", "")
            .stripLeading();
    if ((text.startsWith("<?xml") || text.startsWith("<svg") || text.startsWith("<!--"))
        && text.contains("<svg")) {
      return new Sniffed(SVG, 0, 0);
    }
    return null;
  }

  private static Sniffed sniffOrFail(byte[] b) {
    Sniffed image = sniffImage(b);
    if (image == null) {
      throw fail(415, 9412, "the input is not a supported image");
    }
    return image;
  }

  private static int indexOf(byte[] data, byte[] needle, int from) {
    outer:
    for (int i = Math.max(from, 0); i <= data.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (data[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  /** The parts of a multipart/form-data body by name. */
  static Map<String, byte[]> multipart(String contentType, byte[] body) {
    Matcher m = BOUNDARY.matcher(contentType);
    if (!contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data") || !m.find()) {
      throw fail(400, 9401, "the request is not multipart/form-data");
    }
    byte[] delimiter = ("--" + m.group(1)).getBytes(StandardCharsets.UTF_8);
    Map<String, byte[]> parts = new LinkedHashMap<>();
    int at = indexOf(body, delimiter, 0);
    if (at < 0) {
      return parts;
    }
    at += delimiter.length;
    while (true) {
      int next = indexOf(body, delimiter, at);
      int end = next < 0 ? body.length : next;
      byte[] chunk = Arrays.copyOfRange(body, at, end);
      if (starts(chunk, 0, "--")) {
        break;
      }
      int from = starts(chunk, 0, "\r\n") ? 2 : 0;
      int sep = indexOf(chunk, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), from);
      if (sep < 0) {
        throw fail(400, 9401, "the multipart body is not valid");
      }
      String head = new String(chunk, from, sep - from, StandardCharsets.UTF_8);
      int dataEnd = chunk.length;
      if (dataEnd - (sep + 4) >= 2 && chunk[dataEnd - 2] == '\r' && chunk[dataEnd - 1] == '\n') {
        dataEnd -= 2;
      }
      Matcher name = NAME.matcher(head);
      if (name.find()) {
        parts.put(name.group(1), Arrays.copyOfRange(chunk, sep + 4, dataEnd));
      }
      if (next < 0) {
        break;
      }
      at = next + delimiter.length;
    }
    return parts;
  }

  /** {@code info} and {@code transform} of {@code POST /v1/images/{name}/…}. */
  static DevRuntime.Reply serve(String tail, Map<String, String> headers, byte[] body) {
    if (tail.equals("info")) {
      Sniffed image = sniffOrFail(body);
      JsonObject.Builder info = JsonObject.builder().put("format", image.format());
      if (!image.format().equals(SVG)) {
        info.put("fileSize", body.length).put("width", image.width()).put("height", image.height());
      }
      Map<String, String> h = new HashMap<>();
      h.put("content-type", "application/json");
      return new DevRuntime.Reply(200, h, Json.writeBytes(info.build()));
    }
    Map<String, byte[]> parts = multipart(headers.getOrDefault("content-type", ""), body);
    JsonValue options;
    try {
      options = Json.parse(parts.getOrDefault("options", new byte[0]));
    } catch (JsonException e) {
      throw fail(400, 9401, "the options part is not valid JSON");
    }
    byte[] data = parts.get("image");
    if (data == null) {
      throw fail(400, 9401, "the image part is missing");
    }
    Sniffed image = sniffOrFail(data);
    JsonValue output = options instanceof JsonObject o ? o.get("output") : null;
    String wanted =
        output instanceof JsonObject out && out.get("format") instanceof JsonString f
            ? f.value().toLowerCase(Locale.ROOT)
            : "";
    wanted = MIME.getOrDefault(wanted, wanted);
    if (!image.format().equals(SVG) && !image.format().equals(wanted)) {
      throw fail(
          415,
          9432,
          "format conversion ("
              + image.format()
              + " to "
              + (wanted.isEmpty() ? "none" : wanted)
              + ") needs opngw (the dev runtime is low fidelity)");
    }
    Map<String, String> h = new LinkedHashMap<>();
    h.put("content-type", image.format());
    if (!image.format().equals(SVG)) {
      h.put("x-opngw-images-width", Long.toString(image.width()));
      h.put("x-opngw-images-height", Long.toString(image.height()));
    }
    return new DevRuntime.Reply(200, h, data);
  }
}
