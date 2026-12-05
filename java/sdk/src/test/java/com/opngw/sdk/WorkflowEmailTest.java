package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Workflow and email bindings against a fake proxy (python/tests/test_kv_queue_service.py's
 * test_workflow_binding and python/tests/test_email_binding.py).
 */
class WorkflowEmailTest {
  static final String MESSAGE_ID = "<0193aa00bb11cc22dd33ee44ff550066@example.com>";
  static final String SENT =
      "{\"message_id\": \""
          + MESSAGE_ID
          + "\", \"queued\": [\"ada@example.com\"],"
          + " \"suppressed_recipients\": []}";

  @Test
  void workflowBinding() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      List<JsonValue> created = Collections.synchronizedList(new ArrayList<>());
      proxy.on(
          "POST",
          "/v1/workflow/checkout/instances",
          r -> {
            JsonValue body = r.json();
            if ("taken".equals(body.get("id") == null ? null : body.get("id").asString())) {
              return FakeProxy.error(409, "instance_exists");
            }
            created.add(body);
            String id = body.get("id") == null ? "generated-uuid" : body.get("id").asString();
            return new Answer(
                201, JsonObject.builder().put("id", id).put("status", "queued").build(), Map.of());
          });
      proxy.on(
          "GET",
          "/v1/workflow/checkout/instances/order-7",
          Answer.json(
              "{\"id\": \"order-7\", \"status\": \"errored\", \"output\": null,"
                  + " \"error\": {\"name\": \"Error\", \"message\": \"boom\"}}"));
      proxy.on(
          "GET",
          "/v1/workflow/checkout/instances/missing",
          FakeProxy.error(404, "instance_not_found"));
      proxy.on(
          "POST",
          "/v1/workflow/checkout/instances/order-7/",
          Answer.json("{\"id\": \"order-7\", \"status\": \"paused\"}"));
      proxy.on(
          "POST", "/v1/workflow/checkout/instances/order-7/events", Answer.status(204, Map.of()));
      proxy.on(
          "POST",
          "/v1/workflow/checkout/instances/done/",
          FakeProxy.error(409, "instance_finished"));
      WorkflowBinding checkout =
          proxy
              .env("{\"checkout\": {\"kind\": \"workflow\", \"workflow\": \"checkout\"}}")
              .workflow("checkout");

      WorkflowInstance instance = checkout.create("order-7", Map.of("order", 7));
      assertEquals("order-7", instance.id());
      assertEquals(Json.parse("{\"id\":\"order-7\",\"params\":{\"order\":7}}"), last(created));
      assertEquals("generated-uuid", checkout.create().id());
      assertEquals(JsonObject.EMPTY, last(created));
      checkout.create(null, null);
      assertEquals(Json.parse("{\"params\":null}"), last(created));
      checkout.create(WorkflowCreateOptions.defaults().withParams(List.of(1)));
      assertEquals(Json.parse("{\"params\":[1]}"), last(created));
      assertThrows(InstanceExistsException.class, () -> checkout.create("taken"));
      List<WorkflowInstance> batch =
          checkout.createBatch(
              List.of(
                  WorkflowCreateOptions.defaults().withId("taken"),
                  WorkflowCreateOptions.defaults().withId("b").withParams(1)));
      assertEquals(List.of("taken", "b"), batch.stream().map(WorkflowInstance::id).toList());
      for (String bad : new String[] {"-x", "", "a".repeat(101), "a b", "a\n"}) {
        assertThrows(InvalidRequestException.class, () -> checkout.create(bad), bad);
      }
      assertTrue(WorkflowBinding.validInstanceId("A_b-1"));
      assertFalse(WorkflowBinding.validInstanceId(null));
      assertThrows(
          InvalidRequestException.class,
          () -> checkout.createBatch(Collections.nCopies(101, WorkflowCreateOptions.defaults())));
      assertThrows(TooLargeException.class, () -> checkout.create(null, "x".repeat(1 << 20)));
      assertThrows(InvalidRequestException.class, () -> checkout.create(null, Double.NaN));

