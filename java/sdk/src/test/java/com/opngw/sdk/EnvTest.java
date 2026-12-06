package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class EnvTest {
  @Test
  void parsesBindingsAndThePasswordVariable() {
    Map<String, BindingConfig> parsed =
        BindingConfig.parseBindings(
            "{\"db\": {\"kind\": \"postgres\", \"host\": \"db\", \"port\": 5432, \"database\":"
                + " \"shop\", \"user\": \"shop_app\"}, \"local\": {\"kind\": \"sqlite\","
                + " \"queryUrl\": \"http://n/q\", \"token\": \"t\"}, \"rooms\": {\"kind\":"
                + " \"durable_object\", \"class_name\": \"ChatRoom\", \"component\": \"chat\","
                + " \"runtime\": \"container\", \"unique_key\": \"k1\"}, \"vectors\": {\"kind\":"
                + " \"vectorize\", \"dimensions\": 3, \"metric\": \"cosine\"}, \"checkout\":"
                + " {\"kind\": \"workflow\", \"workflow\": \"orders\"}, \"pay\": {\"kind\":"
                + " \"service\", \"target\": \"http://localhost:8081\"}, \"pg\": {\"kind\":"
                + " \"postgres\", \"connectionString\": \"postgres://u:p@h/d\", \"port\": \"x\"},"
                + " \"mem\": {\"kind\": \"kv\", \"memory\": true, \"url\": \"\"}}");
    assertEquals(5432, parsed.get("db").port());
    assertEquals("shop_app", parsed.get("db").user());
    assertEquals("shop", parsed.get("db").database());
    assertEquals("db", parsed.get("db").host());
    assertEquals("http://n/q", parsed.get("local").queryUrl());
    assertEquals("t", parsed.get("local").token());
    BindingConfig rooms = parsed.get("rooms");
    assertEquals("ChatRoom", rooms.className());
    assertEquals("chat", rooms.component());
    assertEquals("container", rooms.runtime());
    assertEquals("k1", rooms.uniqueKey());
    assertEquals(3, parsed.get("vectors").dimensions());
    assertEquals("cosine", parsed.get("vectors").metric());
    assertEquals("orders", parsed.get("checkout").workflow());
    assertEquals("http://localhost:8081", parsed.get("pay").target());
    assertEquals("postgres://u:p@h/d", parsed.get("pg").connectionString());
    assertNull(parsed.get("pg").port());
    assertTrue(parsed.get("mem").memory());
    assertNull(parsed.get("mem").url());
    assertFalse(parsed.get("pg").toString().contains("u:p"));
    assertTrue(parsed.get("local").toString().contains("token=<redacted>"));
    assertEquals(
        parsed.get("rooms"), BindingConfig.fromJson("rooms", parsed.get("rooms").toJson()));
    assertEquals(
        "OPNGW_BINDING_SHOP_DB_MAIN_PASSWORD", BindingConfig.passwordVariable("shop-db.main"));
    ConfigurationException notObject =
        assertThrows(ConfigurationException.class, () -> BindingConfig.parseBindings("[]"));
    assertEquals("invalid", notObject.code());
    assertThrows(
        ConfigurationException.class,
        () -> BindingConfig.parseBindings("{\"x\": {\"nokind\": 1}}"));
    assertThrows(ConfigurationException.class, () -> BindingConfig.parseBindings("{"));
    assertEquals(15, Kind.ALL.size());
    assertTrue(Kind.ALL.contains(Kind.BROWSER));
  }

  @Test
  void accessorsCheckNameAndKind() {
    Env env =
        Env.builder()
            .environment(
                Map.of(
                    "OPNGW_BINDINGS_URL",
                    "http://opngw-bindings",
                    "OPNGW_BINDINGS",
                    "{\"cache\": {\"kind\": \"sqlite\"}, \"rooms\": {\"kind\": \"durable_object\","
                        + " \"component\": \"chat\"}, \"local\": {\"kind\": \"sqlite\", \"file\":"
                        + " \":memory:\"}}"))
            .binding("files", BindingConfig.of(Kind.BUCKET))
            .build();
    assertEquals(List.of("cache", "files", "local", "rooms"), env.names());
    assertEquals(Optional.of("bucket"), env.kind("files"));
    assertEquals(Optional.empty(), env.kind("nope"));
    assertEquals(Optional.of("http://opngw-bindings"), env.url());
    assertSame(env.sqlite("cache"), env.sqlite("cache"));
    BindingNotFoundException missing =
        assertThrows(BindingNotFoundException.class, () -> env.sqlite("nope"));
    assertTrue(missing.getMessage().contains("cache, files, local, rooms"), missing.getMessage());
    assertEquals("nope", missing.binding());
    assertEquals("binding_not_found", missing.code());
    WrongKindException wrong = assertThrows(WrongKindException.class, () -> env.sqlite("files"));
    assertEquals("wrong_kind", wrong.code());
    assertTrue(wrong.getMessage().contains("it is a bucket binding, not sqlite"));
    // A local file needs the dev runtime.
    ConfigurationException local =
        assertThrows(ConfigurationException.class, () -> env.sqlite("local"));
    assertEquals("unsupported", local.code());
    BindingNotFoundException none =
        assertThrows(
            BindingNotFoundException.class,
            () -> Env.builder().environment(Map.of()).build().sqlite("x"));
    assertTrue(none.getMessage().contains("OPNGW_BINDINGS is not set"));
    assertThrows(
        ConfigurationException.class,
        () -> Env.builder().environment(Map.of("OPNGW_BINDINGS", "[1]")).build());
  }

  @Test
  void aMissingUrlIsAConfigurationError() {
    Env env =
        Env.builder()
            .environment(Map.of("OPNGW_BINDINGS", "{\"cache\": {\"kind\": \"sqlite\"}}"))
            .build();
    ConfigurationException e =
        assertThrows(
            ConfigurationException.class, () -> env.sqlite("cache").prepare("select 1").all());
    assertEquals("not_configured", e.code());
    assertEquals("cache", e.binding());
    assertThrows(ConfigurationException.class, env::discover);
  }

  @Test
  void discoverAddsWhatIsNotConfigured() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "GET",
          "/v1/bindings",
          Answer.json(
              "{\"version\": 1, \"bindings\": {\"cache\": {\"kind\": \"bucket\"}, \"q\":"
                  + " {\"kind\": \"queue\"}}}"));
      try (Env env = proxy.env("{\"cache\": {\"kind\": \"sqlite\"}}")) {
        env.discover();
        assertEquals(List.of("cache", "q"), env.names());
        assertEquals(Optional.of("sqlite"), env.kind("cache"));
        assertEquals("GET", proxy.last().method());
        assertEquals("/v1/bindings", proxy.last().path());
      }
      // The endpoint with a trailing slash.
      Env slash = Env.builder().environment(Map.of()).url(proxy.url + "/").build();
      slash.discover();
      assertEquals(List.of("cache", "q"), slash.names());
      assertEquals("/v1/bindings", proxy.last().path());
    }
  }

  static List<Arguments> responseErrors() {
    return List.of(
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"binding_not_found\"}}",
            "",
            BindingNotFoundException.class,
            "binding_not_found"),
        Arguments.of(
            404,
            Map.of("x-opngw-error", "object_not_found"),
            "",
            "",
            ObjectNotFoundException.class,
            "object_not_found"),
        Arguments.of(
            404, Map.of(), "", "object", ObjectNotFoundException.class, "object_not_found"),
        Arguments.of(404, Map.of(), "", "key", KeyNotFoundException.class, "key_not_found"),
        Arguments.of(404, Map.of(), "", "", BindingNotFoundException.class, "binding_not_found"),
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"not_found\", \"message\": \"no object\"}}",
            "object",
            ObjectNotFoundException.class,
            "not_found"),
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"not_found\", \"message\": \"no binding x\"}}",
            "object",
            BindingNotFoundException.class,
            "not_found"),
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"unknown_call\"}}",
            "",
            UnknownCallException.class,
            "unknown_call"),
        Arguments.of(409, Map.of(), "", "", WrongKindException.class, "wrong_kind"),
        Arguments.of(400, Map.of(), "", "sqlite", SQLiteException.class, "sql"),
        Arguments.of(400, Map.of(), "", "", InvalidRequestException.class, "invalid"),
        Arguments.of(
            409,
            Map.of(),
            "{\"error\": {\"code\": \"busy\"}}",
            "sqlite",
            SQLiteException.class,
            "busy"),
        Arguments.of(
            409, Map.of(), "{\"error\": {\"code\": \"busy\"}}", "", BusyException.class, "busy"),
        Arguments.of(507, Map.of(), "", "", FullException.class, "full"),
        Arguments.of(507, Map.of(), "", "sqlite", SQLiteException.class, "full"),
        Arguments.of(
            412, Map.of(), "", "", PreconditionFailedException.class, "precondition_failed"),
        Arguments.of(304, Map.of(), "", "", NotModifiedException.class, "not_modified"),
        Arguments.of(413, Map.of(), "", "", TooLargeException.class, "too_large"),
        Arguments.of(502, Map.of(), "", "", UnavailableException.class, "unavailable"),
        Arguments.of(
            503,
            Map.of(),
            "{\"error\": {\"code\": \"overloaded\"}}",
            "",
            UnavailableException.class,
            "overloaded"),
        Arguments.of(504, Map.of(), "", "", TimeoutException.class, "timeout"),
        Arguments.of(408, Map.of(), "", "", TimeoutException.class, "timeout"),
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"instance_not_found\"}}",
            "",
            InstanceNotFoundException.class,
            "instance_not_found"),
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"workflow_not_found\"}}",
            "",
            WorkflowNotFoundException.class,
            "workflow_not_found"),
        Arguments.of(
            409,
            Map.of(),
            "{\"error\": {\"code\": \"instance_exists\"}}",
            "",
            InstanceExistsException.class,
            "instance_exists"),
        Arguments.of(
            409,
            Map.of(),
            "{\"error\": {\"code\": \"instance_finished\"}}",
            "",
            InstanceFinishedException.class,
            "instance_finished"),
        Arguments.of(
            404,
            Map.of(),
            "{\"error\": {\"code\": \"message_not_found\"}}",
            "",
            MessageNotFoundException.class,
            "message_not_found"),
        Arguments.of(
            403,
            Map.of(),
            "{\"error\": {\"code\": \"from_not_allowed\"}}",
            "",
            RejectedException.class,
            "from_not_allowed"),
        Arguments.of(
            422,
            Map.of(),
            "{\"error\": {\"code\": \"domain_not_verified\"}}",
            "",
            RejectedException.class,
            "domain_not_verified"),
        Arguments.of(429, Map.of(), "", "", RateLimitedException.class, "rate_limited"),
        Arguments.of(
            429,
            Map.of(),
            "{\"error\": {\"code\": \"queue_full\"}}",
            "",
            RateLimitedException.class,
            "queue_full"),
        Arguments.of(
            429,
            Map.of(),
            "{\"error\": {\"code\": \"too_many_sessions\"}}",
            "",
            RateLimitedException.class,
            "too_many_sessions"),
        Arguments.of(
            400,
            Map.of(),
            "{\"error\": {\"code\": \"E_VALIDATION_ERROR\"}}",
            "",
            EmailSendException.class,
            "E_VALIDATION_ERROR"),
        Arguments.of(
            400,
            Map.of(),
            "{\"error\": {\"code\": \"unsupported_value\"}}",
            "",
            UnsupportedException.class,
            "unsupported_value"),
        Arguments.of(
            409,
            Map.of(),
            "{\"error\": {\"code\": \"idempotency_conflict\"}}",
            "",
            OpngwException.class,
            "idempotency_conflict"),
        Arguments.of(418, Map.of(), "", "", OpngwException.class, "http_418"),
        Arguments.of(500, Map.of(), "not json", "", OpngwException.class, "http_500"));
  }

  @ParameterizedTest
  @MethodSource
  void responseErrors(
      int status,
      Map<String, String> headers,
      String body,
      String flag,
      Class<? extends OpngwException> type,
      String code)
      throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("GET", "/x", new Answer(status, body.isEmpty() ? new byte[0] : body, headers));
      Call call = new Call("GET", proxy.url + "/x").binding("b");
      switch (flag) {
        case "sqlite" -> call.sqlite();
        case "object" -> call.object();
        case "key" -> call.key();
        default -> {}
      }
      try (Transport transport = new Transport(null, null)) {
        OpngwException e = Transport.error(transport.send(call), call);
        assertSame(type, e.getClass());
        assertEquals(status, e.status());
        assertEquals("b", e.binding());
        assertEquals(code, e.code());
        assertFalse(e.message().isEmpty());
      }
    }
  }

  @Test
  void errorDetails() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Transport transport = new Transport(null, null)) {
      proxy.on("GET", "/range", Answer.status(416, Map.of("content-range", "bytes */11")));
      proxy.on("GET", "/method", Answer.status(405, Map.of("allow", "GET, HEAD")));
      proxy.on("GET", "/limited", Answer.status(429, Map.of("retry-after", "1.5")));
      proxy.on(
          "GET",
          "/email",
          new Answer(
              429,
              "{\"error\": {\"code\": \"E_RATE_LIMIT_EXCEEDED\", \"message\": \"slow down\"}}",
              Map.of("retry-after", "30")));
      Call c = new Call("GET", proxy.url + "/range").binding("files");
      var range =
          assertInstanceOf(
              RangeNotSatisfiableException.class, Transport.error(transport.send(c), c));
      assertEquals(11, range.size().getAsLong());
      c = new Call("GET", proxy.url + "/method");
      var method =
          assertInstanceOf(MethodNotAllowedException.class, Transport.error(transport.send(c), c));
      assertEquals(Optional.of("GET, HEAD"), method.allow());
      assertNull(method.binding());
      assertTrue(method.getMessage().endsWith("(method_not_allowed)"), method.getMessage());
      assertEquals("Method Not Allowed", method.message());
      c = new Call("GET", proxy.url + "/limited");
      var limited =
          assertInstanceOf(RateLimitedException.class, Transport.error(transport.send(c), c));
      assertEquals(Optional.of(Duration.ofMillis(1500)), limited.retryAfter());
      c = new Call("GET", proxy.url + "/email").binding("mail");
      var email = assertInstanceOf(EmailSendException.class, Transport.error(transport.send(c), c));
      assertEquals(Optional.of(Duration.ofSeconds(30)), email.retryAfter());
      assertEquals("opngw: binding mail: slow down (E_RATE_LIMIT_EXCEEDED)", email.getMessage());
      proxy.on("HEAD", "/head", FakeProxy.error(404, "binding_not_found"));
      c = new Call("HEAD", proxy.url + "/head").object();
      assertInstanceOf(BindingNotFoundException.class, Transport.error(transport.send(c), c));
      assertInstanceOf(
          NotFoundException.class, new KeyNotFoundException("key_not_found", "", 404, null));
      ObjectException remote = new ObjectException("TypeError", "boom");
      assertEquals("TypeError", remote.name());
      assertEquals("TypeError: boom", remote.getMessage());
    }
  }

  @Test
  void networkErrors() throws IOException {
    int port;
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = s.getLocalPort();
    }
    try (Transport transport = new Transport(null, null)) {
      int closed = port;
      assertThrows(
          UnavailableException.class,
          () -> transport.send(new Call("GET", "http://127.0.0.1:" + closed + "/")));
      assertThrows(UnavailableException.class, () -> transport.send(new Call("GET", "ftp://x/")));
      assertThrows(UnavailableException.class, () -> transport.send(new Call("GET", "not a url")));
    }
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Transport transport = new Transport(null, Duration.ofMillis(200))) {
      String url = "http://127.0.0.1:" + listener.getLocalPort() + "/";
      TimeoutException e =
          assertThrows(TimeoutException.class, () -> transport.send(new Call("GET", url)));
      assertEquals("timeout", e.code());
    }
  }

  @Test
  void interruptedCallsAreCanceled() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Transport transport = new Transport(null, null)) {
      String url = "http://127.0.0.1:" + listener.getLocalPort() + "/";
      OpngwException[] seen = new OpngwException[1];
      boolean[] flag = new boolean[1];
      Thread t =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      transport.send(new Call("GET", url));
                    } catch (OpngwException e) {
                      seen[0] = e;
                      flag[0] = Thread.currentThread().isInterrupted();
                    }
                  });
      Thread.sleep(200);
      t.interrupt();
      t.join(5000);
      assertEquals("canceled", seen[0].code());
      assertTrue(flag[0]);
    }
  }

  @Test
  void theDiscoveryAnswerMustBeJson() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("GET", "/v1/bindings", new Answer(200, "<html>", Map.of()));
      Env env = proxy.env("{}");
      UnavailableException e = assertThrows(UnavailableException.class, env::discover);
      assertEquals(200, e.status());
      proxy.on("GET", "/v1/bindings", Answer.json(Json.parse("{\"version\": 1}")));
      env.discover();
      assertEquals(List.of(), env.names());
    }
  }
}
