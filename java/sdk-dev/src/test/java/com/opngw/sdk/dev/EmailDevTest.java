package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.Attachment;
import com.opngw.sdk.EmailAddress;
import com.opngw.sdk.EmailBinding;
import com.opngw.sdk.EmailMessageBuilder;
import com.opngw.sdk.EmailSendException;
import com.opngw.sdk.EmailSendResult;
import com.opngw.sdk.EmailStatus;
import com.opngw.sdk.Env;
import com.opngw.sdk.Kind;
import com.opngw.sdk.MessageNotFoundException;
import com.opngw.sdk.RawEmail;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The dev runtime's email binding (test_email_binding.py, dev/email_test.go). */
class EmailDevTest {
  static DevRuntime.Builder dev() {
    return DevRuntime.builder()
        .clock(DevClock.virtual(DevRuntimeTest.START))
        .binding(
            "mail",
            DevBinding.builder(Kind.EMAIL)
                .allowedSenderAddresses(List.of("noreply@example.com", "example.org"))
                .allowedDestinationAddresses(List.of("Ada@example.com", "bob@example.com"))
                .build())
        .binding(
            "ops", DevBinding.builder(Kind.EMAIL).destinationAddress("ops@example.com").build())
        .binding("open", DevBinding.of(Kind.EMAIL));
  }

  static EmailMessageBuilder simple(String from, String to) {
    return new EmailMessageBuilder().from(from).to(to).subject("Hi").text("Hello");
  }

  @Test
  void keepsMessagesAndAppliesThePolicy(@TempDir Path dir) throws Exception {
    try (DevRuntime r = dev().dir(dir.toString()).start();
        Env env = r.env()) {
      EmailBinding mail = env.email("mail");
      EmailMessageBuilder message =
          new EmailMessageBuilder()
              .from(new EmailAddress("NoReply@example.com", "Shop"))
              .to("ada@example.com")
              .bcc("bob@example.com")
              .subject("Receipt")
              .text("Thanks")
              .header("X-Order", "7")
              .header("List-Unsubscribe", "<https://example.com/u>")
              .attachment(
                  Attachment.of("hi".getBytes(StandardCharsets.UTF_8), "a.txt", "text/plain"))
              .idempotencyKey("order-7");
      EmailSendResult sent = mail.send(message);
      assertTrue(sent.messageId().matches("<[0-9a-f]{32}@example\\.com>"), sent.messageId());
      EmailStatus status = mail.status(sent.messageId());
      assertEquals(List.of("ada@example.com", "bob@example.com"), status.recipients());
      assertEquals(List.of("queued", "sent"), status.events().stream().map(e -> e.type()).toList());
      byte[] eml = Files.readAllBytes(dir.resolve("email/mail/" + status.id() + ".eml"));
      String text = new String(eml, StandardCharsets.UTF_8);
      assertTrue(text.contains("From: \"Shop\" <NoReply@example.com>\r\n"), text);
      assertTrue(text.contains("To: ada@example.com\r\n"), text);
      assertTrue(text.contains("Message-ID: " + sent.messageId() + "\r\n"), text);
      assertTrue(text.contains("Date: Fri, 04 Dec 2026 10:00:00 +0000\r\n"), text);
      assertTrue(text.contains("X-Order: 7\r\n"), text);
      assertFalse(text.contains("bob@example.com"), text);
      assertTrue(text.contains("Content-Disposition: attachment; filename=\"a.txt\""), text);
      assertTrue(text.contains(Base64.getEncoder().encodeToString("hi".getBytes())), text);
      assertEquals(eml.length, status.size());

      assertEquals(sent, mail.send(message));
      EmailSendException conflict =
          assertThrows(
              EmailSendException.class,
              () -> mail.send(simple("noreply@example.com", "ada@example.com"), "order-7"));
      assertEquals("E_VALIDATION_ERROR", conflict.code());
      assertEquals(409, conflict.status());

      String raw = "From: noreply@example.com\r\nSubject: raw\r\n\r\nbody\r\n";
      EmailSendResult sentRaw =
          mail.sendRaw("noreply@example.com", List.of("ada@example.com"), raw);
      EmailStatus rawStatus = mail.status(sentRaw.messageId());
      assertEquals(
          "Message-ID: " + sentRaw.messageId() + "\r\n" + raw,
          Files.readString(dir.resolve("email/mail/" + rawStatus.id() + ".eml")));
      String own = "Message-ID: <own@example.org>\r\nFrom: x@example.org\r\n\r\nbody\r\n";
      assertEquals(
          "<own@example.org>",
          mail.send(RawEmail.of("x@example.org", "bob@example.com", own)).messageId());

      EmailSendException sender =
          assertThrows(
              EmailSendException.class,
              () -> mail.send(simple("eve@example.net", "ada@example.com")));
      assertEquals("E_SENDER_NOT_VERIFIED", sender.code());
      assertEquals(403, sender.status());
      EmailSendException dest =
          assertThrows(
              EmailSendException.class,
              () ->
                  mail.sendRaw(
                      "noreply@example.com", List.of("ada@example.com", "eve@example.com"), raw));
      assertEquals("E_RECIPIENT_NOT_ALLOWED", dest.code());
      assertEquals(403, dest.status());
      EmailBinding ops = env.email("ops");
      String mime = "From: x@anywhere.com\r\n\r\nx";
      assertFalse(
          ops.sendRaw("x@anywhere.com", List.of("OPS@example.com"), mime).messageId().isEmpty());
      assertThrows(
          EmailSendException.class,
          () -> ops.sendRaw("x@anywhere.com", List.of("other@example.com"), mime));
      assertThrows(MessageNotFoundException.class, () -> mail.status("nope"));
    }
  }

