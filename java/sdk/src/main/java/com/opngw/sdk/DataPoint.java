package com.opngw.sdk;

import java.util.ArrayList;
import java.util.List;

/**
 * One data point of an Analytics Engine dataset (opngw ADR-0140), like Cloudflare's {@code
 * AnalyticsEngineDataPoint}: up to 20 blobs (16,000 bytes together), 20 doubles and one index (96
 * bytes). Blobs and indexes are {@code String}, {@code byte[]} or {@code null}; a list that is
 * {@code null} is left out.
 *
 * <pre>{@code
 * DataPoint point = DataPoint.builder().index("user-1").blob("GET").addDouble(12.5).build();
 * }</pre>
 *
 * @param blobs {@code blob1}…{@code blob20}
 * @param doubles {@code double1}…{@code double20}; finite numbers
 * @param indexes {@code index1}, the sampling key
 */
public record DataPoint(List<Object> blobs, List<Double> doubles, List<Object> indexes) {

  /** A builder of a data point. */
  public static Builder builder() {
    return new Builder();
  }

  /** Builds a {@link DataPoint}. */
  public static final class Builder {
    private List<Object> blobs;
    private List<Double> doubles;
    private List<Object> indexes;

    private Builder() {}

    /** Adds a blob: a {@code String}, {@code byte[]} or {@code null}. */
    public Builder blob(Object value) {
      if (blobs == null) {
        blobs = new ArrayList<>();
      }
      blobs.add(value);
      return this;
    }

    /** Adds a double. */
    public Builder addDouble(double value) {
      if (doubles == null) {
        doubles = new ArrayList<>();
      }
      doubles.add(value);
      return this;
    }

    /** Adds an index: a {@code String}, {@code byte[]} or {@code null}. */
    public Builder index(Object value) {
      if (indexes == null) {
        indexes = new ArrayList<>();
      }
      indexes.add(value);
      return this;
    }

    /** The data point. */
    public DataPoint build() {
      return new DataPoint(blobs, doubles, indexes);
    }
  }
}
