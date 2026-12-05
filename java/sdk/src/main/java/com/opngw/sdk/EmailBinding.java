package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An email binding (kind {@code email}): Cloudflare's {@code send_email} binding (opngw ADR-0117
 * §4).
 *
 * <pre>{@code
 * EmailBinding mail = env.email("mail");
 * EmailSendResult sent = mail.send(new EmailMessageBuilder()
 *     .from(new EmailAddress("noreply@example.com", "Shop")).to("a@example.com")
 *     .subject("Hi").text("Hello"));
 * mail.status(sent.messageId()).events();
 * }</pre>
 *
 * <p>The email service's refusals throw {@link EmailSendException} whose {@link
 * EmailSendException#code()} is Cloudflare's {@code E_*} code; a message that does not match the
 * interface throws {@link IllegalArgumentException} before any request. Safe for concurrent use.
 */
public final class EmailBinding {
  /** The longest idempotency key. */
  public static final int MAX_IDEMPOTENCY_KEY = 255;

  private static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

  /** A {@code Message-ID} of opngw's form, {@code <{uuid without dashes}@domain>}. */
  private static final Pattern OPNGW_MESSAGE_ID =
      Pattern.compile("<?([0-9a-fA-F]{32})@[^<>@\\s]+>?");

  private final Env env;
  private final String name;
  private final BindingConfig config;

