package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.SqlSplit;
import com.opngw.sdk.internal.SqlValues;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.List;

/**
 * A SQLite binding (kind {@code sqlite}), shaped like Cloudflare D1 (opngw ADR-0083, ADR-0064).
 * Statements are prepared, bound and run; a batch runs in one transaction:
 *
 * <pre>{@code
 * SQLite cache = env.sqlite("cache");
 * List<Row> rows = cache.prepare("select * from carts where id = ?").bind(7).all().rows();
 * cache.batch(cache.prepare("insert …").bind(1), cache.prepare("update …"));
 * }</pre>
 *
 * <p>A session ({@link #withSession(String)}, D1's {@code withSession}) may read from read replicas
 * and still sees at least every state it has seen before. Safe for concurrent use.
 */
public final class SQLite {
  /** A session whose first query goes to the primary. */
  public static final String FIRST_PRIMARY = "first-primary";

  /** A session whose first query may read from any copy (the default). */
  public static final String FIRST_UNCONSTRAINED = "first-unconstrained";

  private static final String SESSION_HEADER = "x-opngw-session";

  private final Env env;
  private final String name;
  private final BindingConfig config;

  SQLite(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** A statement for {@code sql}; bind its parameters with {@link Statement#bind(Object...)}. */
  public Statement prepare(String sql) {
    return new Statement(this, sql, List.of(), null);
  }

  /**
   * Runs the statements in one transaction: all of them or none.
   *
   * @throws InvalidRequestException when a statement belongs to another binding
   */
  public List<Result> batch(List<Statement> statements) {
    return batch(statements, null);
  }

  /** Runs the statements in one transaction: all of them or none. */
  public List<Result> batch(Statement... statements) {
    return batch(List.of(statements));
  }

  /**
   * Runs SQL text without parameters, split at top-level semicolons, as one transaction. Trigger
   * bodies with inner semicolons are not split correctly: send those with {@link #prepare}.
   */
  public ExecResult exec(String sql) {
    List<String> parts = SqlSplit.statements(sql);
    if (parts.isEmpty()) {
      return new ExecResult(0, 0.0);
    }
    List<Statement> statements = new ArrayList<>(parts.size());
    for (String part : parts) {
      statements.add(prepare(part));
    }
    double duration = 0;
    List<Result> results = query(statements, null);
    for (Result r : results) {
      duration += r.meta().durationMs();
    }
    return new ExecResult(results.size(), duration);
  }

  /** Starts a session whose first query may read from any copy ({@link #FIRST_UNCONSTRAINED}). */
  public SQLiteSession withSession() {
    return withSession(null);
  }

  /**
   * Starts a session (D1's {@code withSession}, opngw ADR-0125). Its queries see at least the state
   * of the session's earlier queries, while reads may be answered by a read replica. Queries
   * outside a session always reach the primary.
   *
   * @param constraintOrBookmark {@link #FIRST_UNCONSTRAINED} (any copy; also for {@code null}),
   *     {@link #FIRST_PRIMARY}, or an earlier session's {@link SQLiteSession#bookmark()} to
   *     continue at least from there
   */
  public SQLiteSession withSession(String constraintOrBookmark) {
    String initial =
        constraintOrBookmark == null || constraintOrBookmark.isEmpty()
            ? FIRST_UNCONSTRAINED
            : constraintOrBookmark;
    return new SQLiteSession(this, initial);
  }

  List<Result> batch(List<Statement> statements, SQLiteSession session) {
    if (statements.isEmpty()) {
      return List.of();
    }
    for (int i = 0; i < statements.size(); i++) {
      Statement s = statements.get(i);
      if (s.db() != this) {
        throw Errors.invalid(name, "statement " + i + " belongs to binding " + s.db().name());
      }
    }
    return query(statements, session);
  }

  /** {@code POST /v1/sqlite/{name}/query}, or the query API directly. */
  List<Result> query(List<Statement> statements, SQLiteSession session) {
    List<JsonValue> wire = new ArrayList<>(statements.size());
    for (Statement s : statements) {
      wire.add(s.wire());
    }
    JsonValue body =
        wire.size() == 1
            ? wire.get(0)
            : JsonObject.builder().put("batch", new JsonArray(wire)).build();
    Call call;
    if (config.queryUrl() != null) {
      call = new Call("POST", config.queryUrl());
      if (config.token() != null) {
        call.header("Authorization", "Bearer " + config.token());
      }
    } else {
      String base = env.baseUrl(name, config.url());
      call = new Call("POST", base + "/v1/sqlite/" + Transport.segment(name) + "/query");
    }
    call.binding(name).json(body).sqlite();
    if (session != null) {
      call.header(SESSION_HEADER, session.header());
    }
    JsonValue answer = env.transport().sendJson(call);
    JsonArray raw = answer instanceof JsonObject o ? o.getArray("results") : null;
    if (raw == null || raw.size() != statements.size()) {
      int count = raw == null ? 0 : raw.size();
      throw Errors.unexpected(
          name,
          200,
          "the SQLite query API returned "
              + count
              + " results for "
              + statements.size()
              + " statements");
    }
    List<Result> results = new ArrayList<>(raw.size());
    for (JsonValue r : raw.elements()) {
      results.add(result(r));
    }
    if (session != null && answer.get("bookmark") instanceof JsonString b && !b.value().isEmpty()) {
      session.saw(b.value());
    }
    return results;
  }

  private Result result(JsonValue raw) {
    try {
      if (!(raw instanceof JsonObject o)) {
        throw new IllegalArgumentException("a result is not an object");
      }
      List<String> columns = new ArrayList<>();
      JsonArray cols = o.getArray("columns");
      if (cols != null) {
        for (JsonValue c : cols.elements()) {
          columns.add(c instanceof JsonString s ? s.value() : c.toString());
        }
      }
      List<Row> rows = new ArrayList<>();
      JsonArray rawRows = o.getArray("rows");
      if (rawRows != null) {
        for (JsonValue row : rawRows.elements()) {
          List<Object> values = new ArrayList<>();
          for (JsonValue v : row.asArray()) {
            values.add(SqlValues.decode(v));
          }
          rows.add(new Row(columns, values));
        }
      }
      JsonObject meta = o.getObject("meta");
      if (meta == null) {
        meta = JsonObject.EMPTY;
      }
      JsonNumber duration = meta.getNumber("duration_ms");
      return new Result(
          columns,
          rows,
          new Meta(
              integer(meta.get("changes")),
              integer(meta.get("last_row_id")),
              duration == null ? 0.0 : duration.doubleValue(),
              meta.getBoolean("served_by_primary")));
    } catch (IllegalArgumentException e) {
      // JsonException is one too
      throw new UnavailableException(
          "unavailable", "the SQLite result is not valid: " + e.getMessage(), 200, name, e);
    }
  }

  /** A meta integer: a number, a decimal string beyond 2^53, or absent (0). */
  private static long integer(JsonValue v) {
    if (v == null || v.isNull()) {
      return 0;
    }
    if (v instanceof JsonNumber n) {
      return n.longValue();
    }
    if (v instanceof JsonString s) {
      Long parsed = SqlValues.toLong(s.value());
      return parsed == null ? 0 : parsed;
    }
    throw new JsonException("not an integer: " + v);
  }

  @Override
  public String toString() {
    return "SQLite[" + name + "]";
  }
}
