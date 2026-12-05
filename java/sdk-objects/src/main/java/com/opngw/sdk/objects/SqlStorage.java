package com.opngw.sdk.objects;

import com.opngw.sdk.ObjectException;
import java.math.BigInteger;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The object's own SQLite database ({@code ctx.storage().sql()}, opngw ADR-0121 §5): one statement
 * per call, committed when it returns (unless inside {@link Storage#transaction}); the SDK's own
 * {@code _cf_} tables are refused.
 */
public final class SqlStorage {
  private final Storage storage;

  SqlStorage(Storage storage) {
    this.storage = storage;
  }

  /**
   * Runs one statement with its bindings ({@code ?} or {@code ?NNN}): {@code null}, {@code Boolean}
   * (as 1 or 0), integers, {@code Float}/{@code Double}, {@code String} and {@code byte[]}.
   *
   * @throws ObjectException for a second statement, a {@code _cf_} table ({@code SQLITE_AUTH}) or
   *     SQLite's error
   * @throws IllegalArgumentException for a binding of another type
   */
  public Cursor exec(String query, Object... bindings) {
    checkStatement(query);
    Object[] given = bindings == null ? new Object[] {null} : bindings;
    Object[] values = new Object[given.length];
    for (int i = 0; i < given.length; i++) {
      values[i] = input(given[i]);
    }
    return storage.locked(
        db -> {
          long before = Storage.totalChanges(db);
          List<String> columns = new ArrayList<>();
          List<Object[]> rows = new ArrayList<>();
          try (PreparedStatement statement = db.prepareStatement(query)) {
            Storage.bind(statement, values);
            if (statement.execute()) {
              try (ResultSet rs = statement.getResultSet()) {
                ResultSetMetaData meta = rs.getMetaData();
                int n = meta.getColumnCount();
                for (int i = 1; i <= n; i++) {
                  columns.add(meta.getColumnLabel(i));
                }
                while (rs.next()) {
                  Object[] row = new Object[n];
                  for (int i = 0; i < n; i++) {
                    row[i] = Storage.output(rs.getObject(i + 1));
                  }
                  rows.add(row);
                }
              }
            }
          }
          return new Cursor(columns, rows, Storage.totalChanges(db) - before);
        });
  }

  /**
   * The database's size in bytes.
   *
   * @throws ObjectException for SQLite's error
   */
  public long databaseSize() {
    return storage.locked(
        db -> {
          long pages = ((Number) Storage.rows(db, "PRAGMA page_count").get(0)[0]).longValue();
          long size = ((Number) Storage.rows(db, "PRAGMA page_size").get(0)[0]).longValue();
          return pages * size;
        });
  }

  private static Object input(Object value) {
    return switch (value) {
      case null -> null;
      case Boolean b -> b ? 1L : 0L;
      case Byte b -> b.longValue();
      case Short s -> s.longValue();
      case Integer i -> i.longValue();
      case Long l -> l;
      case BigInteger b when b.bitLength() < 64 -> b.longValue();
      case Float f -> f.doubleValue();
      case Double d -> d;
      case String s -> s;
      case byte[] b -> b.clone();
      default ->
          throw new IllegalArgumentException(
              "sql.exec cannot bind a value of type " + value.getClass().getName());
    };
  }

  /**
   * Refuses what {@link #exec} does not run (opngw ADR-0121 §5): a second statement, and names of
   * the SDK's own tables ({@code _cf_…}, {@code SQLITE_AUTH} as workerd). Strings, comments and
   * quoted names are read as SQLite reads them; every SDK does the same.
   *
   * @throws ObjectException for what is refused
   */
  public static void checkStatement(String query) {
    int n = query.length();
    int i = 0;
    boolean ended = false;
    while (i < n) {
      char c = query.charAt(i);
      if (Character.isWhitespace(c)) {
        i++;
        continue;
      }
      if (c == '-' && query.startsWith("--", i)) {
        while (i < n && query.charAt(i) != '\n') {
          i++;
        }
        continue;
      }
      if (c == '/' && query.startsWith("/*", i)) {
        int end = query.indexOf("*/", i + 2);
        i = end < 0 ? n : end + 2;
        continue;
      }
      if (ended) {
        if (c == ';') {
          i++;
          continue;
        }
        throw new ObjectException("Error", "sql.exec runs one statement per call");
      }
      if (c == ';') {
        ended = true;
        i++;
      } else if (c == '\'') {
        i = skipQuoted(query, i, '\'');
      } else if (c == '"' || c == '`' || c == '[') {
        char closer = c == '[' ? ']' : c;
        int end = skipQuoted(query, i, closer);
        String doubled = String.valueOf(closer) + closer;
        checkName(query.substring(i + 1, Math.max(i + 1, end - 1)).replace(doubled, "" + closer));
        i = end;
      } else if (identStart(c)) {
        int start = i;
        while (i < n && identPart(query.charAt(i))) {
          i++;
        }
        checkName(query.substring(start, i));
      } else {
        i++;
      }
    }
  }

  private static int skipQuoted(String query, int start, char closer) {
    int n = query.length();
    int j = start + 1;
    while (j < n) {
      if (query.charAt(j) == closer) {
        if (closer != ']' && j + 1 < n && query.charAt(j + 1) == closer) {
          j += 2;
          continue;
        }
        return j + 1;
      }
      j++;
    }
    return j;
  }

  private static void checkName(String name) {
    if (name.toLowerCase(Locale.ROOT).startsWith("_cf_")) {
      throw new ObjectException(
          "Error", "not authorized: access to " + name + " is prohibited: SQLITE_AUTH");
    }
  }

  private static boolean identStart(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_' || c >= '\u0080';
  }

  private static boolean identPart(char c) {
    return identStart(c) || (c >= '0' && c <= '9') || c == '$';
  }
}
