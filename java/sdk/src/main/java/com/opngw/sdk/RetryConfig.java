package com.opngw.sdk;

import java.time.Duration;
import java.util.Locale;

/**
 * A step's own retries, as on Cloudflare (part of {@link StepConfig}).
 *
 * @param limit at most this many retries after the first attempt (the engine allows 100; 0: none)
 * @param delay the first retry's delay ({@code null}: the engine's 10 s; the engine waits at least
 *     1 s)
 * @param backoff how the delay grows ({@code null}: exponential)
 */
public record RetryConfig(int limit, Duration delay, Backoff backoff) {
  /** How a step's retry delay grows. */
  public enum Backoff {
    /** The same delay every time. */
    CONSTANT,
    /** The delay times the retry's number. */
    LINEAR,
    /** The delay doubled every time. */
    EXPONENTIAL;

    /** The engine's name: {@code constant}, {@code linear} or {@code exponential}. */
    public String wireName() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** Checks the limit and the delay. */
  public RetryConfig {
    if (limit < 0) {
      throw new IllegalArgumentException("a retry limit is 0 or more");
    }
    if (delay != null && delay.isNegative()) {
      throw new IllegalArgumentException("a retry delay is not negative");
    }
  }

  /** At most {@code limit} retries with the engine's delay and backoff. */
  public static RetryConfig of(int limit) {
    return new RetryConfig(limit, null, null);
  }
}
