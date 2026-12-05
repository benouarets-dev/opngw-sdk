package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A received message for a component's email handler (opngw ADR-0111 §6), like {@code
 * ForwardableEmailMessage} on Cloudflare Email Workers: a routing rule with {@code action: worker}
 * sends a message to a component that declares {@code triggers.email: true}, and the control plane
 * calls {@code POST /.opngw/v1/email} with it ({@link Invocations}).
 *
 * <pre>{@code
 * Invocations.builder().email(message -> {
 *   if ("fail".equals(message.auth().dmarc())) {
 *     message.setReject("DMARC failed");
 *     return;
 *   }
 *   message.forward("support@example.net", Map.of("X-Ticket", "42"));
 *   message.reply(EmailReply.of("Re: " + message.subject(), "Thanks, got it."));
 * });
 * }</pre>
 *
 * <p>Its methods record what the handler decides; the control plane carries them out after the
 * handler returns ({@link #answer()}). They are safe to call from several threads.
 */
public final class EmailMessage {
  private final String from;
  private final String to;
  private final List<Map.Entry<String, String>> headers;
  private final byte[] raw;
  private final long rawSize;
  private final String id;
  private final String domain;
  private final Instant receivedAt;
  private final String subject;
  private final String messageId;
  private final String text;
  private final String html;
  private final List<EmailAttachment> attachments;
  private final boolean truncated;
  private final EmailAuth auth;

  private final ReentrantLock lock = new ReentrantLock();
  private String reject;
  private final List<JsonValue> forwards = new ArrayList<>();
  private final List<JsonValue> replies = new ArrayList<>();

  private EmailMessage(JsonObject f, byte[] raw) {
    this.raw = raw;
    List<Map.Entry<String, String>> h = new ArrayList<>();
    if (f.get("headers") instanceof JsonArray list) {
      for (JsonValue item : list.elements()) {
        if (item instanceof JsonArray pair && pair.size() == 2) {
          h.add(Map.entry(text(pair.get(0)), text(pair.get(1))));
        }
      }
    }
    this.headers = List.copyOf(h);
    List<EmailAttachment> a = new ArrayList<>();
    if (f.get("attachments") instanceof JsonArray list) {
      for (JsonValue item : list.elements()) {
        if (item instanceof JsonObject o) {
          String type = string(o.get("content_type"));
          a.add(
              new EmailAttachment(
                  type == null || type.isEmpty() ? "application/octet-stream" : type,
                  integer(o.get("size"), 0),
                  string(o.get("filename"))));
        }
      }
    }
    this.attachments = List.copyOf(a);
    JsonObject au = f.get("auth") instanceof JsonObject o ? o : JsonObject.EMPTY;
    this.auth =
        new EmailAuth(
            orNone(string(au.get("spf"))),
            orNone(string(au.get("dkim"))),
            orNone(string(au.get("dmarc"))),
            string(au.get("dmarc_policy")));
    this.from = orEmpty(string(f.get("from")));
    this.to = orEmpty(string(f.get("to")));
    this.rawSize = integer(f.get("raw_size"), raw.length);
    this.id = orEmpty(string(f.get("id")));
    this.domain = orEmpty(string(f.get("domain")));
    String received = string(f.get("received_at"));
    try {
      this.receivedAt =
          received == null || received.isEmpty()
              ? null
              : OffsetDateTime.parse(received).toInstant();
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("received_at is not a time", e);
    }
    this.subject = string(f.get("subject"));
    this.messageId = string(f.get("message_id"));
    this.text = string(f.get("text"));
    this.html = string(f.get("html"));
    this.truncated = f.get("truncated") instanceof com.opngw.sdk.json.JsonBoolean b && b.value();
  }

  /**
   * The message of a call's JSON body.
   *
   * @throws IllegalArgumentException when it is not one (no object, {@code raw} not base64)
   */
  public static EmailMessage fromJson(JsonValue body) {
    if (!(body instanceof JsonObject f)) {
      throw new IllegalArgumentException("the body is not a received message");
    }
    JsonValue rawText = f.get("raw");
    byte[] raw;
    if (rawText == null || rawText.isNull()) {
      raw = new byte[0];
    } else if (rawText instanceof JsonString s) {
      try {
        raw = Base64.getDecoder().decode(s.value());
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("raw is not base64", e);
      }
    } else {
      throw new IllegalArgumentException("raw is not base64");
    }
    return new EmailMessage(f, raw);
  }

  /**
   * The message of a call's body.
   *
   * @throws IllegalArgumentException when it is not JSON or not a received message
   */
  public static EmailMessage fromJson(byte[] body) {
    try {
      return fromJson(Json.parse(body));
    } catch (JsonException e) {
      throw new IllegalArgumentException("the body is not JSON: " + e.getMessage(), e);
    }
  }

  // --- the message -----------------------------------------------------------------------------

  /** The envelope sender ({@code ""} for a bounce). */
  public String from() {
    return from;
  }

  /** The one recipient this call is for. */
  public String to() {
    return to;
  }

  /** The header fields in order, as name and value. */
  public List<Map.Entry<String, String>> headers() {
    return headers;
  }

  /** The first value of the header field {@code name} (case-insensitive), {@code null} without. */
  public String header(String name) {
    for (Map.Entry<String, String> h : headers) {
      if (h.getKey().equalsIgnoreCase(name)) {
        return h.getValue();
      }
    }
    return null;
  }

  /** The whole message as received (a copy). */
  public byte[] raw() {
    return raw.clone();
  }

  /** The whole message as a stream. */
  public InputStream rawStream() {
    return new ByteArrayInputStream(raw);
  }

  /** The size of {@link #raw()} in bytes. */
  public long rawSize() {
    return rawSize;
  }

  /** The message's id in opngw's activity log. */
  public String id() {
    return id;
  }

  /** The routing domain the message came in for. */
  public String domain() {
    return domain;
  }

  /** When the edge received it, {@code null} when the call does not say. */
  public Instant receivedAt() {
    return receivedAt;
  }

  /** The subject, {@code null} without one. */
  public String subject() {
    return subject;
  }

  /** The {@code Message-ID} header with its angle brackets, {@code null} without one. */
  public String messageId() {
    return messageId;
  }

  /** The plain text body; {@code null} when the message had none or was {@link #truncated()}. */
  public String text() {
    return text;
  }

  /** The HTML body; {@code null} when the message had none or was {@link #truncated()}. */
  public String html() {
    return html;
  }

  /** The attachments (their contents are in {@link #raw()}). */
  public List<EmailAttachment> attachments() {
    return attachments;
  }

  /** Whether {@link #text()} and {@link #html()} were left out to keep the call within 1 MiB. */
  public boolean truncated() {
    return truncated;
  }

  /** SPF, DKIM and DMARC as the edge checked them. */
  public EmailAuth auth() {
    return auth;
  }

  // --- what the handler decides ----------------------------------------------------------------

  /**
   * Rejects the message: the sender gets {@code 550 5.7.1 <reason>}; forwards and the reply are
   * dropped.
   */
  public void setReject(String reason) {
    lock.lock();
    try {
      reject = reason == null ? "" : reason;
    } finally {
      lock.unlock();
    }
  }

  /** Forwards the message to {@code rcptTo}, a verified destination of the tenant. */
  public void forward(String rcptTo) {
    forward(rcptTo, Map.of());
  }

  /**
   * Forwards the message to {@code rcptTo}, a verified destination of the tenant, with extra {@code
   * X-} header fields (not {@code X-Opngw-}); carried out after the handler returns.
   *
   * @throws IllegalArgumentException for other header fields or invalid ones
   */
  public void forward(String rcptTo, Map<String, String> headers) {
    JsonObject.Builder extra = JsonObject.builder();
    for (Map.Entry<String, String> h : new LinkedHashMap<>(headers).entrySet()) {
      String lower = h.getKey().toLowerCase(Locale.ROOT);
      if (!lower.startsWith("x-") || lower.startsWith("x-opngw-")) {
        throw new IllegalArgumentException("forward() takes only X- headers, not " + h.getKey());
      }
      checkHeader(h.getKey(), h.getValue());
      extra.put(h.getKey(), h.getValue());
    }
    JsonObject entry = JsonObject.builder().put("to", rcptTo).put("headers", extra.build()).build();
    lock.lock();
    try {
      forwards.add(entry);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Replies to the envelope sender, at most once, through opngw's send queue after the handler
   * returns (never to a bounce, an automatic message or a sender that failed DMARC).
   *
   * @throws IllegalStateException on a second reply
   * @throws IllegalArgumentException for invalid header fields
   */
  public void reply(EmailReply reply) {
    JsonObject.Builder out = JsonObject.builder();
    byte[] data = reply.raw();
    if (data != null) {
      out.put("raw", Base64.getEncoder().encodeToString(data));
    } else {
      out.putIfNotNull("subject", reply.subject())
          .putIfNotNull("text", reply.text())
          .putIfNotNull("html", reply.html());
      if (reply.headers() != null && !reply.headers().isEmpty()) {
        JsonObject.Builder h = JsonObject.builder();
        for (Map.Entry<String, String> e : reply.headers().entrySet()) {
          checkHeader(e.getKey(), e.getValue());
          h.put(e.getKey(), e.getValue());
        }
        out.put("headers", h.build());
      }
    }
    lock.lock();
    try {
      if (!replies.isEmpty()) {
        throw new IllegalStateException("reply() can be called once");
      }
      replies.add(out.build());
    } finally {
      lock.unlock();
    }
  }

  /**
   * The answer the calls make ({@code {}} for nothing): {@code {"reject"}}, or {@code {"forward"?,
   * "reply"?}}; a reject wins over everything else.
   */
  public JsonObject answer() {
    lock.lock();
    try {
      if (reject != null) {
        return JsonObject.builder().put("reject", reject).build();
      }
      JsonObject.Builder out = JsonObject.builder();
      if (!forwards.isEmpty()) {
        out.put("forward", new JsonArray(forwards));
      }
      if (!replies.isEmpty()) {
        out.put("reply", new JsonArray(replies));
      }
      return out.build();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public String toString() {
    return "EmailMessage(" + id + ", from " + from + " to " + to + ")";
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static void checkHeader(String name, String value) {
    if (name == null
        || name.isEmpty()
        || name.chars().anyMatch(c -> c == ' ' || c == ':' || c == '\r' || c == '\n')
        || value == null
        || value.indexOf('\r') >= 0
        || value.indexOf('\n') >= 0) {
      throw new IllegalArgumentException("header " + name + " is not valid");
    }
  }

  private static String string(JsonValue v) {
    return v instanceof JsonString s ? s.value() : null;
  }

  private static String text(JsonValue v) {
    return v instanceof JsonString s ? s.value() : v == null ? "" : Json.write(v);
  }

  private static long integer(JsonValue v, long otherwise) {
    if (v instanceof JsonNumber n && n.isInteger()) {
      try {
        return n.longValue();
      } catch (JsonException e) {
        return otherwise;
      }
    }
    return otherwise;
  }

  private static String orEmpty(String s) {
    return s == null ? "" : s;
  }

  private static String orNone(String s) {
    return s == null || s.isEmpty() ? "none" : s;
  }
}
