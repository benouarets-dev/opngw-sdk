package com.opngw.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.opngw.sdk.FakeProxy.Answer;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.Test;

/** Analytics Engine (kind analytics_engine, opngw ADR-0140): limits, batches and flush. */
class AnalyticsEngineTest {
  static final String BINDINGS =
      "{\"events\": {\"kind\": \"analytics_engine\", \"dataset\": \"ds\"},"
          + " \"cache\": {\"kind\": \"sqlite\"}}";

  /** Runs the drains when the test says so: points written meanwhile go together. */
  static final class Manual implements java.util.concurrent.Executor {
    final Queue<Runnable> tasks = new ArrayDeque<>();

    @Override
    public void execute(Runnable task) {
      tasks.add(task);
    }

    void runAll() {
      while (!tasks.isEmpty()) {
        tasks.remove().run();
      }
    }
  }

  static List<Integer> sizes(FakeProxy proxy) {
    return proxy.requests.stream()
        .map(r -> ((JsonObject) Json.parse(r.body())).getArray("data_points").size())
        .toList();
  }

  @Test
  void limitsAndMessages() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on("POST", "/v1/analytics_engine/", Answer.status(204, Map.of()));
      assertThrows(WrongKindException.class, () -> env.analyticsEngine("cache"));
      assertThrows(BindingNotFoundException.class, () -> env.analyticsEngine("nope"));
      AnalyticsEngineDataset ds = env.analyticsEngine("events");
      assertEquals(ds, env.analyticsEngine("events"));
      Map<String, DataPoint> cases =
          Map.of(
              "writeDataPoint(): Maximum of 20 blobs supported.",
              new DataPoint(Collections.nCopies(21, "x"), null, null),
              "writeDataPoint(): Maximum of 20 doubles supported.",
              new DataPoint(null, Collections.nCopies(21, 1.0), null),
              "writeDataPoint(): Maximum of 1 indexes supported.",
              DataPoint.builder().index("a").index("b").build(),
              "writeDataPoint(): Size of indexes[0] exceeds 96 bytes).",
              DataPoint.builder().index(new byte[97]).build(),
              "writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes).",
              DataPoint.builder().blob("ü".repeat(4001)).blob("ü".repeat(4000)).build(),
              "writeDataPoint(): doubles are finite numbers",
              DataPoint.builder().addDouble(Double.POSITIVE_INFINITY).build());
      for (Map.Entry<String, DataPoint> c : cases.entrySet()) {
        InvalidRequestException e =
            assertThrows(InvalidRequestException.class, () -> ds.writeDataPoint(c.getValue()));
        assertEquals(c.getKey(), e.getMessage());
      }
      ds.writeDataPoint(DataPoint.builder().index("x".repeat(96)).build());
      ds.flush();
      assertEquals(List.of(1), sizes(proxy));
      assertEquals("/v1/analytics_engine/events/write", proxy.requests.get(0).path());
    }
  }

  @Test
  void batchesAndFlushes() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on("POST", "/v1/analytics_engine/", Answer.status(204, Map.of()));
      Manual manual = new Manual();
      AnalyticsEngineDataset ds =
          new AnalyticsEngineDataset(
              env, "events", BindingConfig.of(Kind.ANALYTICS_ENGINE), manual);
      ds.writeDataPoint(
          new DataPoint(
              Arrays.asList("GET", null, "hi".getBytes(StandardCharsets.UTF_8)),
              List.of(1.5),
              List.of("u1")));
      ds.writeDataPoint(DataPoint.builder().addDouble(2).build());
      assertEquals(1, manual.tasks.size());
      manual.runAll();
      ds.flush();
      assertEquals(
          Json.parse(
              "{\"data_points\": [{\"blobs\": [\"GET\", null, {\"base64\": \"aGk=\"}],"
                  + " \"doubles\": [1.5], \"indexes\": [\"u1\"]}, {\"doubles\": [2.0]}]}"),
          Json.parse(proxy.requests.get(0).body()));
      proxy.requests.clear();
      for (int i = 0; i < 300; i++) {
        ds.writeDataPoint(DataPoint.builder().addDouble(i).build());
      }
      manual.runAll();
      ds.flush();
      assertEquals(List.of(250, 50), sizes(proxy));
      // The default executor sends on its own.
      AnalyticsEngineDataset real = env.analyticsEngine("events");
      proxy.requests.clear();
      real.writeDataPoint(DataPoint.builder().blob("a").build());
      real.flush();
      assertEquals(1, proxy.requests.size());
      JsonArray points =
          ((JsonObject) Json.parse(proxy.requests.get(0).body())).getArray("data_points");
      assertEquals(1, points.size());
    }
  }

  @Test
  void failuresAreLoggedNotThrown() throws IOException {
    try (FakeProxy proxy = new FakeProxy();
        Env env = proxy.env(BINDINGS)) {
      proxy.on("POST", "/v1/analytics_engine/", FakeProxy.error(500, "internal"));
      AnalyticsEngineDataset ds = env.analyticsEngine("events");
      ds.writeDataPoint(DataPoint.builder().blob("a").build());
      ds.flush();
      assertEquals(1, proxy.requests.size());
    }
  }
}
