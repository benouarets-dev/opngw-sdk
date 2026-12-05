package com.opngw.sdk.dev;

import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * A SQLite binding's database with the query API's semantics (D1-like): one call is one
 * transaction, integers beyond ±(2^53 − 1) come back as decimal strings, blobs as {@code {"blob":
 * base64}}. A dev runtime is always the primary (opngw ADR-0125): every result is served by the
 * primary and the bookmark is {@code 0000000000000000-<commits>} of a local commit counter.
 */
final class SqliteDb implements AutoCloseable {
  /** What {@code x-opngw-session} takes: a constraint or a bookmark. */
  static final Pattern SESSION =
      Pattern.compile("first-primary|first-unconstrained|[0-9a-f]{16}-[0-9a-f]{16}");

  private final ReentrantLock lock = new ReentrantLock();
  private final Connection db;
  private long commits;

  SqliteDb(String file) {
    this.db = Util.open(file);
  }

  /** Whether {@code x-opngw-session} is a constraint or a bookmark. */
  static boolean validSession(String value) {
    return SESSION.matcher(value).matches();
  }

  /** The bookmark after the last committed call. */
  String bookmark() {
    return String.format("%016x-%016x", 0, commits);
  }

  /**
   * Runs the statements ({@code {"sql": …, "params": […]}}) in one transaction and returns {@code
   * {"results": […], "bookmark": …}}.
   */
  JsonObject query(List<JsonValue> statements) throws SQLException {
    lock.lock();
    try {
      List<JsonValue> results = run(statements);
      commits++;
      return JsonObject.builder()
          .put("results", new JsonArray(results))
          .put("bookmark", bookmark())
          .build();
    } finally {
      lock.unlock();
    }
  }

  private List<JsonValue> run(List<JsonValue> statements) throws SQLException {
    db.setAutoCommit(false);
    boolean done = false;
    try {
      List<JsonValue> results = new ArrayList<>();
      for (JsonValue s : statements) {
        results.add(statement(s));
      }
      try {
        db.commit();
      } catch (SQLException e) {
        throw new Fail(400, "sql", e.getMessage());
      }
      done = true;
      return results;
    } finally {
      if (!done) {
        db.rollback();
      }
      db.setAutoCommit(true);
    }
  }

  private JsonValue statement(JsonValue s) throws SQLException {
    String sql = s.get("sql") instanceof JsonString t ? t.value() : "";
    JsonValue params = s.get("params");
    long started = System.nanoTime();
    long before = Util.scalar(db, "SELECT total_changes()");
    List<String> columns = new ArrayList<>();
    List<JsonValue> rows = new ArrayList<>();
    try (PreparedStatement ps = db.prepareStatement(sql)) {
      if (params instanceof JsonArray a) {
        for (int i = 0; i < a.size(); i++) {
          bind(ps, i + 1, a.elements().get(i));
        }
      }
      if (ps.execute()) {
        try (ResultSet rs = ps.getResultSet()) {
          ResultSetMetaData md = rs.getMetaData();
          int n = md.getColumnCount();
          for (int i = 1; i <= n; i++) {
            columns.add(md.getColumnLabel(i));
          }
          while (rs.next()) {
            List<JsonValue> row = new ArrayList<>(n);
            for (int i = 1; i <= n; i++) {
              row.add(wire(rs.getObject(i)));
            }
            rows.add(new JsonArray(row));
          }
        }
      }
    } catch (Fail f) {
      throw f;
    } catch (SQLException e) {
      throw new Fail(400, "sql", e.getMessage());
    }
    long after = Util.scalar(db, "SELECT total_changes()");
    long last = Util.scalar(db, "SELECT last_insert_rowid()");
    JsonObject meta =
        JsonObject.builder()
            .put("changes", after - before)
            .put("last_row_id", Util.exact(last))
            .put("duration_ms", JsonNumber.of((System.nanoTime() - started) / 1_000_000.0))
            .put("served_by_primary", true)
            .build();
    return JsonObject.builder()
        .put(
            "columns",
            new JsonArray(columns.stream().map(c -> (JsonValue) new JsonString(c)).toList()))
        .put("rows", new JsonArray(rows))
        .put("meta", meta)
        .build();
  }

  private static void bind(PreparedStatement ps, int i, JsonValue p) throws SQLException {
    switch (p) {
      case JsonNull n -> ps.setObject(i, null);
      case JsonBoolean b -> ps.setLong(i, b.value() ? 1 : 0);
      case JsonString t -> ps.setString(i, t.value());
      case JsonNumber n -> {
        try {
          ps.setLong(i, Long.parseLong(n.text()));
        } catch (NumberFormatException e) {
          ps.setDouble(i, Double.parseDouble(n.text()));
        }
      }
      case JsonObject o when o.get("blob") instanceof JsonString b -> {
        try {
          ps.setBytes(i, Base64.getDecoder().decode(b.value()));
        } catch (IllegalArgumentException e) {
          throw new Fail(400, "sql", "parameter " + i + ": the blob is not base64");
        }
      }
      default ->
          throw new Fail(
              400,
              "sql",
              "parameter "
                  + i
                  + ": a parameter is null, a number, a string, a boolean or {\"blob\": base64}");
    }
  }

  private static JsonValue wire(Object v) {
    return switch (v) {
      case null -> JsonNull.INSTANCE;
      case Integer n -> JsonNumber.of(n.longValue());
      case Long n -> Util.exact(n);
      case Double d -> d.isNaN() || d.isInfinite() ? JsonNull.INSTANCE : JsonNumber.of(d);
      case Float f ->
          f.isNaN() || f.isInfinite() ? JsonNull.INSTANCE : JsonNumber.of(f.doubleValue());
      case byte[] b ->
          JsonObject.builder().put("blob", Base64.getEncoder().encodeToString(b)).build();
      case String t -> new JsonString(t);
      default -> new JsonString(v.toString());
    };
  }

  @Override
  public void close() {
    lock.lock();
    try {
      db.close();
    } catch (SQLException e) {
      // closing anyway
    } finally {
      lock.unlock();
    }
  }
}
