package com.opngw.sdk.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.AnalyticsEngineDataset;
import com.opngw.sdk.DataPoint;
import com.opngw.sdk.Env;
import com.opngw.sdk.Kind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The dev runtime's Analytics Engine datasets (opngw ADR-0140): checks and stored rows. */
class AnalyticsEngineDevTest {
  static final Instant START = Instant.parse("2026-12-06T10:00:00Z");

  static DevRuntime.Reply post(DevRuntime dev, String path, String body) {
    return dev.answer("POST", path, Map.of(), body.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void writesRowsIntoTheStateDatabase(@TempDir Path dir) throws SQLException {
    try (DevRuntime dev =
            DevRuntime.builder()
                .clock(DevClock.virtual(START))
                .dir(dir.toString())
                .binding("events", DevBinding.of(Kind.ANALYTICS_ENGINE))
                .binding(
                    "other", DevBinding.builder(Kind.ANALYTICS_ENGINE).dataset("named").build())
                .start();
        Env env = dev.env()) {
      AnalyticsEngineDataset ds = env.analyticsEngine("events");
      ds.writeDataPoint(
          DataPoint.builder()
              .index("u1")
              .blob("GET")
              .blob("hi".getBytes(StandardCharsets.UTF_8))
              .addDouble(2.5)
              .build());
      ds.flush();
      assertEquals(
          204,
          post(dev, "/v1/analytics_engine/other/write", "{\"data_points\": [{\"blobs\": [null]}]}")
              .status());
      DevRuntime.Reply bad =
          post(
              dev,
              "/v1/analytics_engine/events/write",
              "{\"data_points\": [{\"doubles\": [1]}, {\"indexes\": [\"a\", \"b\"]}]}");
      assertEquals(400, bad.status());
      assertTrue(
          new String(bad.body(), StandardCharsets.UTF_8)
              .contains("writeDataPoint(): Maximum of 1 indexes supported."));
      assertEquals(
          400, post(dev, "/v1/analytics_engine/events/write", "{\"data_points\": []}").status());
      assertEquals(400, post(dev, "/v1/analytics_engine/events/write", "[]").status());
      assertEquals(404, post(dev, "/v1/analytics_engine/events/query", "{}").status());
      assertEquals(
          405,
          dev.answer("GET", "/v1/analytics_engine/events/write", Map.of(), new byte[0]).status());
      String discovery =
          new String(
              dev.answer("GET", "/v1/bindings", Map.of(), new byte[0]).body(),
              StandardCharsets.UTF_8);
      assertTrue(discovery.contains("\"dataset\":\"events\""), discovery);
    }
    List<String> rows = new ArrayList<>();
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("state.sqlite"));
        Statement s = c.createStatement();
        ResultSet r =
            s.executeQuery(
                "SELECT dataset, timestamp, index1, blob1, blob2, blob3, double1, double2"
                    + " FROM data_points ORDER BY dataset")) {
      while (r.next()) {
        rows.add(
            String.join(
                "|",
                r.getString(1),
                Long.toString(r.getLong(2)),
                r.getString(3),
                r.getString(4),
                r.getString(5),
                r.getString(6),
                Double.toString(r.getDouble(7)),
                Double.toString(r.getDouble(8))));
      }
    }
    long ms = START.toEpochMilli();
    assertEquals(
        List.of("events|" + ms + "|u1|GET|hi||2.5|0.0", "named|" + ms + "|||||0.0|0.0"), rows);
  }
}
