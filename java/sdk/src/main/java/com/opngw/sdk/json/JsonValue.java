package com.opngw.sdk.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/**
 * A JSON value: {@link JsonNull}, {@link JsonBoolean}, {@link JsonNumber} (its exact text), {@link
 * JsonString}, {@link JsonArray} or {@link JsonObject}. Values are immutable; {@code toString()} is
 * their compact JSON text.
 *
 * <p>The {@code as…} accessors convert or fail with {@link JsonException}; {@link #get(String)} and
 * {@link #get(int)} navigate and return {@code null} for what is not there.
 */
public sealed interface JsonValue
    permits JsonNull, JsonBoolean, JsonNumber, JsonString, JsonArray, JsonObject {

  /** Whether this is JSON {@code null}. */
  default boolean isNull() {
    return this == JsonNull.INSTANCE;
  }

  /** The member {@code key} of an object; {@code null} when absent or when this is no object. */
  default JsonValue get(String key) {
    return this instanceof JsonObject o ? o.members().get(key) : null;
  }

  /** The element {@code index} of an array; {@code null} when out of range or no array. */
  default JsonValue get(int index) {
    if (this instanceof JsonArray a && index >= 0 && index < a.elements().size()) {
      return a.elements().get(index);
    }
    return null;
  }

  /** The string's value. */
  default String asString() {
    if (this instanceof JsonString s) {
      return s.value();
    }
    throw JsonException.expected("a string", this);
  }

  /** The boolean's value. */
  default boolean asBoolean() {
    if (this instanceof JsonBoolean b) {
      return b.value();
    }
    throw JsonException.expected("a boolean", this);
  }

  /** The number, which must be an integer within 64 bits. */
  default long asLong() {
    return number().longValue();
  }

  /** The number, which must be an integer within 32 bits. */
  default int asInt() {
    return number().intValue();
  }

  /** The number as the nearest {@code double}. */
  default double asDouble() {
    return number().doubleValue();
  }

  /** The number, which must be an integer, exactly. */
  default BigInteger asBigInteger() {
    return number().bigIntegerValue();
  }

  /** The number exactly. */
  default BigDecimal asBigDecimal() {
    return number().bigDecimalValue();
  }

  /** The array's elements (unmodifiable). */
  default List<JsonValue> asArray() {
    if (this instanceof JsonArray a) {
      return a.elements();
    }
    throw JsonException.expected("an array", this);
  }

  /** The object's members in their order (unmodifiable). */
  default Map<String, JsonValue> asObject() {
    if (this instanceof JsonObject o) {
      return o.members();
    }
    throw JsonException.expected("an object", this);
  }

  private JsonNumber number() {
    if (this instanceof JsonNumber n) {
      return n;
    }
    throw JsonException.expected("a number", this);
  }
}
