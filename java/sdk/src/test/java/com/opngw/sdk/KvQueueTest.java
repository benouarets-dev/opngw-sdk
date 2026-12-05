package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * KV namespaces, queues and push batches against a fake proxy
 * (python/tests/test_kv_queue_service.py).
 */
class KvQueueTest {
  static final Instant AT = Instant.ofEpochSecond(1800000000L);

  @Test
  void kv() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on("PUT", "/v1/kv/config/values/", Answer.status(204, Map.of()));
      proxy.on("DELETE", "/v1/kv/config/values/", Answer.status(204, Map.of()));
      proxy.on(
          "GET",
          "/v1/kv/config/values/",
          new Answer(
              200,
              new byte[] {0, 1},
              Map.of(
                  "x-opngw-kv-metadata",
                  "%7B%22plan%22%3A%22pro%C3%A9%22%7D",
                  "x-opngw-kv-expiration",
                  "1800000000")));
      proxy.on("GET", "/v1/kv/config/values/missing", FakeProxy.error(404, "key_not_found"));
      proxy.on("GET", "/v1/kv/config/values/bare", Answer.status(404, Map.of()));
      proxy.on(
          "GET",
          "/v1/kv/config/keys",
          Answer.json(
              "{\"keys\": [{\"name\": \"a\", \"expiration\": 1800000000, \"metadata\": {\"x\": 1}},"
                  + " {\"name\": \"b\"}], \"list_complete\": false, \"cursor\": \"c\"}"));
      Kv kv = proxy.env("{\"config\": {\"kind\": \"kv\"}}").kv("config");

      kv.put(
          "user/1 ä",
          new byte[] {0, 1},
          KvPutOptions.defaults()
              .withExpirationTtl(Duration.ofHours(1))
              .withMetadata(Map.of("plan", "proé")));
      FakeProxy.Request sent = proxy.last();
      assertEquals("/v1/kv/config/values/user%2F1%20%C3%A4?expiration_ttl=3600", sent.path());
      assertEquals("%7B%22plan%22%3A%22pro%C3%A9%22%7D", sent.header("x-opngw-kv-metadata"));
      assertArrayEquals(new byte[] {0, 1}, sent.body());
      Instant at = Instant.parse("2027-01-01T00:00:00Z");
      kv.put("k", "text", KvPutOptions.defaults().withExpiration(at));
      assertEquals("/v1/kv/config/values/k?expiration=" + at.getEpochSecond(), proxy.last().path());
      assertEquals("text", proxy.last().text());
      assertNull(proxy.last().header("x-opngw-kv-metadata"));
      kv.put("k", "v", KvPutOptions.defaults().withMetadata(null));
      assertEquals("null", proxy.last().header("x-opngw-kv-metadata"));
      kv.put("k", new ByteArrayInputStream("streamed".getBytes(StandardCharsets.UTF_8)), null);
      assertEquals("streamed", proxy.last().text());

      KvValue value = kv.get("k", KvGetOptions.defaults().withCacheTtl(Duration.ofMinutes(1)));
      assertEquals("/v1/kv/config/values/k?cache_ttl=60", proxy.last().path());
      assertArrayEquals(new byte[] {0, 1}, value.bytes());
      assertEquals(Json.parse("{\"plan\": \"proé\"}"), value.metadata());
      assertEquals(Map.of("plan", "proé"), value.metadata(Map.class));
      assertEquals(AT, value.expiration());
      assertArrayEquals(new byte[] {0, 1}, value.stream().readAllBytes());
      assertThrows(KeyNotFoundException.class, () -> kv.get("missing"));
      KeyNotFoundException bare = assertThrows(KeyNotFoundException.class, () -> kv.get("bare"));
      assertEquals("key_not_found", bare.code());

