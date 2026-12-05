package com.opngw.sdk;

import java.time.Duration;

/**
 * A step's own settings (Cloudflare's {@code WorkflowStepConfig}).
 *
 * <pre>{@code
 * StepConfig config = StepConfig.defaults()
 *     .withRetries(5, Duration.ofSeconds(30), RetryConfig.Backoff.LINEAR)
 *     .withTimeout(Duration.ofMinutes(2));
 * }</pre>
 *
 * @param retries the step's retries; {@code null}: the component's {@code workflow.retries} (10 s,
 *     exponential)
 * @param timeout the longest one attempt may take; {@code null}: no limit. A slower attempt fails
 *     (and is retried); its thread is interrupted.
 */
public record StepConfig(RetryConfig retries, Duration timeout) {
  /** Checks the timeout. */
  public StepConfig {
    if (timeout != null && (timeout.isNegative() || timeout.isZero())) {
      throw new IllegalArgumentException("a step's timeout is positive");
    }
  }

  /** The component's retries and no timeout. */
  public static StepConfig defaults() {
    return new StepConfig(null, null);
  }

  /** This config with these retries. */
  public StepConfig withRetries(RetryConfig value) {
    return new StepConfig(value, timeout);
  }

  /**
   * This config with at most {@code limit} retries after {@code delay} ({@code null}: the engine's
   * 10 s), growing by {@code backoff} ({@code null}: exponential).
   */
  public StepConfig withRetries(int limit, Duration delay, RetryConfig.Backoff backoff) {
    return new StepConfig(new RetryConfig(limit, delay, backoff), timeout);
  }

  /** This config with a timeout per attempt. */
  public StepConfig withTimeout(Duration value) {
    return new StepConfig(retries, value);
  }
}
