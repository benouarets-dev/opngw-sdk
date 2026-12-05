package com.opngw.sdk.dev;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The dev runtime's email binding (opngw ADR-0117 §4, ADR-0108 §8): the calls {@code send} and
 * {@code send_raw} with the email service's checks and {@code E_*} codes, the deprecated call
 * {@code messages} (ADR-0108, removed in 0.3.0), the binding's policy as opngw applies it, and
 * every message kept instead of sent: its view, an {@code .eml} file under {@code
 * <dir>/email/<binding>/} and one log line on standard error.
 */
final class Mail {
  /** The largest request body the dev runtime takes for a message. */
  static final int MAX_EMAIL_BODY = 52 << 20;

  // Limits of the email service (opngw ADR-0117 §5).
  static final int MAX_MESSAGE_BYTES = 25 << 20;
  static final int MAX_RECIPIENTS = 50;
  static final int MAX_ATTACHMENTS = 32;
  static final int MAX_HEADER_VALUE = 2048;
  static final int MAX_HEADERS_BYTES = 16 * 1024;
  static final int MAX_LISTED_HEADERS = 20;
  static final int MAX_X_HEADER_NAME = 100;

  /** Headers a message may carry besides {@code X-…} ones (Cloudflare's allowlist). */
  static final Set<String> ALLOWED_HEADERS =
      Set.of(
          "in-reply-to",
          "references",
          "thread-index",
          "thread-topic",
          "list-unsubscribe",
          "list-unsubscribe-post",
          "list-id",
          "list-archive",
          "list-help",
          "list-owner",
          "list-post",
          "list-subscribe",
          "precedence",
          "auto-submitted",
          "content-language",
          "keywords",
          "comments",
          "importance",
          "priority",
          "sensitivity",
          "organization",
          "require-recipient-valid-since",
          "expires",
          "reply-by",
          "archived-at",
          "otp-token");

  /** Headers the builder's own fields set. */
  static final Set<String> API_FIELD_HEADERS =
      Set.of("from", "to", "cc", "bcc", "subject", "reply-to");

  /** The words some headers take (compared without case). */
  static final Map<String, List<String>> HEADER_VALUES =
      Map.of(
          "precedence", List.of("bulk", "list", "junk"),
          "importance", List.of("high", "normal", "low"),
          "priority", List.of("normal", "non-urgent", "urgent"),
          "sensitivity", List.of("personal", "private", "company-confidential"));

