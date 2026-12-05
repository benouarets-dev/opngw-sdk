package com.opngw.sdk;

import java.time.Duration;
import java.util.Optional;

/**
 * Too many calls ({@code 429 rate_limited}, also a bare {@code 429}), a full send queue ({@code 429
 * queue_full}) or too many browser sessions ({@code too_many_sessions}); {@link #retryAfter()} is
 * the answer's {@code Retry-After}.
 */
public class RateLimitedException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final Duration retryAfter;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status
   * @param binding the binding's name, {@code null} for none
   * @param retryAfter how long to wait before retrying, {@code null} when the answer did not say
   */
  public RateLimitedException(
      String code, String message, int status, String binding, Duration retryAfter) {
    super(code, message, status, binding);
    this.retryAfter = retryAfter;
  }

  /** How long to wait before retrying ({@code Retry-After}), when the answer said it. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }
}
