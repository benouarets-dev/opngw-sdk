package com.opngw.sdk;

import java.time.Duration;

/**
 * A message to send ({@link Queue#send(QueueMessage)}, {@link Queue#sendBatch}): a {@code byte[]}
 * (content type {@code bytes}), a {@code String} with content type {@code text}, or any value
 * {@link com.opngw.sdk.json.Json#from(Object)} takes (content type {@code json}, the default).
 *
 * <pre>{@code
 * jobs.sendBatch(List.of(QueueMessage.text("zwei"), QueueMessage.bytes(new byte[] {0, 1}),
 *     QueueMessage.json(Map.of("order", 7)).withDelay(Duration.ofHours(1))));
 * }</pre>
 *
 * @param body the body
 * @param contentType {@code json}, {@code text}, {@code bytes} or {@code v8} (Workers' type: sent
 *     as {@code bytes} for a {@code byte[]} and as {@code json} otherwise); {@code null} for the
 *     same choice
 * @param delay how long before the message can be delivered, at most 12 hours; {@code null} for
 *     none
 */
public record QueueMessage(Object body, String contentType, Duration delay) {
  /** {@code json} for a JSON value. */
  public static final String JSON = "json";

  /** {@code text} for a string. */
  public static final String TEXT = "text";

  /** {@code bytes} for binary data. */
  public static final String BYTES = "bytes";

  /** A message of that body: {@code bytes} for a {@code byte[]}, {@code json} otherwise. */
  public static QueueMessage of(Object body) {
    return new QueueMessage(body, null, null);
  }

  /** A JSON message (a value {@link com.opngw.sdk.json.Json#from(Object)} takes). */
  public static QueueMessage json(Object body) {
    return new QueueMessage(body, JSON, null);
  }

  /** A text message. */
  public static QueueMessage text(String body) {
    return new QueueMessage(body, TEXT, null);
  }

  /** A binary message. */
  public static QueueMessage bytes(byte[] body) {
    return new QueueMessage(body, BYTES, null);
  }

  /** This message with a delay (at most 12 hours). */
  public QueueMessage withDelay(Duration value) {
    return new QueueMessage(body, contentType, value);
  }

  /** This message with a content type. */
  public QueueMessage withContentType(String value) {
    return new QueueMessage(body, value, delay);
  }
}
