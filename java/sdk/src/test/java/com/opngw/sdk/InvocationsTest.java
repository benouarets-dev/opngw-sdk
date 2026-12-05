package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * Invocations and received mail (python/tests/test_invocations.py, email_test.go and
 * durable_object_test.go's TestInvocationsRouteObjects).
 */
class InvocationsTest {
  static final Map<String, List<String>> AUTH = Map.of("authorization", List.of("Bearer s3cret"));
  static final String WORKFLOW_CALL =
      "{\"version\": 1, \"workflow\": \"checkout\", \"instance\": {\"id\": \"i1\", \"params\": 2,"
          + " \"created_at\": \"2026-12-04T09:00:00Z\"}, \"steps\": {}}";

  static byte[] body(String json) {
    return json.getBytes(StandardCharsets.UTF_8);
  }

  static JsonValue json(String text) {
    return Json.parse(text);
  }

  static final Workflow DOUBLE =
      (event, step) -> step.run("double", () -> event.payloadAs(Long.class) * 2);
  static final Workflow TRIPLE =
      (event, step) -> step.run("triple", () -> event.payloadAs(Long.class) * 3);

  @Test
  void tokenAndRequestChecks() {
    Invocations unset = Invocations.builder().scheduled(c -> {}).environment(Map.of()).build();
    assertNull(unset.handle("GET", Invocations.SCHEDULED_PATH, AUTH, body("{}")));
    assertNull(unset.handle("POST", "/other", AUTH, body("{}")));
    // No token configured: every invocation is refused.
    assertEquals(401, unset.handle("POST", Invocations.SCHEDULED_PATH, AUTH, body("{}")).status());

    Invocations inv =
        Invocations.builder()
            .scheduled(c -> {})
            .environment(Map.of(Invocations.TOKEN_VARIABLE, "s3cret"))
            .build();
    for (Map<String, List<String>> headers :
        List.of(
            Map.<String, List<String>>of(),
            Map.of("authorization", List.of("Bearer nope")),
            Map.of("authorization", List.of("s3cret")))) {
      InvocationResponse answer =
          inv.handle("POST", Invocations.SCHEDULED_PATH, headers, body("{}"));
      assertEquals(401, answer.status());
      assertEquals("unauthorized", answer.json().get("error").get("code").asString());
      assertEquals("application/json", answer.header("Content-Type"));
    }
    InvocationResponse answer =
        inv.handle(
            "POST",
            Invocations.SCHEDULED_PATH,
            Map.of("Authorization", List.of("Bearer s3cret")),
            body("[]"));
    assertEquals(400, answer.status());
    byte[] large = new byte[(1 << 20) + 1];
    java.util.Arrays.fill(large, (byte) ' ');
    assertEquals(413, inv.handle("POST", Invocations.SCHEDULED_PATH, AUTH, large).status());
    answer =
        Invocations.builder()
            .token("t")
            .build()
            .handle(
                "POST",
                Invocations.QUEUE_PATH,
                Map.of("authorization", List.of("Bearer t")),
                body("{}"));
    assertEquals(501, answer.status());
    assertEquals("no_handler", answer.json().get("error").get("code").asString());
    assertTrue(Invocations.isInvocation("post", Invocations.WORKFLOW_PATH + "?x=1"));
    assertTrue(!Invocations.isInvocation("POST", Invocations.OBJECTS_PATH));
  }

  @Test
  void scheduled() {
    List<ScheduledController> fired = Collections.synchronizedList(new ArrayList<>());
    Invocations inv =
        Invocations.builder()
            .scheduled(
                c -> {
                  fired.add(c);
                  if (c.cron().equals("fail")) {
                    throw new IllegalStateException("cleanup failed");
                  }
                })
            .token("s3cret")
            .build();
    InvocationResponse answer =
        inv.handle(
            "POST",
            Invocations.SCHEDULED_PATH,
            AUTH,
            body("{\"cron\": \"*/5 * * * *\", \"scheduled_time\": 1800000000000}"));
    assertEquals(200, answer.status());
    assertEquals(json("{\"ok\": true}"), answer.json());
    assertEquals("*/5 * * * *", fired.get(0).cron());
    assertEquals(Instant.ofEpochSecond(1_800_000_000L), fired.get(0).scheduledTime());
    answer = inv.handle("POST", Invocations.SCHEDULED_PATH, AUTH, body("{\"cron\": \"fail\"}"));
    assertEquals(500, answer.status());
    assertEquals(
        json("{\"error\": {\"code\": \"failed\", \"message\": \"cleanup failed\"}}"),
        answer.json());
    assertNotNull(fired.get(1).scheduledTime());
  }

  @Test
  void queue() {
    Invocations inv =
        Invocations.builder()
            .queue(
                batch -> {
                  batch.messages().get(0).retry(Duration.ofSeconds(10));
                  if ("boom".equals(batch.messages().get(1).body())) {
                    throw new IllegalStateException("boom");
                  }
                })
            .token("s3cret")
            .build();
    String call =
        "{\"version\": 1, \"queue\": \"jobs\", \"messages\": [{\"id\": \"a\", \"timestamp\": 0,"
            + " \"attempts\": 1, \"content_type\": \"json\", \"body\": 1}, {\"id\": \"b\","
            + " \"timestamp\": 0, \"attempts\": 1, \"content_type\": \"text\", \"body\": \"%s\"}]}";
    InvocationResponse answer =
        inv.handle("POST", Invocations.QUEUE_PATH, AUTH, body(String.format(call, "ok")));
    assertEquals(
        json("{\"ack\": [\"b\"], \"retry\": [{\"id\": \"a\", \"delay_seconds\": 10}]}"),
        answer.json());
    answer = inv.handle("POST", Invocations.QUEUE_PATH, AUTH, body(String.format(call, "boom")));
    assertEquals(200, answer.status());
    assertEquals(
        json(
            "{\"ack\": [], \"retry\": [{\"id\": \"a\", \"delay_seconds\": 10}, {\"id\": \"b\"}],"
                + " \"error\": \"boom\"}"),
        answer.json());
    assertEquals(
        400,
        inv.handle("POST", Invocations.QUEUE_PATH, AUTH, body("{\"messages\": \"x\"}")).status());
  }

  @Test
  void workflows() {
    Invocations one = Invocations.builder().workflow(DOUBLE).token("s3cret").build();
    InvocationResponse answer =
        one.handle("POST", Invocations.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL));
    assertEquals(
        json(
            "{\"steps\": [{\"name\": \"double\", \"output\": 4}],"
                + " \"next\": {\"kind\": \"complete\", \"output\": 4}}"),
        answer.json());
    Invocations named =
        Invocations.builder()
            .workflows(Map.of("checkout", TRIPLE, "other", DOUBLE))
            .token("s3cret")
            .build();
    answer = named.handle("POST", Invocations.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL));
    assertEquals(200, answer.status());
    assertEquals(json("{\"kind\": \"complete\", \"output\": 6}"), answer.json().get("next"));
    answer =
        named.handle(
            "POST",
            Invocations.WORKFLOW_PATH,
            AUTH,
            body(WORKFLOW_CALL.replace("\"checkout\"", "\"nope\"")));
    assertEquals(500, answer.status());
    assertEquals(
        "no workflow named nope in this component",
        answer.json().get("error").get("message").asString());
    answer =
        one.handle(
            "POST",
            Invocations.WORKFLOW_PATH,
            AUTH,
            body(WORKFLOW_CALL.replace("\"version\": 1", "\"version\": 9")));
    assertEquals(500, answer.status());
    answer =
        Invocations.builder()
            .token("s3cret")
            .build()
            .handle("POST", Invocations.WORKFLOW_PATH, AUTH, body(WORKFLOW_CALL));
    assertEquals(501, answer.status());
  }

  /** An HTTP server with {@code handler} on a free loopback port. */
  static HttpServer serve(com.sun.net.httpserver.HttpHandler handler) throws IOException {
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", handler);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    return server;
  }

  static List<Object> send(HttpServer server, String method, String path, String data, String auth)
      throws IOException, InterruptedException {
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      HttpRequest.Builder b =
          HttpRequest.newBuilder(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
              .method(method, HttpRequest.BodyPublishers.ofString(data));
      if (auth != null) {
        b.header("authorization", auth);
      }
      HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
      return List.of(r.statusCode(), r.body());
    }
  }

  @Test
  void httpHandler() throws Exception {
    com.sun.net.httpserver.HttpHandler app =
        ex -> {
          byte[] data = "app".getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, data.length);
          try (OutputStream out = ex.getResponseBody()) {
            out.write(data);
          }
        };
    Invocations inv = Invocations.builder().workflow(TRIPLE).token("s3cret").build();
    HttpServer wrapped = serve(new InvocationsHttpHandler(inv, app));
    HttpServer bare = serve(new InvocationsHttpHandler(inv, null));
    HttpServer empty =
        serve(new InvocationsHttpHandler(Invocations.builder().token("s3cret").build(), null));
    try {
      List<Object> r =
          send(wrapped, "POST", Invocations.WORKFLOW_PATH, WORKFLOW_CALL, "Bearer s3cret");
      assertEquals(200, r.get(0));
      assertEquals(
          json("{\"kind\": \"complete\", \"output\": 6}"), json((String) r.get(1)).get("next"));
      assertEquals(List.of(200, "app"), send(wrapped, "GET", "/", "", null));
      assertEquals(List.of(404, "not found"), send(bare, "GET", "/", "", null));
      assertEquals(
          501, send(empty, "POST", Invocations.SCHEDULED_PATH, "{}", "Bearer s3cret").get(0));
      assertEquals(
          401, send(wrapped, "POST", Invocations.WORKFLOW_PATH, WORKFLOW_CALL, null).get(0));
    } finally {
      wrapped.stop(0);
      bare.stop(0);
      empty.stop(0);
    }
  }

  @Test
  void objectHostRoutes() throws Exception {
    List<String> hits = Collections.synchronizedList(new ArrayList<>());
    Invocations inv =
        Invocations.builder()
            .objectHost(
                (method, target, headers, data) -> {
                  hits.add(method + " " + target + " " + new String(data, StandardCharsets.UTF_8));
                  return InvocationResponse.json(200, json("{\"ok\": 1}"));
                })
            .environment(Map.of(Invocations.TOKEN_VARIABLE, "secret"))
            .build();
    com.sun.net.httpserver.HttpHandler next =
        ex -> {
          ex.sendResponseHeaders(299, -1);
          ex.close();
        };
    HttpServer server = serve(new InvocationsHttpHandler(inv, next));
    try {
      assertEquals(200, send(server, "GET", "/.opngw/v1/objects", "", "Bearer secret").get(0));
      assertEquals(
          200,
          send(server, "POST", "/.opngw/v1/objects/Counter/x/fetch?a=1", "hi", "Bearer secret")
              .get(0));
      assertEquals(
          299,
          send(server, "GET", "/.opngw/v1/objects/Counter/x/fetch", "", "Bearer wrong").get(0));
      assertEquals(299, send(server, "GET", "/.opngw/v1/objectsX", "", "Bearer secret").get(0));
    } finally {
      server.stop(0);
    }
    assertEquals(
        List.of("GET /.opngw/v1/objects ", "POST /.opngw/v1/objects/Counter/x/fetch?a=1 hi"), hits);
    // Without a host the paths are the application's.
    assertNull(
        Invocations.builder()
            .token("secret")
            .build()
            .handle(
                "GET",
                "/.opngw/v1/objects",
                Map.of("authorization", List.of("Bearer secret")),
                null));
  }

  static byte[] mail(String subject) {
    return body(
        "{\"version\": 1, \"id\": \"m1\", \"from\": \"alice@example.org\","
            + " \"to\": \"orders+42@example.com\", \"domain\": \"example.com\","
            + " \"received_at\": \"2026-12-04T10:00:00Z\", \"headers\": [[\"Subject\", \""
            + subject
            + "\"]], \"subject\": \"Order 42\", \"message_id\": \"<abc@example.org>\","
            + " \"text\": \"hello\", \"attachments\": [{\"filename\": \"a.pdf\","
            + " \"content_type\": \"application/pdf\", \"size\": 3}],"
            + " \"raw\": \"U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=\", \"raw_size\": 26,"
            + " \"truncated\": false, \"auth\": {\"spf\": \"pass\", \"dkim\": \"pass\","
            + " \"dmarc\": \"pass\", \"dmarc_policy\": \"none\"}}");
  }

  static void onMail(EmailMessage message) {
    String subject = message.header("subject");
    switch (subject) {
      case "spam" -> {
        message.setReject("no spam");
        message.forward("me@example.net");
        return;
      }
      case "boom" -> throw new IllegalStateException("mail boom");
      case "raw" -> {
        message.reply(EmailReply.raw("Subject: x\r\n\r\nhi"));
        return;
      }
      default -> {}
    }
    message.forward("me@example.net", Map.of("X-Ticket", String.valueOf(message.raw().length)));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> message.forward("x@example.net", Map.of("Subject", "no")));
    assertTrue(e.getMessage().contains("X- headers"));
    message.reply(
        EmailReply.of(
                "Re: " + message.subject(),
                message.from()
                    + ">"
                    + message.to()
                    + ":"
                    + message.rawSize()
                    + ":"
                    + message.auth().dmarc())
            .withHeaders(Map.of("X-Ref", message.messageId())));
    IllegalStateException twice =
        assertThrows(
            IllegalStateException.class, () -> message.reply(EmailReply.of(null, "twice")));
    assertTrue(twice.getMessage().contains("once"));
    assertEquals(
        List.of(new EmailAttachment("application/pdf", 3, "a.pdf")), message.attachments());
    assertEquals(Instant.parse("2026-12-04T10:00:00Z"), message.receivedAt());
    assertEquals(new EmailAuth("pass", "pass", "pass", "none"), message.auth());
    assertEquals("hello", message.text());
    assertNull(message.html());
  }

  @Test
  void email() {
    Invocations inv = Invocations.builder().email(InvocationsTest::onMail).token("s3cret").build();
    InvocationResponse answer = inv.handle("POST", Invocations.EMAIL_PATH, AUTH, mail("Order 42"));
    assertEquals(200, answer.status());
    assertEquals(
        json(
            "{\"forward\": [{\"to\": \"me@example.net\", \"headers\": {\"X-Ticket\": \"26\"}}],"
                + " \"reply\": [{\"subject\": \"Re: Order 42\","
                + " \"text\": \"alice@example.org>orders+42@example.com:26:pass\","
                + " \"headers\": {\"X-Ref\": \"<abc@example.org>\"}}]}"),
        answer.json());
    assertEquals(
        json("{\"reply\": [{\"raw\": \"U3ViamVjdDogeA0KDQpoaQ==\"}]}"),
        inv.handle("POST", Invocations.EMAIL_PATH, AUTH, mail("raw")).json());
    assertEquals(
        json("{\"reject\": \"no spam\"}"),
        inv.handle("POST", Invocations.EMAIL_PATH, AUTH, mail("spam")).json());
    InvocationResponse failed = inv.handle("POST", Invocations.EMAIL_PATH, AUTH, mail("boom"));
    assertEquals(500, failed.status());
    assertTrue(failed.json().get("error").get("message").asString().contains("mail boom"));

    Invocations quiet = Invocations.builder().email(m -> {}).token("s3cret").build();
    InvocationResponse nothing = quiet.handle("POST", Invocations.EMAIL_PATH, AUTH, mail("x"));
    assertEquals(200, nothing.status());
    assertEquals(json("{}"), nothing.json());
    assertEquals(
        501,
        Invocations.builder()
            .token("s3cret")
            .build()
            .handle("POST", Invocations.EMAIL_PATH, AUTH, mail("x"))
            .status());
    assertEquals(
        400,
        quiet
            .handle("POST", Invocations.EMAIL_PATH, AUTH, body("{\"raw\": \"not base64!\"}"))
            .status());
    // Header checks of forward and reply, and the defaults of a sparse message.
    EmailMessage sparse = EmailMessage.fromJson(json("{\"raw\": \"aGk=\"}"));
    assertEquals(2, sparse.rawSize());
    assertEquals("", sparse.from());
    assertEquals(new EmailAuth("none", "none", "none", null), sparse.auth());
    assertNull(sparse.receivedAt());
    assertThrows(
        IllegalArgumentException.class,
        () -> sparse.forward("a@example.net", Map.of("X-Opngw-Route", "1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> sparse.forward("a@example.net", Map.of("X-Bad", "a\r\nb")));
    assertThrows(
        IllegalArgumentException.class,
        () -> sparse.reply(EmailReply.of("s", "t").withHeaders(Map.of("Bad Name", "x"))));
  }
}
