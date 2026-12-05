package com.opngw.sdk.json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A JSON array.
 *
 * @param elements the elements (copied; unmodifiable)
 */
public record JsonArray(List<JsonValue> elements) implements JsonValue {
  /** The empty array. */
  public static final JsonArray EMPTY = new JsonArray(List.of());

  /** Copies the elements; a {@code null} element becomes {@link JsonNull#INSTANCE}. */
  public JsonArray {
    List<JsonValue> copy = new ArrayList<>(elements.size());
    for (JsonValue v : elements) {
      copy.add(Objects.requireNonNullElse(v, JsonNull.INSTANCE));
    }
    elements = Collections.unmodifiableList(copy);
  }

  /** An array of these elements. */
  public static JsonArray of(JsonValue... elements) {
    return new JsonArray(List.of(elements));
  }

  /** The number of elements. */
  public int size() {
    return elements.size();
  }

  @Override
  public String toString() {
    return Json.write(this);
  }
}
