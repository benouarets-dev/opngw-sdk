package com.opngw.sdk.objects;

import com.opngw.sdk.InvalidRequestException;
import com.opngw.sdk.ObjectException;
import com.opngw.sdk.RpcValues;
import com.opngw.sdk.TooLargeException;
import com.opngw.sdk.UnsupportedException;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.locks.ReentrantLock;

/**
 * An object's storage (opngw ADR-0121 §5): one SQLite file in workerd's layout, key-value in {@code
 * _cf_KV}, {@link #sql()}, transactions and the alarm (in the namespace's {@code metadata.sqlite}).
 * Every call is synchronous and committed when it returns (the output gate), unless inside {@link
 * #transaction}. Values are those of {@link RpcValues}, stored as their UTF-8 JSON.
 */
public final class Storage {
  static final int MAX_KEY = 2048;
  static final int MAX_VALUE = 2 << 20;
  static final int MAX_KEYS = 128;

  private final Connection db;
  private final Meta meta;
  private final String id;
  private final String name;
  private final ReentrantLock lock = new ReentrantLock();
  private final SqlStorage sql;
  private int depth;
  private boolean closed;

  /** The namespace's metadata database and its lock. */
  record Meta(Connection db, ReentrantLock lock) {}

  /** Work on a connection under the storage's lock. */
  @FunctionalInterface
  interface SqlWork<T> {
    T run(Connection db) throws SQLException;
  }

  Storage(Connection db, Meta meta, String id, String name) {
    this.db = db;
    this.meta = meta;
    this.id = id;
    this.name = name;
    this.sql = new SqlStorage(this);
    locked(
        c ->
            update(
                c,
                "CREATE TABLE IF NOT EXISTS _cf_KV (key TEXT PRIMARY KEY, value BLOB) WITHOUT ROWID"));
  }

  /** The object's own SQL database. */
  public SqlStorage sql() {
    return sql;
  }

  // --- key-value -------------------------------------------------------------------------------

  /**
   * The value of a key, {@code null} when it is missing.
   *
   * @throws TooLargeException for a key longer than 2 KiB
   * @throws UnsupportedException for a value another runtime wrote
   */
  public Object get(String key) {
    String data = raw(key);
    return data == null ? null : decode(key, data);
  }

  /**
   * The value of a key as {@code type} (see {@link RpcValues#decode(com.opngw.sdk.json.JsonValue,
   * Class)}), {@code null} when it is missing.
   *
   * @throws TooLargeException for a key longer than 2 KiB
   * @throws JsonException when the value does not fit the type
   */
  public <T> T get(String key, Class<T> type) {
    String data = raw(key);
    return data == null ? null : RpcValues.decode(parse(key, data), type);
  }