  EmailBinding(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  private String url(String rest) {
    return env.baseUrl(name, config.url()) + "/v1/email/" + Transport.segment(name) + "/" + rest;
  }

  // --- the builder as the RPC takes it ---------------------------------------------------------

  private static JsonValue address(Object value, String what) {
    if (value instanceof String s) {
      if (s.isBlank()) {
        throw new IllegalArgumentException(what + " is an empty address");
      }
      return new JsonString(s);
    }
    if (value instanceof EmailAddress a) {
      if (a.email() == null || a.email().isBlank()) {
        throw new IllegalArgumentException(what + ": an EmailAddress needs an email");
      }
      if (a.name() == null) {
        throw new IllegalArgumentException(what + ": an EmailAddress needs a name");
      }
      return JsonObject.builder().put("address", a.email()).put("name", a.name()).build();
    }
    throw new IllegalArgumentException(what + " is a String or an EmailAddress");
  }

  private static JsonObject attachment(Attachment a, int i) {
    String what = "attachments[" + i + "]";
    if (a == null) {
      throw new IllegalArgumentException(what + " is an Attachment");
    }
    if (a.filename() == null || a.filename().isEmpty()) {
      throw new IllegalArgumentException(what + " needs a filename");
    }
    if (a.type() == null || a.type().isEmpty()) {
      throw new IllegalArgumentException(what + " needs a type");
    }
    String disposition = a.disposition() == null ? Attachment.ATTACHMENT : a.disposition();
    if (!disposition.equals(Attachment.ATTACHMENT) && !disposition.equals(Attachment.INLINE)) {
      throw new IllegalArgumentException(what + ": disposition is attachment or inline");
    }
    if (disposition.equals(Attachment.INLINE)
        && (a.contentId() == null || a.contentId().isEmpty())) {
      throw new IllegalArgumentException(what + ": an inline attachment needs a content id");
    }
    if (a.content() == null) {
      throw new IllegalArgumentException(what + ": content is base64 text");
    }
    JsonObject.Builder out =
        JsonObject.builder()
            .put("content", a.content())
            .put("filename", a.filename())
            .put("type", a.type())
            .put("disposition", disposition);
    if (a.contentId() != null) {
      out.put("content_id", a.contentId());
    }
    return out.build();
  }

  static JsonObject builderBody(EmailMessageBuilder message) {
    if (message.from == null) {
      throw new IllegalArgumentException("a message needs a from address");
    }
    JsonObject.Builder body = JsonObject.builder().put("from", address(message.from, "from"));
    int count = 0;
    for (Map.Entry<String, List<Object>> e :
        List.of(
            Map.entry("to", message.to),
            Map.entry("cc", message.cc),
            Map.entry("bcc", message.bcc))) {
      if (e.getValue().isEmpty()) {
        continue;
      }
      List<JsonValue> listed = new ArrayList<>();
      for (Object a : e.getValue()) {
        listed.add(address(a, e.getKey()));
      }
      count += listed.size();
      body.put(e.getKey(), new JsonArray(listed));
    }
    if (count == 0) {
      throw new IllegalArgumentException("a message needs at least one recipient in to, cc or bcc");
    }
    if (message.replyTo != null) {
      body.put("reply_to", address(message.replyTo, "replyTo"));
    }
    if (message.subject == null) {
      throw new IllegalArgumentException("a message needs a subject");
    }
    body.put("subject", message.subject);
    if (message.text != null) {
      body.put("text", message.text);
    }
    if (message.html != null) {
      body.put("html", message.html);
    }
    if (!message.headers.isEmpty()) {
      JsonObject.Builder headers = JsonObject.builder();
      message.headers.forEach(
          (k, v) -> {
            if (k == null || v == null) {
              throw new IllegalArgumentException("headers map names to values");
            }
            headers.put(k, v);
          });
      body.put("headers", headers.build());
    }
    if (!message.attachments.isEmpty()) {
      List<JsonValue> listed = new ArrayList<>();
      for (int i = 0; i < message.attachments.size(); i++) {
        listed.add(attachment(message.attachments.get(i), i));
      }
      body.put("attachments", new JsonArray(listed));
    }
    if (message.unsubscribe) {
      body.put("unsubscribe", true);
    }
    return body.build();
  }

  private static String checkKey(String key) {
    if (key != null && (key.isEmpty() || key.length() > MAX_IDEMPOTENCY_KEY)) {
      throw new IllegalArgumentException("an idempotency key has 1–255 characters");
    }
    return key;
  }

  private EmailSendResult post(String callName, JsonObject body, String key) {
    Call call = new Call("POST", url(callName)).binding(name).json(body);
    if (key != null) {
      call.header(IDEMPOTENCY_HEADER, key);
    }
    Response response = env.transport().send(call);
    if (response.status() < 200 || response.status() > 299) {
      OpngwException error = Transport.error(response, call);
      if (error instanceof TooLargeException) {
        // The proxy's own size limit, before the email service saw the message.
        throw new EmailSendException(
            "E_CONTENT_TOO_LARGE", error.message(), error.status(), name, null);
      }
      throw error;
    }
    JsonValue answer = Transport.json(response, name);
    String messageId = answer.get("message_id") instanceof JsonString s ? s.value() : null;
    if (messageId == null || messageId.isEmpty()) {
      throw Errors.unexpected(name, response.status(), "the answer has no message_id");
    }
    return new EmailSendResult(messageId);
  }

  // --- calls -----------------------------------------------------------------------------------

  /** Sends Cloudflare's message builder ({@link #send(EmailMessageBuilder, String)}). */
  public EmailSendResult send(EmailMessageBuilder message) {
    return send(message, null);
  }

  /**
   * Sends Cloudflare's message builder and answers once opngw has queued it.
   *
   * @param idempotencyKey 1–255 characters, else the message's own; {@code null} for none
   * @throws EmailSendException with Cloudflare's {@code E_*} code ({@code retryAfter} on {@code
   *     E_RATE_LIMIT_EXCEEDED})
   * @throws IllegalArgumentException for a message that does not match the interface (before any
   *     request)
   */
  public EmailSendResult send(EmailMessageBuilder message, String idempotencyKey) {
    if (message == null) {
      throw new IllegalArgumentException("send takes an EmailMessageBuilder or a RawEmail");
    }
    String key = checkKey(idempotencyKey != null ? idempotencyKey : message.idempotencyKey);
    return post("send", builderBody(message), key);
  }

  /** Sends a raw MIME message (Cloudflare's {@code EmailMessage}). */
  public EmailSendResult send(RawEmail message) {
    return send(message, null);
  }

  /**
   * Sends a raw MIME message (Cloudflare's {@code EmailMessage}).
   *
   * @param idempotencyKey 1–255 characters, else the message's own; {@code null} for none
   */
  public EmailSendResult send(RawEmail message, String idempotencyKey) {
    if (message == null) {
      throw new IllegalArgumentException("send takes an EmailMessageBuilder or a RawEmail");
    }
    return sendRaw(
        message.from(),
        message.to(),
        message.raw(),
        idempotencyKey != null ? idempotencyKey : message.idempotencyKey());
  }

  /** Sends a raw MIME message ({@link #sendRaw(String, List, String, String)}). */
  public EmailSendResult sendRaw(String from, List<String> to, String raw) {
    return sendRaw(from, to, raw, null);
  }

  /** Sends a raw MIME message given as bytes (read as UTF-8). */
  public EmailSendResult sendRaw(String from, List<String> to, byte[] raw, String idempotencyKey) {
    if (raw == null) {
      throw new IllegalArgumentException("a raw message is bytes or text");
    }
    return sendRaw(from, to, new String(raw, StandardCharsets.UTF_8), idempotencyKey);
  }

  /**
   * Sends a raw MIME message; {@code from} must be the address of its {@code From} header.
   *
   * @param to the envelope recipients (at least one)
   * @param idempotencyKey 1–255 characters, {@code null} for none
   * @throws EmailSendException with Cloudflare's {@code E_*} code
   * @throws IllegalArgumentException without a sender, recipients or message (before any request)
   */
  public EmailSendResult sendRaw(String from, List<String> to, String raw, String idempotencyKey) {
    if (from == null || from.isBlank()) {
      throw new IllegalArgumentException("a message needs a from address");
    }
    if (to == null || to.isEmpty() || to.stream().anyMatch(r -> r == null || r.isBlank())) {
      throw new IllegalArgumentException("a message needs at least one recipient");
    }
    String key = checkKey(idempotencyKey);
    if (raw == null || raw.isEmpty()) {
      throw new IllegalArgumentException("a raw message is empty");
    }
    List<JsonValue> recipients = new ArrayList<>();
    for (String r : to) {
      recipients.add(new JsonString(r));
    }
    JsonObject body =
        JsonObject.builder()
            .put("from", from)
            .put("recipients", new JsonArray(recipients))
            .put("mime_message", raw)
            .build();
    return post("send_raw", body, key);
  }

  /**
   * opngw's: the message (by its {@code messageId} or opngw's id) with its delivery events.
   *
   * @throws MessageNotFoundException for an unknown one
   */
  public EmailStatus status(String id) {
    if (id == null || id.isEmpty()) {
      throw Errors.invalid(name, "a message id must not be empty");
    }
    Matcher m = OPNGW_MESSAGE_ID.matcher(id);
    String wanted = m.matches() ? m.group(1).toLowerCase(Locale.ROOT) : id;
    JsonValue answer =
        env.transport()
            .sendJson(new Call("GET", url("messages/" + Transport.segment(wanted))).binding(name));
    JsonObject view = answer instanceof JsonObject o ? o : JsonObject.EMPTY;
    List<EmailEvent> events = new ArrayList<>();
    if (view.getArray("events") != null) {
      for (JsonValue e : view.getArray("events").elements()) {
        if (e instanceof JsonObject o) {
          events.add(
              new EmailEvent(
                  text(o.get("id")),
                  text(o.get("type")),
                  text(o.get("created_at")),
                  o.getString("recipient"),
                  o.getString("detail")));
        }
      }
    }
    List<String> recipients = new ArrayList<>();
    if (view.getArray("recipients") != null) {
      for (JsonValue r : view.getArray("recipients").elements()) {
        recipients.add(text(r));
      }
    }
    Map<String, JsonValue> rest = new LinkedHashMap<>(view.members());
    rest.remove("events");
    return new EmailStatus(
        text(view.get("id")),
        text(view.get("status")),
        text(view.get("from")),
        recipients,
        number(view.get("size")),
        number(view.get("attempts")),
        view.getString("last_error"),
        text(view.get("created_at")),
        view.getString("sent_at"),
        events,
        new JsonObject(rest));
  }

  private static String text(JsonValue value) {
    return WorkflowBinding.text(value);
  }

  private static long number(JsonValue value) {
    if (value instanceof JsonNumber n) {
      try {
        return n.longValue();
      } catch (RuntimeException e) {
        return 0;
      }
    }
    return 0;
  }

  @Override
  public String toString() {
    return "EmailBinding(" + name + ")";
  }
}
