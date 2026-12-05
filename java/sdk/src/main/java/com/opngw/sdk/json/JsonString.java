package com.opngw.sdk.json;

import java.util.Objects;

/**
 * A JSON string.
 *
 * @param value the string
 */
public record JsonString(String value) implements JsonValue {
  /** Checks the value. */
  public JsonString {
    Objects.requireNonNull(value, "value");
  }

  /** The string {@code value}. */
  public static JsonString of(String value) {
    return new JsonString(value);
  }

  @Override
  public String toString() {
    return Json.write(this);
  }
}