  /**
   * The values of the keys that exist (at most 128), in the keys' order.
   *
   * @throws InvalidRequestException for more than 128 keys
   */
  public Map<String, Object> get(Collection<String> keys) {
    if (keys.size() > MAX_KEYS) {
      throw new InvalidRequestException("invalid", "at most 128 keys", 0, null);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    for (String k : keys) {
      String data = raw(k);
      if (data != null) {
        out.put(k, decode(k, data));
      }
    }
    return out;
  }

  /**
   * Stores a value under a key.
   *
   * @throws TooLargeException for a key longer than 2 KiB or a value larger than 2 MiB
   * @throws UnsupportedException for a value §4 cannot carry
   */
  public void put(String key, Object value) {
    checkKey(key);
    byte[] data = Json.writeBytes(RpcValues.encode(value));
    if (data.length > MAX_VALUE) {
      throw new TooLargeException("too_large", "a value has at most 2 MiB", 0, null);
    }
    locked(c -> update(c, "INSERT OR REPLACE INTO _cf_KV (key, value) VALUES (?, ?)", key, data));
  }

  /**
   * Stores every entry (all or none, at most 128).
   *
   * @throws InvalidRequestException for more than 128 entries
   */
  public void put(Map<String, ?> entries) {
    if (entries.size() > MAX_KEYS) {
      throw new InvalidRequestException("invalid", "at most 128 entries", 0, null);
    }
    transaction(() -> entries.forEach(this::put));
  }

  /**
   * Removes a key.
   *
   * @return whether it existed
   */
  public boolean delete(String key) {
    checkKey(key);
    return locked(c -> update(c, "DELETE FROM _cf_KV WHERE key = ?", key)) > 0;
  }

  /**
   * Removes keys (at most 128).
   *
   * @return how many existed
   * @throws InvalidRequestException for more than 128 keys
   */
  public int delete(Collection<String> keys) {
    if (keys.size() > MAX_KEYS) {
      throw new InvalidRequestException("invalid", "at most 128 keys", 0, null);
    }
    int[] count = {0};
    transaction(
        () -> {
          for (String k : keys) {
            if (delete(k)) {
              count[0]++;
            }
          }
        });
    return count[0];
  }

  /** Removes every key and every table, view and trigger of the object's own; the alarm stays. */
  public void deleteAll() {
    transaction(
        () -> {
          locked(
              c -> {
                List<Object[]> found =
                    rows(
                        c,
                        "SELECT type, name FROM sqlite_master "
                            + "WHERE name NOT LIKE '\\_cf\\_%' ESCAPE '\\' "
                            + "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' "
                            + "AND type IN ('table', 'view', 'trigger')");
                for (Object[] row : found) {
                  String kind = ((String) row[0]).toUpperCase(Locale.ROOT);
                  String quoted = ((String) row[1]).replace("\"", "\"\"");
                  update(c, "DROP " + kind + " IF EXISTS \"" + quoted + "\"");
                }
                return update(c, "DELETE FROM _cf_KV");
              });
        });
  }

  /** Every entry in key order. */
  public Map<String, Object> list() {
    return list(ListOptions.defaults());
  }

  /** The entries in key order (UTF-8 bytes, as workerd). */
  public Map<String, Object> list(ListOptions options) {
    List<String> where = new ArrayList<>();
    List<Object> args = new ArrayList<>();
    if (options.start() != null) {
      where.add("key >= ?");
      args.add(options.start());
    }
    if (options.startAfter() != null) {
      where.add("key > ?");
      args.add(options.startAfter());
    }
    if (options.end() != null) {
      where.add("key < ?");
      args.add(options.end());
    }
    if (options.prefix() != null && !options.prefix().isEmpty()) {
      where.add("substr(key, 1, length(?)) = ?");
      args.add(options.prefix());
      args.add(options.prefix());
    }
    StringBuilder query = new StringBuilder("SELECT key, value FROM _cf_KV");
    if (!where.isEmpty()) {
      query.append(" WHERE ").append(String.join(" AND ", where));
    }
    query.append(options.reverse() ? " ORDER BY key DESC" : " ORDER BY key");
    if (options.limit() != null && options.limit() > 0) {
      query.append(" LIMIT ").append(options.limit().intValue());
    }
    List<Object[]> found = locked(c -> rows(c, query.toString(), args.toArray()));
    Map<String, Object> out = new LinkedHashMap<>();
    for (Object[] row : found) {
      String k = (String) row[0];
      out.put(k, decode(k, text(row[1])));
    }
    return out;
  }

  // --- transactions ----------------------------------------------------------------------------

  /**
   * Runs {@code body} in a transaction: committed when it returns, rolled back when it throws.
   * Transactions nest.
   *
   * @return what {@code body} returns
   * @throws Exception what {@code body} throws
   */
  public <T> T transaction(Callable<T> body) throws Exception {
    String savepoint = begin();
    T result;
    try {
      result = body.call();
    } catch (Throwable e) {
      end(savepoint, false);
      throw e;
    }
    end(savepoint, true);
    return result;
  }

  /**
   * Runs {@code body} in a transaction: committed when it returns, rolled back when it throws.
   * Transactions nest.
   */
  public void transaction(Runnable body) {
    String savepoint = begin();
    try {
      body.run();
    } catch (Throwable e) {
      end(savepoint, false);
      throw e;
    }
    end(savepoint, true);
  }

  private String begin() {
    return locked(
        c -> {
          depth++;
          String savepoint = "opngw_tx_" + depth;
          update(c, "SAVEPOINT " + savepoint);
          return savepoint;
        });
  }

  private void end(String savepoint, boolean commit) {
    locked(
        c -> {
          try {
            if (!commit) {
              update(c, "ROLLBACK TO " + savepoint);
            }
            update(c, "RELEASE " + savepoint);
          } finally {
            depth--;
          }
          return null;
        });
  }

  /** Returns at once: writes are committed when they return. */
  public void sync() {}

  // --- the alarm -------------------------------------------------------------------------------

  /** The alarm's time in milliseconds since the epoch, {@code null} without one. */
  public Long getAlarm() {
    Long ns = alarmNanos();
    return ns == null ? null : Math.floorDiv(ns, 1_000_000L);
  }

  /** Sets the object's alarm (milliseconds since the epoch). */
  public void setAlarm(long scheduledTime) {
    long ns = Math.multiplyExact(scheduledTime, 1_000_000L);
    meta(
        c ->
            update(
                c,
                "INSERT OR REPLACE INTO _cf_ALARM (actor_id, scheduled_time, actor_name) "
                    + "VALUES (?, ?, ?)",
                id,
                ns,
                name));
  }

  /** Sets the object's alarm. */
  public void setAlarm(Instant scheduledTime) {
    setAlarm(scheduledTime.toEpochMilli());
  }

  /** Removes the object's alarm. */
  public void deleteAlarm() {
    meta(c -> update(c, "DELETE FROM _cf_ALARM WHERE actor_id = ?", id));
  }

  Long alarmNanos() {
    List<Object[]> found =
        meta(c -> rows(c, "SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?", id));
    return found.isEmpty() || found.get(0)[0] == null
        ? null
        : ((Number) found.get(0)[0]).longValue();
  }

  // --- internals -------------------------------------------------------------------------------

  void close() {
    lock.lock();
    try {
      if (!closed) {
        closed = true;
        db.close();
      }
    } catch (SQLException e) {
      // closing a connection that failed already
    } finally {
      lock.unlock();
    }
  }

  <T> T locked(SqlWork<T> work) {
    lock.lock();
    try {
      return work.run(db);
    } catch (SQLException e) {
      throw sqlError(e);
    } finally {
      lock.unlock();
    }
  }

  private <T> T meta(SqlWork<T> work) {
    meta.lock().lock();
    try {
      return work.run(meta.db());
    } catch (SQLException e) {
      throw sqlError(e);
    } finally {
      meta.lock().unlock();
    }
  }

  private String raw(String key) {
    checkKey(key);
    List<Object[]> found = locked(c -> rows(c, "SELECT value FROM _cf_KV WHERE key = ?", key));
    return found.isEmpty() ? null : text(found.get(0)[0]);
  }

  private static String text(Object stored) {
    return stored instanceof byte[] b
        ? new String(b, StandardCharsets.UTF_8)
        : String.valueOf(stored);
  }

  private static com.opngw.sdk.json.JsonValue parse(String key, String data) {
    try {
      return Json.parse(data);
    } catch (JsonException e) {
      throw new UnsupportedException(
          "unsupported_value",
          "the value of " + key + " is not opngw's JSON (written by another runtime?)",
          0,
          null);
    }
  }

  private static Object decode(String key, String data) {
    return RpcValues.decode(parse(key, data));
  }

  private static void checkKey(String key) {
    Objects.requireNonNull(key, "key");
    if (key.getBytes(StandardCharsets.UTF_8).length > MAX_KEY) {
      throw new TooLargeException("too_large", "a key has at most 2048 bytes", 0, null);
    }
  }

  static ObjectException sqlError(SQLException e) {
    ObjectException error = new ObjectException("Error", String.valueOf(e.getMessage()));
    error.initCause(e);
    return error;
  }

  static int update(Connection db, String query, Object... args) throws SQLException {
    try (PreparedStatement statement = db.prepareStatement(query)) {
      bind(statement, args);
      return statement.executeUpdate();
    }
  }

  static List<Object[]> rows(Connection db, String query, Object... args) throws SQLException {
    try (PreparedStatement statement = db.prepareStatement(query)) {
      bind(statement, args);
      List<Object[]> out = new ArrayList<>();
      try (ResultSet rs = statement.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          Object[] row = new Object[n];
          for (int i = 0; i < n; i++) {
            row[i] = output(rs.getObject(i + 1));
          }
          out.add(row);
        }
      }
      return out;
    }
  }

  static void bind(PreparedStatement statement, Object[] args) throws SQLException {
    for (int i = 0; i < args.length; i++) {
      if (args[i] == null) {
        statement.setNull(i + 1, Types.NULL);
      } else {
        statement.setObject(i + 1, args[i]);
      }
    }
  }

  static Object output(Object value) {
    return switch (value) {
      case Integer i -> i.longValue();
      case Short s -> s.longValue();
      case Byte b -> b.longValue();
      case Float f -> f.doubleValue();
      case null, default -> value;
    };
  }

  static long totalChanges(Connection db) throws SQLException {
    return ((Number) rows(db, "SELECT total_changes()").get(0)[0]).longValue();
  }
}