  static Map<String, Object> builder(Map<String, Object> changes) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("from", "a@example.com");
    m.put("to", List.of("b@example.org"));
    m.put("subject", "Hi");
    m.put("text", "Hello");
    m.putAll(changes);
    return m;
  }

  static String code(DevRuntime r, String call, Object body) {
    DevRuntime.Reply reply =
        r.answer("POST", "/v1/email/open/" + call, Map.of(), Json.writeBytes(Json.from(body)));
    return reply.status() == 200 ? "ok" : reply.headers().get("x-opngw-error");
  }

  static Map<String, Object> attachment(String content) {
    Map<String, Object> a = new LinkedHashMap<>();
    a.put("content", content);
    a.put("filename", "a.txt");
    a.put("type", "text/plain");
    a.put("disposition", "attachment");
    return a;
  }

  @Test
  void limitsAndHeaderRules() {
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      many.add("r" + i + "@example.org");
    }
    Map<String, Object> listed = new LinkedHashMap<>();
    for (String n :
        List.of(
            "List-Id",
            "List-Archive",
            "List-Help",
            "List-Owner",
            "List-Post",
            "List-Subscribe",
            "Keywords",
            "Comments",
            "Organization",
            "Expires",
            "Reply-By",
            "Archived-At",
            "In-Reply-To",
            "References",
            "Thread-Index",
            "Thread-Topic",
            "Auto-Submitted",
            "Content-Language",
            "Require-Recipient-Valid-Since",
            "OTP-Token")) {
      listed.put(n, "v");
    }
    listed.put("Precedence", "bulk");
    Map<String, Object> large = new LinkedHashMap<>();
    for (int i = 0; i < 9; i++) {
      large.put("X-H" + i, "v".repeat(2000));
    }
    Map<String, Object> ok = attachment("aGk=");
    List<Object> attachments33 = new ArrayList<>();
    for (int i = 0; i < 33; i++) {
      attachments33.add(ok);
    }
    String big = Base64.getEncoder().encodeToString(new byte[26 << 20]);
    List<Map.Entry<Map<String, Object>, String>> cases =
        List.of(
            Map.entry(builder(Map.of("to", many)), "E_TOO_MANY_RECIPIENTS"),
            Map.entry(
                builder(
                    Map.of(
                        "to", many.subList(0, 20),
                        "cc", many.subList(20, 40),
                        "bcc", many.subList(40, 51))),
                "E_TOO_MANY_RECIPIENTS"),
            Map.entry(builder(Map.of("attachments", attachments33)), "E_TOO_MANY_ATTACHMENTS"),
            Map.entry(builder(Map.of("subject", "")), "E_VALIDATION_ERROR"),
            Map.entry(builder(Map.of("subject", "x".repeat(999))), "E_VALIDATION_ERROR"),
            Map.entry(builder(Map.of("text", "")), "E_VALIDATION_ERROR"),
            Map.entry(builder(Map.of("to", "not an address")), "E_VALIDATION_ERROR"),
            Map.entry(
                builder(Map.of("attachments", List.of(attachment("*no*")))), "E_VALIDATION_ERROR"),
            Map.entry(
                builder(Map.of("attachments", List.of(attachment("aGk")))), "E_VALIDATION_ERROR"),
            Map.entry(builder(Map.of("headers", Map.of("Received", "x"))), "E_HEADER_NOT_ALLOWED"),
            Map.entry(
                builder(Map.of("headers", Map.of("Message-ID", "<x@y>"))), "E_HEADER_NOT_ALLOWED"),
            Map.entry(
                builder(Map.of("headers", Map.of("X-Opngw-Tenant", "x"))), "E_HEADER_NOT_ALLOWED"),
            Map.entry(
                builder(Map.of("headers", Map.of("OTP-Token", "1", "otp-token", "2"))),
                "E_HEADER_NOT_ALLOWED"),
            Map.entry(builder(Map.of("headers", Map.of("Subject", "x"))), "E_HEADER_USE_API_FIELD"),
            Map.entry(
                builder(Map.of("headers", Map.of("reply-to", "x@y.z"))), "E_HEADER_USE_API_FIELD"),
            Map.entry(
                builder(Map.of("headers", Map.of("X-A", "a\r\nBcc: x@y.z"))),
                "E_HEADER_VALUE_INVALID"),
            Map.entry(builder(Map.of("headers", Map.of("X-A", " "))), "E_HEADER_VALUE_INVALID"),
            Map.entry(
                builder(Map.of("headers", Map.of("Importance", "extreme"))),
                "E_HEADER_VALUE_INVALID"),
            Map.entry(
                builder(Map.of("headers", Map.of("List-Unsubscribe", "<http://x.test/u>"))),
                "E_HEADER_VALUE_INVALID"),
            Map.entry(
                builder(
                    Map.of(
                        "headers", Map.of("List-Unsubscribe-Post", "List-Unsubscribe=One-Click"))),
                "E_HEADER_VALUE_INVALID"),
            Map.entry(
                builder(Map.of("headers", Map.of("X-A", "v".repeat(2049)))),
                "E_HEADER_VALUE_TOO_LONG"),
            Map.entry(builder(Map.of("headers", Map.of("X-Ä", "v"))), "E_HEADER_NAME_INVALID"),
            Map.entry(builder(Map.of("headers", Map.of("X-a.b", "v"))), "E_HEADER_NAME_INVALID"),
            Map.entry(
                builder(Map.of("headers", Map.of("X-" + "n".repeat(99), "v"))),
                "E_HEADER_NAME_INVALID"),
            Map.entry(builder(Map.of("headers", large)), "E_HEADERS_TOO_LARGE"),
            Map.entry(builder(Map.of("headers", listed)), "E_HEADERS_TOO_MANY"),
            Map.entry(
                builder(Map.of("attachments", List.of(attachment(big)))), "E_CONTENT_TOO_LARGE"),
            Map.entry(
                builder(Map.of("unsubscribe", true, "to", many.subList(0, 2))),
                "E_VALIDATION_ERROR"));
    try (DevRuntime r = dev().start()) {
      for (Map.Entry<Map<String, Object>, String> c : cases) {
        assertEquals(c.getValue(), code(r, "send", c.getKey()), c.getValue());
      }
      List<Object> attachments32 = new ArrayList<>();
      for (int i = 0; i < 32; i++) {
        attachments32.add(ok);
      }
      Map<String, Object> headers = new LinkedHashMap<>();
      headers.put("List-Unsubscribe", "<https://example.com/u>, <mailto:u@example.com>");
      headers.put("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
      headers.put("Precedence", "Bulk");
      headers.put("X-Ok_1", "v");
      assertEquals(
          "ok",
          code(
              r,
              "send",
              builder(
                  Map.of(
                      "to", many.subList(0, 50),
                      "attachments", attachments32,
                      "headers", headers))));
      for (Object[] c :
          List.of(
              new Object[] {List.of("b@example.org"), "no headers here", "E_VALIDATION_ERROR"},
              new Object[] {List.of("b@example.org"), "Subject: x\r\n\r\nbody", "E_FIELD_MISSING"},
              new Object[] {many, "From: a@example.com\r\n\r\nx", "E_TOO_MANY_RECIPIENTS"})) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", "a@example.com");
        body.put("recipients", c[0]);
        body.put("mime_message", c[1]);
        assertEquals(c[2], code(r, "send_raw", body));
      }
      DevRuntime.Reply notJson =
          r.answer("POST", "/v1/email/open/send", Map.of(), "{".getBytes(StandardCharsets.UTF_8));
      assertEquals("E_VALIDATION_ERROR", notJson.headers().get("x-opngw-error"));
      DevRuntime.Reply key =
          r.answer(
              "POST",
              "/v1/email/open/send",
              Map.of("idempotency-key", "k".repeat(256)),
              Json.writeBytes(Json.from(builder(Map.of()))));
      assertEquals("E_VALIDATION_ERROR", key.headers().get("x-opngw-error"));
      assertEquals(405, r.answer("GET", "/v1/email/open/send", Map.of(), new byte[0]).status());
      assertEquals(404, r.answer("POST", "/v1/email/open/nope", Map.of(), new byte[0]).status());
    }
  }

  @Test
  void theDeprecatedMessagesCall(@TempDir Path dir) throws Exception {
    try (DevRuntime r = dev().dir(dir.toString()).start()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("from", "noreply@example.com");
      m.put("to", "ada@example.com");
      m.put("cc", List.of("bob@example.com"));
      m.put("subject", "Old");
      m.put("text", "line\nnext");
      m.put("attachments", List.of(Map.of("filename", "a.txt", "content", "aGk=")));
      byte[] body = Json.writeBytes(Json.from(m));
      DevRuntime.Reply sent =
          r.answer("POST", "/v1/email/mail/messages", Map.of("idempotency-key", "k1"), body);
      assertEquals(202, sent.status());
      JsonValue view = Json.parse(sent.body());
      String id = view.get("id").asString();
      assertEquals(
          List.of("ada@example.com", "bob@example.com"),
          ((JsonArray) view.get("recipients"))
              .elements().stream().map(JsonValue::asString).toList());
      String eml = Files.readString(dir.resolve("email/mail/" + id + ".eml"));
      assertTrue(eml.contains("Message-ID: <" + id + "@opngw.dev>\r\n"), eml);
      assertTrue(eml.contains("Cc: bob@example.com\r\n"), eml);
      assertTrue(eml.contains("line\r\nnext"), eml);
      assertTrue(eml.contains("Content-Type: application/octet-stream"), eml);
      DevRuntime.Reply again =
          r.answer("POST", "/v1/email/mail/messages", Map.of("idempotency-key", "k1"), body);
      assertEquals(200, again.status());
      assertEquals("true", again.headers().get("idempotent-replayed"));
      DevRuntime.Reply conflict =
          r.answer(
              "POST",
              "/v1/email/mail/messages",
              Map.of("idempotency-key", "k1"),
              "{}".getBytes(StandardCharsets.UTF_8));
      assertEquals("idempotency_conflict", conflict.headers().get("x-opngw-error"));
      DevRuntime.Reply status =
          r.answer("GET", "/v1/email/mail/messages/" + id, Map.of(), new byte[0]);
      JsonObject s = (JsonObject) Json.parse(status.body());
      assertEquals(2, s.getArray("events").size());
      m.put("from", "eve@example.net");
      DevRuntime.Reply refused =
          r.answer("POST", "/v1/email/mail/messages", Map.of(), Json.writeBytes(Json.from(m)));
      assertEquals(403, refused.status());
      assertEquals("from_not_allowed", refused.headers().get("x-opngw-error"));
      Map<String, Object> raw = new LinkedHashMap<>();
      raw.put("from", "noreply@example.com");
      raw.put("to", "ops@example.com");
      raw.put("raw", Base64.getEncoder().encodeToString("From: x\r\n\r\nx".getBytes()));
      DevRuntime.Reply ops =
          r.answer("POST", "/v1/email/ops/messages", Map.of(), Json.writeBytes(Json.from(raw)));
      assertEquals(202, ops.status());
      String opsId = Json.parse(ops.body()).get("id").asString();
      assertArrayEquals(
          "From: x\r\n\r\nx".getBytes(),
          Files.readAllBytes(dir.resolve("email/ops/" + opsId + ".eml")));
      raw.put("to", "eve@example.com");
      DevRuntime.Reply notOps =
          r.answer("POST", "/v1/email/ops/messages", Map.of(), Json.writeBytes(Json.from(raw)));
      assertEquals("destination_not_allowed", notOps.headers().get("x-opngw-error"));
      assertEquals(
          400,
          r.answer(
                  "POST",
                  "/v1/email/ops/messages",
                  Map.of(),
                  "{\"from\":\"a@b.c\"}".getBytes(StandardCharsets.UTF_8))
              .status());
    }
  }

  @Test
  void destinationFieldsExcludeEachOther() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                DevRuntime.builder()
                    .binding(
                        "mail",
                        DevBinding.builder(Kind.EMAIL)
                            .destinationAddress("a@example.com")
                            .allowedDestinationAddresses(List.of("a@example.com"))
                            .build())
                    .start());
    assertTrue(e.getMessage().contains("exclude each other"), e.getMessage());
  }
}
