package com.opngw.sdk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The result of one statement.
 *
 * @param columns the column names
 * @param rows the rows, each with its values in the order of {@code columns}
 * @param meta what the statement reported besides its rows
 */
public record Result(List<String> columns, List<Row> rows, Meta meta) {
  /** Copies the lists. */
  public Result {
    columns = List.copyOf(columns);
    rows = List.copyOf(rows);
  }

  /** The rows as maps from column name to value (D1's {@code results}). */
  public List<Map<String, Object>> results() {
    List<Map<String, Object>> out = new ArrayList<>(rows.size());
    for (Row row : rows) {
      out.add(row.toMap());
    }
    return out;
  }

  /** The rows as lists of values, in the order of {@code columns} (D1's {@code raw()}). */
  public List<List<Object>> raw() {
    List<List<Object>> out = new ArrayList<>(rows.size());
    for (Row row : rows) {
      out.add(row.values());
    }
    return out;
  }

  /** Every row mapped to the record {@code type} by its components' names ({@link Row#to}). */
  public <R> List<R> as(Class<R> type) {
    List<R> out = new ArrayList<>(rows.size());
    for (Row row : rows) {
      out.add(row.to(type));
    }
    return out;
  }
}
