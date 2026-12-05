package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.util.Arrays;
import java.util.Objects;

/**
 * A vector of an index: {@link VectorizeIndex#insert(java.util.List)} and {@code upsert} take it,
 * {@link VectorizeIndex#getByIds(java.util.List)} returns it.
 *
 * <pre>{@code
 * Vector.of("a", 0.1f, 0.2f, 0.3f).withNamespace("docs").withMetadata(Map.of("genre", "doc"));
 * }</pre>
 *
 * @param id 1–64 bytes
 * @param values 1–1536 finite numbers, as many as the index's dimensions
 * @param namespace at most 64 bytes, partitions the index; {@code null} for none
 * @param metadata a JSON object of at most 10 KiB, queries filter on it; {@code null} for none
 */
public record Vector(String id, float[] values, String namespace, JsonValue metadata) {
  /** A vector without namespace and metadata. */
  public static Vector of(String id, float... values) {
    return new Vector(id, values, null, null);
  }

  /** This vector in a namespace. */
  public Vector withNamespace(String value) {
    return new Vector(id, values, value, metadata);
  }

  /**
   * This vector with metadata: a map or record {@link Json#from(Object)} takes.
   *
   * @throws com.opngw.sdk.json.JsonException when the value has no JSON form
   */
  public Vector withMetadata(Object value) {
    return new Vector(id, values, namespace, value == null ? null : Json.from(value));
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Vector v
        && Objects.equals(id, v.id)
        && Arrays.equals(values, v.values)
        && Objects.equals(namespace, v.namespace)
        && Objects.equals(metadata, v.metadata);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, Arrays.hashCode(values), namespace, metadata);
  }

  @Override
  public String toString() {
    return "Vector[id="
        + id
        + ", values="
        + Arrays.toString(values)
        + ", namespace="
        + namespace
        + ", metadata="
        + metadata
        + "]";
  }
}