  private static final Pattern HEADER_NAME = Pattern.compile("[\\x21-\\x39\\x3b-\\x7e]+");
  private static final Pattern X_HEADER_NAME = Pattern.compile("x-[a-z0-9_-]+");
  private static final Pattern UNSUBSCRIBE_URI =
      Pattern.compile("<(https://|mailto:)[^<>\\s]+>", Pattern.CASE_INSENSITIVE);
  private static final Pattern ADDRESS = Pattern.compile("[^\\s@<>(),;:\"]+@[^\\s@<>(),;:\"]+");
  private static final Pattern NAMED_ADDRESS = Pattern.compile("\\s*(.*?)\\s*<([^<>]+)>\\s*");
  private static final Pattern HEADER_LINE = Pattern.compile("^[\\x21-\\x39\\x3b-\\x7e]+:");
  private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/\\s]*={0,2}\\s*");
  private static final Pattern NOT_ALNUM = Pattern.compile("[^A-Za-z0-9]");
  private static final DateTimeFormatter DATE =
      DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss xx", Locale.US)
          .withZone(ZoneOffset.UTC);

  private record Seen(byte[] body, String id) {}

  private record Sent(byte[] body, JsonObject answer) {}

  private final String name;
  private final DevBinding config;
  private final String dir;
  private final DevClock clock;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<String, JsonObject> views = new HashMap<>();
  private final Map<String, Seen> idempotency = new HashMap<>();
  private final Map<String, Sent> sent = new HashMap<>();
  private final Map<String, String> aliases = new HashMap<>();

  Mail(String name, DevBinding config, String dir, DevClock clock) {
    this.name = name;
    this.config = config;
    this.dir = dir;
    this.clock = clock;
  }

  /** Checks an email binding's fields when the runtime starts. */
  static void checkBinding(String name, DevBinding b) {
    String fixed = b.destinationAddress();
    List<String> listed = b.allowedDestinationAddresses();
    if (fixed != null && !fixed.isEmpty() && listed != null && !listed.isEmpty()) {
      throw new IllegalArgumentException(
          "dev: binding "
              + name
              + ": destination_address and allowed_destination_addresses exclude each other");
    }
  }

  private static Fail refuse(String code, String message) {
    return new Fail(400, code, message);
  }

  private static Fail refuse(String code, String message, int status) {
    return new Fail(status, code, message);
  }

  private static DevRuntime.Reply json(int status, JsonValue value, Map<String, String> extra) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("content-type", "application/json");
    if (extra != null) {
      h.putAll(extra);
    }
    return new DevRuntime.Reply(status, h, Json.writeBytes(value));
  }

  // --- the RPC -----------------------------------------------------------------------------------

  /** A call of {@code /v1/email/{name}/…}. */
  DevRuntime.Reply serve(String method, String tail, Map<String, String> headers, byte[] body) {
    String call = tail == null ? "" : tail;
    if (call.equals("send") || call.equals("send_raw")) {
      DevRuntime.allow(method, "POST");
      return send(call.equals("send_raw"), headers, body);
    }
    String[] parts = call.split("/", -1);
    if (!parts[0].equals("messages") || parts.length > 2) {
      throw Fail.unknownCall();
    }
    if (parts.length == 2) {
      DevRuntime.allow(method, "GET");
      String id = Util.pathUnescape(parts[1]);
      if (id == null) {
        throw Fail.invalid("the message id is not valid");
      }
      JsonObject view;
      lock.lock();
      try {
        id = aliases.getOrDefault(id.toLowerCase(Locale.ROOT), id);
        view = views.get(id);
      } finally {
        lock.unlock();
      }
      if (view == null) {
        throw new Fail(404, "message_not_found", "no message " + id);
      }
      JsonValue created = view.get("created_at");
      JsonObject.Builder out = JsonObject.builder();
      view.members().forEach(out::put);
      out.put(
          "events",
          JsonArray.of(
              JsonObject.builder()
                  .put("id", id + "-1")
                  .put("type", "queued")
                  .put("created_at", created)
                  .build(),
              JsonObject.builder()
                  .put("id", id + "-2")
                  .put("type", "sent")
                  .put("created_at", created)
                  .build()));
      return json(200, out.build(), null);
    }
    DevRuntime.allow(method, "POST");
    return deprecated(headers, body);
  }

  /** {@code POST …/messages} (ADR-0108's shape, removed in 0.3.0). */
  private DevRuntime.Reply deprecated(Map<String, String> headers, byte[] body) {
    if (body.length > MAX_EMAIL_BODY) {
      throw new Fail(413, "too_large", "the message is too large");
    }
    String key = headers.get("idempotency-key");
    if (key != null && (key.isEmpty() || key.length() > 255)) {
      throw Fail.invalid("Idempotency-Key has 1 to 255 characters");
    }
    if (key != null) {
      Seen seen;
      JsonObject view = null;
      lock.lock();
      try {
        seen = idempotency.get(key);
        if (seen != null) {
          view = views.get(seen.id());
        }
      } finally {
        lock.unlock();
      }
      if (seen != null) {
        if (!Arrays.equals(seen.body(), body)) {
          throw new Fail(409, "idempotency_conflict", "the key was used with another message");
        }
        return json(200, view, Map.of("idempotent-replayed", "true"));
      }
    }
    JsonValue parsed;
    if (body.length == 0) {
      parsed = JsonObject.EMPTY;
    } else {
      try {
        parsed = Json.parse(body);
      } catch (JsonException e) {
        throw Fail.invalid("the body is not valid JSON");
      }
    }
    if (!(parsed instanceof JsonObject data)) {
      throw Fail.invalid("the body is a JSON object");
    }
    JsonValue from = data.get("from");
    if (!(from instanceof JsonString fs) || fs.value().isEmpty()) {
      throw Fail.invalid("from is required");
    }
    String sender = fs.value();
    List<String> to = addressList(data.get("to"), "to");
    if (to.isEmpty()) {
      throw Fail.invalid("to names at least one recipient");
    }
    List<String> cc = List.of();
    List<String> bcc = List.of();
    if (!data.has("raw")) {
      if (!(data.get("subject") instanceof JsonString s) || s.value().isEmpty()) {
        throw Fail.invalid("subject is required");
      }
      if (!(data.get("text") instanceof JsonString) && !(data.get("html") instanceof JsonString)) {
        throw Fail.invalid("a message has text, html or both");
      }
      cc = addressList(data.get("cc"), "cc");
      bcc = addressList(data.get("bcc"), "bcc");
    }
    List<String> all = new ArrayList<>(to);
    all.addAll(cc);
    all.addAll(bcc);
    policy(sender, all, false);
    String id = Util.uuid4();
    byte[] raw =
        data.has("raw")
            ? b64decode(data.get("raw"), "raw")
            : legacyMime(data, id, sender, to, cc, clock.now());
    JsonObject view = keep(id, sender, all, raw, key, null);
    if (key != null) {
      lock.lock();
      try {
        idempotency.put(key, new Seen(body.clone(), id));
      } finally {
        lock.unlock();
      }
    }
    return json(202, view, null);
  }

  /** Records a message: its view, the {@code .eml} file and the log line. */
  private JsonObject keep(
      String id,
      String sender,
      List<String> recipients,
      byte[] raw,
      String key,
      Map<String, String> extra) {
    String now = Util.iso(clock.millis());
    List<JsonValue> listed = new ArrayList<>();
    recipients.forEach(r -> listed.add(new JsonString(r)));
    JsonObject.Builder v =
        JsonObject.builder()
            .put("id", id)
            .put("status", "sent")
            .put("from", sender)
            .put("recipients", new JsonArray(listed))
            .put("size", raw.length)
            .put("attempts", 1)
            .put("last_error", JsonNull.INSTANCE)
            .put("idempotency_key", key)
            .put("created_at", now)
            .put("updated_at", now)
            .put("sent_at", now);
    if (extra != null) {
      extra.forEach(v::put);
    }
    JsonObject view = v.build();
    Path path = null;
    if (dir != null) {
      Path folder = Path.of(dir, "email", name);
      path = folder.resolve(id + ".eml");
      try {
        Files.createDirectories(folder);
        Files.write(path, raw);
      } catch (IOException e) {
        throw new UncheckedIOException("dev: email " + name + ": " + e.getMessage(), e);
      }
    }
    lock.lock();
    try {
      views.put(id, view);
    } finally {
      lock.unlock();
    }
    System.err.println(
        "opngw dev: email "
            + name
            + ": "
            + id
            + " from "
            + sender
            + " to "
            + String.join(", ", recipients)
            + " ("
            + raw.length
            + " bytes)"
            + (path != null ? " -> " + path : ""));
    return view;
  }

  /**
   * {@code send} and {@code send_raw} (opngw ADR-0117 §1, §2, §5): the email service's checks and
   * {@code E_*} codes, answered {@code {message_id, queued, suppressed_recipients}}.
   */
  private DevRuntime.Reply send(boolean raw, Map<String, String> headers, byte[] body) {
    if (body.length > MAX_EMAIL_BODY) {
      throw refuse("E_CONTENT_TOO_LARGE", "the request is too large", 413);
    }
    String key = headers.get("idempotency-key");
    if (key != null && (key.isEmpty() || key.length() > 255)) {
      throw refuse("E_VALIDATION_ERROR", "Idempotency-Key has 1 to 255 characters");
    }
    if (key != null) {
      Sent seen;
      lock.lock();
      try {
        seen = sent.get(key);
      } finally {
        lock.unlock();
      }
      if (seen != null) {
        if (!Arrays.equals(seen.body(), body)) {
          throw refuse("E_VALIDATION_ERROR", "the key was used for another message", 409);
        }
        return json(200, seen.answer(), Map.of("idempotent-replayed", "true"));
      }
    }
    JsonValue tree;
    try {
      tree = Json.parse(body);
    } catch (JsonException e) {
      throw refuse("E_VALIDATION_ERROR", "the body is not valid JSON");
    }
    if (!(tree instanceof JsonObject data)) {
      throw refuse("E_VALIDATION_ERROR", "the body is a JSON object");
    }
    Parsed parsed = raw ? parseRaw(data) : parseBuilder(data, clock.now());
    String id = Util.uuid4();
    String simple = id.replace("-", "");
    String sender = parsed.sender();
    String headerId =
        parsed.messageId() != null
            ? parsed.messageId()
            : "<" + simple + "@" + sender.substring(sender.lastIndexOf('@') + 1) + ">";
    byte[] mime = parsed.mime().apply(headerId);
    if (mime.length > MAX_MESSAGE_BYTES) {
      throw refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB");
    }
    policy(sender, parsed.recipients(), true);
    keep(id, sender, parsed.recipients(), mime, key, Map.of("message_id", headerId));
    List<JsonValue> queued = new ArrayList<>();
    parsed.recipients().forEach(r -> queued.add(new JsonString(r)));
    JsonObject answer =
        JsonObject.builder()
            .put("message_id", headerId)
            .put("queued", new JsonArray(queued))
            .put("suppressed_recipients", JsonArray.EMPTY)
            .build();
    lock.lock();
    try {
      aliases.put(simple, id);
      aliases.put(headerId.toLowerCase(Locale.ROOT), id);
      if (key != null) {
        sent.put(key, new Sent(body.clone(), answer));
      }
    } finally {
      lock.unlock();
    }
    return json(200, answer, null);
  }

  // --- the policy --------------------------------------------------------------------------------

  /** The binding's policy; {@code cloudflare} picks ADR-0117's codes over ADR-0108's. */
  void policy(String sender, List<String> recipients, boolean cloudflare) {
    String senderCode = cloudflare ? "E_SENDER_NOT_VERIFIED" : "from_not_allowed";
    String recipientCode = cloudflare ? "E_RECIPIENT_NOT_ALLOWED" : "destination_not_allowed";
    List<String> allowed = config.allowedSenderAddresses();
    if (allowed != null && !allowed.isEmpty()) {
      String low = sender.toLowerCase(Locale.ROOT);
      String domain = low.substring(low.lastIndexOf('@') + 1);
      boolean ok = false;
      for (String a : allowed) {
        String al = a.toLowerCase(Locale.ROOT);
        if (al.equals(low) || (!a.contains("@") && al.equals(domain))) {
          ok = true;
          break;
        }
      }
      if (!ok) {
        throw new Fail(403, senderCode, sender + " is not an allowed sender");
      }
    }
    String fixed = config.destinationAddress();
    if (fixed != null && !fixed.isEmpty()) {
      for (String r : recipients) {
        if (!r.equalsIgnoreCase(fixed)) {
          throw new Fail(403, recipientCode, "every recipient must be " + fixed);
        }
      }
    }
    List<String> listed = config.allowedDestinationAddresses();
    if (listed != null && !listed.isEmpty()) {
      Set<String> lows = new HashSet<>();
      listed.forEach(a -> lows.add(a.toLowerCase(Locale.ROOT)));
      List<String> refused =
          recipients.stream().filter(r -> !lows.contains(r.toLowerCase(Locale.ROOT))).toList();
      if (!refused.isEmpty()) {
        throw new Fail(403, recipientCode, "not allowed recipients: " + String.join(", ", refused));
      }
    }
  }

  // --- Cloudflare's checks -----------------------------------------------------------------------

  private static int utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  /** Cloudflare's header rules (opngw ADR-0117 §5). */
  static void checkHeaders(JsonObject headers) {
    int total = 0;
    int listed = 0;
    int otp = 0;
    String unsubscribe = "";
    boolean unsubscribePost = false;
    for (Map.Entry<String, JsonValue> e : headers.members().entrySet()) {
      String name = e.getKey();
      if (!HEADER_NAME.matcher(name).matches()) {
        throw refuse("E_HEADER_NAME_INVALID", "invalid header name '" + name + "'");
      }
      String lower = name.toLowerCase(Locale.ROOT);
      if (API_FIELD_HEADERS.contains(lower)) {
        throw refuse("E_HEADER_USE_API_FIELD", "set " + name + " with the message's own field");
      }
      if (lower.startsWith("x-")) {
        if (lower.startsWith("x-opngw-")) {
          throw refuse("E_HEADER_NOT_ALLOWED", name + ": X-Opngw-* headers are reserved");
        }
        if (!X_HEADER_NAME.matcher(lower).matches() || utf8(name) > MAX_X_HEADER_NAME) {
          throw refuse("E_HEADER_NAME_INVALID", "invalid header name " + name);
        }
      } else if (ALLOWED_HEADERS.contains(lower)) {
        listed++;
        if (lower.equals("otp-token")) {
          otp++;
          if (otp > 1) {
            throw refuse("E_HEADER_NOT_ALLOWED", "at most one OTP-Token header");
          }
        }
      } else {
        throw refuse("E_HEADER_NOT_ALLOWED", "header " + name + " is not allowed");
      }
      if (!(e.getValue() instanceof JsonString s)
          || s.value().isBlank()
          || s.value().contains("\r")
          || s.value().contains("\n")) {
        throw refuse("E_HEADER_VALUE_INVALID", name + ": a value is one non-empty line");
      }
      String value = s.value();
      int size = utf8(value);
      if (size > MAX_HEADER_VALUE) {
        throw refuse("E_HEADER_VALUE_TOO_LONG", name + ": a value has at most 2048 bytes");
      }
      List<String> words = HEADER_VALUES.get(lower);
      if (words != null && !words.contains(value.strip().toLowerCase(Locale.ROOT))) {
        throw refuse("E_HEADER_VALUE_INVALID", name + " is one of " + String.join(", ", words));
      }
      if (lower.equals("list-unsubscribe")) {
        for (String u : value.split(",", -1)) {
          if (!UNSUBSCRIBE_URI.matcher(u.strip()).matches()) {
            throw refuse("E_HEADER_VALUE_INVALID", name + " lists <https://…> or <mailto:…> URIs");
          }
        }
        unsubscribe = value;
      }
      if (lower.equals("list-unsubscribe-post")) {
        if (!value.strip().equals("List-Unsubscribe=One-Click")) {
          throw refuse("E_HEADER_VALUE_INVALID", name + " is List-Unsubscribe=One-Click");
        }
        unsubscribePost = true;
      }
      total += utf8(name) + size;
    }
    if (unsubscribePost && !unsubscribe.toLowerCase(Locale.ROOT).contains("<https://")) {
      throw refuse(
          "E_HEADER_VALUE_INVALID", "List-Unsubscribe-Post needs an https List-Unsubscribe");
    }
    if (total > MAX_HEADERS_BYTES) {
      throw refuse("E_HEADERS_TOO_LARGE", "custom headers have at most 16 KB together");
    }
    if (listed > MAX_LISTED_HEADERS) {
      throw refuse("E_HEADERS_TOO_MANY", "at most 20 headers besides X-… ones");
    }
  }

  /** An address and how a header shows it. */
  private record Address(String address, String shown) {}

  /** One address ({@code a@x}, {@code Name <a@x>} or {@code {address|email, name?}}). */
  private static Address parseAddress(JsonValue value, String what) {
    String name = null;
    String address;
    if (value instanceof JsonString s) {
      Matcher m = NAMED_ADDRESS.matcher(s.value());
      boolean named = m.matches();
      address = (named ? m.group(2) : s.value()).strip();
      if (named && !m.group(1).isEmpty()) {
        name = m.group(1).replaceAll("^\"+|\"+$", "");
      }
    } else if (value instanceof JsonObject o) {
      JsonValue a = o.has("address") ? o.get("address") : o.get("email");
      if (!(a instanceof JsonString as)) {
        throw refuse("E_VALIDATION_ERROR", what + " needs an address");
      }
      address = as.value().strip();
      JsonValue rawName = o.get("name");
      if (rawName != null && !rawName.isNull() && !(rawName instanceof JsonString)) {
        throw refuse("E_VALIDATION_ERROR", what + ": name is a string");
      }
      if (rawName instanceof JsonString ns && !ns.value().isEmpty()) {
        name = ns.value();
      }
    } else {
      throw refuse("E_VALIDATION_ERROR", what + " is an address");
    }
    if (!ADDRESS.matcher(address).matches()) {
      throw refuse("E_VALIDATION_ERROR", what + ": '" + address + "' is not an address");
    }
    if (name != null && !name.isEmpty()) {
      String quoted = name.replace("\\", "\\\\").replace("\"", "\\\"");
      return new Address(address, "\"" + quoted + "\" <" + address + ">");
    }
    return new Address(address, address);
  }

  private static List<Address> parseAddresses(JsonValue value, String what) {
    if (value == null || value.isNull()) {
      return List.of();
    }
    List<JsonValue> items = value instanceof JsonArray a ? a.elements() : List.of(value);
    List<Address> out = new ArrayList<>();
    for (JsonValue v : items) {
      out.add(parseAddress(v, what));
    }
    return out;
  }

  /** Recipients without repeats (by address, without case): 1 to 50 of them. */
  private static List<String> distinct(List<String> addresses) {
    Set<String> seen = new HashSet<>();
    List<String> out = new ArrayList<>();
    for (String a : addresses) {
      if (seen.add(a.toLowerCase(Locale.ROOT))) {
        out.add(a);
      }
    }
    if (out.isEmpty()) {
      throw refuse("E_VALIDATION_ERROR", "a message needs at least one recipient");
    }
    if (out.size() > MAX_RECIPIENTS) {
      throw refuse("E_TOO_MANY_RECIPIENTS", "at most " + MAX_RECIPIENTS + " recipients");
    }
    return out;
  }

  /** A parsed message: sender, recipients, the MIME bytes for a Message-ID, its own Message-ID. */
  record Parsed(
      String sender, List<String> recipients, Function<String, byte[]> mime, String messageId) {}

  /** One MIME part: its header lines and its text. */
  private record Part(List<String> head, String text) {}

  private static String wrap76(String encoded) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < encoded.length(); i += 76) {
      out.append(encoded, i, Math.min(encoded.length(), i + 76)).append("\r\n");
    }
    return out.toString();
  }

  private static Part attachmentPart(JsonValue value, int i) {
    String what = "attachments[" + i + "]";
    if (!(value instanceof JsonObject o)) {
      throw refuse("E_VALIDATION_ERROR", what + " is an object");
    }
    JsonValue filename = o.get("filename");
    JsonValue kind = o.get("type");
    JsonValue disposition = o.get("disposition");
    JsonValue contentId = o.get("content_id");
    JsonValue content = o.get("content");
    if (!(filename instanceof JsonString fn) || fn.value().isBlank()) {
      throw refuse("E_VALIDATION_ERROR", what + " needs a filename");
    }
    if (!(kind instanceof JsonString k) || k.value().isBlank()) {
      throw refuse("E_VALIDATION_ERROR", what + " needs a type");
    }
    String disp = disposition instanceof JsonString d ? d.value() : null;
    if (!"attachment".equals(disp) && !"inline".equals(disp)) {
      throw refuse("E_VALIDATION_ERROR", what + ": disposition is attachment or inline");
    }
    String cid = contentId instanceof JsonString c && !c.value().isEmpty() ? c.value() : null;
    if (disp.equals("inline") && cid == null) {
      throw refuse("E_VALIDATION_ERROR", what + ": an inline attachment needs a content_id");
    }
    if (!(content instanceof JsonString cs) || !BASE64.matcher(cs.value()).matches()) {
      throw refuse("E_VALIDATION_ERROR", what + ": content is base64");
    }
    byte[] data;
    String compact = cs.value().replaceAll("\\s", "");
    try {
      if (compact.length() % 4 != 0) {
        throw new IllegalArgumentException("padding");
      }
      data = Base64.getDecoder().decode(compact);
    } catch (IllegalArgumentException e) {
      throw refuse("E_VALIDATION_ERROR", what + ": content is base64");
    }
    String safeName = fn.value().replace("\"", "");
    List<String> head = new ArrayList<>();
    head.add("Content-Type: " + k.value());
    head.add("Content-Disposition: " + disp + "; filename=\"" + safeName + "\"");
    if (cid != null) {
      head.add("Content-ID: <" + cid + ">");
    }
    head.add("Content-Transfer-Encoding: base64");
    return new Part(head, wrap76(Base64.getEncoder().encodeToString(data)));
  }

  private static String crlf(String text) {
    return text.replace("\r\n", "\n").replace("\n", "\r\n");
  }

  private static byte[] mimeOf(List<String> head, List<Part> parts, String messageId) {
    if (parts.size() == 1) {
      Part p = parts.get(0);
      List<String> lines = new ArrayList<>(head);
      lines.addAll(p.head());
      return (String.join("\r\n", lines) + "\r\n\r\n" + crlf(p.text()))
          .getBytes(StandardCharsets.UTF_8);
    }
    String boundary = "opngw-" + NOT_ALNUM.matcher(messageId).replaceAll("");
    List<String> lines = new ArrayList<>(head);
    lines.add("Content-Type: multipart/mixed; boundary=\"" + boundary + "\"");
    StringBuilder out = new StringBuilder(String.join("\r\n", lines)).append("\r\n\r\n");
    for (Part p : parts) {
      out.append("--")
          .append(boundary)
          .append("\r\n")
          .append(String.join("\r\n", p.head()))
          .append("\r\n\r\n")
          .append(crlf(p.text()))
          .append("\r\n");
    }
    out.append("--").append(boundary).append("--\r\n");
    return out.toString().getBytes(StandardCharsets.UTF_8);
  }

  /** Cloudflare's builder (opngw ADR-0117 §1). */
  static Parsed parseBuilder(JsonObject data, Instant now) {
    Address sender = parseAddress(data.get("from"), "from");
    List<Address> to = parseAddresses(data.get("to"), "to");
    List<Address> cc = parseAddresses(data.get("cc"), "cc");
    List<Address> bcc = parseAddresses(data.get("bcc"), "bcc");
    List<String> all = new ArrayList<>();
    for (List<Address> list : List.of(to, cc, bcc)) {
      list.forEach(a -> all.add(a.address()));
    }
    List<String> recipients = distinct(all);
    JsonValue replyTo = data.get("reply_to");
    String replyToShown =
        replyTo == null || replyTo.isNull() ? null : parseAddress(replyTo, "reply_to").shown();
    if (!(data.get("subject") instanceof JsonString subjectValue)
        || subjectValue.value().isBlank()
        || subjectValue.value().length() > 998
        || subjectValue.value().contains("\r")
        || subjectValue.value().contains("\n")) {
      throw refuse("E_VALIDATION_ERROR", "subject is one line of 1–998 characters");
    }
    String subject = subjectValue.value();
    Map<String, String> bodies = new LinkedHashMap<>();
    for (String kind : List.of("text", "html")) {
      JsonValue value = data.get(kind);
      if (value != null && !value.isNull() && !(value instanceof JsonString)) {
        throw refuse("E_VALIDATION_ERROR", kind + " is a string");
      }
      if (value instanceof JsonString s && !s.value().isEmpty()) {
        bodies.put(kind, s.value());
      }
    }
    if (bodies.isEmpty()) {
      throw refuse("E_VALIDATION_ERROR", "a message needs text or html");
    }
    JsonValue rawHeaders = data.get("headers");
    JsonObject headers;
    if (rawHeaders == null || rawHeaders.isNull()) {
      headers = JsonObject.EMPTY;
    } else if (rawHeaders instanceof JsonObject h) {
      headers = h;
    } else {
      throw refuse("E_VALIDATION_ERROR", "headers is an object");
    }
    checkHeaders(headers);
    JsonValue rawAttachments = data.get("attachments");
    List<JsonValue> attachments;
    if (rawAttachments == null || rawAttachments.isNull()) {
      attachments = List.of();
    } else if (rawAttachments instanceof JsonArray a) {
      attachments = a.elements();
    } else {
      throw refuse("E_VALIDATION_ERROR", "attachments is a list");
    }
    if (attachments.size() > MAX_ATTACHMENTS) {
      throw refuse("E_TOO_MANY_ATTACHMENTS", "at most " + MAX_ATTACHMENTS + " attachments");
    }
    List<Part> parts = new ArrayList<>();
    bodies.forEach(
        (kind, text) ->
            parts.add(
                new Part(
                    List.of(
                        "Content-Type: text/"
                            + (kind.equals("text") ? "plain" : "html")
                            + "; charset=utf-8",
                        "Content-Transfer-Encoding: 8bit"),
                    text)));
    for (int i = 0; i < attachments.size(); i++) {
      parts.add(attachmentPart(attachments.get(i), i));
    }
    JsonValue unsubscribe = data.get("unsubscribe");
    if (unsubscribe != null && !unsubscribe.isNull() && !(unsubscribe instanceof JsonBoolean)) {
      throw refuse("E_VALIDATION_ERROR", "unsubscribe is a boolean");
    }
    if (JsonBoolean.TRUE.equals(unsubscribe) && recipients.size() != 1) {
      throw refuse("E_VALIDATION_ERROR", "unsubscribe needs exactly one recipient");
    }
    String date = DATE.format(now);
    Function<String, byte[]> mime =
        messageId -> {
          List<String> head = new ArrayList<>();
          head.add("From: " + sender.shown());
          if (!to.isEmpty()) {
            head.add("To: " + String.join(", ", to.stream().map(Address::shown).toList()));
          }
          if (!cc.isEmpty()) {
            head.add("Cc: " + String.join(", ", cc.stream().map(Address::shown).toList()));
          }
          if (replyToShown != null) {
            head.add("Reply-To: " + replyToShown);
          }
          head.add("Subject: " + subject);
          head.add("Date: " + date);
          head.add("Message-ID: " + messageId);
          head.add("MIME-Version: 1.0");
          headers.members().forEach((k, v) -> head.add(k + ": " + ((JsonString) v).value()));
          return mimeOf(head, parts, messageId);
        };
    return new Parsed(sender.address(), recipients, mime, null);
  }

  /** A raw message {@code {from, recipients, mime_message}} (opngw ADR-0117 §2). */
  static Parsed parseRaw(JsonObject data) {
    if (!(data.get("from") instanceof JsonString)) {
      throw refuse("E_VALIDATION_ERROR", "from is an address");
    }
    String sender = parseAddress(data.get("from"), "from").address();
    if (!(data.get("recipients") instanceof JsonArray listed)
        || !listed.elements().stream().allMatch(r -> r instanceof JsonString)) {
      throw refuse("E_VALIDATION_ERROR", "recipients is a list of addresses");
    }
    List<String> all = new ArrayList<>();
    for (JsonValue r : listed.elements()) {
      all.add(parseAddress(r, "recipients").address());
    }
    List<String> recipients = distinct(all);
    if (!(data.get("mime_message") instanceof JsonString t) || t.value().isEmpty()) {
      throw refuse("E_VALIDATION_ERROR", "mime_message is the MIME message");
    }
    String text = t.value();
    byte[] raw = text.getBytes(StandardCharsets.UTF_8);
    if (raw.length > MAX_MESSAGE_BYTES) {
      throw refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB");
    }
    String head = text.split("\r?\n\r?\n", 2)[0];
    String[] lines = head.split("\r?\n", -1);
    boolean valid = HEADER_LINE.matcher(lines[0]).find();
    for (String line : lines) {
      valid =
          valid
              && (HEADER_LINE.matcher(line).find()
                  || line.startsWith(" ")
                  || line.startsWith("\t"));
    }
    if (!valid) {
      throw refuse("E_VALIDATION_ERROR", "mime_message is not a MIME message");
    }
    boolean hasFrom = false;
    String existing = null;
    for (String line : lines) {
      String low = line.toLowerCase(Locale.ROOT);
      hasFrom = hasFrom || low.startsWith("from:");
      if (existing == null && low.startsWith("message-id:")) {
        existing = line.substring(line.indexOf(':') + 1).strip();
      }
    }
    if (!hasFrom) {
      throw refuse("E_FIELD_MISSING", "the message has no From header");
    }
    String own = existing;
    Function<String, byte[]> mime =
        messageId -> {
          if (own != null) {
            return raw.clone();
          }
          byte[] prefix = ("Message-ID: " + messageId + "\r\n").getBytes(StandardCharsets.UTF_8);
          byte[] out = Arrays.copyOf(prefix, prefix.length + raw.length);
          System.arraycopy(raw, 0, out, prefix.length, raw.length);
          return out;
        };
    return new Parsed(sender, recipients, mime, existing);
  }

  // --- ADR-0108's shape --------------------------------------------------------------------------

  private static byte[] b64decode(JsonValue value, String what) {
    if (!(value instanceof JsonString s)) {
      throw Fail.invalid(what + " is base64 text");
    }
    try {
      if (s.value().length() % 4 != 0) {
        throw new IllegalArgumentException("padding");
      }
      return Base64.getDecoder().decode(s.value());
    } catch (IllegalArgumentException e) {
      throw Fail.invalid(what + " is not valid base64");
    }
  }

  private static List<String> addressList(JsonValue value, String what) {
    if (value == null || value.isNull()) {
      return List.of();
    }
    List<JsonValue> items = value instanceof JsonString ? List.of(value) : null;
    if (value instanceof JsonArray a) {
      items = a.elements();
    }
    if (items == null
        || !items.stream().allMatch(v -> v instanceof JsonString s && !s.value().isEmpty())) {
      throw Fail.invalid(what + " is an address or a list of addresses");
    }
    return items.stream().map(v -> ((JsonString) v).value()).toList();
  }

  private static byte[] legacyMime(
      JsonObject data, String id, String sender, List<String> to, List<String> cc, Instant now) {
    List<String> lines = new ArrayList<>();
    lines.add("From: " + sender);
    lines.add("To: " + String.join(", ", to));
    if (!cc.isEmpty()) {
      lines.add("Cc: " + String.join(", ", cc));
    }
    if (data.get("reply_to") instanceof JsonString r) {
      lines.add("Reply-To: " + r.value());
    }
    lines.add("Subject: " + data.getString("subject"));
    lines.add("Date: " + DATE.format(now));
    lines.add("Message-ID: <" + id + "@opngw.dev>");
    lines.add("MIME-Version: 1.0");
    if (data.get("headers") instanceof JsonObject extra) {
      extra
          .members()
          .forEach(
              (k, v) ->
                  lines.add(k + ": " + (v instanceof JsonString s ? s.value() : Json.write(v))));
    }
    List<Part> parts = new ArrayList<>();
    for (String kind : List.of("text", "html")) {
      if (data.get(kind) instanceof JsonString s) {
        String type = kind.equals("text") ? "text/plain" : "text/html";
        parts.add(
            new Part(
                List.of(
                    "Content-Type: " + type + "; charset=utf-8", "Content-Transfer-Encoding: 8bit"),
                crlf(s.value())));
      }
    }
    JsonValue rawAttachments = data.get("attachments");
    List<JsonValue> attachments = List.of();
    if (rawAttachments != null && !rawAttachments.isNull()) {
      if (!(rawAttachments instanceof JsonArray a)) {
        throw Fail.invalid("attachments is a list");
      }
      attachments = a.elements();
    }
    for (JsonValue a : attachments) {
      if (!(a instanceof JsonObject o) || !(o.get("filename") instanceof JsonString fn)) {
        throw Fail.invalid("an attachment has a filename and content");
      }
      byte[] content = b64decode(o.get("content"), "an attachment's content");
      String disposition =
          o.get("disposition") instanceof JsonString d && !d.value().isEmpty()
              ? d.value()
              : "attachment";
      String type =
          o.get("content_type") instanceof JsonString t && !t.value().isEmpty()
              ? t.value()
              : "application/octet-stream";
      List<String> head = new ArrayList<>();
      head.add("Content-Type: " + type);
      head.add("Content-Disposition: " + disposition + "; filename=\"" + fn.value() + "\"");
      if (o.get("content_id") instanceof JsonString c && !c.value().isEmpty()) {
        head.add("Content-ID: <" + c.value() + ">");
      }
      head.add("Content-Transfer-Encoding: base64");
      String encoded = Base64.getEncoder().encodeToString(content);
      List<String> chunks = new ArrayList<>();
      for (int i = 0; i < encoded.length(); i += 76) {
        chunks.add(encoded.substring(i, Math.min(encoded.length(), i + 76)));
      }
      parts.add(new Part(head, String.join("\r\n", chunks)));
    }
    if (parts.size() == 1 && attachments.isEmpty()) {
      List<String> out = new ArrayList<>(lines);
      out.addAll(parts.get(0).head());
      out.add("");
      out.add(parts.get(0).text());
      return String.join("\r\n", out).getBytes(StandardCharsets.UTF_8);
    }
    String boundary = "opngw-" + id;
    List<String> out = new ArrayList<>(lines);
    out.add("Content-Type: multipart/mixed; boundary=\"" + boundary + "\"");
    out.add("");
    for (Part p : parts) {
      out.add("--" + boundary);
      out.addAll(p.head());
      out.add("");
      out.add(p.text());
    }
    out.add("--" + boundary + "--");
    out.add("");
    return String.join("\r\n", out).getBytes(StandardCharsets.UTF_8);
  }
}
