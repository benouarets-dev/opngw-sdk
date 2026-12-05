package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.VectorQuery.ReturnMetadata;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonObject;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Vector indexes against a fake proxy (python/tests/test_vectorize.py). */
class VectorizeTest {
  static final String BINDINGS =
      "{\"docs\": {\"kind\": \"vectorize\", \"dimensions\": 3, \"metric\": \"cosine\"},"
          + " \"cache\": {\"kind\": \"sqlite\"}}";

  @Test
  void accessor() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      assertEquals(Optional.of(Kind.VECTORIZE), env.kind("docs"));
      assertThrows(WrongKindException.class, () -> env.vectorize("cache"));
      assertThrows(BindingNotFoundException.class, () -> env.vectorize("nope"));
      assertSame(env.vectorize("docs"), env.vectorize("docs"));
    }
  }

  @Test
  void writes() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/vectorize/docs/",
          Answer.json("{\"mutationId\": \"7\", \"count\": 1, \"ids\": [\"a\"]}"));
      VectorizeIndex index = proxy.env(BINDINGS).vectorize("docs");
      VectorMutation m =
          index.upsert(
              List.of(
                  Vector.of("a", 1, 0.1f, 0)
                      .withNamespace("n")
                      .withMetadata(Map.of("genre", "doc", "html", "<b>ä")),
                  Vector.of("b", 0, 1, 0)));
      assertEquals(new VectorMutation("7", 1, List.of("a")), m);
      FakeProxy.Request request = proxy.last();
      assertEquals("POST /v1/vectorize/docs/upsert", request.method() + " " + request.path());
      assertEquals("application/json", request.header("content-type"));
      assertEquals(
          Json.parse(
              "{\"vectors\": [{\"id\": \"a\", \"values\": [1.0, 0.1, 0.0], \"namespace\": \"n\","
                  + " \"metadata\": {\"genre\": \"doc\", \"html\": \"<b>ä\"}}, {\"id\": \"b\","
                  + " \"values\": [0.0, 1.0, 0.0]}]}"),
          request.json());
      assertTrue(request.text().contains("[1.0,0.1,0.0]"));
      index.insert(List.of(Vector.of("a", 1, 2, 3)));
      assertEquals("/v1/vectorize/docs/insert", proxy.last().path());
      proxy.on(
          "POST",
          "/v1/vectorize/docs/delete_by_ids",
          Answer.json("{\"mutationId\": \"8\", \"count\": 0, \"ids\": []}"));
      assertEquals(new VectorMutation("8", 0, List.of()), index.deleteByIds(List.of()));
      assertEquals(Json.parse("{\"ids\": []}"), proxy.last().json());
    }
  }

  @Test
  void limits() throws IOException {
    List<Map.Entry<Class<? extends OpngwException>, Consumer<VectorizeIndex>>> cases =
        List.of(
            Map.entry(InvalidRequestException.class, i -> i.insert(List.of(Vector.of("", 1)))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.insert(List.of(Vector.of("x".repeat(65), 1)))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.insert(List.of(Vector.of("ä".repeat(33), 1)))),
            Map.entry(InvalidRequestException.class, i -> i.insert(List.of(Vector.of("a")))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.insert(List.of(Vector.of("a", new float[1537])))),
            Map.entry(
                InvalidRequestException.class, i -> i.upsert(List.of(Vector.of("a", Float.NaN)))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.upsert(List.of(Vector.of("a", Float.POSITIVE_INFINITY)))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.upsert(List.of(new Vector("a", null, null, null)))),
            Map.entry(
                InvalidRequestException.class, i -> i.query(new float[] {Float.NEGATIVE_INFINITY})),
            Map.entry(
                InvalidRequestException.class,
                i -> i.upsert(List.of(Vector.of("a", 1).withNamespace("x".repeat(65))))),
            Map.entry(
                InvalidRequestException.class,
                i ->
                    i.upsert(
                        List.of(
                            Vector.of("a", 1).withMetadata(Map.of("t", "x".repeat(10 << 10)))))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.upsert(List.of(Vector.of("a", 1).withMetadata(List.of(1))))),
            Map.entry(
                TooLargeException.class,
                i -> i.upsert(Collections.nCopies(1001, Vector.of("a", 1)))),
            Map.entry(TooLargeException.class, i -> i.getByIds(Collections.nCopies(1001, "a"))),
            Map.entry(InvalidRequestException.class, i -> i.deleteByIds(List.of(""))),
            Map.entry(InvalidRequestException.class, i -> i.deleteByIds(null)),
            Map.entry(
                InvalidRequestException.class,
                i -> i.query(new float[] {1}, VectorQuery.defaults().withTopK(0))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.query(new float[] {1}, VectorQuery.defaults().withTopK(101))),
            Map.entry(
                InvalidRequestException.class,
                i ->
                    i.query(
                        new float[] {1},
                        VectorQuery.defaults().withTopK(51).withReturnValues(true))),
            Map.entry(
                InvalidRequestException.class,
                i ->
                    i.queryById(
                        "a",
                        VectorQuery.defaults()
                            .withTopK(51)
                            .withReturnMetadata(ReturnMetadata.ALL))),
            Map.entry(
                InvalidRequestException.class,
                i -> i.query(new float[] {1}, VectorQuery.defaults().withFilter(List.of(1)))),
            Map.entry(InvalidRequestException.class, i -> i.queryById("")),
            Map.entry(
                InvalidRequestException.class,
                i ->
                    i.query(
                        new float[] {1}, VectorQuery.defaults().withNamespace("x".repeat(65)))));
    try (FakeProxy proxy = new FakeProxy()) {
      VectorizeIndex index = proxy.env(BINDINGS).vectorize("docs");
      for (int n = 0; n < cases.size(); n++) {
        var c = cases.get(n);
        assertThrows(c.getKey(), () -> c.getValue().accept(index), "case " + n);
      }
      assertThrows(
          JsonException.class, () -> Vector.of("a", 1).withMetadata(Map.of("t", Double.NaN)));
      assertTrue(proxy.requests.isEmpty());
    }
  }

  @Test
  void query() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/vectorize/docs/query",
          Answer.json(
              "{\"count\": 2, \"matches\": [{\"id\": \"a\", \"score\": 0.99, \"values\": [1,"
                  + " 0.10000000149011612, 0], \"namespace\": \"n\", \"metadata\": {\"genre\":"
                  + " \"doc\", \"year\": 2001}}, {\"id\": \"b\", \"score\": null}]}"));
      VectorizeIndex index = proxy.env(BINDINGS).vectorize("docs");
      VectorMatches found =
          index.query(
              new float[] {1, 0, 0},
              VectorQuery.defaults()
                  .withTopK(2)
                  .withNamespace("n")
                  .withReturnValues(true)
                  .withReturnMetadata(ReturnMetadata.ALL)
                  .withFilter(Map.of("genre", "doc", "year", Map.of("$gte", 2000))));
      assertEquals(2, found.count());
      VectorMatch a = found.matches().get(0);
      VectorMatch b = found.matches().get(1);
      assertEquals(List.of("a", 0.99, "n"), List.of(a.id(), a.score(), a.namespace()));
      assertArrayEquals(new float[] {1, 0.1f, 0}, a.values());
      assertEquals(Json.parse("{\"genre\": \"doc\", \"year\": 2001}"), a.metadata());
      assertEquals("b", b.id());
      assertTrue(Double.isNaN(b.score()));
      assertNull(b.values());
      assertNull(b.namespace());
      assertNull(b.metadata());
      JsonObject sent = (JsonObject) proxy.last().json();
      assertEquals(
          Json.parse(
              "{\"vector\": [1.0, 0.0, 0.0], \"topK\": 2, \"namespace\": \"n\", \"returnValues\":"
                  + " true, \"returnMetadata\": \"all\", \"filter\": {\"genre\": \"doc\", \"year\":"
                  + " {\"$gte\": 2000}}}"),
          sent);
      index.queryById("a");
      assertEquals(Json.parse("{\"id\": \"a\", \"topK\": 5}"), proxy.last().json());
      index.query(
          new float[] {1, 0, 0},
          VectorQuery.defaults().withTopK(51).withReturnMetadata(ReturnMetadata.INDEXED));
      assertEquals("indexed", proxy.last().json().get("returnMetadata").asString());
    }
  }

  @Test
  void getAndDescribe() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/vectorize/docs/get_by_ids",
          Answer.json(
              "{\"vectors\": [{\"id\": \"b\", \"values\": [0, 1, 0]}, {\"id\": \"a\", \"values\":"
                  + " [1, 0, 0], \"namespace\": \"n\", \"metadata\": {\"g\": 1}}]}"));
      proxy.on(
          "GET",
          "/v1/vectorize/docs",
          Answer.json(
              "{\"dimensions\": 3, \"metric\": \"cosine\", \"vectorCount\": 2,"
                  + " \"processedUpToDatetime\": 1764928800000, \"processedUpToMutation\": 8}"));
      VectorizeIndex index = proxy.env(BINDINGS).vectorize("docs");
      assertEquals(
          List.of(
              Vector.of("b", 0, 1, 0),
              Vector.of("a", 1, 0, 0).withNamespace("n").withMetadata(Map.of("g", 1))),
          index.getByIds(List.of("b", "a", "c")));
      assertEquals(Json.parse("{\"ids\": [\"b\", \"a\", \"c\"]}"), proxy.last().json());
      assertEquals(new VectorIndexInfo(3, "cosine", 2, 1764928800000L, 8), index.describe());
      assertEquals("GET /v1/vectorize/docs", proxy.last().method() + " " + proxy.last().path());
    }
  }

  @Test
  void errors() throws IOException {
    try (FakeProxy proxy = new FakeProxy()) {
      proxy.on(
          "POST",
          "/v1/vectorize/docs/query",
          FakeProxy.error(400, "invalid", "the index has 3 dimensions"));
      proxy.on("POST", "/v1/vectorize/docs/insert", FakeProxy.error(413, "too_large"));
      proxy.on("GET", "/v1/vectorize/docs", FakeProxy.error(502, "unavailable"));
      VectorizeIndex index = proxy.env(BINDINGS).vectorize("docs");
      InvalidRequestException e =
          assertThrows(InvalidRequestException.class, () -> index.query(new float[] {1, 2}));
      assertEquals(List.of(400, "docs"), List.of(e.status(), e.binding()));
      assertThrows(TooLargeException.class, () -> index.insert(List.of(Vector.of("a", 1))));
      assertThrows(UnavailableException.class, index::describe);
    }
  }
}
