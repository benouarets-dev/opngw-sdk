package com.opngw.sdk.json;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A JSON object; its members keep their order.
 *
 * @param members the members (copied; unmodifiable)
 */
public record JsonObject(Map<String, JsonValue> members) implements JsonValue {
  /** The empty object. */
  public static final JsonObject EMPTY = new JsonObject(Map.of());

  /** Copies the members; a {@code null} value becomes {@link JsonNull#INSTANCE}. */
  public JsonObject {
    Map<String, JsonValue> copy = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> e : members.entrySet()) {
      copy.put(
          Objects.requireNonNull(e.getKey(), "key"),
          Objects.requireNonNullElse(e.getValue(), JsonNull.INSTANCE));
    }
    members = Collections.unmodifiableMap(copy);
  }

  /** A builder of an object; members keep the order they were put in. */
  public static Builder builder() {
    return new Builder();
  }

  /** Whether the object has the member {@code key}. */
  public boolean has(String key) {
    return members.containsKey(key);
  }

  /** The member {@code key} if it is a string; {@code null} otherwise. */
  public String getString(String key) {
    return members.get(key) instanceof JsonString s ? s.value() : null;
  }

  /** The member {@code key} if it is a number; {@code null} otherwise. */
  public JsonNumber getNumber(String key) {
    return members.get(key) instanceof JsonNumber n ? n : null;
  }

  /** The member {@code key} if it is a boolean; {@code null} otherwise. */
  public Boolean getBoolean(String key) {
    return members.get(key) instanceof JsonBoolean b ? b.value() : null;
  }

  /** The member {@code key} if it is an object; {@code null} otherwise. */
  public JsonObject getObject(String key) {
    return members.get(key) instanceof JsonObject o ? o : null;
  }

  /** The member {@code key} if it is an array; {@code null} otherwise. */
  public JsonArray getArray(String key) {
    return members.get(key) instanceof JsonArray a ? a : null;
  }

  @Override
  public String toString() {
    return Json.write(this);
  }

  /** Builds a {@link JsonObject}. */
  public static final class Builder {
    private final Map<String, JsonValue> members = new LinkedHashMap<>();

    Builder() {}

    /** Sets {@code key} to {@code value} ({@code null} is JSON {@code null}). */
    public Builder put(String key, JsonValue value) {
      members.put(key, Objects.requireNonNullElse(value, JsonNull.INSTANCE));
      return this;
    }

    /** Sets {@code key} to the string {@code value} ({@code null} is JSON {@code null}). */
    public Builder put(String key, String value) {
      return put(key, value == null ? JsonNull.INSTANCE : new JsonString(value));
    }

    /** Sets {@code key} to the number {@code value}. */
    public Builder put(String key, long value) {
      return put(key, JsonNumber.of(value));
    }

    /** Sets {@code key} to the boolean {@code value}. */
    public Builder put(String key, boolean value) {
      return put(key, JsonBoolean.of(value));
    }

    /** Sets {@code key} unless {@code value} is {@code null}. */
    public Builder putIfNotNull(String key, JsonValue value) {
      if (value != null) {
        members.put(key, value);
      }
      return this;
    }

    /** Sets {@code key} to the string {@code value} unless it is {@code null}. */
    public Builder putIfNotNull(String key, String value) {
      if (value != null) {
        members.put(key, new JsonString(value));
      }
      return this;
    }

    /** The object. */
    public JsonObject build() {
      return new JsonObject(members);
    }
  }
}
