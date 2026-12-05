package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;

/**
 * Options of {@link VectorizeIndex#query(float[], VectorQuery)} and {@link
 * VectorizeIndex#queryById(String, VectorQuery)}, like Vectorize's.
 *
 * <pre>{@code
 * index.query(embedding, VectorQuery.defaults().withTopK(3)
 *     .withFilter(Map.of("genre", "doc", "year", Map.of("$gte", 2000)))
 *     .withReturnMetadata(VectorQuery.ReturnMetadata.ALL));
 * }</pre>
 *
 * @param topK the most matches: 1–100, at most 50 with values or all metadata (default 5)
 * @param namespace only vectors of this namespace; {@code null} for all
 * @param returnValues whether matches carry their values
 * @param returnMetadata which metadata matches carry
 * @param filter Vectorize's metadata filter ({@code {"genre": "doc"}}, {@code {"year": {"$gte":
 *     2000}}}; {@code $eq}, {@code $ne}, {@code $in}, {@code $nin}, {@code $lt}, {@code $lte},
 *     {@code $gt}, {@code $gte}; keys are dot paths); {@code null} for none
 */
public record VectorQuery(
    int topK,
    String namespace,
    boolean returnValues,
    ReturnMetadata returnMetadata,
    JsonValue filter) {
  /** The default number of matches. */
  public static final int DEFAULT_TOP_K = 5;

  /** Which metadata a match carries. */
  public enum ReturnMetadata {
    /** None (the default). */
    NONE("none"),
    /** The properties of the index's metadata indexes. */
    INDEXED("indexed"),
    /** All of it. */
    ALL("all");

    private final String wire;

    ReturnMetadata(String wire) {
      this.wire = wire;
    }

    /** The name on the wire ({@code none}, {@code indexed}, {@code all}). */
    public String wire() {
      return wire;
    }
  }

  /** Five matches, any namespace, no values, no metadata, no filter. */
  public static VectorQuery defaults() {
    return new VectorQuery(DEFAULT_TOP_K, null, false, ReturnMetadata.NONE, null);
  }

  /** These options with another number of matches. */
  public VectorQuery withTopK(int value) {
    return new VectorQuery(value, namespace, returnValues, returnMetadata, filter);
  }

  /** These options in a namespace. */
  public VectorQuery withNamespace(String value) {
    return new VectorQuery(topK, value, returnValues, returnMetadata, filter);
  }

  /** These options with or without values. */
  public VectorQuery withReturnValues(boolean value) {
    return new VectorQuery(topK, namespace, value, returnMetadata, filter);
  }

  /** These options with that metadata. */
  public VectorQuery withReturnMetadata(ReturnMetadata value) {
    return new VectorQuery(topK, namespace, returnValues, value, filter);
  }

  /**
   * These options with a filter: a map {@link Json#from(Object)} takes.
   *
   * @throws com.opngw.sdk.json.JsonException when the value has no JSON form
   */
  public VectorQuery withFilter(Object value) {
    return new VectorQuery(
        topK, namespace, returnValues, returnMetadata, value == null ? null : Json.from(value));
  }
}
