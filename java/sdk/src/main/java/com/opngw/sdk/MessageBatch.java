package com.opngw.sdk;

import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A batch pushed to a consumer ({@code POST /.opngw/v1/queue}), like Cloudflare's {@code
 * MessageBatch}.
 *
 * <pre>{@code
 * MessageBatch batch = MessageBatch.fromJson(body);
 * QueueAnswer answer;
 * try {
 *   for (Message m : batch.messages()) handle(m);
 *   answer = batch.answer(null);
 * } catch (RuntimeException e) {
 *   answer = batch.answer(e);
 * }
 * respond(200, answer.toJson());
 * }</pre>
 *
 * <p>Each message is acknowledged or retried once (the first decision wins); {@link #ackAll()} and
 * {@link #retryAll()} decide the rest. Undecided messages are acknowledged when the handler
 * returned and retried when it failed. Safe for concurrent use.
 */
public final class MessageBatch {
  private record Decision(boolean ack, Long delaySeconds) {}

  private final String queue;
  private final List<Message> messages;
  private final List<String> order;
  private final Map<String, Decision> decided = new ConcurrentHashMap<>();

  private MessageBatch(String queue, List<JsonObject> wire) {
    this.queue = queue;
    List<Message> out = new ArrayList<>();
    List<String> ids = new ArrayList<>();
    for (JsonObject m : wire) {
      String id = text(m.get("id"));
      ids.add(id);
      JsonValue body = m.get("body");
      String contentType = m.getString("content_type");
      out.add(
          new Message(
              id,
              null,
              millis(m.get("timestamp")),
              integer(m.get("attempts")),
              contentType == null || contentType.isEmpty() ? QueueMessage.JSON : contentType,
              body == null ? JsonNull.INSTANCE : body,
              (ack, delay) -> decided.putIfAbsent(id, new Decision(ack, delay))));
    }
    this.messages = List.copyOf(out);
    this.order = List.copyOf(ids);
  }

  /**
   * Reads the body of {@code POST /.opngw/v1/queue}.
   *
   * @throws InvalidRequestException when it is not a queue batch
   */
  public static MessageBatch fromJson(JsonValue body) {
    if (!(body instanceof JsonObject o)
        || (o.get("messages") != null && !(o.get("messages") instanceof JsonArray))) {
      throw Errors.invalid(null, "the body is not a queue batch");
    }
    List<JsonObject> wire = new ArrayList<>();
    JsonArray list = o.getArray("messages");
    if (list != null) {
      for (JsonValue m : list.elements()) {
        if (m instanceof JsonObject mo) {
          wire.add(mo);
        }
      }
    }
    String queue = o.getString("queue");
    return new MessageBatch(queue == null ? "" : queue, wire);
  }

  /**
   * Reads the body of {@code POST /.opngw/v1/queue} from its bytes.
   *
   * @throws InvalidRequestException when it is not JSON or not a queue batch
   */
  public static MessageBatch fromJson(byte[] body) {
    try {
      return fromJson(Json.parse(body));
    } catch (JsonException e) {
      throw Errors.invalid(null, "the body is not a queue batch: " + e.getMessage());
    }
  }

  /** The queue's name. */
  public String queue() {
    return queue;
  }

  /** The messages, in the order they were sent. */
  public List<Message> messages() {
    return messages;
  }

  /** Acknowledges every message not decided yet. */
  public void ackAll() {
    messages.forEach(Message::ack);
  }

  /** Retries every message not decided yet after the consumer's {@code retry_delay}. */
  public void retryAll() {
    messages.forEach(Message::retry);
  }

  /**
   * Retries every message not decided yet after {@code delay}.
   *
   * @throws InvalidRequestException for a delay outside 0 to 12 hours
   */
  public void retryAll(Duration delay) {
    Queue.delaySeconds(null, delay);
    messages.forEach(m -> m.retry(delay));
  }

  /** The answer after the handler returned. */
  public QueueAnswer answer() {
    return answer(null);
  }

  /**
   * The answer after the handler returned ({@code error} {@code null}) or failed: undecided
   * messages are acknowledged, or retried after a failure, whose message (at most 4096 characters)
   * the answer carries.
   */
  public QueueAnswer answer(Throwable error) {
    List<String> ack = new ArrayList<>();
    List<QueueRetry> retry = new ArrayList<>();
    for (String id : order) {
      Decision d = decided.getOrDefault(id, new Decision(error == null, null));
      if (d.ack()) {
        ack.add(id);
      } else {
        retry.add(new QueueRetry(id, d.delaySeconds()));
      }
    }
    String text = null;
    if (error != null) {
      String message = error.getMessage();
      text =
          Text.cut(
              message == null || message.isEmpty() ? error.getClass().getSimpleName() : message,
              4096);
    }
    return new QueueAnswer(ack, retry, text);
  }

  private static String text(JsonValue v) {
    if (v instanceof JsonString s) {
      return s.value();
    }
    return v instanceof JsonNumber n ? n.text() : "";
  }

  private static int integer(JsonValue v) {
    try {
      return v instanceof JsonNumber n ? n.intValue() : 0;
    } catch (JsonException e) {
      return 0;
    }
  }

  static Instant millis(JsonValue v) {
    if (v instanceof JsonNumber n) {
      try {
        return Instant.ofEpochMilli(n.longValue());
      } catch (JsonException e) {
        return Instant.ofEpochMilli(Math.round(n.doubleValue()));
      }
    }
    return Instant.EPOCH;
  }

  static Message pulled(JsonObject m) {
    JsonValue body = m.get("body");
    String contentType = m.getString("content_type");
    return new Message(
        text(m.get("id")),
        text(m.get("lease_id")),
        millis(m.get("timestamp")),
        integer(m.get("attempts")),
        contentType == null || contentType.isEmpty() ? QueueMessage.JSON : contentType,
        body == null ? JsonNull.INSTANCE : body,
        null);
  }
}
