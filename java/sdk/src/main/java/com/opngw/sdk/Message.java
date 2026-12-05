package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * A delivered message: pulled ({@link Queue#pull}, with a {@link #leaseId()}) or part of a pushed
 * {@link MessageBatch} (acknowledged or retried with {@link #ack()} and {@link #retry()}).
 */
public final class Message {
  private final String id;
  private final String leaseId;
  private final Instant timestamp;
  private final int attempts;
  private final String contentType;
  private final JsonValue raw;
  private final BiConsumer<Boolean, Long> decide;

  Message(
      String id,
      String leaseId,
      Instant timestamp,
      int attempts,
      String contentType,
      JsonValue raw,
      BiConsumer<Boolean, Long> decide) {
    this.id = id;
    this.leaseId = leaseId;
    this.timestamp = timestamp;
    this.attempts = attempts;
    this.contentType = contentType;
    this.raw = raw;
    this.decide = decide;
  }

  /** The message's id. */
  public String id() {
    return id;
  }

  /** The lease of a pulled message ({@link Retry}, {@link Queue#ack}); {@code null} if pushed. */
  public String leaseId() {
    return leaseId;
  }

  /** When it was sent. */
  public Instant timestamp() {
    return timestamp;
  }

  /** How often it has been delivered, this delivery included. */
  public int attempts() {
    return attempts;
  }

  /** {@code json}, {@code text} or {@code bytes}. */
  public String contentType() {
    return contentType;
  }

  /** The body as it travelled: the JSON value, a JSON string for text and bytes (base64). */
  public JsonValue raw() {
    return raw;
  }

  /**
   * The body: {@code byte[]} for bytes, {@code String} for text, plain Java values for JSON ({@link
   * Json#toJava(JsonValue)}).
   */
  public Object body() {
    return switch (contentType) {
      case QueueMessage.BYTES -> bytes();
      case QueueMessage.TEXT -> text();
      default -> Json.toJava(raw);
    };
  }

  /** The body of a JSON message as a tree. */
  public JsonValue json() {
    return raw;
  }

  /**
   * The body of a JSON message converted to {@code type}.
   *
   * @throws com.opngw.sdk.json.JsonException when it does not fit
   */
  public <T> T json(Class<T> type) {
    return Json.to(raw, type);
  }

  /** The text of a text message; the JSON text of other messages. */
  public String text() {
    return raw instanceof JsonString s ? s.value() : Json.write(raw);
  }

  /** The bytes of a bytes message; the UTF-8 of a text message; the JSON text of others. */
  public byte[] bytes() {
    if (contentType.equals(QueueMessage.BYTES) && raw instanceof JsonString s) {
      try {
        return Base64.getDecoder().decode(s.value());
      } catch (IllegalArgumentException e) {
        return s.value().getBytes(StandardCharsets.UTF_8);
      }
    }
    return text().getBytes(StandardCharsets.UTF_8);
  }

  /** Acknowledges a message of a pushed batch (the first decision wins). */
  public void ack() {
    if (decide != null) {
      decide.accept(true, null);
    }
  }

  /** Returns a message of a pushed batch to the queue after the consumer's {@code retry_delay}. */
  public void retry() {
    if (decide != null) {
      decide.accept(false, null);
    }
  }

  /**
   * Returns a message of a pushed batch to the queue after {@code delay} (zero or {@code null}: the
   * consumer's {@code retry_delay}); the first decision wins.
   *
   * @throws InvalidRequestException for a delay outside 0 to 12 hours
   */
  public void retry(Duration delay) {
    Long seconds = Queue.delaySeconds(null, delay);
    if (decide != null) {
      decide.accept(false, seconds == null || seconds == 0 ? null : seconds);
    }
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Message m
        && id.equals(m.id)
        && Objects.equals(leaseId, m.leaseId)
        && timestamp.equals(m.timestamp)
        && attempts == m.attempts
        && contentType.equals(m.contentType)
        && raw.equals(m.raw);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, leaseId, timestamp, attempts, contentType, raw);
  }

  @Override
  public String toString() {
    return "Message[id="
        + id
        + ", leaseId="
        + leaseId
        + ", attempts="
        + attempts
        + ", contentType="
        + contentType
        + "]";
  }
}
