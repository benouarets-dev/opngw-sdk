package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs the shared vectors of testdata/realtime-changes (see its README) against {@link
 * RealtimeClient} with a fake socket, a fake scheduler and a fixed clock, and changes-token.json
 * against {@link RealtimeBinding#createChangesToken} on the fake proxy.
 */
class RealtimeChangesTest {
  static final Path VECTORS = IdentityTest.root().resolve("testdata/realtime-changes");

  static Stream<String> vectors() throws IOException {
    try (Stream<Path> files = Files.list(VECTORS)) {
      return files
          .map(p -> p.getFileName().toString())
          .filter(n -> n.endsWith(".json") && !n.equals("changes-token.json"))
          .sorted()
          .toList()
          .stream();
    }
  }

  @Test
  void everyVectorIsFound() throws IOException {
    assertTrue(vectors().count() >= 10);
  }

  @ParameterizedTest
  @MethodSource("vectors")
  void vector(String file) throws Exception {
    JsonObject vector = (JsonObject) Json.parse(Files.readAllBytes(VECTORS.resolve(file)));
    new Harness(vector).run();
  }

  @Test
  void endpoint() {
    assertEquals(
        "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=2.0.0",
        new RealtimeClient("wss://h/realtime/v1/", "rtpk_1").endpoint());
    assertEquals(
        "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=1.0.0",
        new RealtimeClient(
                "wss://h/realtime/v1/websocket",
                "rtpk_1",
                RealtimeClientOptions.defaults().withVsn("1.0.0"))
            .endpoint());
    assertThrows(
        IllegalArgumentException.class, () -> RealtimeClientOptions.defaults().withVsn("3"));
  }

  @Test
  void createChangesTokenVectors() throws IOException {
    JsonObject vector =
        (JsonObject) Json.parse(Files.readAllBytes(VECTORS.resolve("changes-token.json")));
    String binding = vector.getString("binding");
    for (JsonValue c : vector.getArray("cases").elements()) {
      JsonObject response = (JsonObject) c.get("response");
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("content-type", "application/json");
      if (response.get("headers") instanceof JsonObject h) {
        h.members().forEach((k, v) -> headers.put(k, v.asString()));
      }
      try (FakeProxy proxy = new FakeProxy();
          Env env = proxy.env("{\"" + binding + "\": {\"kind\": \"realtime\"}}")) {
        proxy.on(
            "POST",
            "/v1/realtime/" + binding + "/changes/tokens",
            new Answer(response.get("status").asInt(), response.get("body"), headers));
        JsonObject input = (JsonObject) c.get("input");
        @SuppressWarnings("unchecked")
        Map<String, Object> claims = (Map<String, Object>) Json.toJava(input.get("claims"));
        RealtimeBinding rtc = env.realtime(binding);
        if (c.get("error") instanceof JsonObject error) {
          OpngwException e =
              assertThrows(
                  OpngwException.class,
                  () -> {
                    if (input.has("ttl")) {
                      rtc.createChangesToken(claims, input.get("ttl").asInt());
                    } else {
                      rtc.createChangesToken(claims);
                    }
                  });
          assertEquals(error.getString("code"), e.code());
          assertEquals(error.get("status").asInt(), e.status());
        } else {
          ChangesToken token =
              input.has("ttl")
                  ? rtc.createChangesToken(claims, input.get("ttl").asInt())
                  : rtc.createChangesToken(claims);
          JsonObject got =
              JsonObject.builder()
                  .put("token", token.token())
                  .put("expires_at", token.expiresAt())
                  .put("public_key", token.publicKey())
                  .build();
          assertTrue(jsonEquals(got, c.get("result")), "result " + got);
        }
        JsonObject request = (JsonObject) c.get("request");
        FakeProxy.Request sent = proxy.last();
        assertEquals(request.getString("method"), sent.method());
        assertEquals(request.getString("path"), sent.path());
        assertTrue(jsonEquals(sent.json(), request.get("body")), "body " + sent.text());
      }
    }
  }

  // --- JSON
  // ----------------------------------------------------------------------------------------

  static boolean jsonEquals(JsonValue a, JsonValue b) {
    a = a == null ? JsonNull.INSTANCE : a;
    b = b == null ? JsonNull.INSTANCE : b;
    if (a instanceof JsonNumber x && b instanceof JsonNumber y) {
      return x.bigDecimalValue().compareTo(y.bigDecimalValue()) == 0;
    }
    if (a instanceof JsonObject x && b instanceof JsonObject y) {
      if (!x.members().keySet().equals(y.members().keySet())) {
        return false;
      }
      for (var e : x.members().entrySet()) {
        if (!jsonEquals(e.getValue(), y.get(e.getKey()))) {
          return false;
        }
      }
      return true;
    }
    if (a instanceof JsonArray x && b instanceof JsonArray y) {
      if (x.size() != y.size()) {
        return false;
      }
      for (int i = 0; i < x.size(); i++) {
        if (!jsonEquals(x.get(i), y.get(i))) {
          return false;
        }
      }
      return true;
    }
    return a.equals(b);
  }

  /** Every field {@code expected} names is equal; {@code change} compares exactly. */
  static String mismatch(JsonValue actual, JsonValue expected, String path) {
    if (!(expected instanceof JsonObject e)) {
      return jsonEquals(actual, expected) ? null : path + ": got " + actual + ", want " + expected;
    }
    if (!(actual instanceof JsonObject a)) {
      return path + ": got " + actual + ", want an object";
    }
    for (var m : e.members().entrySet()) {
      String k = m.getKey();
      String problem =
          k.equals("change")
              ? jsonEquals(a.get(k), m.getValue())
                  ? null
                  : path + "." + k + ": got " + a.get(k) + ", want " + m.getValue()
              : mismatch(a.get(k), m.getValue(), path + "." + k);
      if (problem != null) {
        return problem;
      }
    }
    return null;
  }

  /** The DatabaseChange as the vectors write it: the eleven fields, too_large only when set. */
  static JsonObject changeJson(DatabaseChange c) {
    JsonObject.Builder o =
        JsonObject.builder()
            .put("id", c.id())
            .put("cursor", c.cursor())
            .put("database", c.database())
            .put("engine", c.engine().wire())
            .put("type", c.type().name())
            .put("schema", c.schema())
            .put("table", c.table())
            .put("commit_timestamp", c.commitTimestamp())
            .put("primary_key", c.primaryKey())
            .put("record", c.record())
            .put("old_record", c.oldRecord());
    if (c.tooLarge()) {
      o.put("too_large", true);
    }
    return o.build();
  }

  // --- the fakes
  // -----------------------------------------------------------------------------------

  static final class FakeSocket implements RealtimeSocket {
    final Harness harness;
    final String url;
    final RealtimeSocket.Listener listener;
    final CompletableFuture<RealtimeSocket> ready = new CompletableFuture<>();
    boolean opened;

    FakeSocket(Harness harness, String url, RealtimeSocket.Listener listener) {
      this.harness = harness;
      this.url = url;
      this.listener = listener;
    }

    @Override
    public void send(String text) {
      synchronized (harness.lock) {
        harness.sent.add(text);
      }
    }

    @Override
    public void close(int code, String reason) {
      synchronized (harness.lock) {
        harness.closes.add(code);
      }
    }
  }

  record PendingTimer(long delayMs, Runnable fire) {}

  static final class Harness {
    final Object lock = new Object();
    final List<String> sent = new ArrayList<>();
    final List<Integer> closes = new ArrayList<>();
    final List<FakeSocket> connects = new ArrayList<>();
    final List<JsonValue> outputs = new ArrayList<>();
    final Map<String, PendingTimer> timers = new HashMap<>();
    final JsonObject vector;
    final String name;
    final String vsn;

    Harness(JsonObject vector) {
      this.vector = vector;
      this.name = vector.getString("name");
      this.vsn = ((JsonObject) vector.get("client")).getString("vsn");
    }

    void output(JsonObject o) {
      synchronized (lock) {
        outputs.add(o);
      }
    }

    void until(String what, BooleanSupplier ready) throws InterruptedException {
      long deadline = System.nanoTime() + 3_000_000_000L;
      while (true) {
        synchronized (lock) {
          if (ready.getAsBoolean()) {
            return;
          }
        }
        if (System.nanoTime() > deadline) {
          fail("timed out waiting for " + what);
        }
        Thread.sleep(1);
      }
    }

    static void settle(RealtimeClient client) throws InterruptedException {
      for (int i = 0; i < 3; i++) {
        Thread.sleep(5);
        client.sync();
      }
    }

    JsonObject decode(String text) {
      JsonValue value = Json.parse(text);
      if (vsn.equals("1.0.0")) {
        assertTrue(
            value instanceof JsonObject o && o.members().size() == 5,
            "vsn 1.0.0 frames are objects of five: " + text);
        return (JsonObject) value;
      }
      assertTrue(
          value instanceof JsonArray a && a.size() == 5,
          "vsn 2.0.0 frames are arrays of five: " + text);
      return JsonObject.builder()
          .put("join_ref", value.get(0))
          .put("ref", value.get(1))
          .put("topic", value.get(2))
          .put("event", value.get(3))
          .put("payload", value.get(4))
          .build();
    }

    String encode(JsonObject frame) {
      if (vsn.equals("1.0.0")) {
        return Json.write(frame);
      }
      List<JsonValue> parts = new ArrayList<>();
      for (String k : List.of("join_ref", "ref", "topic", "event", "payload")) {
        parts.add(frame.get(k) == null ? JsonNull.INSTANCE : frame.get(k));
      }
      return Json.write(new JsonArray(parts));
    }

    void idle(RealtimeClient client, String where) throws InterruptedException {
      settle(client);
      synchronized (lock) {
        assertTrue(
            sent.isEmpty() && outputs.isEmpty() && connects.isEmpty() && closes.isEmpty(),
            where
                + ": not idle: sent "
                + sent
                + ", outputs "
                + outputs
                + ", connects "
                + connects.size()
                + ", closes "
                + closes);
      }
    }

    void run() throws Exception {
      JsonObject config = (JsonObject) vector.get("client");
      long nowMs = config.get("now_ms") instanceof JsonNumber n ? n.longValue() : 0;
      RealtimeClientOptions options =
          RealtimeClientOptions.defaults()
              .withVsn(vsn)
              .withAccessToken(config.getString("access_token"))
              .withSocketFactory(
                  (url, listener) -> {
                    FakeSocket socket = new FakeSocket(this, url, listener);
                    synchronized (lock) {
                      connects.add(socket);
                    }
                    return socket.ready;
                  })
              .withOnError(
                  e ->
                      output(
                          JsonObject.builder()
                              .put("type", "error")
                              .put("kind", e.kind())
                              .put(
                                  "code",
                                  e.closeCode() == null
                                      ? JsonNull.INSTANCE
                                      : JsonNumber.of(e.closeCode().longValue()))
                              .put("fatal", e.fatal())
                              .build()));
      if (config.get("token_source") instanceof JsonArray source) {
        List<String> queue = new ArrayList<>();
        for (JsonValue t : source.elements()) {
          queue.add(t instanceof JsonString s ? s.value() : null);
        }
        options =
            options.withGetAccessToken(
                () -> {
                  output(JsonObject.builder().put("type", "token_request").build());
                  synchronized (lock) {
                    return queue.isEmpty() ? null : queue.remove(0);
                  }
                });
      }
      RealtimeClient client =
          new RealtimeClient(config.getString("url"), config.getString("api_key"), options);
      client.scheduler =
          (kind, delayMs, fire) -> {
            PendingTimer timer = new PendingTimer(delayMs, fire);
            synchronized (lock) {
              timers.put(kind, timer);
            }
            return () -> {
              synchronized (lock) {
                timers.remove(kind, timer);
              }
            };
          };
      client.clock = () -> nowMs;

      Map<String, RealtimeChannel> channels = new HashMap<>();
      for (JsonValue c : vector.getArray("channels").elements()) {
        JsonObject ch = (JsonObject) c;
        String channelName = ch.getString("name");
        RealtimeChannel channel =
            client.channel(
                channelName,
                new RealtimeChannelOptions(ch.getString("database"), ch.getString("after")));
        int index = 0;
        for (JsonValue b : ch.getArray("bindings").elements()) {
          JsonObject binding = (JsonObject) b;
          int i = index++;
          channel.onPostgresChanges(
              new PostgresChangesFilter(
                  binding.getString("event"),
                  binding.getString("schema"),
                  binding.getString("table"),
                  binding.getString("filter")),
              change ->
                  output(
                      JsonObject.builder()
                          .put("type", "change")
                          .put("channel", channelName)
                          .put("binding", i)
                          .put("change", changeJson(change))
                          .build()));
        }
        channel.onSystem(
            n ->
                output(
                    JsonObject.builder()
                        .put("type", "system")
                        .put("channel", channelName)
                        .put("payload", n.payload())
                        .build()));
        channels.put(channelName, channel);
      }

      FakeSocket socket = null;
      List<JsonValue> steps = vector.getArray("steps").elements();
      for (int n = 0; n < steps.size(); n++) {
        JsonObject step = (JsonObject) steps.get(n);
        String op = step.getString("op");
        String at = name + " step " + n + " (" + op + ")";
        switch (op) {
          case "subscribe" -> {
            String channelName = step.getString("channel");
            channels
                .get(channelName)
                .subscribe(
                    (status, error) -> {
                      JsonObject.Builder o =
                          JsonObject.builder()
                              .put("type", "status")
                              .put("channel", channelName)
                              .put("status", status.name());
                      if (error != null) {
                        o.put(
                            "error",
                            JsonObject.builder()
                                .put("kind", error.kind())
                                .put("message", error.message())
                                .build());
                      }
                      output(o.build());
                    });
          }
          case "unsubscribe" -> channels.get(step.getString("channel")).unsubscribe();
          case "set_auth" -> client.setAuth(step.getString("token"));
          case "disconnect" -> client.disconnect();
          case "expect_connect" -> {
            until(at + ": a connect", () -> !connects.isEmpty());
            synchronized (lock) {
              socket = connects.remove(0);
            }
            assertEquals(step.getString("url"), socket.url, at + ": url");
          }
          case "open" -> {
            socket.opened = true;
            socket.ready.complete(socket);
          }
          case "close" -> {
            int code = step.get("code").asInt();
            if (socket.opened) {
              String reason = step.getString("reason");
              socket.listener.onClose(code, reason == null ? "" : reason);
            } else {
              socket.ready.completeExceptionally(new ConnectException("connection refused"));
            }
          }
          case "expect_closed" -> {
            until(at + ": a close", () -> !closes.isEmpty());
            int code;
            synchronized (lock) {
              code = closes.remove(0);
            }
            assertEquals(step.get("code").asInt(), code, at + ": close code");
          }
          case "expect_send" -> {
            until(at + ": a frame", () -> !sent.isEmpty());
            String text;
            synchronized (lock) {
              text = sent.remove(0);
            }
            assertTrue(
                jsonEquals(decode(text), step.get("frame")),
                at + ": sent " + text + ", want " + step.get("frame"));
          }
          case "receive" -> {
            String text =
                step.get("text") instanceof JsonString s
                    ? s.value()
                    : encode((JsonObject) step.get("frame"));
            socket.listener.onText(text);
          }
          case "expect" -> {
            until(at + ": an output", () -> !outputs.isEmpty());
            JsonValue got;
            synchronized (lock) {
              got = outputs.remove(0);
            }
            String problem = mismatch(got, step.get("output"), at);
            assertTrue(problem == null, problem);
          }
          case "expect_cursor" -> {
            settle(client);
            String want = step.getString("cursor");
            assertEquals(want, channels.get(step.getString("channel")).cursor(), at + ": cursor");
          }
          case "expect_timer" -> {
            String kind = step.getString("timer");
            until(at + ": timer " + kind, () -> timers.containsKey(kind));
            long delay;
            synchronized (lock) {
              delay = timers.get(kind).delayMs();
            }
            assertEquals(step.get("delay_ms").asLong(), delay, at + ": delay");
          }
          case "expect_no_timer" -> {
            settle(client);
            boolean pending;
            synchronized (lock) {
              pending = timers.containsKey(step.getString("timer"));
            }
            assertFalse(pending, at + ": timer pending");
          }
          case "fire" -> {
            String kind = step.getString("timer");
            until(at + ": timer " + kind, () -> timers.containsKey(kind));
            PendingTimer timer;
            synchronized (lock) {
              timer = timers.remove(kind);
            }
            timer.fire().run();
          }
          case "expect_idle" -> idle(client, at);
          default -> fail(at + ": unknown op");
        }
      }
      idle(client, name + ": end");
      client.disconnect();
    }
  }
}