      Map<String, KvValue> many = kv.getMany(List.of("k", "missing"));
      assertEquals(List.of("k", "missing"), new ArrayList<>(many.keySet()));
      assertNull(many.get("missing"));
      assertArrayEquals(new byte[] {0, 1}, many.get("k").bytes());
      Map<String, KvValue> reversed = kv.getMany(List.of("missing", "k"));
      assertEquals(List.of("missing", "k"), new ArrayList<>(reversed.keySet()));
      assertThrows(
          InvalidRequestException.class,
          () -> kv.getMany(IntStream.range(0, 101).mapToObj(Integer::toString).toList()));

      assertThrows(
          InvalidRequestException.class,
          () -> kv.get("k", KvGetOptions.defaults().withCacheTtl(Duration.ofSeconds(10))));
      assertThrows(InvalidRequestException.class, () -> kv.get(""));
      assertThrows(InvalidRequestException.class, () -> kv.get("a\0b"));
      assertThrows(InvalidRequestException.class, () -> kv.get("\ud800"));
      assertThrows(TooLargeException.class, () -> kv.get("k".repeat(513)));
      assertThrows(TooLargeException.class, () -> kv.put("k", new byte[2 * 1024 * 1024 + 1]));
      assertThrows(
          TooLargeException.class,
          () ->
              kv.put(
                  "k",
                  new byte[0],
                  KvPutOptions.defaults().withMetadata(Map.of("x", "y".repeat(1100)))));
      assertThrows(
          com.opngw.sdk.json.JsonException.class,
          () -> KvPutOptions.defaults().withMetadata(new Object()));

