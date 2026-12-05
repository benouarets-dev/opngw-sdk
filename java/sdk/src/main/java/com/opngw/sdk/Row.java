package com.opngw.sdk;

import com.opngw.sdk.internal.SqlValues;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * One row of a result. Values are {@code null}, {@code Long}, {@code Double}, {@code String} or
 * {@code byte[]}; integers outside ±(2^53 − 1) arrive as decimal strings (ADR-0083), and {@link
 * #getLong(String)}, {@link #getBigInteger(String)} and {@link #to(Class)} read them exactly.
 *
 * <p>Look values up by column name (a later column of the same name wins) or by index; an unknown
 * column name fails with {@link IllegalArgumentException}.
 */
public final class Row {
  private final List<String> columns;
  private final List<Object> values;

  /**
   * A row.
   *
   * @param columns the column names
   * @param values the values, in the order of {@code columns}
   */
  public Row(List<String> columns, List<Object> values) {
    this.columns = List.copyOf(columns);
    this.values = Collections.unmodifiableList(new ArrayList<>(values));
    if (this.columns.size() != this.values.size()) {
      throw new IllegalArgumentException(
          columns.size() + " columns but " + values.size() + " values");
    }
  }

  /** The column names. */
  public List<String> columns() {
    return columns;
  }

  /** The values, in the order of {@link #columns()}. */
  public List<Object> values() {
    return values;
  }

  /** Whether the row has a column of that name. */
  public boolean has(String column) {
    return columns.contains(column);
  }

  /** The value at {@code index}. */
  public Object get(int index) {
    return values.get(index);
  }

  /**
   * The value of {@code column} ({@code null} for NULL).
   *
   * @throws IllegalArgumentException when the row has no column of that name
   */
  public Object get(String column) {
    int i = columns.lastIndexOf(column);
    if (i < 0) {
      throw new IllegalArgumentException("the row has no column " + column);
    }
    return values.get(i);
  }

  /**
   * The column as an integer, also when it arrived as a decimal string (beyond 2^53 − 1); {@code
   * null} for NULL.
   *
   * @throws IllegalArgumentException when it is no integer within 64 bits
   */
  public Long getLong(String column) {
    return SqlValues.toLong(get(column));
  }

  /**
   * The column as an exact integer; {@code null} for NULL.
   *
   * @throws IllegalArgumentException when it is no integer
   */
  public BigInteger getBigInteger(String column) {
    return SqlValues.toBigInteger(get(column));
  }

  /**
   * The column as a {@code Double}; {@code null} for NULL.
   *
   * @throws IllegalArgumentException when it is no number
   */
  public Double getDouble(String column) {
    return (Double) SqlValues.convert(get(column), Double.class);
  }

  /**
   * The column as text (numbers as their decimal text); {@code null} for NULL.
   *
   * @throws IllegalArgumentException for a blob
   */
  public String getString(String column) {
    return (String) SqlValues.convert(get(column), String.class);
  }

  /**
   * The column as bytes (text as UTF-8); {@code null} for NULL.
   *
   * @throws IllegalArgumentException for a number
   */
  public byte[] getBytes(String column) {
    return (byte[]) SqlValues.convert(get(column), byte[].class);
  }

  /**
   * The column as a boolean (an integer; nonzero is {@code true}); {@code null} for NULL.
   *
   * @throws IllegalArgumentException when it is no integer
   */
  public Boolean getBoolean(String column) {
    return (Boolean) SqlValues.convert(get(column), Boolean.class);
  }

  /**
   * The column converted to {@code type} ({@code Long}, {@code int}, {@code BigInteger}, {@code
   * String}, {@code Instant}, an enum, a {@code JsonValue} of JSON text, …; see {@link #to}).
   *
   * @throws IllegalArgumentException when it does not convert
   */
  public <T> T get(String column, Class<T> type) {
    @SuppressWarnings("unchecked")
    T out = (T) SqlValues.convert(get(column), type);
    return out;
  }

  /** The row as a map from column name to value (a later column of the same name wins). */
  public Map<String, Object> toMap() {
    Map<String, Object> out = new LinkedHashMap<>();
    for (int i = 0; i < columns.size(); i++) {
      out.put(columns.get(i), values.get(i));
    }
    return out;
  }

  /**
   * The row as the record {@code type}: each component takes the column of its name, converted to
   * its type: {@code null} (NULL for reference types), the integer types, {@code BigInteger} and
   * {@code BigDecimal} (decimal strings beyond 2^53 exactly), {@code double}, {@code float}, {@code
   * boolean} (nonzero), {@code String}, {@code byte[]}, {@code Instant}, {@code OffsetDateTime},
   * {@code LocalDateTime} and {@code LocalDate} (from ISO 8601 text), {@code UUID}, enums (by
   * name), {@code JsonValue} (a column of JSON text) and {@code Optional} of these. A component
   * without a column fails, unless it is an {@code Optional}.
   *
   * @throws IllegalArgumentException when a column is missing or does not convert
   */
  public <R> R to(Class<R> type) {
    if (!type.isRecord()) {
      throw new IllegalArgumentException(type.getName() + " is not a record");
    }
    RecordComponent[] components = type.getRecordComponents();
    Class<?>[] types = new Class<?>[components.length];
    Object[] args = new Object[components.length];
    for (int k = 0; k < components.length; k++) {
      RecordComponent c = components[k];
      types[k] = c.getType();
      if (!has(c.getName())) {
        if (c.getType() == Optional.class) {
          args[k] = Optional.empty();
          continue;
        }
        throw new IllegalArgumentException(
            type.getSimpleName() + "." + c.getName() + ": the row has no column " + c.getName());
      }
      try {
        args[k] = SqlValues.convert(get(c.getName()), c.getGenericType());
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            type.getSimpleName() + "." + c.getName() + ": " + e.getMessage(), e);
      }
    }
    try {
      Constructor<R> constructor = type.getDeclaredConstructor(types);
      constructor.trySetAccessible();
      return constructor.newInstance(args);
    } catch (InvocationTargetException e) {
      throw new IllegalArgumentException(
          type.getSimpleName() + " refused the row: " + e.getCause(), e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException("cannot construct " + type.getName(), e);
    }
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof Row other) || !columns.equals(other.columns)) {
      return false;
    }
    for (int i = 0; i < values.size(); i++) {
      if (!Objects.deepEquals(values.get(i), other.values.get(i))) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int h = columns.hashCode();
    for (Object v : values) {
      h = 31 * h + (v instanceof byte[] b ? Arrays.hashCode(b) : Objects.hashCode(v));
    }
    return h;
  }

  @Override
  public String toString() {
    StringBuilder out = new StringBuilder("Row{");
    for (int i = 0; i < columns.size(); i++) {
      if (i > 0) {
        out.append(", ");
      }
      Object v = values.get(i);
      out.append(columns.get(i))
          .append('=')
          .append(v instanceof byte[] b ? "<" + b.length + " bytes>" : v);
    }
    return out.append('}').toString();
  }
}
