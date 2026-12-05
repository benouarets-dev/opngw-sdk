package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.Env;
import com.opngw.sdk.InvalidRequestException;
import com.opngw.sdk.Kind;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.Vector;
import com.opngw.sdk.VectorIndexInfo;
import com.opngw.sdk.VectorMatch;
import com.opngw.sdk.VectorMatches;
import com.opngw.sdk.VectorMutation;
import com.opngw.sdk.VectorQuery;
import com.opngw.sdk.VectorQuery.ReturnMetadata;
import com.opngw.sdk.VectorizeIndex;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The dev runtime's vector indexes (test_vectorize.py, dev/vectorize_test.go). */
class VectorizeDevTest {
  static final Instant START = Instant.parse("2026-12-05T10:00:00Z");

  static Map<String, Object> map(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  static final List<Vector> FIXTURE =
      List.of(
          Vector.of("a", 1, 0, 0)
              .withNamespace("x")
              .withMetadata(
                  map(
                      "genre",
                      "doc",
                      "year",
                      1999,
                      "tags",
                      List.of("t1", "t2"),
                      "nested",
                      Map.of("k", "v"),
                      "flag",
                      true)),
          Vector.of("b", 0.9f, 0.1f, 0)
              .withMetadata(map("genre", "news", "year", 2005, "score", null)),
          Vector.of("c", 0, 1, 0)
              .withNamespace("y")
              .withMetadata(map("genre", "Doc", "year", "2001")),
          Vector.of("d", 0, 0, 1),
          Vector.of("e", -1, 0, 0).withMetadata(map("genre", "doc", "year", 2010.5)));

  static void withIndex(DevBinding binding, DevClock clock, Consumer<VectorizeIndex> test) {
    try (DevRuntime dev =
            DevRuntime.builder()
                .clock(clock != null ? clock : DevClock.virtual(START))
                .binding("vectors", binding)
                .start();
        Env env = dev.env()) {
      VectorizeIndex index = env.vectorize("vectors");
      index.upsert(FIXTURE);
      test.accept(index);
    }
  }

  static String ids(VectorMatches found) {
    return String.join(",", found.matches().stream().map(VectorMatch::id).toList());
  }

  static String sortedIds(VectorMatches found) {
    return String.join(",", found.matches().stream().map(VectorMatch::id).sorted().toList());
  }

  static double hypot(double a, double b) {
    return Math.sqrt(a * a + b * b);
  }

  static Stream<Arguments> scores() {
    double f9 = 0.9f;
    double f1 = 0.1f;
    return Stream.of(
        Arguments.of("cosine", new double[] {1, f9 / hypot(f9, f1), 0, 0, -1}),
        Arguments.of("euclidean", new double[] {0, hypot(f1, f1), Math.sqrt(2), Math.sqrt(2), 2}),
        Arguments.of("dot-product", new double[] {-1, -f9, 0, 0, 1}));
  }

  @ParameterizedTest
  @MethodSource("scores")
  void scoresPerMetric(String metric, double[] scores) {
    withIndex(
        DevBinding.builder(Kind.VECTORIZE).metric(metric).build(),
        null,
        index -> {
          VectorMatches found =
              index.query(new float[] {1, 0, 0}, VectorQuery.defaults().withTopK(10));
          assertEquals("a,b,c,d,e", ids(found));
          assertEquals(5, found.count());
          for (int i = 0; i < scores.length; i++) {
            VectorMatch m = found.matches().get(i);
            assertEquals(scores[i], m.score(), 1e-6, metric + " " + m.id());
            assertNull(m.values());
            assertNull(m.metadata());
          }
          VectorIndexInfo info = index.describe();
          assertEquals(metric, info.metric());
          assertEquals(3, info.dimensions());
          assertEquals(5, info.vectorCount());
          assertEquals(1, info.processedUpToMutation());
        });
  }

  static Stream<Arguments> filters() {
    return Stream.of(
        Arguments.of(map("genre", "doc"), "a,e"),
        Arguments.of(map("genre", map("$eq", "doc")), "a,e"),
        Arguments.of(map("genre", map("$ne", "doc")), "b,c,d"),
        Arguments.of(map("genre", map("$in", List.of("doc", "news"))), "a,b,e"),
        Arguments.of(map("genre", map("$nin", List.of("doc", "news"))), "c,d"),
        Arguments.of(map("genre", map("$in", List.of())), ""),
        Arguments.of(map("genre", map("$nin", List.of())), "a,b,c,d,e"),
        Arguments.of(map("genre", map("$in", Arrays.asList("news", null))), "b,d"),
        Arguments.of(map("genre", map("$nin", Arrays.asList("news", null))), "a,c,e"),
        Arguments.of(map("genre", null), "d"),
        Arguments.of(map("genre", map("$ne", null)), "a,b,c,e"),
        Arguments.of(map("score", null), "a,b,c,d,e"),
        Arguments.of(map("score", map("$ne", null)), ""),
        Arguments.of(map("year", map("$gte", 2000)), "b,e"),
        Arguments.of(map("year", map("$gte", "2000")), "c"),
        Arguments.of(map("year", map("$gt", 1999, "$lt", 2010)), "b"),
        Arguments.of(map("year", map("$lte", 1999)), "a"),
        Arguments.of(map("year", 1999.0), "a"),
        Arguments.of(map("year", 1999, "genre", "doc"), "a"),
        Arguments.of(map("nested.k", "v"), "a"),
        Arguments.of(map("nested.k", map("$ne", "v")), "b,c,d,e"),
        Arguments.of(map("tags.0", "t1"), "a"),
        Arguments.of(map("tags.-1", "t2"), "a"),
        Arguments.of(map("flag", true), "a"),
        Arguments.of(map("flag", 1), ""),
        Arguments.of(map("genre", map("$lt", "doc")), "c"));
  }

  @ParameterizedTest
  @MethodSource("filters")
  void filtersMatch(Map<String, Object> spec, String want) {
    withIndex(
        DevBinding.builder(Kind.VECTORIZE).dimensions(3).build(),
        null,
        index ->
            assertEquals(
                want,
                sortedIds(
                    index.query(
                        new float[] {1, 0, 0},
                        VectorQuery.defaults().withTopK(10).withFilter(spec)))));
  }

  static Stream<Map<String, Object>> invalidFilters() {
    return Stream.of(
        map(),
        map("genre", map()),
        map("genre", map("$eq", "a", "$ne", "b")),
        map("genre", map("$in", List.of("a"), "$gt", "b")),
        map("year", map("$gt", 1, "$gte", 2)),
        map("year", map("$lt", 1, "$lte", 2)),
        map("genre", map("$foo", 1)),
        map("genre", map("plain", 1)),
        map("$genre", 1),
        map("a..b", 1),
        map("a|b", 1),
        map("genre", map("$in", "doc")),
        map("genre", map("$in", List.of(List.of("doc")))),
        map("genre", map("$lt", true)),
        map("genre", List.of("doc")),
        map("genre", map("$eq", map("a", 1))),
        map("genre", "x".repeat(2048)));
  }

  @ParameterizedTest
  @MethodSource("invalidFilters")
  void invalidFiltersAreRefused(Map<String, Object> spec) {
    withIndex(
        DevBinding.of(Kind.VECTORIZE),
        null,
        index ->
            assertThrows(
                InvalidRequestException.class,
                () -> index.query(new float[] {1, 0, 0}, VectorQuery.defaults().withFilter(spec))));
  }

  @Test
  void queryOptions() {
    String longText = "a".repeat(63) + "é";
    DevBinding binding =
        DevBinding.builder(Kind.VECTORIZE)
            .metadataIndexes(
                Map.of(
                    "genre", "string", "nested.k", "string", "long", "string", "missing", "number"))
            .build();
    withIndex(
        binding,
        null,
        index -> {
          index.upsert(
              List.of(
                  Vector.of("f", 0, 1, 1)
                      .withMetadata(map("genre", "x", "long", longText, "other", 1))));
          VectorMatches found =
              index.query(
                  new float[] {1, 0, 0},
                  VectorQuery.defaults()
                      .withTopK(2)
                      .withNamespace("y")
                      .withReturnValues(true)
                      .withReturnMetadata(ReturnMetadata.ALL));
          assertEquals("c", ids(found));
          assertEquals("y", found.matches().get(0).namespace());
          assertArrayEquals(new float[] {0, 1, 0}, found.matches().get(0).values());
          assertEquals(
              "{\"genre\":\"Doc\",\"year\":\"2001\"}",
              Json.write(found.matches().get(0).metadata()));
          found =
              index.query(
                  new float[] {0, 1, 1},
                  VectorQuery.defaults().withTopK(1).withReturnMetadata(ReturnMetadata.INDEXED));
          assertEquals(
              "{\"genre\":\"x\",\"long\":\"" + "a".repeat(63) + "\"}",
              Json.write(found.matches().get(0).metadata()));
          found =
              index.query(
                  new float[] {1, 0, 0},
                  VectorQuery.defaults().withTopK(1).withReturnMetadata(ReturnMetadata.INDEXED));
          assertEquals(
              "{\"genre\":\"doc\",\"nested\":{\"k\":\"v\"}}",
              Json.write(found.matches().get(0).metadata()));
          found =
              index.query(
                  new float[] {0, 0, 1},
                  VectorQuery.defaults().withTopK(1).withReturnMetadata(ReturnMetadata.ALL));
          assertEquals("d", ids(found));
          assertNull(found.matches().get(0).metadata());
          found = index.queryById("c", VectorQuery.defaults().withTopK(2));
          assertEquals("c,f", ids(found));
          assertEquals(1, found.matches().get(0).score(), 1e-6);
          assertEquals(0, index.queryById("zz").count());
          assertEquals(5, index.query(new float[] {1, 0, 0}).count());
          assertThrows(InvalidRequestException.class, () -> index.query(new float[] {1, 0}));
        });
  }

  @Test
  void writesAndReads() {
    DevClock clock = DevClock.virtual(START);
    withIndex(
        DevBinding.of(Kind.VECTORIZE),
        clock,
        index -> {
          VectorMutation m =
              index.insert(
                  List.of(
                      Vector.of("a", 0, 0, 1), Vector.of("g", 1, 1, 0), Vector.of("g", 0, 1, 1)));
          assertEquals(new VectorMutation("2", 1, List.of("g")), m);
          m =
              index.upsert(
                  List.of(
                      Vector.of("a", 0, 0, 2), Vector.of("h", 1, 1, 0), Vector.of("h", 0, 1, 2)));
          assertEquals(new VectorMutation("3", 2, List.of("a", "h")), m);
          assertEquals(
              List.of(Vector.of("h", 0, 1, 2), Vector.of("a", 0, 0, 2), Vector.of("g", 1, 1, 0)),
              index.getByIds(List.of("h", "zz", "a", "g", "h")));
          Vector c = index.getByIds(List.of("c")).get(0);
          assertEquals("y", c.namespace());
          assertEquals("{\"genre\":\"Doc\",\"year\":\"2001\"}", Json.write(c.metadata()));
          assertEquals(
              new VectorMutation("4", 2, List.of("h", "g")),
              index.deleteByIds(List.of("zz", "h", "g", "h")));
          VectorIndexInfo info = index.describe();
          assertEquals(5, info.vectorCount());
          assertEquals(4, info.processedUpToMutation());
          assertEquals(clock.millis(), info.processedUpToDatetime());
          assertThrows(
              InvalidRequestException.class, () -> index.upsert(List.of(Vector.of("x", 1, 2))));
          assertThrows(
              InvalidRequestException.class,
              () -> index.upsert(List.of(Vector.of("x", 1, 2, 3), Vector.of("y", 1, 2, 3, 4))));
        });
  }

  @Test
  void dimensions() {
    try (DevRuntime dev =
            DevRuntime.builder()
                .binding("open", DevBinding.of(Kind.VECTORIZE))
                .binding(
                    "fixed",
                    DevBinding.builder(Kind.VECTORIZE).dimensions(4).metric("euclidean").build())
                .start();
        Env env = dev.env()) {
      VectorizeIndex open = env.vectorize("open");
      assertEquals(0, open.query(new float[] {1, 2}).count());
      assertEquals(List.of(), open.getByIds(List.of("a")));
      assertEquals(new VectorIndexInfo(0, "cosine", 0, 0, 0), open.describe());
      assertEquals(new VectorMutation("1", 0, List.of()), open.deleteByIds(List.of("a")));
      assertEquals("2", open.upsert(List.of()).mutationId());
      open.upsert(List.of(Vector.of("a", 1, 2)));
      assertEquals(2, open.describe().dimensions());
      VectorizeIndex fixed = env.vectorize("fixed");
      assertEquals(4, fixed.describe().dimensions());
      assertEquals("euclidean", fixed.describe().metric());
      assertThrows(InvalidRequestException.class, () -> fixed.query(new float[] {1, 2, 3}));
      assertThrows(
          InvalidRequestException.class, () -> fixed.insert(List.of(Vector.of("a", 1, 2, 3))));
    }
    for (DevBinding bad :
        List.of(
            DevBinding.builder(Kind.VECTORIZE).metric("manhattan").build(),
            DevBinding.builder(Kind.VECTORIZE).dimensions(1537).build(),
            DevBinding.builder(Kind.VECTORIZE).metadataIndexes(Map.of("genre", "date")).build(),
            DevBinding.builder(Kind.VECTORIZE)
                .metadataIndexes(Map.of("$genre", "string"))
                .build())) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class, () -> DevRuntime.builder().binding("v", bad).start());
      assertTrue(e.getMessage().contains("binding v"), e.getMessage());
    }
  }

  @Test
  void persists(@TempDir Path dir) {
    DevBinding binding = DevBinding.builder(Kind.VECTORIZE).metric("dot-product").build();
    try (DevRuntime dev =
            DevRuntime.builder().dir(dir.toString()).binding("vectors", binding).start();
        Env env = dev.env()) {
      env.vectorize("vectors").upsert(FIXTURE);
      assertEquals(
          "{\"vectors\":{\"dimensions\":null,\"kind\":\"vectorize\",\"metric\":\"dot-product\"}}",
          dev.bindingsJson());
    }
    try (DevRuntime dev =
            DevRuntime.builder().dir(dir.toString()).binding("vectors", binding).start();
        Env env = dev.env()) {
      VectorizeIndex index = env.vectorize("vectors");
      VectorIndexInfo info = index.describe();
      assertEquals(5, info.vectorCount());
      assertEquals(3, info.dimensions());
      assertEquals(1, info.processedUpToMutation());
      VectorMatches found =
          index.query(
              new float[] {1, 0, 0},
              VectorQuery.defaults().withTopK(1).withReturnMetadata(ReturnMetadata.ALL));
      assertEquals("a", ids(found));
      assertEquals("1999", Json.write(found.matches().get(0).metadata().get("year")));
    }
    DevBinding changed = DevBinding.builder(Kind.VECTORIZE).dimensions(5).build();
    try (DevRuntime dev =
            DevRuntime.builder().dir(dir.toString()).binding("vectors", changed).start();
        Env env = dev.env()) {
      assertThrows(InvalidRequestException.class, () -> env.vectorize("vectors").describe());
    }
  }

  static String[] post(DevRuntime dev, String call, String body) {
    DevRuntime.Reply r =
        dev.answer(
            "POST",
            "/v1/vectorize/vectors/" + call,
            Map.of(),
            body.getBytes(StandardCharsets.UTF_8));
    String code = r.headers().get("x-opngw-error");
    return new String[] {
      Integer.toString(r.status()),
      code == null ? "" : code,
      new String(r.body(), StandardCharsets.UTF_8)
    };
  }

  @Test
  void rpc() {
    try (DevRuntime dev =
            DevRuntime.builder().binding("vectors", DevBinding.of(Kind.VECTORIZE)).start();
        Env env = dev.env()) {
      env.vectorize("vectors").upsert(FIXTURE);
      List<Object> many = new ArrayList<>();
      for (int i = 0; i < 1001; i++) {
        many.add(map("id", "v" + i, "values", List.of(1, 2, 3)));
      }
      String manyIds = Json.write(Json.from(map("ids", java.util.Collections.nCopies(1001, "a"))));
      String[][] cases = {
        {"upsert", Json.write(Json.from(map("vectors", many))), "413", "too_large"},
        {"get_by_ids", manyIds, "413", "too_large"},
        {"delete_by_ids", manyIds, "413", "too_large"},
        {
          "upsert",
          "{\"vectors\":[{\"id\":\"a\",\"values\":[1,2,3],\"extra\":1}]}",
          "400",
          "invalid"
        },
        {
          "upsert",
          "{\"vectors\":[{\"id\":\"a\",\"values\":[1,2,3],\"metadata\":[1]}]}",
          "400",
          "invalid"
        },
        {"upsert", "{\"vectors\":[{\"id\":\"a\",\"values\":[1,\"2\",3]}]}", "400", "invalid"},
        {"upsert", "{\"vectors\":[{\"id\":\"a\",\"values\":[1,2,1e39]}]}", "400", "invalid"},
        {"upsert", "{\"vectors\":[{\"id\":\"a\",\"values\":[1,2,NaN]}]}", "400", "invalid"},
        {"upsert", "{\"vectors\":{}}", "400", "invalid"},
        {"upsert", "nope", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"topK\":51,\"returnValues\":true}", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"topK\":51,\"returnMetadata\":true}", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"topK\":101}", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"topK\":0}", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"topK\":2.0}", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"id\":\"a\"}", "400", "invalid"},
        {"query", "{}", "400", "invalid"},
        {"query", "{\"vector\":[1,0,0],\"other\":1}", "400", "invalid"},
        {"nope", "{}", "404", "unknown_call"},
      };
      for (String[] c : cases) {
        String[] got = post(dev, c[0], c[1]);
        assertEquals(
            c[2] + " " + c[3],
            got[0] + " " + got[1],
            c[0] + " " + c[1].substring(0, Math.min(60, c[1].length())));
      }
      String[] ok =
          post(dev, "query", "{\"vector\":[1,0,0],\"topK\":51,\"returnMetadata\":\"indexed\"}");
      assertEquals("200", ok[0]);
      assertEquals("5", Json.write(Json.parse(ok[2]).get("count")));
      String[] one =
          post(
              dev,
              "query",
              "{\"vector\":[1,0,0],\"topK\":1,\"returnMetadata\":true,\"returnValues\":true}");
      JsonValue match = Json.parse(one[2]).get("matches").get(0);
      assertEquals("doc", match.get("metadata").get("genre").asString());
      assertEquals("x", match.get("namespace").asString());
      assertEquals("[1.0,0.0,0.0]", Json.write(match.get("values")));
      assertEquals(
          405, dev.answer("POST", "/v1/vectorize/vectors", Map.of(), new byte[0]).status());
      assertEquals(
          405, dev.answer("GET", "/v1/vectorize/vectors/query", Map.of(), new byte[0]).status());
      OpngwException e =
          assertThrows(
              OpngwException.class, () -> env.vectorize("vectors").query(new float[] {1, 0}));
      assertEquals(400, e.status());
    }
  }

  @Test
  void helpers() {
    assertEquals(
        0.0, VectorIndex.distance("cosine", new float[] {1, 0}, new float[] {2, 0}), 1e-12);
    assertTrue(
        Double.isNaN(VectorIndex.distance("cosine", new float[] {0, 0}, new float[] {1, 0})));
    assertTrue(VectorIndex.score("cosine", Double.NaN).isNull());
    assertEquals(
        5.0, VectorIndex.distance("euclidean", new float[] {0, 0}, new float[] {3, 4}), 1e-12);
    assertEquals(
        -11.0, VectorIndex.distance("dot-product", new float[] {1, 2}, new float[] {3, 4}), 1e-12);
    assertTrue(VectorIndex.compareText("z", "😀") < 0);
    assertTrue(VectorIndex.compareText("￿", "😀") < 0);
    assertTrue(VectorIndex.validFilterKey("a.b"));
    assertTrue(!VectorIndex.validFilterKey("a."));
    assertArrayEquals(
        new float[] {1.5f, -2f}, VectorIndex.unpack(VectorIndex.pack(new float[] {1.5f, -2f})));
  }
}
