package com.opngw.sdk;

import java.time.Duration;
import java.util.Objects;

/**
 * A pulled message to return to its queue ({@link Queue#ack(java.util.List, java.util.List)}).
 *
 * @param leaseId the message's lease ({@link Message#leaseId()})
 * @param delay how long before it is delivered again (at most 12 hours); {@code null} for at once
 */
public record Retry(String leaseId, Duration delay) {
  /** Checks the lease. */
  public Retry {
    Objects.requireNonNull(leaseId, "leaseId");
  }

  /** Retries the message at once. */
  public static Retry of(String leaseId) {
    return new Retry(leaseId, null);
  }

  /** Retries the message after {@code delay}. */
  public static Retry of(String leaseId, Duration delay) {
    return new Retry(leaseId, delay);
  }
}
