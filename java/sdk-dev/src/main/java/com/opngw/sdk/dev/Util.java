package com.opngw.sdk.dev;

import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Helpers of the dev runtime. */
final class Util {
  /** The largest integer JSON numbers carry exactly in JavaScript (2^53 − 1). */
  static final long MAX_SAFE = (1L << 53) - 1;

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final DateTimeFormatter HTTP_DATE =
      DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
          .withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter ISO =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
          .withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter RFC850 =
      DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss 'GMT'", Locale.US);
  private static final DateTimeFormatter ANSI_C =
      DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", Locale.US);

  private Util() {}

  static String hex(int bytes) {
    byte[] b = new byte[bytes];
    RANDOM.nextBytes(b);
    return HexFormat.of().formatHex(b);
  }

  /** A random id of 32 hex digits (leases, versions). */
  static String randomId() {
    return hex(16);
  }

  /** A random UUID (message ids). */
  static String uuid4() {
    byte[] b = new byte[16];
    RANDOM.nextBytes(b);
    b[6] = (byte) ((b[6] & 0x0f) | 0x40);
    b[8] = (byte) ((b[8] & 0x3f) | 0x80);
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, 8)
        + "-"
        + h.substring(8, 12)
        + "-"
        + h.substring(12, 16)
        + "-"
        + h.substring(16, 20)
        + "-"
        + h.substring(20);
  }

  /** The entity tag of a body: the first 16 bytes of its SHA-256, in hex. */
  static String etag(byte[] body) {
    try {
      byte[] sum = MessageDigest.getInstance("SHA-256").digest(body);
      return HexFormat.of().formatHex(sum, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** An integer as JSON: a number within ±(2^53 − 1), else its decimal string. */
  static JsonValue exact(long v) {
    return v > MAX_SAFE || v < -MAX_SAFE ? new JsonString(Long.toString(v)) : JsonNumber.of(v);
  }

  static String httpDate(long ms) {
    return HTTP_DATE.format(Instant.ofEpochMilli(ms));
  }

  static String iso(long ms) {
    return ISO.format(Instant.ofEpochMilli(ms));
  }

  /** Seconds of an HTTP date (IMF-fixdate, RFC 850 or asctime) that ends in GMT. */
  static long httpSeconds(String value, String name) {
    String v = value.trim();
    if (v.endsWith("GMT")) {
      try {
        return ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond();
      } catch (DateTimeParseException e) {
        // the next form
      }
      try {
        return LocalDateTime.parse(v, RFC850).toEpochSecond(ZoneOffset.UTC);
      } catch (DateTimeParseException e) {
        // the next form
      }
      try {
        return LocalDateTime.parse(v.substring(0, v.length() - 3).trim(), ANSI_C)
            .toEpochSecond(ZoneOffset.UTC);
      } catch (DateTimeParseException e) {
        // not a date
      }
    }
    throw Fail.invalid(name + " is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)");
  }

  /**
   * Percent-decodes a path segment as UTF-8 ({@code +} stays); {@code null} when it is not valid.
   */
  static String pathUnescape(String text) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '%') {
        if (i + 2 >= text.length()) {
          return null;
        }
        int hi = Character.digit(text.charAt(i + 1), 16);
        int lo = Character.digit(text.charAt(i + 2), 16);
        if (hi < 0 || lo < 0) {
          return null;
        }
        out.write(hi * 16 + lo);
        i += 2;
      } else {
        byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
        if (Character.isHighSurrogate(c) && i + 1 < text.length()) {
          b = text.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
          i++;
        }
        out.write(b, 0, b.length);
      }
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(out.toByteArray()))
          .toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /** The parameters of a query ({@code +} is a space); the first value of a name counts. */
  static Map<String, String> query(String raw) {
    Map<String, String> out = new LinkedHashMap<>();
    if (raw == null || raw.isEmpty()) {
      return out;
    }
    for (String pair : raw.split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String k = eq < 0 ? pair : pair.substring(0, eq);
      String v = eq < 0 ? "" : pair.substring(eq + 1);
      String key = pathUnescape(k.replace('+', ' '));
      String value = pathUnescape(v.replace('+', ' '));
      if (key != null && value != null) {
        out.putIfAbsent(key, value);
      }
    }
    return out;
  }

  /** Percent-encodes everything but unreserved characters (Python's quote with safe=''). */
  static String quote(String text) {
    StringBuilder b = new StringBuilder();
    for (byte x : text.getBytes(StandardCharsets.UTF_8)) {
      int c = x & 0xff;
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '.'
          || c == '_'
          || c == '~') {
        b.append((char) c);
      } else {
        b.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)));
        b.append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
      }
    }
    return b.toString();
  }

  /** Opens a SQLite database: a file (made with its directory) or {@code null} for memory. */
  static Connection open(String file) {
    boolean memory = file == null || file.isEmpty() || file.equals(":memory:");
    try {
      String url = "jdbc:sqlite::memory:";
      if (!memory) {
        Path parent = Path.of(file).toAbsolutePath().getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        url = "jdbc:sqlite:" + file;
      }
      Connection c = new org.sqlite.JDBC().connect(url, new Properties());
      try (Statement s = c.createStatement()) {
        s.execute("PRAGMA foreign_keys = ON");
        if (!memory) {
          s.execute("PRAGMA busy_timeout = 5000");
          s.execute("PRAGMA journal_mode = WAL");
        }
      }
      return c;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (SQLException e) {
      throw new IllegalStateException("dev: open " + (memory ? ":memory:" : file) + ": " + e, e);
    }
  }

  /** A single integer of a query (or {@code null}). */
  static Long scalar(Connection c, String sql) throws SQLException {
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      if (!rs.next()) {
        return null;
      }
      long v = rs.getLong(1);
      return rs.wasNull() ? null : v;
    }
  }
}
