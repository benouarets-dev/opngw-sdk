package com.opngw.sdk.internal;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/** Text helpers of the bindings: percent-encoding, queries and HTTP dates. */
public final class Text {
  private static final DateTimeFormatter IMF_FIXDATE =
      DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
          .withZone(ZoneOffset.UTC);

  private Text() {}

  /** Whether {@code s} is valid UTF-16 (no lone surrogates), so it has a UTF-8 form. */
  public static boolean validUtf16(String s) {
    return StandardCharsets.UTF_8.newEncoder().canEncode(s);
  }

  /** The length of {@code s} in UTF-8. */
  public static int utf8Length(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  /**
   * Decodes {@code %XX} sequences (a {@code +} stays); invalid sequences stay as they are.
   *
   * @param strict {@code true}: {@code null} when the bytes are not UTF-8; {@code false}: invalid
   *     bytes become U+FFFD
   */
  public static String percentDecode(String s, boolean strict) {
    if (s.indexOf('%') < 0) {
      return s;
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
    byte[] raw = s.getBytes(StandardCharsets.UTF_8);
    for (int i = 0; i < raw.length; i++) {
      int hi = i + 2 < raw.length ? Character.digit(raw[i + 1], 16) : -1;
      int lo = i + 2 < raw.length ? Character.digit(raw[i + 2], 16) : -1;
      if (raw[i] == '%' && hi >= 0 && lo >= 0) {
        out.write(hi << 4 | lo);
        i += 2;
      } else {
        out.write(raw[i]);
      }
    }
    byte[] bytes = out.toByteArray();
    if (!strict) {
      return new String(bytes, StandardCharsets.UTF_8);
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /** A query string ({@code ?a=1&b=2}, "" for none) of the entries whose values are not null. */
  public static String query(Map<String, String> entries) {
    StringJoiner out = new StringJoiner("&", "?", "");
    out.setEmptyValue("");
    for (Map.Entry<String, String> e : entries.entrySet()) {
      if (e.getValue() != null) {
        out.add(Transport.segment(e.getKey()) + "=" + Transport.segment(e.getValue()));
      }
    }
    return out.toString();
  }

  /** An ordered map for {@link #query(Map)}: keys and values alternate. */
  public static Map<String, String> params(String... keysAndValues) {
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
      out.put(keysAndValues[i], keysAndValues[i + 1]);
    }
    return out;
  }

  /** An IMF-fixdate ({@code Fri, 04 Dec 2026 10:00:00 GMT}), to the second. */
  public static String httpDate(Instant at) {
    return IMF_FIXDATE.format(at);
  }

  /** Reads an HTTP date; {@code null} when absent or not one. */
  public static Instant parseHttpDate(String text) {
    if (text == null || text.isEmpty()) {
      return null;
    }
    try {
      return ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /** Reads an ISO 8601 instant ({@code 2026-12-04T10:00:00.123Z}); {@code null} otherwise. */
  public static Instant parseIso(String text) {
    if (text == null || text.isEmpty()) {
      return null;
    }
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  /** Cuts {@code s} to at most {@code max} chars without splitting a surrogate pair. */
  public static String cut(String s, int max) {
    if (s.length() <= max) {
      return s;
    }
    int end = max;
    if (Character.isHighSurrogate(s.charAt(end - 1))) {
      end--;
    }
    return s.substring(0, end);
  }
}