      kv.delete("k");
      assertEquals("DELETE", proxy.last().method());
      KvList page = kv.list(KvListOptions.defaults().withPrefix("a").withLimit(2).withCursor("x"));
      assertEquals("/v1/kv/config/keys?prefix=a&cursor=x&limit=2", proxy.last().path());
      assertEquals(new KvKey("a", AT, Json.parse("{\"x\": 1}")), page.keys().get(0));
      assertNull(page.keys().get(1).expiration());
      assertFalse(page.listComplete());
      assertEquals("c", page.cursor());
      assertThrows(
          InvalidRequestException.class, () -> kv.list(KvListOptions.defaults().withLimit(0)));
      assertEquals("/v1/kv/config/keys", kvListPath(proxy, kv));
    }
  }

  private static String kvListPath(FakeProxy proxy, Kv kv) {
    kv.list();
    return proxy.last().path();
  }

  @Test
  void queue() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/queue/jobs/messages",
          r -> {
            int n = ((JsonObject) r.json()).getArray("messages").size();
            List<JsonValue> ids = new ArrayList<>();
            for (int i = 0; i < n; i++) {
              ids.add(Json.from("m" + i));
            }
            return Answer.json(JsonObject.builder().put("ids", new JsonArray(ids)).build());
          });
      proxy.on(
          "POST",
          "/v1/queue/jobs/pull",
          Answer.json(
              "{\"messages\": [{\"id\": \"m0\", \"lease_id\": \"l0\", \"timestamp\": 1800000000000,"
                  + " \"attempts\": 1, \"content_type\": \"json\", \"body\": {\"a\": 1}}, {\"id\":"
                  + " \"m1\", \"lease_id\": \"l1\", \"timestamp\": 0, \"attempts\": 2,"
                  + " \"content_type\": \"bytes\", \"body\": \"AAE=\"}, {\"id\": \"m2\", \"lease_id\":"
                  + " \"l2\", \"timestamp\": 0, \"attempts\": 1, \"content_type\": \"text\","
                  + " \"body\": \"zwei\"}]}"));
      proxy.on("POST", "/v1/queue/jobs/ack", Answer.json("{\"acked\": 2, \"retried\": 1}"));
      proxy.on("POST", "/v1/queue/full/messages", FakeProxy.error(507, "full"));
      Env env = proxy.env("{\"jobs\": {\"kind\": \"queue\"}, \"full\": {\"kind\": \"queue\"}}");
      Queue jobs = env.queue("jobs");

      assertEquals(
          "m0", jobs.send(QueueMessage.of(Map.of("order", 7)).withDelay(Duration.ofSeconds(30))));
      assertEquals(
          Json.parse(
              "{\"messages\": [{\"body\": {\"order\": 7}, \"content_type\": \"json\","
                  + " \"delay_seconds\": 30}]}"),
          proxy.last().json());
      List<String> ids =
          jobs.sendBatch(
              List.of(
                  QueueMessage.text("zwei"),
                  QueueMessage.of(new byte[] {0, 1}),
                  QueueMessage.of(4).withDelay(Duration.ofHours(1)),
                  QueueMessage.of(List.of(1)).withContentType("v8")),
              Duration.ofSeconds(5));
      assertEquals(List.of("m0", "m1", "m2", "m3"), ids);
      assertEquals(
          Json.parse(
              "[{\"body\": \"zwei\", \"content_type\": \"text\", \"delay_seconds\": 5},"
                  + " {\"body\": \"AAE=\", \"content_type\": \"bytes\", \"delay_seconds\": 5},"
                  + " {\"body\": 4, \"content_type\": \"json\", \"delay_seconds\": 3600},"
                  + " {\"body\": [1], \"content_type\": \"json\", \"delay_seconds\": 5}]"),
          ((JsonObject) proxy.last().json()).get("messages"));
      assertEquals("m0", jobs.send("plain"));
      assertEquals(
          Json.parse("{\"messages\": [{\"body\": \"plain\", \"content_type\": \"json\"}]}"),
          proxy.last().json());
      int sent = proxy.requests.size();
      assertEquals(List.of(), jobs.sendBatch(List.of()));
      assertEquals(sent, proxy.requests.size());
      assertThrows(
          TooLargeException.class, () -> jobs.send(QueueMessage.text("x".repeat(128 * 1024 + 1))));
      assertThrows(
          TooLargeException.class,
          () -> jobs.sendBatch(IntStream.range(0, 101).mapToObj(i -> QueueMessage.of(i)).toList()));
      assertThrows(
          TooLargeException.class,
          () -> jobs.sendBatch(Collections.nCopies(3, QueueMessage.of(new byte[100_000]))));
      assertThrows(
          InvalidRequestException.class,
          () -> jobs.send(QueueMessage.of("x").withContentType("bytes")));
      assertThrows(
          InvalidRequestException.class,
          () -> jobs.send(QueueMessage.of(new byte[] {1}).withContentType("text")));
      assertThrows(
          InvalidRequestException.class,
          () -> jobs.send(QueueMessage.of(1).withDelay(Duration.ofHours(13))));
      assertThrows(InvalidRequestException.class, () -> jobs.send(new Object()));
      assertThrows(
          InvalidRequestException.class,
          () -> jobs.send(QueueMessage.of(1).withContentType("xml")));
      assertEquals(sent, proxy.requests.size());
      FullException full = assertThrows(FullException.class, () -> env.queue("full").send(1));
      assertEquals(507, full.status());

      List<Message> pulled =
          jobs.pull(
              QueuePullOptions.defaults()
                  .withBatchSize(3)
                  .withVisibilityTimeout(Duration.ofMillis(500)));
      assertEquals(
          Json.parse("{\"batch_size\": 3, \"visibility_timeout_ms\": 500}"), proxy.last().json());
      assertEquals(Map.of("a", 1L), pulled.get(0).body());
      assertArrayEquals(new byte[] {0, 1}, (byte[]) pulled.get(1).body());
      assertEquals("zwei", pulled.get(2).body());
      assertEquals("zwei", pulled.get(2).text());
      assertEquals("l0", pulled.get(0).leaseId());
      assertEquals(AT, pulled.get(0).timestamp());
      assertEquals(2, pulled.get(1).attempts());
      jobs.pull();
      assertEquals(JsonObject.EMPTY, proxy.last().json());
      assertEquals(
          new QueueAckResult(2, 1),
          jobs.ack(
              List.of("l0", "l1"), List.of(Retry.of("l2", Duration.ofMinutes(1)), Retry.of("l3"))));
      assertEquals(
          Json.parse(
              "{\"acks\": [\"l0\", \"l1\"], \"retries\": [{\"lease_id\": \"l2\", \"delay_seconds\":"
                  + " 60}, {\"lease_id\": \"l3\"}]}"),
          proxy.last().json());
    }
  }

  @Test
  void messageBatch() {
    StringBuilder messages = new StringBuilder();
    for (int i = 0; i < 4; i++) {
      messages.append(i == 0 ? "" : ", ");
      messages.append(
          "{\"id\": \""
              + i
              + "\", \"timestamp\": 0, \"attempts\": 1, \"content_type\": \"json\", \"body\": "
              + i
              + "}");
    }
    MessageBatch batch =
        MessageBatch.fromJson(
            Json.parse("{\"version\": 1, \"queue\": \"jobs\", \"messages\": [" + messages + "]}"));
    assertEquals("jobs", batch.queue());
    assertEquals(4, batch.messages().size());
    assertEquals(Instant.EPOCH, batch.messages().get(0).timestamp());
    assertNull(batch.messages().get(0).leaseId());
    batch.messages().get(0).retry(Duration.ofSeconds(30));
    batch.messages().get(0).ack(); // the first decision wins
    batch.messages().get(1).ack();
    assertEquals(
        Json.parse(
            "{\"ack\": [\"1\", \"2\", \"3\"], \"retry\": [{\"id\": \"0\", \"delay_seconds\": 30}]}"),
        batch.answer().toJson());
    assertEquals(
        Json.parse(
            "{\"ack\": [\"1\"], \"retry\": [{\"id\": \"0\", \"delay_seconds\": 30}, {\"id\": \"2\"},"
                + " {\"id\": \"3\"}], \"error\": \"boom\"}"),
        batch.answer(new IllegalStateException("boom")).toJson());
    assertEquals("IllegalStateException", batch.answer(new IllegalStateException()).error());
    assertEquals(4096, batch.answer(new RuntimeException("x".repeat(5000))).error().length());
    batch.retryAll();
    assertEquals(
        List.of(new QueueRetry("2", null), new QueueRetry("3", null)),
        batch.answer().retry().subList(1, 3));
    assertThrows(
        InvalidRequestException.class, () -> batch.messages().get(2).retry(Duration.ofHours(13)));
    assertThrows(
        InvalidRequestException.class,
        () -> MessageBatch.fromJson(Json.parse("{\"messages\": 1}")));
    assertThrows(InvalidRequestException.class, () -> MessageBatch.fromJson(JsonNull.INSTANCE));
    assertThrows(
        InvalidRequestException.class,
        () -> MessageBatch.fromJson("not json".getBytes(StandardCharsets.UTF_8)));

    MessageBatch all =
        MessageBatch.fromJson(
            ("{\"queue\": \"q\", \"messages\": [{\"id\": \"a\", \"timestamp\": 1800000000000,"
                    + " \"attempts\": 2, \"content_type\": \"bytes\", \"body\": \"AAE=\"}, {\"id\":"
                    + " \"b\", \"content_type\": \"text\", \"body\": \"hi\"}]}")
                .getBytes(StandardCharsets.UTF_8));
    assertEquals(AT, all.messages().get(0).timestamp());
    assertArrayEquals(new byte[] {0, 1}, all.messages().get(0).bytes());
    assertEquals("hi", all.messages().get(1).body());
    all.retryAll(Duration.ofMinutes(2));
    all.ackAll(); // decided already
    QueueAnswer answer = all.answer();
    assertTrue(answer.ack().isEmpty());
    assertEquals(List.of(new QueueRetry("a", 120L), new QueueRetry("b", 120L)), answer.retry());
    assertNotNull(answer.toJson().getArray("ack"));
  }
}
