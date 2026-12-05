package com.opngw.sdk;

import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.SqlValues;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * A prepared statement of a {@link SQLite} binding (D1's {@code D1PreparedStatement}). Statements
 * are immutable: {@link #bind(Object...)} returns a new one; safe for concurrent use.
 */
public final class Statement {
  private final SQLite db;
  private final String sql;
  private final List<Object> params;
  private final SQLiteSession session;

  Statement(SQLite db, String sql, List<Object> params, SQLiteSession session) {
    this.db = db;
    this.sql = sql;
    this.params = params;
    this.session = session;
  }

  /** The statement's SQL text. */
  public String sql() {
    return sql;
  }

  /** The bound parameters (unmodifiable). */
  public List<Object> params() {
    return params;
  }

  SQLite db() {
    return db;
  }

  /**
   * A statement with these parameters (replacing earlier ones). Supported: {@code null}, {@code
   * Boolean} (as 1/0), {@code Long}/{@code Integer}/{@code Short}/{@code Byte} and {@code
   * BigInteger} within 64 bits, finite {@code Double}/{@code Float} (stored as REAL), {@code
   * BigDecimal}, {@code String}, {@code byte[]}/{@code ByteBuffer} (a blob), {@code Instant},
   * {@code OffsetDateTime}, {@code ZonedDateTime} and {@code LocalDateTime} (ISO 8601 in UTC; local
   * ones count as UTC) and {@code LocalDate} (ISO 8601). Another type fails when the statement
   * runs, with {@link InvalidRequestException}.
   */
  public Statement bind(Object... values) {
    List<Object> copy = Collections.unmodifiableList(new ArrayList<>(Arrays.asList(values)));
    return new Statement(db, sql, copy, session);
  }

  /**
   * Runs the statement and returns all rows.
   *
   * @throws SQLiteException for an error of the database ({@code sql}, …)
   * @throws OpngwException for other errors of the call
   */
  public Result all() {
    return db.query(List.of(this), session).get(0);
  }

  /** Runs the statement for its effect; its {@link Result#meta()} has the changes and rowid. */
  public Result run() {
    return all();
  }

  /** Runs the statement and returns the rows as lists of values (D1's {@code raw()}). */
  public List<List<Object>> raw() {
    return all().raw();
  }

  /** Runs the statement and returns its first row; empty when there is none. */
  public Optional<Row> first() {
    Result result = all();
    return result.rows().isEmpty() ? Optional.empty() : Optional.of(result.rows().get(0));
  }

  /**
   * Runs the statement and returns that column of the first row; {@code null} without rows (and for
   * NULL).
   *
   * @throws InvalidRequestException when the statement has no column of that name
   */
  public Object first(String column) {
    Result result = all();
    if (result.rows().isEmpty()) {
      return null;
    }
    Row row = result.rows().get(0);
    if (!row.has(column)) {
      throw Errors.invalid(db.name(), "the statement has no column " + column);
    }
    return row.get(column);
  }

  /** Runs the statement and maps every row to the record {@code type} ({@link Row#to}). */
  public <R> List<R> allAs(Class<R> type) {
    return all().as(type);
  }

  /** Runs the statement and maps its first row to the record {@code type} ({@link Row#to}). */
  public <R> Optional<R> firstAs(Class<R> type) {
    return first().map(row -> row.to(type));
  }

  /** The statement on the wire: {@code {"sql", "params"}}. */
  JsonValue wire() {
    List<JsonValue> encoded = new ArrayList<>(params.size());
    for (int i = 0; i < params.size(); i++) {
      try {
        encoded.add(SqlValues.encode(params.get(i)));
      } catch (IllegalArgumentException e) {
        throw Errors.invalid(db.name(), "parameter " + (i + 1) + ": " + e.getMessage());
      }
    }
    return JsonObject.builder().put("sql", sql).put("params", new JsonArray(encoded)).build();
  }

  @Override
  public String toString() {
    return "Statement[" + sql + ", params=" + params + "]";
  }
}
