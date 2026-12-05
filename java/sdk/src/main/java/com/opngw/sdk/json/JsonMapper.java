package com.opngw.sdk.json;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Conversions between JSON trees and Java values (see {@link Json}). */
final class JsonMapper {
  private JsonMapper() {}

  // --- Java → JSON -----------------------------------------------------------------------------

  static JsonValue from(Object value, int depth) {
    if (depth > Json.MAX_DEPTH) {
      throw new JsonException("nested deeper than " + Json.MAX_DEPTH + " (a cycle?)");
    }
    return switch (value) {
      case null -> JsonNull.INSTANCE;
      case JsonValue v -> v;
      case CharSequence s -> new JsonString(s.toString());
      case Character c -> new JsonString(c.toString());
      case Boolean b -> JsonBoolean.of(b);
      case Long n -> JsonNumber.of(n);
      case Integer n -> JsonNumber.of(n.longValue());
      case Short n -> JsonNumber.of(n.longValue());
      case Byte n -> JsonNumber.of(n.longValue());
      case Double n -> JsonNumber.of(n.doubleValue());
      case Float n -> JsonNumber.of(n.floatValue());
      case BigInteger n -> JsonNumber.of(n);
      case BigDecimal n -> JsonNumber.of(n);
      case Number n -> new JsonNumber(new BigDecimal(n.toString()).toString());
      case Enum<?> e -> new JsonString(e.name());
      case Optional<?> o -> o.isPresent() ? from(o.get(), depth + 1) : JsonNull.INSTANCE;
      case Instant t -> new JsonString(t.toString());
      case LocalDate t -> new JsonString(t.toString());
      case LocalDateTime t -> new JsonString(t.toString());
      case LocalTime t -> new JsonString(t.toString());
      case OffsetDateTime t -> new JsonString(t.toString());
      case ZonedDateTime t -> new JsonString(t.toOffsetDateTime().toString());
      case UUID u -> new JsonString(u.toString());
      case Map<?, ?> m -> {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
          members.put(String.valueOf(e.getKey()), from(e.getValue(), depth + 1));
        }
        yield new JsonObject(members);
      }
      case Iterable<?> it -> {
        List<JsonValue> elements = new ArrayList<>();
        for (Object v : it) {
          elements.add(from(v, depth + 1));
        }
        yield new JsonArray(elements);
      }
      case byte[] b ->
          throw new JsonException("bytes have no JSON form; encode them (base64) first");
      case Record r -> fromRecord(r, depth);
      default -> {
        if (value.getClass().isArray()) {
          int n = Array.getLength(value);
          List<JsonValue> elements = new ArrayList<>(n);
          for (int k = 0; k < n; k++) {
            elements.add(from(Array.get(value, k), depth + 1));
          }
          yield new JsonArray(elements);
        }
        throw new JsonException("no JSON form for " + value.getClass().getName());
      }
    };
  }

  private static JsonValue fromRecord(Record r, int depth) {
    Map<String, JsonValue> members = new LinkedHashMap<>();
    for (RecordComponent c : r.getClass().getRecordComponents()) {
      var accessor = c.getAccessor();
      accessor.trySetAccessible();
      Object v;
      try {
        v = accessor.invoke(r);
      } catch (IllegalAccessException | InvocationTargetException e) {
        throw new JsonException("cannot read " + r.getClass().getName() + "." + c.getName(), e);
      }
      members.put(c.getName(), from(v, depth + 1));
    }
    return new JsonObject(members);
  }

  // --- JSON → Java -----------------------------------------------------------------------------

  static Object toJava(JsonValue value) {
    return switch (value) {
      case JsonNull n -> null;
      case JsonBoolean b -> b.value();
      case JsonString s -> s.value();
      case JsonNumber n -> plainNumber(n);
      case JsonArray a -> {
        List<Object> out = new ArrayList<>(a.size());
        for (JsonValue v : a.elements()) {
          out.add(toJava(v));
        }
        yield out;
      }
      case JsonObject o -> {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonValue> e : o.members().entrySet()) {
          out.put(e.getKey(), toJava(e.getValue()));
        }
        yield out;
      }
    };
  }

  private static Object plainNumber(JsonNumber n) {
    if (!n.isInteger()) {
      return n.doubleValue();
    }
    try {
      return Long.parseLong(n.text());
    } catch (NumberFormatException e) {
      return new BigInteger(n.text());
    }
  }

  static Object to(JsonValue value, Type type, String path, int depth) {
    if (depth > Json.MAX_DEPTH) {
      throw new JsonException(path + ": nested deeper than " + Json.MAX_DEPTH);
    }
    if (value == null) {
      value = JsonNull.INSTANCE;
    }
    if (type instanceof WildcardType w) {
      Type[] upper = w.getUpperBounds();
      return to(value, upper.length > 0 ? upper[0] : Object.class, path, depth);
    }
    if (type instanceof ParameterizedType p) {
      return parameterized(value, p, path, depth);
    }
    if (type instanceof GenericArrayType g) {
      return array(
          value, g.getGenericComponentType(), raw(g.getGenericComponentType()), path, depth);
    }
    if (!(type instanceof Class<?> cls)) {
      return toJava(value); // a type variable: the plain form
    }
    if (JsonValue.class.isAssignableFrom(cls)) {
      if (!cls.isInstance(value)) {
        throw mismatch(path, cls.getSimpleName(), value);
      }
      return value;
    }
    if (cls == Object.class) {
      return toJava(value);
    }
    if (value.isNull()) {
      if (cls.isPrimitive()) {
        throw mismatch(path, cls.getName(), value);
      }
      return cls == Optional.class ? Optional.empty() : null;
    }
    try {
      return scalar(value, cls, path, depth);
    } catch (JsonException e) {
      if (e.getMessage().startsWith(path)) {
        throw e;
      }
      throw new JsonException(path + ": " + e.getMessage(), e);
    }
  }

  private static Object scalar(JsonValue value, Class<?> cls, String path, int depth) {
    if (cls == String.class) {
      return value.asString();
    }
    if (cls == boolean.class || cls == Boolean.class) {
      return value.asBoolean();
    }
    if (cls == long.class || cls == Long.class) {
      return value.asLong();
    }
    if (cls == int.class || cls == Integer.class) {
      return value.asInt();
    }
    if (cls == short.class || cls == Short.class) {
      int v = value.asInt();
      if (v != (short) v) {
        throw new JsonException("not an integer within 16 bits: " + value);
      }
      return (short) v;
    }
    if (cls == byte.class || cls == Byte.class) {
      int v = value.asInt();
      if (v != (byte) v) {
        throw new JsonException("not an integer within 8 bits: " + value);
      }
      return (byte) v;
    }
    if (cls == double.class || cls == Double.class) {
      return value.asDouble();
    }
    if (cls == float.class || cls == Float.class) {
      return (float) value.asDouble();
    }
    if (cls == BigInteger.class) {
      return value.asBigInteger();
    }
    if (cls == BigDecimal.class || cls == Number.class) {
      return value.asBigDecimal();
    }
    if (cls == char.class || cls == Character.class) {
      String s = value.asString();
      if (s.length() != 1) {
        throw new JsonException("expected one character, got " + value);
      }
      return s.charAt(0);
    }
    if (cls.isEnum()) {
      String name = value.asString();
      for (Object constant : cls.getEnumConstants()) {
        if (((Enum<?>) constant).name().equals(name)) {
          return constant;
        }
      }
      throw new JsonException("no constant " + name + " in " + cls.getSimpleName());
    }
    if (cls.isRecord()) {
      return toRecord(value, cls, path, depth);
    }
    if (cls.isArray()) {
      return array(value, cls.getComponentType(), cls.getComponentType(), path, depth);
    }
    if (cls == List.class || cls == Collection.class || cls == Iterable.class) {
      return list(value, Object.class, path, depth);
    }
    if (cls == Set.class) {
      return new LinkedHashSet<>(list(value, Object.class, path, depth));
    }
    if (cls == Map.class) {
      return map(value, Object.class, path, depth);
    }
    if (cls == Optional.class) {
      return Optional.ofNullable(toJava(value));
    }
    try {
      if (cls == Instant.class) {
        return Instant.parse(value.asString());
      }
      if (cls == LocalDate.class) {
        return LocalDate.parse(value.asString());
      }
      if (cls == LocalDateTime.class) {
        return LocalDateTime.parse(value.asString());
      }
      if (cls == LocalTime.class) {
        return LocalTime.parse(value.asString());
      }
      if (cls == OffsetDateTime.class) {
        return OffsetDateTime.parse(value.asString());
      }
      if (cls == ZonedDateTime.class) {
        return ZonedDateTime.parse(value.asString());
      }
      if (cls == UUID.class) {
        return UUID.fromString(value.asString());
      }
    } catch (DateTimeParseException | IllegalArgumentException e) {
      if (e instanceof JsonException j) {
        throw j;
      }
      throw new JsonException("not a " + cls.getSimpleName() + ": " + value, e);
    }
    throw new JsonException("cannot convert JSON to " + cls.getName());
  }

  private static Object parameterized(JsonValue value, ParameterizedType p, String path, int d) {
    Class<?> cls = raw(p);
    Type[] args = p.getActualTypeArguments();
    if (cls == Optional.class) {
      return value.isNull() ? Optional.empty() : Optional.of(to(value, args[0], path, d + 1));
    }
    if (value.isNull()) {
      return null;
    }
    if (cls == List.class || cls == Collection.class || cls == Iterable.class) {
      return list(value, args[0], path, d);
    }
    if (cls == Set.class) {
      return new LinkedHashSet<>(list(value, args[0], path, d));
    }
    if (cls == Map.class) {
      if (raw(args[0]) != String.class && raw(args[0]) != Object.class) {
        throw new JsonException(path + ": map keys must be strings");
      }
      return map(value, args[1], path, d);
    }
    return to(value, cls, path, d);
  }

  private static List<Object> list(JsonValue value, Type element, String path, int depth) {
    if (!(value instanceof JsonArray a)) {
      throw mismatch(path, "an array", value);
    }
    List<Object> out = new ArrayList<>(a.size());
    for (int k = 0; k < a.size(); k++) {
      out.add(to(a.elements().get(k), element, path + "[" + k + "]", depth + 1));
    }
    return out;
  }

  private static Map<String, Object> map(JsonValue value, Type element, String path, int depth) {
    if (!(value instanceof JsonObject o)) {
      throw mismatch(path, "an object", value);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> e : o.members().entrySet()) {
      out.put(e.getKey(), to(e.getValue(), element, path + "." + e.getKey(), depth + 1));
    }
    return out;
  }

  private static Object array(
      JsonValue value, Type element, Class<?> rawElement, String path, int depth) {
    List<Object> items = list(value, element, path, depth);
    Object out = Array.newInstance(rawElement, items.size());
    for (int k = 0; k < items.size(); k++) {
      Array.set(out, k, items.get(k));
    }
    return out;
  }

  private static Object toRecord(JsonValue value, Class<?> cls, String path, int depth) {
    if (!(value instanceof JsonObject o)) {
      throw mismatch(path, "an object", value);
    }
    RecordComponent[] components = cls.getRecordComponents();
    Class<?>[] types = new Class<?>[components.length];
    Object[] args = new Object[components.length];
    for (int k = 0; k < components.length; k++) {
      RecordComponent c = components[k];
      types[k] = c.getType();
      JsonValue member = o.members().get(c.getName());
      if (member == null) {
        args[k] = missing(c.getType());
      } else {
        args[k] = to(member, c.getGenericType(), path + "." + c.getName(), depth + 1);
      }
    }
    try {
      Constructor<?> constructor = cls.getDeclaredConstructor(types);
      constructor.trySetAccessible();
      return constructor.newInstance(args);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      throw new JsonException(path + ": " + cls.getSimpleName() + " refused: " + cause, cause);
    } catch (ReflectiveOperationException e) {
      throw new JsonException(path + ": cannot construct " + cls.getName(), e);
    }
  }

  /** A record component the object does not have: empty, zero, false or null. */
  private static Object missing(Class<?> type) {
    if (type == Optional.class) {
      return Optional.empty();
    }
    if (!type.isPrimitive()) {
      return null;
    }
    if (type == boolean.class) {
      return false;
    }
    if (type == char.class) {
      return '\0';
    }
    if (type == long.class) {
      return 0L;
    }
    if (type == double.class) {
      return 0.0;
    }
    if (type == float.class) {
      return 0.0f;
    }
    if (type == short.class) {
      return (short) 0;
    }
    if (type == byte.class) {
      return (byte) 0;
    }
    return 0;
  }

  private static Class<?> raw(Type type) {
    return switch (type) {
      case Class<?> c -> c;
      case ParameterizedType p -> (Class<?>) p.getRawType();
      case GenericArrayType g -> Array.newInstance(raw(g.getGenericComponentType()), 0).getClass();
      case WildcardType w ->
          w.getUpperBounds().length > 0 ? raw(w.getUpperBounds()[0]) : Object.class;
      default -> Object.class;
    };
  }

  private static JsonException mismatch(String path, String expected, JsonValue got) {
    return new JsonException(path + ": " + JsonException.expected(expected, got).getMessage());
  }
}
