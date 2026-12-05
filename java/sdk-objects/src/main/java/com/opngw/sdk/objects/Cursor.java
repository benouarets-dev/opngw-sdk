package com.opngw.sdk.objects;

import com.opngw.sdk.ObjectException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * The rows of one statement of {@link SqlStorage#exec(String, Object...)}, read at once. Values are
 * {@code Long}, {@code Double}, {@code String}, {@code byte[]} or {@code null}; {@link #toArray},
 * {@link #raw} and iteration consume what is left.
 */
public final class Cursor implements Iterator<Map<String, Object>>, Iterable<Map<String, Object>> {
  private final List<String> columnNames;
  private final List<Object[]> rows;
  private final long rowsWritten;
  private int position;

  Cursor(List<String> columnNames, List<Object[]> rows, long rowsWritten) {
    this.columnNames = List.copyOf(columnNames);
    this.rows = rows;
    this.rowsWritten = rowsWritten;
  }

  /** The result's column names. */
  public List<String> columnNames() {
    return columnNames;
  }

  /** How many rows the statement read. */
  public long rowsRead() {
    return rows.size();
  }

  /** How many rows the statement wrote. */
  public long rowsWritten() {
    return rowsWritten;
  }

  @Override
  public boolean hasNext() {
    return position < rows.size();
  }

  /** The next row by column name. */
  @Override
  public Map<String, Object> next() {
    if (!hasNext()) {
      throw new NoSuchElementException("no more rows");
    }
    Object[] row = rows.get(position++);
    Map<String, Object> out = new LinkedHashMap<>();
    for (int i = 0; i < columnNames.size(); i++) {
      out.put(columnNames.get(i), row[i]);
    }
    return Collections.unmodifiableMap(out);
  }

  /** This cursor (iterating consumes its rows). */
  @Override
  public Iterator<Map<String, Object>> iterator() {
    return this;
  }

  /** The rows not read yet, by column name. */
  public List<Map<String, Object>> toArray() {
    List<Map<String, Object>> out = new ArrayList<>();
    while (hasNext()) {
      out.add(next());
    }
    return out;
  }

  /**
   * The only row.
   *
   * @throws ObjectException unless the statement returned exactly one row (not read yet)
   */
  public Map<String, Object> one() {
    List<Map<String, Object>> rest = toArray();
    if (rest.size() == 1) {
      return rest.get(0);
    }
    throw new ObjectException(
        "Error",
        rest.isEmpty()
            ? "Expected exactly one result from SQL query, but got no results."
            : "Expected exactly one result from SQL query, but got multiple results.");
  }

  /** The rows not read yet as lists in column order. */
  public List<List<Object>> raw() {
    List<List<Object>> out = new ArrayList<>();
    while (hasNext()) {
      out.add(Collections.unmodifiableList(Arrays.asList(rows.get(position++).clone())));
    }
    return out;
  }
}
