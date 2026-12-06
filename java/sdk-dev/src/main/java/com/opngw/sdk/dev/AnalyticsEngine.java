package com.opngw.sdk.dev;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Analytics Engine datasets of the dev runtime (opngw ADR-0140): {@code POST
 * /v1/analytics_engine/{name}/write} with the proxy's checks; the rows are kept in the state
 * database, table {@code data_points} (the agent's schema), so a local query can read them. The SQL
 * API is not served.
 */
final class AnalyticsEngine {
  /** The table of the data points, the same as the agent's. */
  static final String SCHEMA =
      """
      CREATE TABLE IF NOT EXISTS data_points (dataset TEXT NOT NULL, timestamp INTEGER NOT NULL, \
      index1 TEXT NOT NULL DEFAULT '', \
      blob1 TEXT NOT NULL DEFAULT '', blob2 TEXT NOT NULL DEFAULT '', blob3 TEXT NOT NULL DEFAULT '', \
      blob4 TEXT NOT NULL DEFAULT '', blob5 TEXT NOT NULL DEFAULT '', blob6 TEXT NOT NULL DEFAULT '', \
      blob7 TEXT NOT NULL DEFAULT '', blob8 TEXT NOT NULL DEFAULT '', blob9 TEXT NOT NULL DEFAULT '', \
      blob10 TEXT NOT NULL DEFAULT '', blob11 TEXT NOT NULL DEFAULT '', blob12 TEXT NOT NULL DEFAULT '', \
      blob13 TEXT NOT NULL DEFAULT '', blob14 TEXT NOT NULL DEFAULT '', blob15 TEXT NOT NULL DEFAULT '', \
      blob16 TEXT NOT NULL DEFAULT '', blob17 TEXT NOT NULL DEFAULT '', blob18 TEXT NOT NULL DEFAULT '', \
      blob19 TEXT NOT NULL DEFAULT '', blob20 TEXT NOT NULL DEFAULT '', \
      double1 REAL NOT NULL DEFAULT 0, double2 REAL NOT NULL DEFAULT 0, double3 REAL NOT NULL DEFAULT 0, \
      double4 REAL NOT NULL DEFAULT 0, double5 REAL NOT NULL DEFAULT 0, double6 REAL NOT NULL DEFAULT 0, \
      double7 REAL NOT NULL DEFAULT 0, double8 REAL NOT NULL DEFAULT 0, double9 REAL NOT NULL DEFAULT 0, \
      double10 REAL NOT NULL DEFAULT 0, double11 REAL NOT NULL DEFAULT 0, double12 REAL NOT NULL DEFAULT 0, \
      double13 REAL NOT NULL DEFAULT 0, double14 REAL NOT NULL DEFAULT 0, double15 REAL NOT NULL DEFAULT 0, \
      double16 REAL NOT NULL DEFAULT 0, double17 REAL NOT NULL DEFAULT 0, double18 REAL NOT NULL DEFAULT 0, \
      double19 REAL NOT NULL DEFAULT 0, double20 REAL NOT NULL DEFAULT 0);
      CREATE INDEX IF NOT EXISTS data_points_time ON data_points (dataset, timestamp);
      CREATE INDEX IF NOT EXISTS data_points_index ON data_points (dataset, index1, timestamp)
      """;

  private static final int MAX_BLOBS = 20;
  private static final int MAX_DOUBLES = 20;
  private static final int MAX_INDEXES = 1;
  private static final int MAX_INDEX_BYTES = 96;
  private static final int MAX_BLOB_BYTES = 16_000;
  private static final int MAX_POINTS = 250;
  private static final int MAX_REQUEST = 8 << 20;

  private AnalyticsEngine() {}

  /** A binding's dataset: its own, else its name. */
  static String dataset(String name, DevBinding b) {
    return b.dataset() == null || b.dataset().isEmpty() ? name : b.dataset();
  }

  /** A checked point as stored. */
  private record Point(String index, List<String> blobs, List<Double> doubles) {}

  /** The text of a blob or index and its size as written. */
  private record Text(String text, int size) {}

  static DevRuntime.Reply serve(
      State state, String dataset, String method, String tail, byte[] body) throws SQLException {
    if (!"write".equals(tail)) {
      throw Fail.unknownCall();
    }
    DevRuntime.allow(method, "POST");
    if (body.length > MAX_REQUEST) {
      throw new Fail(413, "too_large", "the request is larger than 8 MiB");
    }
    String shape = "the body is {\"data_points\": [...]}";
    JsonValue parsed;
    try {
      parsed = Json.parse(body);
    } catch (JsonException e) {
      throw Fail.invalid(shape);
    }
    JsonArray points = parsed instanceof JsonObject o ? o.getArray("data_points") : null;
    if (points == null) {
      throw Fail.invalid(shape);
    }
    if (points.size() < 1 || points.size() > MAX_POINTS) {
      throw Fail.invalid("1 to " + MAX_POINTS + " data points per request");
    }
    List<Point> checked = new ArrayList<>();
    for (JsonValue p : points.elements()) {
      checked.add(check(p));
    }
    long now = state.ms();
    state.tx(
        c -> {
          for (Point p : checked) {
            List<String> columns = new ArrayList<>(List.of("dataset", "timestamp", "index1"));
            List<Object> values = new ArrayList<>(List.of(dataset, now, p.index()));
            for (int i = 0; i < p.blobs().size(); i++) {
              columns.add("blob" + (i + 1));
              values.add(p.blobs().get(i));
            }
            for (int i = 0; i < p.doubles().size(); i++) {
              columns.add("double" + (i + 1));
              values.add(p.doubles().get(i));
            }
            State.update(
                c,
                "INSERT INTO data_points ("
                    + String.join(", ", columns)
                    + ") VALUES ("
                    + String.join(", ", Collections.nCopies(columns.size(), "?"))
                    + ")",
                values.toArray());
          }
          return null;
        });
    return new DevRuntime.Reply(204, Map.of(), new byte[0]);
  }

  private static List<JsonValue> list(JsonObject point, String key) {
    JsonValue v = point.members().get(key);
    if (v == null || v instanceof JsonNull) {
      return List.of();
    }
    if (v instanceof JsonArray a) {
      return a.elements();
    }
    throw Fail.invalid("writeDataPoint(): " + key + " is an array");
  }

  private static Text text(JsonValue value, String what) {
    if (value == null || value instanceof JsonNull) {
      return new Text("", 0);
    }
    if (value instanceof JsonString s) {
      return new Text(s.value(), s.value().getBytes(StandardCharsets.UTF_8).length);
    }
    if (value instanceof JsonObject o && o.getString("base64") != null) {
      try {
        byte[] bytes = Base64.getDecoder().decode(o.getString("base64"));
        return new Text(new String(bytes, StandardCharsets.UTF_8), bytes.length);
      } catch (IllegalArgumentException e) {
        // refused below
      }
    }
    throw Fail.invalid("writeDataPoint(): " + what + " is a string, {\"base64\": …} or null");
  }

  private static Point check(JsonValue value) {
    if (!(value instanceof JsonObject point)) {
      throw Fail.invalid("writeDataPoint(): a data point is an object");
    }
    List<JsonValue> blobs = list(point, "blobs");
    List<JsonValue> doubles = list(point, "doubles");
    List<JsonValue> indexes = list(point, "indexes");
    if (doubles.size() > MAX_DOUBLES) {
      throw Fail.invalid("writeDataPoint(): Maximum of " + MAX_DOUBLES + " doubles supported.");
    }
    if (blobs.size() > MAX_BLOBS) {
      throw Fail.invalid("writeDataPoint(): Maximum of " + MAX_BLOBS + " blobs supported.");
    }
    if (indexes.size() > MAX_INDEXES) {
      throw Fail.invalid("writeDataPoint(): Maximum of " + MAX_INDEXES + " indexes supported.");
    }
    int size = 0;
    List<String> texts = new ArrayList<>();
    for (JsonValue blob : blobs) {
      Text t = text(blob, "a blob");
      size += t.size();
      texts.add(t.text());
    }
    if (size > MAX_BLOB_BYTES) {
      throw Fail.invalid(
          "writeDataPoint(): Cumulative size of blobs exceeds " + MAX_BLOB_BYTES + " bytes).");
    }
    String index = "";
    if (!indexes.isEmpty()) {
      Text t = text(indexes.get(0), "an index");
      if (t.size() > MAX_INDEX_BYTES) {
        throw Fail.invalid(
            "writeDataPoint(): Size of indexes[0] exceeds " + MAX_INDEX_BYTES + " bytes).");
      }
      index = t.text();
    }
    List<Double> values = new ArrayList<>();
    for (JsonValue d : doubles) {
      double v = d instanceof JsonNumber n ? n.doubleValue() : Double.NaN;
      if (!Double.isFinite(v)) {
        throw Fail.invalid("writeDataPoint(): doubles are finite numbers");
      }
      values.add(v);
    }
    return new Point(index, texts, values);
  }
}
