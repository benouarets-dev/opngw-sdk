package com.opngw.sdk;

import java.time.Duration;

/**
 * Options of {@link Queue#pull(QueuePullOptions)}.
 *
 * @param batchSize how many messages at most, 1 to 100; {@code null} for 10
 * @param visibilityTimeout how long the lease lasts before the messages are delivered again (at
 *     most 12 hours); {@code null} for 30 seconds
 */
public record QueuePullOptions(Integer batchSize, Duration visibilityTimeout) {
  /** No options: 10 messages, a lease of 30 seconds. */
  public static QueuePullOptions defaults() {
    return new QueuePullOptions(null, null);
  }

  /** These options with a batch size. */
  public QueuePullOptions withBatchSize(int value) {
    return new QueuePullOptions(value, visibilityTimeout);
  }

  /** These options with a visibility timeout. */
  public QueuePullOptions withVisibilityTimeout(Duration value) {
    return new QueuePullOptions(batchSize, value);
  }
}
