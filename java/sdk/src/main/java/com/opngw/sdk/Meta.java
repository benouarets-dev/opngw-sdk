package com.opngw.sdk;

import java.time.Duration;

/**
 * What a statement reports besides its rows (D1's meta).
 *
 * @param changes rows the statement inserted, updated or deleted
 * @param lastRowId the rowid of the last inserted row (exact beyond 2^53)
 * @param durationMs how long the database took, in milliseconds
 * @param servedByPrimary whether the primary answered ({@code false}: a read replica); {@code null}
 *     from servers before read replicas (opngw ADR-0125)
 */
public record Meta(long changes, long lastRowId, double durationMs, Boolean servedByPrimary) {
  /** How long the database took. */
  public Duration duration() {
    return Duration.ofNanos(Math.round(durationMs * 1e6));
  }
}
