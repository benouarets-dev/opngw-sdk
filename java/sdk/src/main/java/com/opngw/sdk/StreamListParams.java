package com.opngw.sdk;

import java.time.Instant;

/**
 * Parameters of {@code videos().list}: comparisons are {@code eq}, {@code gt}, {@code gte}, {@code
 * lt} or {@code lte}; null members are not sent. Start from {@link #defaults()}.
 *
 * @param limit at most this many videos (1–1000)
 * @param before videos created before this time
 * @param beforeComp the comparison with {@code before} ({@code lt} by default)
 * @param after videos created after this time
 * @param afterComp the comparison with {@code after} ({@code gte} by default)
 */
public record StreamListParams(
    Integer limit, Instant before, String beforeComp, Instant after, String afterComp) {

  /** Every video (up to 1000). */
  public static StreamListParams defaults() {
    return new StreamListParams(null, null, null, null, null);
  }

  /** With this limit. */
  public StreamListParams withLimit(int v) {
    return new StreamListParams(v, before, beforeComp, after, afterComp);
  }

  /** Created before this time, compared with {@code comparison}. */
  public StreamListParams withBefore(Instant v, String comparison) {
    return new StreamListParams(limit, v, comparison, after, afterComp);
  }

  /** Created after this time, compared with {@code comparison}. */
  public StreamListParams withAfter(Instant v, String comparison) {
    return new StreamListParams(limit, before, beforeComp, v, comparison);
  }
}
