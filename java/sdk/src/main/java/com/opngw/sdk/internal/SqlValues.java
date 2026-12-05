package com.opngw.sdk.internal;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * SQLite values on the wire (docs/contract.md, "SQLite") and their conversions to Java types.
 *
 * <p>Results hold {@code null}, {@code Long}, {@code Double}, {@code String} and {@code byte[]};
 * integers outside ±(2^53 − 1) arrive as decimal strings and convert exactly to {@code long} and
 * {@code BigInteger}.
 */
public final class SqlValues {
  private static final BigInteger MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);

  private SqlValues() {}

  /**
   * A bound value in its JSON form: {@code null}, booleans as 1/0, integers within 64 bits, finite
   * floats (always with a fraction, so SQLite stores a REAL), strings, {@code BigDecimal}s, bytes
   * as {@code {"blob": "<base64>"}}, instants and date-times as ISO 8601 text in UTC (local ones
   * count as UTC), dates as ISO 8601 dates.
   *
   * @throws IllegalArgumentException for other values
   */
  public static JsonValue encode(Object value) {
    return switch (value) {
      case null -> JsonNull.INSTANCE;
      case CharSequence s -> new JsonString(s.toString());
      case Boolean b -> JsonNumber.of(b ? 1 : 0);
      case Long n -> JsonNumber.of(n);
      case Integer n -> JsonNumber.of(n.longValue());
      case Short n -> JsonNumber.of(n.longValue());
      case Byte n -> JsonNumber.of(n.longValue());
      case BigInteger n -> {
        if (n.compareTo(MIN_LONG) < 0 || n.compareTo(MAX_LONG) > 0) {
          throw new IllegalArgumentException("integer " + n + " does not fit in 64 bits");
        }
        yield JsonNumber.of(n);
      }
      case Double n -> finite(n);
      case Float n -> finite(n.doubleValue());
      case BigDecimal n -> JsonNumber.of(n);
      case byte[] b -> blob(b);
      case ByteBuffer b -> {
        ByteBuffer copy = b.duplicate();
        byte[] data = new byte[copy.remaining()];
        copy.get(data);
        yield blob(data);
      }
      case Instant t -> new JsonString(t.toString());
      case OffsetDateTime t -> new JsonString(t.toInstant().toString());
      case ZonedDateTime t -> new JsonString(t.toInstant().toString());
      case LocalDateTime t -> new JsonString(t.toInstant(ZoneOffset.UTC).toString());
      case LocalDate t -> new JsonString(t.toString());
      default ->
          throw new IllegalArgumentException(
              "cannot bind a value of type " + value.getClass().getName());
    };
  }

  private static JsonValue finite(double d) {
    if (Double.isNaN(d) || Double.isInfinite(d)) {
      throw new IllegalArgumentException("cannot bind " + d);
    }
    return JsonNumber.of(d);
  }

  private static JsonValue blob(byte[] data) {
    return JsonObject.builder().put("blob", Base64.getEncoder().encodeToString(data)).build();
  }

  /**
   * A value of a result: JSON booleans become 1/0, {@code {"blob": …}} becomes bytes, integers
   * {@code Long} ({@code BigInteger} beyond 64 bits), other numbers {@code Double}.
   *
   * @throws IllegalArgumentException for anything else
   */
  public static Object decode(JsonValue value) {
    return switch (value) {
      case JsonNull n -> null;
      case JsonString s -> s.value();
      case JsonBoolean b -> b.value() ? 1L : 0L;
      case JsonNumber n -> {
        if (!n.isInteger()) {
          yield n.doubleValue();
        }
        try {
          yield Long.parseLong(n.text());
        } catch (NumberFormatException e) {
          yield new BigInteger(n.text());
        }
      }
      case JsonObject o when o.members().size() == 1 && o.getString("blob") != null -> {
        try {
          yield Base64.getDecoder().decode(o.getString("blob"));
        } catch (IllegalArgumentException e) {
          throw new IllegalArgumentException("a blob that is not base64", e);
        }
      }
      case JsonObject o ->
          throw new IllegalArgumentException("unexpected value in a SQLite result: " + o);
      case JsonArray a ->
          throw new IllegalArgumentException("unexpected value in a SQLite result: " + a);
    };
  }

  /**
   * An integer result as {@code Long}: {@code null} stays {@code null}, decimal strings are read
   * exactly, whole doubles convert.
   *
   * @throws IllegalArgumentException when it is no integer within 64 bits
   */
  public static Long toLong(Object value) {
    return switch (value) {
      case null -> null;
      case Long n -> n;
      case Integer n -> n.longValue();
      case BigInteger n -> {
        if (n.compareTo(MIN_LONG) < 0 || n.compareTo(MAX_LONG) > 0) {
          throw new IllegalArgumentException("integer " + n + " does not fit in 64 bits");
        }
        yield n.longValue();
      }
      case Double d -> {
        if (d != Math.rint(d) || Double.isInfinite(d) || Math.abs(d) >= 0x1p63) {
          throw new IllegalArgumentException("not an integer: " + d);
        }
        yield d.longValue();
      }
      case String s -> {
        try {
          yield Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("not an integer: \"" + s + "\"");
        }
      }
      default -> throw new IllegalArgumentException("not an integer: " + describe(value));
    };
  }

  /**
   * An integer result as {@code BigInteger}, exactly.
   *
   * @throws IllegalArgumentException when it is no integer
   */
  public static BigInteger toBigInteger(Object value) {
    return switch (value) {
      case null -> null;
      case BigInteger n -> n;
      case String s -> {
        try {
          yield new BigInteger(s.strip());
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("not an integer: \"" + s + "\"");
        }
      }
      default -> BigInteger.valueOf(toLong(value));
    };
  }

  /**
   * Converts a result value to {@code type}: {@code Object}, {@code String}, the integer types,
   * {@code BigInteger}, {@code BigDecimal}, {@code double}/{@code float}, {@code boolean} (an
   * integer, nonzero is true), {@code byte[]}, {@code java.time} instants and dates and {@code
   * UUID} (from text), enums (by name), {@link JsonValue} (a column of JSON text) and {@code
   * Optional} of any of them.
   *
   * @throws IllegalArgumentException when the value does not convert
   */
  public static Object convert(Object value, Type type) {
    if (type instanceof ParameterizedType p && p.getRawType() == Optional.class) {
      return Optional.ofNullable(convert(value, p.getActualTypeArguments()[0]));
    }
    Class<?> cls =
        type instanceof Class<?> c
            ? c
            : type instanceof ParameterizedType p ? (Class<?>) p.getRawType() : Object.class;
    if (cls == Optional.class) {
      return Optional.ofNullable(value);
    }
    if (value == null) {
      if (cls.isPrimitive()) {
        throw new IllegalArgumentException("NULL for a " + cls.getName());
      }
      return null;
    }
    if (cls == Object.class) {
      return value;
    }
    if (cls == long.class || cls == Long.class) {
      return toLong(value);
    }
    if (cls == int.class || cls == Integer.class) {
      long v = toLong(value);
      if (v != (int) v) {
        throw new IllegalArgumentException("integer " + v + " does not fit in 32 bits");
      }
      return (int) v;
    }
    if (cls == short.class || cls == Short.class) {
      long v = toLong(value);
      if (v != (short) v) {
        throw new IllegalArgumentException("integer " + v + " does not fit in 16 bits");
      }
      return (short) v;
    }
    if (cls == byte.class || cls == Byte.class) {
      long v = toLong(value);
      if (v != (byte) v) {
        throw new IllegalArgumentException("integer " + v + " does not fit in 8 bits");
      }
      return (byte) v;
    }
    if (cls == BigInteger.class) {
      return toBigInteger(value);
    }
    if (cls == boolean.class || cls == Boolean.class) {
      return toLong(value) != 0;
    }
    if (cls == double.class || cls == Double.class) {
      return toDouble(value);
    }
    if (cls == float.class || cls == Float.class) {
      return (float) toDouble(value);
    }
    if (cls == BigDecimal.class) {
      return switch (value) {
        case Long n -> BigDecimal.valueOf(n);
        case Double d -> BigDecimal.valueOf(d);
        case BigInteger n -> new BigDecimal(n);
        case String s -> decimal(s);
        default -> throw new IllegalArgumentException("not a number: " + describe(value));
      };
    }
    if (cls == String.class) {
      if (value instanceof byte[]) {
        throw new IllegalArgumentException("a blob is not text");
      }
      return value.toString();
    }
    if (cls == byte[].class) {
      return switch (value) {
        case byte[] b -> b;
        case String s -> s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        default -> throw new IllegalArgumentException("not a blob: " + describe(value));
      };
    }
    String text = value instanceof String s ? s : null;
    if (text == null) {
      throw new IllegalArgumentException(
          "cannot convert " + describe(value) + " to " + cls.getSimpleName());
    }
    try {
      if (cls == Instant.class) {
        return OffsetDateTime.parse(text.replace(' ', 'T')).toInstant();
      }
      if (cls == OffsetDateTime.class) {
        return OffsetDateTime.parse(text.replace(' ', 'T'));
      }
      if (cls == LocalDateTime.class) {
        return LocalDateTime.parse(text.replace(' ', 'T'));
      }
      if (cls == LocalDate.class) {
        return LocalDate.parse(text);
      }
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("not a " + cls.getSimpleName() + ": \"" + text + "\"", e);
    }
    if (cls == UUID.class) {
      return UUID.fromString(text);
    }
    if (cls.isEnum()) {
      for (Object constant : cls.getEnumConstants()) {
        if (((Enum<?>) constant).name().equals(text)) {
          return constant;
        }
      }
      throw new IllegalArgumentException("no constant " + text + " in " + cls.getSimpleName());
    }
    if (JsonValue.class.isAssignableFrom(cls)) {
      try {
        JsonValue parsed = Json.parse(text);
        if (!cls.isInstance(parsed)) {
          throw new IllegalArgumentException("the JSON is not a " + cls.getSimpleName());
        }
        return parsed;
      } catch (JsonException e) {
        throw new IllegalArgumentException("not JSON: " + e.getMessage(), e);
      }
    }
    throw new IllegalArgumentException("cannot convert a column to " + cls.getName());
  }

  private static double toDouble(Object value) {
    return switch (value) {
      case Double d -> d;
      case Long n -> n.doubleValue();
      case BigInteger n -> n.doubleValue();
      case String s -> decimal(s).doubleValue();
      default -> throw new IllegalArgumentException("not a number: " + describe(value));
    };
  }

  private static BigDecimal decimal(String s) {
    try {
      return new BigDecimal(s.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("not a number: \"" + s + "\"");
    }
  }

  private static String describe(Object value) {
    return value instanceof byte[] b ? "a blob of " + b.length + " bytes" : String.valueOf(value);
  }
}
