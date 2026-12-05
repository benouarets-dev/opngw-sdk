package com.opngw.sdk;

import com.opngw.sdk.json.JsonObject;
import java.util.Arrays;
import java.util.Objects;

/**
 * One match of a query.
 *
 * @param id the vector's id
 * @param score Vectorize's score: cosine similarity (higher is closer), Euclidean distance or the
 *     negative dot product (lower is closer); NaN where it is no number
 * @param values the values with {@code returnValues}, else {@code null}
 * @param namespace the vector's namespace, {@code null} for none
 * @param metadata the metadata with {@code returnMetadata} indexed or all when the vector has some,
 *     else {@code null}
 */
public record VectorMatch(
    String id, double score, float[] values, String namespace, JsonObject metadata) {
  @Override
  public boolean equals(Object o) {
    return o instanceof VectorMatch m
        && Objects.equals(id, m.id)
        && Double.compare(score, m.score) == 0
        && Arrays.equals(values, m.values)
        && Objects.equals(namespace, m.namespace)
        && Objects.equals(metadata, m.metadata);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, score, Arrays.hashCode(values), namespace, metadata);
  }

  @Override
  public String toString() {
    return "VectorMatch[id="
        + id
        + ", score="
        + score
        + ", values="
        + Arrays.toString(values)
        + ", namespace="
        + namespace
        + ", metadata="
        + metadata
        + "]";
  }
}
