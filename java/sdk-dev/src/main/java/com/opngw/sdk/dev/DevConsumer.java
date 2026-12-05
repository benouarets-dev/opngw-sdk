package com.opngw.sdk.dev;

import java.time.Duration;
import java.util.Objects;

/**
 * A queue's consumer (the manifest's {@code triggers.queues} entry): the runtime delivers the
 * queue's messages in batches to its invocations target, as opngw's dispatcher does. {@code
 * retries}, {@code retryDelay} and {@code deadLetter} apply to pulled messages too.
 *
 * @param batchSize messages per batch, 1–100 (default 10)
 * @param retries how often a message is retried before it is dead (default 3)
 * @param retryDelay how long a retried message waits that names no delay of its own (default 0)
 * @param deadLetter the queue that dead messages move to; {@code null} deletes them
 */
public record DevConsumer(int batchSize, int retries, Duration retryDelay, String deadLetter) {
  /** Checks the values. */
  public DevConsumer {
    if (batchSize < 1 || batchSize > 100) {
      throw new IllegalArgumentException("batchSize is 1 to 100");
    }
    if (retries < 0) {
      throw new IllegalArgumentException("retries is at least 0");
    }
    Objects.requireNonNull(retryDelay, "retryDelay");
    if (retryDelay.isNegative()) {
      throw new IllegalArgumentException("retryDelay is not negative");
    }
  }

  /** Batches of 10, three retries without delay, no dead-letter queue. */
  public static DevConsumer defaults() {
    return new DevConsumer(10, 3, Duration.ZERO, null);
  }

  /** With messages per batch (1–100). */
  public DevConsumer withBatchSize(int value) {
    return new DevConsumer(value, retries, retryDelay, deadLetter);
  }

  /** With how often a message is retried before it is dead. */
  public DevConsumer withRetries(int value) {
    return new DevConsumer(batchSize, value, retryDelay, deadLetter);
  }

  /** With the delay of a retried message that names none of its own. */
  public DevConsumer withRetryDelay(Duration value) {
    return new DevConsumer(batchSize, retries, value, deadLetter);
  }

  /** With the queue that dead messages move to ({@code null} deletes them). */
  public DevConsumer withDeadLetter(String value) {
    return new DevConsumer(batchSize, retries, retryDelay, value);
  }
}
