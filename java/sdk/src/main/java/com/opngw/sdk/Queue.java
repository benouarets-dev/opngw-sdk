package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * A queue (kind {@code queue}), like Cloudflare Queues (opngw ADR-0090): a producer ({@link #send},
 * {@link #sendBatch}) and pull consumers ({@link #pull}, {@link #ack}). A push consumer gets a
 * {@link MessageBatch} through the invocations.
 *
 * <pre>{@code
 * Queue jobs = env.queue("jobs");
 * jobs.send(Map.of("order", 7));
 * jobs.sendBatch(List.of(QueueMessage.text("zwei"), QueueMessage.bytes(new byte[] {0, 1})));
 * }</pre>
 *
 * <p>A message has at most 128 KiB, a batch at most 100 messages and 256 KiB, a delay at most 12
 * hours; the SDK checks these before a call. Safe for concurrent use.
 */
public final class Queue {
  /** The largest message in bytes. */
  public static final int MAX_MESSAGE = 128 << 10;

  /** The most messages of a batch. */
  public static final int MAX_BATCH = 100;

  /** The largest batch in bytes. */
  public static final int MAX_BATCH_BYTES = 256 << 10;

  /** The longest delay. */
  public static final Duration MAX_DELAY = Duration.ofHours(12);

  private final Env env;
  private final String name;
  private final BindingConfig config;

  Queue(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** A delay in whole seconds, checked: {@code null} for none. */
  static Long delaySeconds(String binding, Duration delay) {
    if (delay == null) {
      return null;
    }
    if (delay.isNegative() || delay.compareTo(MAX_DELAY) > 0) {
      throw Errors.invalid(binding, "a delay is 0 to 12 hours");
    }
    return delay.toSeconds();
  }

  private record Wire(JsonObject json, int size) {}

  private Wire wire(QueueMessage m) {
    String ct = m.contentType();
    Object body = m.body();
    boolean isBytes = body instanceof byte[];
    if (ct == null || ct.equals("v8")) {
      ct = isBytes ? QueueMessage.BYTES : QueueMessage.JSON;
    }
    JsonValue value;
    int size;
    switch (ct) {
      case QueueMessage.BYTES -> {
        if (!(body instanceof byte[] raw)) {
          throw Errors.invalid(name, "a bytes message's body is a byte[]");
        }
        value = new JsonString(Base64.getEncoder().encodeToString(raw));
        size = raw.length;
      }
      case QueueMessage.TEXT -> {
        if (!(body instanceof String text)) {
          throw Errors.invalid(name, "a text message's body is a String");
        }
        value = new JsonString(text);
        size = Text.utf8Length(text);
      }
      case QueueMessage.JSON -> {
        try {
          value = Json.from(body);
        } catch (JsonException e) {
          throw Errors.invalid(name, "the body is not JSON: " + e.getMessage());
        }
        size = Text.utf8Length(Json.write(value));
      }
      default -> throw Errors.invalid(name, "content type " + ct + " is not json, text or bytes");
    }
    if (size > MAX_MESSAGE) {
      throw Errors.tooLarge(name, "a message has at most 128 KiB");
    }
    JsonObject.Builder out = JsonObject.builder().put("body", value).put("content_type", ct);
    Long delay = delaySeconds(name, m.delay());
    if (delay != null) {
      out.put("delay_seconds", delay);
    }
    return new Wire(out.build(), size);
  }

  private JsonObject post(String path, JsonObject payload) {
    String url =
        env.baseUrl(name, config.url()) + "/v1/queue/" + Transport.segment(name) + "/" + path;
    JsonValue out =
        Transport.json(
            env.transport().sendOk(new Call("POST", url).binding(name).json(payload)), name);
    return out instanceof JsonObject o ? o : JsonObject.EMPTY;
  }

  /**
   * Sends one message ({@code bytes} for a {@code byte[]}, {@code json} otherwise) and returns its
   * id; it is stored durably when {@code send} returns.
   */
  public String send(Object body) {
    return send(QueueMessage.of(body));
  }

  /** Sends one message and returns its id; it is stored durably when {@code send} returns. */
  public String send(QueueMessage message) {
    List<String> ids = sendBatch(List.of(message));
    if (ids.isEmpty()) {
      throw Errors.unexpected(name, 200, "the proxy returned no id");
    }
    return ids.get(0);
  }

  /** Sends up to 100 messages (256 KiB together), all or none, and returns their ids. */
  public List<String> sendBatch(List<QueueMessage> messages) {
    return sendBatch(messages, null);
  }

  /**
   * Sends up to 100 messages (256 KiB together), all or none, and returns their ids.
   *
   * @param delay applies to the messages without one of their own; {@code null} for none
   * @throws TooLargeException for more than 100 messages, 128 KiB in one or 256 KiB in all
   * @throws InvalidRequestException for a body that does not fit its content type, or a delay
   *     outside 0 to 12 hours
   */
  public List<String> sendBatch(List<QueueMessage> messages, Duration delay) {
    if (messages.isEmpty()) {
      return List.of();
    }
    if (messages.size() > MAX_BATCH) {
      throw Errors.tooLarge(name, "a batch has at most 100 messages");
    }
    List<JsonValue> wire = new ArrayList<>();
    long total = 0;
    for (QueueMessage message : messages) {
      QueueMessage m =
          delay != null && message.delay() == null ? message.withDelay(delay) : message;
      Wire w = wire(m);
      wire.add(w.json());
      total += w.size();
    }
    if (total > MAX_BATCH_BYTES) {
      throw Errors.tooLarge(name, "a batch has at most 256 KiB");
    }
    JsonObject out =
        post("messages", JsonObject.builder().put("messages", new JsonArray(wire)).build());
    List<String> ids = new ArrayList<>();
    JsonArray list = out.getArray("ids");
    if (list != null) {
      for (JsonValue id : list.elements()) {
        ids.add(id instanceof JsonString s ? s.value() : Json.write(id));
      }
    }
    return ids;
  }

  /** Leases up to 10 messages for 30 seconds ({@link #pull(QueuePullOptions)}). */
  public List<Message> pull() {
    return pull(null);
  }

  /**
   * Leases up to {@code batchSize} (1 to 100, default 10) messages for a pull consumer, in the
   * order they were sent. Messages not acknowledged within the visibility timeout (default 30
   * seconds) are delivered again; settle them with {@link #ack}.
   */
  public List<Message> pull(QueuePullOptions options) {
    JsonObject.Builder payload = JsonObject.builder();
    if (options != null) {
      if (options.batchSize() != null) {
        payload.put("batch_size", options.batchSize().longValue());
      }
      if (options.visibilityTimeout() != null) {
        payload.put(
            "visibility_timeout_ms", Math.round(options.visibilityTimeout().toNanos() / 1e6));
      }
    }
    JsonObject out = post("pull", payload.build());
    List<Message> messages = new ArrayList<>();
    JsonArray list = out.getArray("messages");
    if (list != null) {
      for (JsonValue m : list.elements()) {
        if (m instanceof JsonObject o) {
          messages.add(MessageBatch.pulled(o));
        }
      }
    }
    return messages;
  }

  /**
   * Deletes acknowledged pulled messages and returns retried ones to the queue. Leases that ran out
   * are skipped.
   *
   * @param acks the leases of the messages to delete
   * @param retries the messages to deliver again
   * @return how many it acknowledged and retried
   */
  public QueueAckResult ack(List<String> acks, List<Retry> retries) {
    List<JsonValue> ackWire = new ArrayList<>();
    for (String lease : acks) {
      ackWire.add(new JsonString(lease));
    }
    List<JsonValue> retryWire = new ArrayList<>();
    for (Retry r : retries) {
      JsonObject.Builder entry = JsonObject.builder().put("lease_id", r.leaseId());
      Long delay = delaySeconds(name, r.delay());
      if (delay != null && delay > 0) {
        entry.put("delay_seconds", delay);
      }
      retryWire.add(entry.build());
    }
    JsonObject out =
        post(
            "ack",
            JsonObject.builder()
                .put("acks", new JsonArray(ackWire))
                .put("retries", new JsonArray(retryWire))
                .build());
    return new QueueAckResult(count(out.get("acked")), count(out.get("retried")));
  }

  /** Deletes acknowledged pulled messages. */
  public QueueAckResult ack(List<String> acks) {
    return ack(acks, List.of());
  }

  private static int count(JsonValue v) {
    try {
      return v instanceof JsonNumber n ? n.intValue() : 0;
    } catch (JsonException e) {
      return 0;
    }
  }

  @Override
  public String toString() {
    return "Queue(" + name + ")";
  }
}
