package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The values of Durable Object RPC and storage across languages (opngw ADR-0121 §4): JSON with
 * tagged values, a subset of structured clone every SDK can represent.
 *
 * <table>
 *   <caption>Java values and their wire form</caption>
 *   <tr><th>Java</th><th>wire</th></tr>
 *   <tr><td>{@code null}, {@code Boolean}, {@code String}</td><td>themselves</td></tr>
 *   <tr><td>{@code Integer}, {@code Long}, …</td><td>numbers; beyond ±(2^53 − 1) {@code
 *       {"$opngw": "bigint", "v": "<decimal>"}}</td></tr>
 *   <tr><td>{@code BigInteger}</td><td>{@code {"$opngw": "bigint", "v": "<decimal>"}}</td></tr>
 *   <tr><td>{@code Double}, {@code Float}, {@code BigDecimal}</td><td>numbers (no NaN or
 *       infinities)</td></tr>
 *   <tr><td>{@code byte[]}, {@code ByteBuffer}</td><td>{@code {"$opngw": "bytes", "v":
 *       "<base64>"}}</td></tr>
 *   <tr><td>{@code Instant}, {@code Date}, {@code OffsetDateTime}, {@code ZonedDateTime}</td>
 *       <td>{@code {"$opngw": "date", "v": <unix ms>}}</td></tr>
 *   <tr><td>{@link Undefined#INSTANCE}</td><td>{@code {"$opngw": "undefined"}}</td></tr>
 *   <tr><td>maps with string keys / other maps</td><td>objects / {@code {"$opngw": "map", "v":
 *       [[k, v], …]}}</td></tr>
 *   <tr><td>{@code Set}</td><td>{@code {"$opngw": "set", "v": […]}}</td></tr>
 *   <tr><td>other collections, arrays</td><td>arrays</td></tr>
 *   <tr><td>a {@code Throwable}</td><td>{@code {"$opngw": "error", "name", "message"}} ({@link
 *       ObjectException} keeps its name, others send their class's simple name)</td></tr>
 *   <tr><td>records, enums, {@code Optional}</td><td>objects of their components, the
 *       constant's name, the value or {@code null}</td></tr>
 *   <tr><td>a {@link JsonValue}</td><td>as it is (already tagged JSON)</td></tr>
 * </table>
 *
 * <p>An object with a {@code $opngw} key travels as {@code {"$opngw": "object", "v": {…}}}. Other
 * values fail with {@link UnsupportedException} (code {@code unsupported_value}).
 */
public final class RpcValues {
  private static final String TAG = "$opngw";
  private static final long MAX_SAFE = (1L << 53) - 1;
  private static final int MAX_DEPTH = 256;

  private RpcValues() {}

  /**
   * The tagged JSON of a value.
   *
   * @throws UnsupportedException for a value §4 cannot carry
   */
  public static JsonValue encode(Object value) {
    return encode(value, 0, null);
  }

  /** {@link #encode(Object)} with the binding the errors name. */
  static JsonValue encode(Object value, String binding) {
    return encode(value, 0, binding);
  }

  /**
   * Reads tagged JSON back into a value: {@code null}, {@code Boolean}, {@code String}, {@code
   * Long} (integers within 64 bits), {@code Double} (other numbers), {@code BigInteger} (bigint),
   * {@code byte[]} (bytes), {@code Instant} (date), {@link Undefined#INSTANCE}, {@code List},
   * {@code Map} (objects with string keys and maps with any keys, in their order), {@code Set} and
   * {@link ObjectException} (error).
   *
   * @throws UnsupportedException for a tag this SDK does not know or a malformed one
   */
  public static Object decode(JsonValue wire) {
    return decode(wire, 0);
  }

  /**
   * Reads tagged JSON as {@code type}: the decoded value when it is one already ({@code byte[]},
   * {@code BigInteger}, {@code Instant}, {@code Map}, …), else the plain JSON form converted by
   * {@link Json#to(JsonValue, Class)} (bigints as numbers, dates as ISO text, bytes as base64 text,
   * maps with other keys as {@code [key, value]} pairs, sets as arrays, errors as {@code {"name",
   * "message"}}, undefined as {@code null}).
   *
   * @throws UnsupportedException for a tag this SDK does not know or a malformed one
   * @throws com.opngw.sdk.json.JsonException when the value does not fit the type
   */
  public static <T> T decode(JsonValue wire, Class<T> type) {
    Object value = decode(wire);
    if (type == Object.class || (value != null && type.isInstance(value))) {
      return type.cast(value);
    }
    return Json.to(plain(wire, 0), type);
  }

  /**
   * Reads tagged JSON as a generic {@code type} such as {@code List<Order>} or a method's parameter
   * type: a {@code Class} as {@link #decode(JsonValue, Class)}, otherwise the plain JSON form
   * converted by {@link Json#to(JsonValue, Type)}.
   *
   * @throws UnsupportedException for a tag this SDK does not know or a malformed one
   * @throws com.opngw.sdk.json.JsonException when the value does not fit the type
   */
  public static Object decode(JsonValue wire, Type type) {
    if (type instanceof Class<?> c) {
      return decode(wire, c);
    }
    decode(wire);
    return Json.to(plain(wire, 0), type);
  }

  // --- encoding --------------------------------------------------------------------------------

  private static UnsupportedException unsupported(String message, String binding) {
    return new UnsupportedException(
        "unsupported_value", message + " (opngw ADR-0121 §4)", 0, binding);
  }

  private static JsonObject tag(String tag, JsonValue v) {
    return JsonObject.builder().put(TAG, tag).put("v", v).build();
  }

  private static JsonValue integer(BigInteger n) {
    if (n.bitLength() < 63 && Math.abs(n.longValue()) <= MAX_SAFE) {
      return JsonNumber.of(n.longValue());
    }
    return tag("bigint", new JsonString(n.toString()));
  }

  private static JsonValue error(String name, String message) {
    return JsonObject.builder()
        .put(TAG, "error")
        .put("name", name == null || name.isEmpty() ? "Error" : name)
        .put("message", message == null ? "" : message)
        .build();
  }

  private static JsonValue encode(Object value, int depth, String binding) {
    if (depth > MAX_DEPTH) {
      throw unsupported("the value nests deeper than " + MAX_DEPTH + " levels", binding);
    }
    return switch (value) {
      case null -> JsonNull.INSTANCE;
      case JsonValue v -> v;
      case Undefined u -> JsonObject.builder().put(TAG, "undefined").build();
      case Boolean b -> JsonBoolean.of(b);
      case CharSequence s -> new JsonString(s.toString());
      case Character c -> new JsonString(c.toString());
      case BigInteger n -> tag("bigint", new JsonString(n.toString()));
      case Long n -> integer(BigInteger.valueOf(n));
      case Integer n -> JsonNumber.of(n.longValue());
      case Short n -> JsonNumber.of(n.longValue());
      case Byte n -> JsonNumber.of(n.longValue());
      case Double n -> finite(n, binding);
      case Float n -> {
        if (n.isNaN() || n.isInfinite()) {
          throw unsupported("NaN and infinities have no JSON form", binding);
        }
        yield JsonNumber.of(n.floatValue());
      }
      case BigDecimal n -> JsonNumber.of(n);
      case byte[] b -> tag("bytes", new JsonString(Base64.getEncoder().encodeToString(b)));
      case ByteBuffer b -> {
        ByteBuffer copy = b.duplicate();
        byte[] data = new byte[copy.remaining()];
        copy.get(data);
        yield tag("bytes", new JsonString(Base64.getEncoder().encodeToString(data)));
      }
      case Instant t -> date(t);
      case Date t -> date(t.toInstant());
      case OffsetDateTime t -> date(t.toInstant());
      case ZonedDateTime t -> date(t.toInstant());
      case ObjectException e -> error(e.name(), e.message());
      case Throwable e -> error(e.getClass().getSimpleName(), e.getMessage());
      case Optional<?> o -> o.isPresent() ? encode(o.get(), depth + 1, binding) : JsonNull.INSTANCE;
      case Enum<?> e -> new JsonString(e.name());
      case Map<?, ?> m -> map(m, depth, binding);
      case Set<?> s -> tag("set", array(s, depth, binding));
      case Collection<?> c -> array(c, depth, binding);
      case Record r -> record(r, depth, binding);
      default -> {
        if (value.getClass().isArray()) {
          int n = Array.getLength(value);
          List<Object> items = new ArrayList<>(n);
          for (int i = 0; i < n; i++) {
            items.add(Array.get(value, i));
          }
          yield array(items, depth, binding);
        }
        throw unsupported(
            "a value of type " + value.getClass().getName() + " cannot be sent", binding);
      }
    };
  }

  private static JsonValue finite(double n, String binding) {
    if (Double.isNaN(n) || Double.isInfinite(n)) {
      throw unsupported("NaN and infinities have no JSON form", binding);
    }
    return JsonNumber.of(n);
  }

  private static JsonValue date(Instant t) {
    return tag("date", JsonNumber.of(t.toEpochMilli()));
  }

  private static JsonArray array(Collection<?> items, int depth, String binding) {
    List<JsonValue> out = new ArrayList<>(items.size());
    for (Object item : items) {
      out.add(encode(item, depth + 1, binding));
    }
    return new JsonArray(out);
  }

  private static JsonValue map(Map<?, ?> m, int depth, String binding) {
    boolean strings = true;
    for (Object k : m.keySet()) {
      if (!(k instanceof String)) {
        strings = false;
        break;
      }
    }
    if (strings) {
      Map<String, JsonValue> out = new LinkedHashMap<>();
      for (Map.Entry<?, ?> e : m.entrySet()) {
        out.put((String) e.getKey(), encode(e.getValue(), depth + 1, binding));
      }
      JsonObject object = new JsonObject(out);
      return out.containsKey(TAG) ? tag("object", object) : object;
    }
    List<JsonValue> entries = new ArrayList<>(m.size());
    for (Map.Entry<?, ?> e : m.entrySet()) {
      entries.add(
          JsonArray.of(
              encode(e.getKey(), depth + 1, binding), encode(e.getValue(), depth + 1, binding)));
    }
    return tag("map", new JsonArray(entries));
  }

  private static JsonValue record(Record r, int depth, String binding) {
    Map<String, Object> fields = new LinkedHashMap<>();
    for (RecordComponent c : r.getClass().getRecordComponents()) {
      try {
        c.getAccessor().trySetAccessible();
        fields.put(c.getName(), c.getAccessor().invoke(r));
      } catch (IllegalAccessException | InvocationTargetException | RuntimeException e) {
        throw unsupported(
            "the record " + r.getClass().getName() + " cannot be read: " + e.getMessage(), binding);
      }
    }
    return map(fields, depth, binding);
  }

  // --- decoding --------------------------------------------------------------------------------

  private static Object decode(JsonValue wire, int depth) {
    if (depth > MAX_DEPTH + 2) {
      throw unsupported("the value nests deeper than " + MAX_DEPTH + " levels", null);
    }
    if (wire == null) {
      return null;
    }
    if (wire instanceof JsonArray a) {
      List<Object> out = new ArrayList<>(a.size());
      for (JsonValue v : a.elements()) {
        out.add(decode(v, depth + 1));
      }
      return out;
    }
    if (!(wire instanceof JsonObject o)) {
      return Json.toJava(wire);
    }
    if (!o.has(TAG)) {
      Map<String, Object> out = new LinkedHashMap<>();
      o.members().forEach((k, v) -> out.put(k, decode(v, depth + 1)));
      return out;
    }
    String tag = o.get(TAG) instanceof JsonString s ? s.value() : Json.write(o.get(TAG));
    JsonValue v = o.get("v");
    switch (tag) {
      case "bigint" -> {
        if (v instanceof JsonString s) {
          try {
            return new BigInteger(s.value());
          } catch (NumberFormatException e) {
            // below
          }
        }
        throw unsupported("bigint " + v, null);
      }
      case "bytes" -> {
        if (v instanceof JsonString s) {
          try {
            return Base64.getDecoder().decode(s.value());
          } catch (IllegalArgumentException e) {
            // below
          }
        }
        throw unsupported("bytes without base64 text", null);
      }
      case "date" -> {
        if (v instanceof JsonNumber n) {
          try {
            BigDecimal ms = n.bigDecimalValue();
            BigDecimal nanos = ms.multiply(BigDecimal.valueOf(1_000_000L));
            BigDecimal[] parts =
                nanos
                    .setScale(0, RoundingMode.FLOOR)
                    .divideAndRemainder(BigDecimal.valueOf(1_000_000_000L));
            long seconds = parts[0].longValueExact();
            long rest = parts[1].longValueExact();
            if (rest < 0) {
              seconds -= 1;
              rest += 1_000_000_000L;
            }
            return Instant.ofEpochSecond(seconds, rest);
          } catch (ArithmeticException | JsonException | java.time.DateTimeException e) {
            // below
          }
        }
        throw unsupported("date without a number", null);
      }
      case "undefined" -> {
        return Undefined.INSTANCE;
      }
      case "map" -> {
        if (!(v instanceof JsonArray pairs)) {
          throw unsupported("map without entries", null);
        }
        Map<Object, Object> out = new LinkedHashMap<>();
        for (JsonValue pair : pairs.elements()) {
          if (!(pair instanceof JsonArray p) || p.size() != 2) {
            throw unsupported("a map entry is not a pair", null);
          }
          out.put(decode(p.get(0), depth + 1), decode(p.get(1), depth + 1));
        }
        return out;
      }
      case "set" -> {
        if (!(v instanceof JsonArray items)) {
          throw unsupported("set without items", null);
        }
        Set<Object> out = new LinkedHashSet<>();
        for (JsonValue item : items.elements()) {
          out.add(decode(item, depth + 1));
        }
        return out;
      }
      case "error" -> {
        String name = o.get("name") instanceof JsonString s ? s.value() : "Error";
        String message = o.get("message") instanceof JsonString s ? s.value() : "";
        return new ObjectException(name, message);
      }
      case "object" -> {
        if (!(v instanceof JsonObject inner)) {
          throw unsupported("object tag without an object", null);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        inner.members().forEach((k, x) -> out.put(k, decode(x, depth + 1)));
        return out;
      }
      default -> throw unsupported("unknown tag " + tag, null);
    }
  }

  /** Tagged JSON as plain JSON, for conversions to types of the application. */
  private static JsonValue plain(JsonValue wire, int depth) {
    if (depth > MAX_DEPTH + 2) {
      throw unsupported("the value nests deeper than " + MAX_DEPTH + " levels", null);
    }
    if (wire instanceof JsonArray a) {
      List<JsonValue> out = new ArrayList<>(a.size());
      for (JsonValue v : a.elements()) {
        out.add(plain(v, depth + 1));
      }
      return new JsonArray(out);
    }
    if (!(wire instanceof JsonObject o)) {
      return wire == null ? JsonNull.INSTANCE : wire;
    }
    if (!o.has(TAG)) {
      Map<String, JsonValue> out = new LinkedHashMap<>();
      o.members().forEach((k, v) -> out.put(k, plain(v, depth + 1)));
      return new JsonObject(out);
    }
    String tag = o.get(TAG) instanceof JsonString s ? s.value() : "";
    JsonValue v = o.get("v");
    return switch (tag) {
      case "bigint" -> {
        Object n = decode(o);
        yield JsonNumber.of((BigInteger) n);
      }
      case "bytes" -> v == null ? JsonNull.INSTANCE : v;
      case "date" -> new JsonString(((Instant) decode(o)).toString());
      case "undefined" -> JsonNull.INSTANCE;
      case "map" -> {
        if (!(v instanceof JsonArray pairs)) {
          throw unsupported("map without entries", null);
        }
        Map<String, JsonValue> object = new LinkedHashMap<>();
        List<JsonValue> list = new ArrayList<>();
        boolean strings = true;
        for (JsonValue pair : pairs.elements()) {
          if (!(pair instanceof JsonArray p) || p.size() != 2) {
            throw unsupported("a map entry is not a pair", null);
          }
          JsonValue key = plain(p.get(0), depth + 1);
          JsonValue value = plain(p.get(1), depth + 1);
          list.add(JsonArray.of(key, value));
          if (key instanceof JsonString s) {
            object.put(s.value(), value);
          } else {
            strings = false;
          }
        }
        yield strings ? new JsonObject(object) : new JsonArray(list);
      }
      case "set" -> {
        if (!(v instanceof JsonArray items)) {
          throw unsupported("set without items", null);
        }
        yield plain(items, depth + 1);
      }
      case "error" ->
          JsonObject.builder()
              .put("name", o.get("name") instanceof JsonString s ? s.value() : "Error")
              .put("message", o.get("message") instanceof JsonString s ? s.value() : "")
              .build();
      case "object" -> {
        if (!(v instanceof JsonObject inner)) {
          throw unsupported("object tag without an object", null);
        }
        Map<String, JsonValue> out = new LinkedHashMap<>();
        inner.members().forEach((k, x) -> out.put(k, plain(x, depth + 1)));
        yield new JsonObject(out);
      }
      default -> throw unsupported("unknown tag " + tag, null);
    };
  }
}