      InstanceStatus status = checkout.get("order-7").status();
      assertEquals(new InstanceStatus("errored", null, new InstanceError("Error", "boom")), status);
      assertNull(status.outputAs(String.class));
      assertThrows(InstanceNotFoundException.class, () -> checkout.get("missing"));
      Map<String, Runnable> actions =
          Map.of(
              "pause", instance::pause,
              "resume", instance::resume,
              "terminate", instance::terminate,
              "restart", instance::restart);
      for (Map.Entry<String, Runnable> a : actions.entrySet()) {
        a.getValue().run();
        assertEquals("/v1/workflow/checkout/instances/order-7/" + a.getKey(), proxy.last().path());
        assertEquals(JsonObject.EMPTY, proxy.last().json());
      }
      instance.sendEvent("approved", Map.of("by", "ops"));
      assertEquals(
          Json.parse("{\"type\":\"approved\",\"payload\":{\"by\":\"ops\"}}"), proxy.last().json());
      instance.sendEvent("ping");
      assertEquals(Json.parse("{\"type\":\"ping\"}"), proxy.last().json());
      assertThrows(InvalidRequestException.class, () -> instance.sendEvent(" "));
      assertThrows(InstanceFinishedException.class, () -> checkout.instance("done").pause());
      assertThrows(
          WrongKindException.class,
          () -> proxy.env("{\"jobs\": {\"kind\": \"queue\"}}").workflow("jobs"));
    }
  }

  static JsonValue last(List<JsonValue> list) {
    return list.get(list.size() - 1);
  }

  static EmailBinding mail(FakeProxy proxy) {
    return proxy
        .env("{\"mail\": {\"kind\": \"email\"}, \"jobs\": {\"kind\": \"queue\"}}")
        .email("mail");
  }

  static EmailMessageBuilder simple() {
    return new EmailMessageBuilder()
        .from("a@example.com")
        .to("b@example.com")
        .subject("s")
        .text("t");
  }

  @Test
  void builderSend() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("POST", "/v1/email/mail/send", Answer.json(SENT));
      EmailBinding mail = mail(proxy);
      EmailSendResult sent =
          mail.send(
              new EmailMessageBuilder()
                  .from(new EmailAddress("noreply@example.com", "Shop"))
                  .to("ada@example.com")
                  .to(new EmailAddress("bob@example.com", "Bob"))
                  .cc("c@example.com")
                  .bcc(new EmailAddress("d@example.com", ""))
                  .replyTo(new EmailAddress("help@example.com", "Help"))
                  .subject("Receipt")
                  .text("Thanks")
                  .html("<p>Thanks</p>")
                  .header("X-Order", "7")
                  .attachment(
                      Attachment.base64("aGk=", "a.txt", "text/plain"),
                      Attachment.inline(
                          new byte[] {(byte) 0x89, 'P', 'N', 'G'}, "logo.png", "image/png", "logo"))
                  .idempotencyKey("order-7"));
      assertEquals(new EmailSendResult(MESSAGE_ID), sent);
      FakeProxy.Request request = proxy.last();
      assertEquals("POST /v1/email/mail/send", request.method() + " " + request.path());
      assertEquals("order-7", request.header("idempotency-key"));
      String png = Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G'});
      assertEquals(
          Json.parse(
              "{\"from\": {\"address\": \"noreply@example.com\", \"name\": \"Shop\"},"
                  + " \"to\": [\"ada@example.com\", {\"address\": \"bob@example.com\", \"name\":"
                  + " \"Bob\"}], \"cc\": [\"c@example.com\"], \"bcc\": [{\"address\":"
                  + " \"d@example.com\", \"name\": \"\"}], \"reply_to\": {\"address\":"
                  + " \"help@example.com\", \"name\": \"Help\"}, \"subject\": \"Receipt\","
                  + " \"text\": \"Thanks\", \"html\": \"<p>Thanks</p>\", \"headers\": {\"X-Order\":"
                  + " \"7\"}, \"attachments\": [{\"content\": \"aGk=\", \"filename\": \"a.txt\","
                  + " \"type\": \"text/plain\", \"disposition\": \"attachment\"}, {\"content\": \""
                  + png
                  + "\", \"filename\": \"logo.png\", \"type\": \"image/png\", \"disposition\":"
                  + " \"inline\", \"content_id\": \"logo\"}]}"),
          request.json());
      mail.send(simple().unsubscribe(true), "other");
      assertEquals("other", proxy.last().header("idempotency-key"));
      assertEquals(Boolean.TRUE, ((JsonObject) proxy.last().json()).getBoolean("unsubscribe"));
      mail.send(
          new EmailMessageBuilder()
              .from("a@example.com")
              .bcc("x@example.com")
              .subject("s")
              .html("h"));
      assertNull(proxy.last().header("idempotency-key"));
      assertEquals(
          Json.parse(
              "{\"from\": \"a@example.com\", \"bcc\": [\"x@example.com\"], \"subject\": \"s\","
                  + " \"html\": \"h\"}"),
          proxy.last().json());
    }
  }

  @Test
  void rawSend() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("POST", "/v1/email/mail/send_raw", Answer.json(SENT));
      EmailBinding mail = mail(proxy);
      String mime = "From: a@example.com\r\nTo: b@example.com\r\nSubject: x\r\n\r\nhi\r\n";
      assertEquals(
          new EmailSendResult(MESSAGE_ID),
          mail.send(
              RawEmail.of(
                  "a@example.com", "b@example.com", mime.getBytes(StandardCharsets.UTF_8))));
      FakeProxy.Request first = proxy.last();
      mail.sendRaw("a@example.com", List.of("b@example.com", "c@example.com"), mime, "k");
      assertEquals("/v1/email/mail/send_raw", first.path());
      assertEquals(
          JsonObject.builder()
              .put("from", "a@example.com")
              .put("recipients", Json.from(List.of("b@example.com")))
              .put("mime_message", mime)
              .build(),
          first.json());
      assertNull(first.header("idempotency-key"));
      assertEquals(
          Json.from(List.of("b@example.com", "c@example.com")),
          proxy.last().json().get("recipients"));
      assertEquals("k", proxy.last().header("idempotency-key"));
      mail.send(RawEmail.of("a@example.com", "b@example.com", mime).withIdempotencyKey("r"));
      assertEquals("r", proxy.last().header("idempotency-key"));
    }
  }

  @Test
  void errors() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      EmailBinding mail = mail(proxy);
      Object[][] cases = {
        {400, "E_VALIDATION_ERROR"},
        {400, "E_TOO_MANY_RECIPIENTS"},
        {400, "E_TOO_MANY_ATTACHMENTS"},
        {400, "E_HEADER_NOT_ALLOWED"},
        {400, "E_CONTENT_TOO_LARGE"},
        {400, "E_RECIPIENT_SUPPRESSED"},
        {403, "E_SENDER_NOT_VERIFIED"},
        {403, "E_RECIPIENT_NOT_ALLOWED"},
        {403, "E_SENDER_DOMAIN_NOT_AVAILABLE"},
        {409, "E_EMAIL_SENDING_NOT_READY"},
        {500, "E_INTERNAL_SERVER_ERROR"},
      };
      for (Object[] c : cases) {
        String code = (String) c[1];
        proxy.on(
            "POST", "/v1/email/mail/send", FakeProxy.error((int) c[0], code, code + " happened"));
        EmailSendException e = assertThrows(EmailSendException.class, () -> mail.send(simple()));
        assertEquals(
            List.of(code, c[0], code + " happened"), List.of(e.code(), e.status(), e.message()));
      }
      Answer limited = FakeProxy.error(429, "E_RATE_LIMIT_EXCEEDED");
      proxy.on(
          "POST",
          "/v1/email/mail/send_raw",
          new Answer(
              429,
              limited.body(),
              Map.of("x-opngw-error", "E_RATE_LIMIT_EXCEEDED", "Retry-After", "30")));
      EmailSendException e =
          assertThrows(
              EmailSendException.class,
              () -> mail.sendRaw("a@example.com", List.of("b@example.com"), "x"));
      assertEquals("E_RATE_LIMIT_EXCEEDED", e.code());
      assertEquals(Optional.of(Duration.ofSeconds(30)), e.retryAfter());
      proxy.on("POST", "/v1/email/mail/send", FakeProxy.error(413, "too_large"));
      EmailSendException big = assertThrows(EmailSendException.class, () -> mail.send(simple()));
      assertEquals(List.of("E_CONTENT_TOO_LARGE", 413), List.of(big.code(), big.status()));
      proxy.on("POST", "/v1/email/mail/send", FakeProxy.error(404, "binding_not_found"));
      assertThrows(BindingNotFoundException.class, () -> mail.send(simple()));
      proxy.on("POST", "/v1/email/mail/send", Answer.status(503, Map.of()));
      assertThrows(UnavailableException.class, () -> mail.send(simple()));
      assertThrows(
          WrongKindException.class,
          () -> proxy.env("{\"jobs\": {\"kind\": \"queue\"}}").email("jobs"));
    }
  }

  @Test
  void argumentErrorsBeforeAnyRequest() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      EmailBinding mail = mail(proxy);
      List<Supplier<EmailMessageBuilder>> bad =
          List.of(
              () -> null,
              () -> new EmailMessageBuilder().from("a@example.com").subject("s").text("t"),
              () -> simple().from(""),
              () -> simple().from(new EmailAddress("", "x")),
              () -> simple().to(new EmailAddress("b@example.com", null)),
              () -> simple().replyTo(" "),
              () -> new EmailMessageBuilder().from("a@example.com").to("b@example.com").text("t"),
              () -> simple().attachment((Attachment) null),
              () -> simple().attachment(Attachment.base64("aGk=", "", "text/plain")),
              () -> simple().attachment(Attachment.base64("aGk=", "a", "")),
              () -> simple().attachment(new Attachment("aGk=", "a", "t", "x", null)),
              () -> simple().attachment(new Attachment("aGk=", "a", "t", Attachment.INLINE, null)),
              () -> simple().attachment(new Attachment(null, "a", "t", null, null)),
              () -> simple().idempotencyKey("k".repeat(256)),
              () -> simple().idempotencyKey(""));
      for (Supplier<EmailMessageBuilder> message : bad) {
        // not an OpngwException: the message does not match the interface
        assertThrows(IllegalArgumentException.class, () -> mail.send(message.get()));
      }
      assertThrows(IllegalArgumentException.class, () -> mail.send((RawEmail) null));
      assertThrows(
          IllegalArgumentException.class, () -> mail.sendRaw("", List.of("b@example.com"), "x"));
      assertThrows(
          IllegalArgumentException.class, () -> mail.sendRaw("a@example.com", List.of(), "x"));
      assertThrows(
          IllegalArgumentException.class,
          () -> mail.sendRaw("a@example.com", List.of("b@example.com"), ""));
      assertThrows(
          IllegalArgumentException.class,
          () -> mail.sendRaw("a@example.com", List.of("b@example.com"), new byte[0], null));
      assertTrue(proxy.requests.isEmpty());
    }
  }

  @Test
  void status() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "GET",
          "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066",
          Answer.json(
              "{\"id\": \"0193aa00-bb11-cc22-dd33-ee44ff550066\", \"status\": \"sent\", \"from\":"
                  + " \"noreply@example.com\", \"recipients\": [\"ada@example.com\"], \"size\": 512,"
                  + " \"attempts\": 1, \"last_error\": null, \"created_at\":"
                  + " \"2026-12-05T10:00:00.000Z\", \"sent_at\": \"t2\", \"events\": [{\"id\":"
                  + " \"e1\", \"type\": \"queued\", \"created_at\": \"t1\"}, {\"id\": \"e2\","
                  + " \"type\": \"sent\", \"recipient\": \"ada@example.com\", \"detail\": \"250"
                  + " ok\", \"created_at\": \"t2\"}]}"));
      proxy.on("GET", "/v1/email/mail/messages/nope", FakeProxy.error(404, "message_not_found"));
      EmailBinding mail = mail(proxy);
      EmailStatus status = mail.status(MESSAGE_ID);
      assertEquals(
          List.of("sent", "t2", "noreply@example.com", List.of("ada@example.com"), 512L, 1L),
          List.of(
              status.status(),
              status.sentAt(),
              status.from(),
              status.recipients(),
              status.size(),
              status.attempts()));
      assertNull(status.lastError());
      assertEquals(
          List.of(
              new EmailEvent("e1", "queued", "t1", null, null),
              new EmailEvent("e2", "sent", "t2", "ada@example.com", "250 ok")),
          status.events());
      assertFalse(status.view().has("events"));
      assertEquals("0193aa00-bb11-cc22-dd33-ee44ff550066", status.view().getString("id"));
      MessageNotFoundException missing =
          assertThrows(MessageNotFoundException.class, () -> mail.status("nope"));
      assertInstanceOf(NotFoundException.class, missing);
      assertThrows(InvalidRequestException.class, () -> mail.status(""));
    }
  }
}
