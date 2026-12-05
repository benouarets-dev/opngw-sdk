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
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The runtime's store of buckets (every version of every object), KV namespaces and queues: one
 * SQLite database, in memory or in {@code <dir>/state.sqlite}, with the same tables as every other
 * SDK's dev runtime, so one state file serves them all. Calls are serialized.
 */
final class State implements AutoCloseable {
  static final String SCHEMA =
      """
      CREATE TABLE IF NOT EXISTS objects (
        seq INTEGER PRIMARY KEY AUTOINCREMENT,
        bucket TEXT NOT NULL, key TEXT NOT NULL, version_id TEXT,
        latest INTEGER NOT NULL, delete_marker INTEGER NOT NULL,
        body BLOB, size INTEGER NOT NULL, etag TEXT NOT NULL, uploaded INTEGER NOT NULL,
        http_metadata TEXT NOT NULL, custom_metadata TEXT NOT NULL);
      CREATE INDEX IF NOT EXISTS objects_key ON objects (bucket, key, seq);
      CREATE TABLE IF NOT EXISTS kv (
        namespace TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, metadata TEXT,
        expiration INTEGER, PRIMARY KEY (namespace, key));
      CREATE TABLE IF NOT EXISTS messages (
        seq INTEGER PRIMARY KEY AUTOINCREMENT, queue TEXT NOT NULL, id TEXT NOT NULL UNIQUE,
        body BLOB NOT NULL, content_type TEXT NOT NULL, attempts INTEGER NOT NULL,
        enqueued_at INTEGER NOT NULL, visible_at INTEGER NOT NULL, lease TEXT, lease_until INTEGER);
      CREATE INDEX IF NOT EXISTS messages_queue ON messages (queue, visible_at, seq);
      CREATE TABLE IF NOT EXISTS vector_indexes (
        name TEXT PRIMARY KEY, dimensions INTEGER, mutation INTEGER NOT NULL DEFAULT 0,
        processed_at INTEGER);
      CREATE TABLE IF NOT EXISTS vectors (
        vector_index TEXT NOT NULL, id TEXT NOT NULL, namespace TEXT, vector BLOB NOT NULL,
        metadata TEXT, PRIMARY KEY (vector_index, id));
      """;

  /** The object headers stored with an object and returned as they were. */
  static final List<String> HTTP_METADATA =
      List.of(
          "content-type",
          "content-language",
          "content-disposition",
          "content-encoding",
          "cache-control");

  static final int KV_MAX_VALUE = 2 << 20;
  static final int KV_MAX_METADATA = 1024;
  static final int QUEUE_MAX_MESSAGE = 128 << 10;
  static final int QUEUE_MAX_BATCH = 100;
  static final int QUEUE_MAX_BYTES = 256 << 10;
  static final long QUEUE_MAX_DELAY = 43200;

  private static final String COLUMNS =
      "seq, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata,"
          + " custom_metadata";

  private final ReentrantLock lock = new ReentrantLock();
  private final Connection db;
  private final DevClock clock;

  State(String dir, DevClock clock) {
    this.db = Util.open(dir == null ? null : Path.of(dir, "state.sqlite").toString());
    this.clock = clock;
    try (Statement s = db.createStatement()) {
      for (String sql : SCHEMA.split(";")) {
        if (!sql.isBlank()) {
          s.execute(sql);
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException("dev: state: " + e.getMessage(), e);
    }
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

  private long ms() {
    return clock.millis();
  }

  private long seconds() {
    return Math.floorDiv(clock.millis(), 1000);
  }

  /** Work in one transaction. */
  interface Work<T> {
    T run(Connection c) throws SQLException;
  }

  private <T> T tx(Work<T> work) throws SQLException {
    lock.lock();
    try {
      db.setAutoCommit(false);
      boolean done = false;
      try {
        T out = work.run(db);
        db.commit();
        done = true;
        return out;
      } finally {
        if (!done) {
          db.rollback();
        }
        db.setAutoCommit(true);
      }
    } finally {
      lock.unlock();
    }
  }

  private static PreparedStatement prepare(Connection c, String sql, Object... args)
      throws SQLException {
    PreparedStatement ps = c.prepareStatement(sql);
    for (int i = 0; i < args.length; i++) {
      ps.setObject(i + 1, args[i]);
    }
    return ps;
  }

  private static int update(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = prepare(c, sql, args)) {
      return ps.executeUpdate();
    }
  }

  // --- buckets ---------------------------------------------------------------------------------

  /** One version of an object (or a delete marker). */
  record Obj(
      long seq,
      String key,
      String version,
      boolean latest,
      boolean marker,
      byte[] body,
      long size,
      String etag,
      long uploaded,
      Map<String, String> http,
      Map<String, String> custom) {
    String versionId() {
      return version == null ? "null" : version;
    }
  }

  private static Map<String, String> stringMap(String text) {
    Map<String, String> out = new LinkedHashMap<>();
    try {
      if (Json.parse(text) instanceof JsonObject o) {
        o.members().forEach((k, v) -> out.put(k, v instanceof JsonString s ? s.value() : ""));
      }
    } catch (JsonException e) {
      // no metadata
    }
    return out;
  }

  private static String json(Map<String, String> map) {
    JsonObject.Builder b = JsonObject.builder();
    new TreeMap<>(map).forEach(b::put);
    return Json.write(b.build());
  }

  private static Obj scan(ResultSet rs) throws SQLException {
    byte[] body = rs.getBytes(6);
    return new Obj(
        rs.getLong(1),
        rs.getString(2),
        rs.getString(3),
        rs.getLong(4) == 1,
        rs.getLong(5) == 1,
        body == null ? new byte[0] : body,
        rs.getLong(7),
        rs.getString(8),
        rs.getLong(9),
        stringMap(rs.getString(10)),
        stringMap(rs.getString(11)));
  }

  private static Obj one(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = prepare(c, sql, args);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? scan(rs) : null;
    }
  }

  /** The object's latest version; {@code null} when there is none or it is a delete marker. */
  private Obj current(Connection c, String bucket, String key) throws SQLException {
    Obj o =
        one(
            c,
            "SELECT " + COLUMNS + " FROM objects WHERE bucket = ? AND key = ? AND latest = 1",
            bucket,
            key);
    return o == null || o.marker() ? null : o;
  }

  /** One version by its id ("null" is the version of an unversioned write). */
  private Obj version(Connection c, String bucket, String key, String id) throws SQLException {
    if (id.equals("null")) {
      return one(
          c,
          "SELECT " + COLUMNS + " FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
          bucket,
          key);
    }
    return one(
        c,
        "SELECT " + COLUMNS + " FROM objects WHERE bucket = ? AND key = ? AND version_id = ?",
        bucket,
        key,
        id);
  }

  /** What a GET or HEAD answers. */
  record Got(Obj object, byte[] body, long start, long end, boolean ranged, boolean versioned) {}

  Got bucketGet(
      String bucket,
      String key,
      String versionId,
      String range,
      Conditions conditions,
      boolean versioned)
      throws SQLException {
    return tx(
        c -> {
          Obj o;
          if (versionId != null) {
            o = version(c, bucket, key, versionId);
            if (o != null && o.marker()) {
              throw new Fail(
                      404,
                      "object_not_found",
                      "version " + versionId + " of " + key + " is a delete marker")
                  .header("x-opngw-delete-marker", "true")
                  .header("x-opngw-version-id", versionId);
            }
          } else {
            o = current(c, bucket, key);
          }
          if (o == null) {
            throw new Fail(404, "object_not_found", "no object " + key);
          }
          int verdict = conditions.evaluate(o, false);
          if (verdict == 412) {
            throw new Fail(412, "precondition_failed", key + ": a condition does not hold");
          }
          if (verdict == 304) {
            throw new Fail(304, "not_modified", "")
                .header("etag", "\"" + o.etag() + "\"")
                .header("last-modified", Util.httpDate(o.uploaded()));
          }
          boolean isVersioned = versioned || o.version() != null;
          if (range != null && !range.isEmpty()) {
            long[] part = Conditions.parseRange(range, o.size());
            if (part == null) {
              throw new Fail(
                      416,
                      "range_not_satisfiable",
                      key + ": range " + range + " is not satisfiable")
                  .header("content-range", "bytes */" + o.size());
            }
            byte[] slice = Arrays.copyOfRange(o.body(), (int) part[0], (int) part[1] + 1);
            return new Got(o, slice, part[0], part[1], true, isVersioned);
          }
          return new Got(o, o.body(), 0, 0, false, isVersioned);
        });
  }

  JsonObject bucketPut(
      String bucket,
      String key,
      byte[] body,
      Map<String, String> http,
      Map<String, String> custom,
      Conditions conditions,
      boolean versioned)
      throws SQLException {
    return tx(
        c -> {
          Obj current = current(c, bucket, key);
          if (!conditions.empty() && conditions.evaluate(current, true) != 0) {
            throw new Fail(
                412, "precondition_failed", key + ": a condition of the upload does not hold");
          }
          String etag = Util.etag(body);
          String version = null;
          if (versioned) {
            version = Util.randomId();
          } else {
            update(
                c,
                "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                bucket,
                key);
          }
          update(c, "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", bucket, key);
          update(
              c,
              "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size,"
                  + " etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 0, ?, ?,"
                  + " ?, ?, ?, ?)",
              bucket,
              key,
              version,
              body,
              (long) body.length,
              etag,
              ms(),
              json(http),
              json(custom));
          return JsonObject.builder()
              .put("key", key)
              .put("size", (long) body.length)
              .put("etag", etag)
              .put("version_id", version)
              .build();
        });
  }

  private static void relink(Connection c, String bucket, String key) throws SQLException {
    update(
        c,
        "UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects WHERE bucket = ?1 AND"
            + " key = ?2)) WHERE bucket = ?1 AND key = ?2",
        bucket,
        key);
  }

  /**
   * Removes an object: for good with a version id; with versioning, a plain delete adds a delete
   * marker. Returns the version id removed or added ({@code null} for none) and whether that is a
   * marker.
   */
  Object[] bucketDelete(String bucket, String key, String versionId, boolean versioned)
      throws SQLException {
    return tx(
        c -> {
          if (versionId != null) {
            int n;
            boolean marker = false;
            if (versionId.equals("null")) {
              n =
                  update(
                      c,
                      "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
                      bucket,
                      key);
            } else {
              Obj o = version(c, bucket, key, versionId);
              marker = o != null && o.marker();
              n =
                  update(
                      c,
                      "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id = ?",
                      bucket,
                      key,
                      versionId);
            }
            relink(c, bucket, key);
            return new Object[] {versionId, n > 0 && marker};
          }
          if (versioned) {
            String id = Util.randomId();
            update(c, "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", bucket, key);
            update(
                c,
                "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size,"
                    + " etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 1,"
                    + " NULL, 0, '', ?, '{}', '{}')",
                bucket,
                key,
                id,
                ms());
            return new Object[] {id, true};
          }
          update(
              c,
              "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL",
              bucket,
              key);
          relink(c, bucket, key);
          return new Object[] {null, false};
        });
  }

  JsonObject bucketList(String bucket, String prefix, String delimiter, String cursor, int limit)
      throws SQLException {
    return tx(
        c -> {
          List<JsonValue> objects = new ArrayList<>();
          List<String> prefixes = new ArrayList<>();
          Set<String> seen = new HashSet<>();
          String last = "";
          boolean truncated = false;
          try (PreparedStatement ps =
                  prepare(
                      c,
                      "SELECT "
                          + COLUMNS
                          + " FROM objects WHERE bucket = ? AND latest = 1 AND delete_marker = 0"
                          + " AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key",
                      bucket,
                      prefix,
                      prefix,
                      cursor);
              ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              Obj o = scan(rs);
              String entry = o.key();
              boolean isPrefix = false;
              if (!delimiter.isEmpty()) {
                int at = o.key().indexOf(delimiter, prefix.length());
                if (at >= 0) {
                  entry = o.key().substring(0, at + delimiter.length());
                  isPrefix = true;
                }
              }
              if (isPrefix && seen.contains(entry)) {
                last = o.key();
                continue;
              }
              if (objects.size() + prefixes.size() >= limit) {
                truncated = true;
                break;
              }
              if (isPrefix) {
                seen.add(entry);
                prefixes.add(entry);
              } else {
                objects.add(
                    JsonObject.builder()
                        .put("key", o.key())
                        .put("size", o.size())
                        .put("etag", o.etag())
                        .put("uploaded", Util.iso(o.uploaded()))
                        .build());
              }
              last = o.key();
            }
          }
          return JsonObject.builder()
              .put("objects", new JsonArray(objects))
              .put("prefixes", strings(prefixes))
              .put("truncated", truncated)
              .put("cursor", truncated ? last : null)
              .build();
        });
  }

  /**
   * Every version by key, newest first within a key; {@code limit} counts keys and a page ends at a
   * key (the cursor is the last key), as the storage node's ListObjectVersions.
   */
  JsonObject bucketVersions(String bucket, String prefix, String cursor, int limit)
      throws SQLException {
    return tx(
        c -> {
          List<JsonValue> versions = new ArrayList<>();
          Set<String> keys = new HashSet<>();
          String last = "";
          boolean truncated = false;
          try (PreparedStatement ps =
                  prepare(
                      c,
                      "SELECT "
                          + COLUMNS
                          + " FROM objects WHERE bucket = ? AND substr(key, 1, length(?)) = ? AND"
                          + " key > ? ORDER BY key, seq DESC",
                      bucket,
                      prefix,
                      prefix,
                      cursor);
              ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              Obj o = scan(rs);
              if (!keys.contains(o.key())) {
                if (keys.size() >= limit) {
                  truncated = true;
                  break;
                }
                keys.add(o.key());
              }
              versions.add(
                  JsonObject.builder()
                      .put("key", o.key())
                      .put("version_id", o.versionId())
                      .put("latest", o.latest())
                      .put("delete_marker", o.marker())
                      .put("size", o.size())
                      .put("etag", o.marker() ? null : o.etag())
                      .put("uploaded", Util.iso(o.uploaded()))
                      .build());
              last = o.key();
            }
          }
          return JsonObject.builder()
              .put("versions", new JsonArray(versions))
              .put("truncated", truncated)
              .put("cursor", truncated ? last : null)
              .build();
        });
  }

  private static JsonArray strings(List<String> values) {
    return new JsonArray(values.stream().map(v -> (JsonValue) new JsonString(v)).toList());
  }

  // --- KV --------------------------------------------------------------------------------------

  /** A stored value with its metadata (JSON text) and expiration (seconds), both optional. */
  record KvEntry(byte[] value, String metadata, Long expiration) {}

  KvEntry kvGet(String ns, String key) throws SQLException {
    return tx(
        c -> {
          try (PreparedStatement ps =
                  prepare(
                      c,
                      "SELECT value, metadata, expiration FROM kv WHERE namespace = ? AND key = ?"
                          + " AND (expiration IS NULL OR expiration > ?)",
                      ns,
                      key,
                      seconds());
              ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
              throw new Fail(404, "key_not_found", "no key " + key);
            }
            byte[] value = rs.getBytes(1);
            String metadata = rs.getString(2);
            long expiration = rs.getLong(3);
            Long exp = rs.wasNull() ? null : expiration;
            return new KvEntry(value == null ? new byte[0] : value, metadata, exp);
          }
        });
  }

  /**
   * Stores a value; {@code metadata} is JSON text or {@code null}, {@code expiration} absolute
   * seconds (0 for none), {@code ttl} seconds from now (0 for none).
   */
  void kvPut(String ns, String key, byte[] value, String metadata, long expiration, long ttl)
      throws SQLException {
    if (value.length > KV_MAX_VALUE) {
      throw new Fail(413, "too_large", "a value has at most 2 MiB");
    }
    if (metadata != null && metadata.getBytes(StandardCharsets.UTF_8).length > KV_MAX_METADATA) {
      throw new Fail(413, "too_large", "metadata has at most 1024 bytes");
    }
    if (metadata != null) {
      try {
        Json.parse(metadata);
      } catch (JsonException e) {
        throw Fail.invalid("metadata is not JSON");
      }
    }
    long now = seconds();
    long exp = expiration;
    if (ttl != 0) {
      if (ttl < 60) {
        throw Fail.invalid("expiration_ttl is at least 60 seconds");
      }
      exp = now + ttl;
    } else if (exp != 0 && exp < now + 60) {
      throw Fail.invalid("expiration is at least 60 seconds ahead");
    }
    Long stored = exp == 0 ? null : exp;
    tx(
        c ->
            update(
                c,
                "INSERT OR REPLACE INTO kv (namespace, key, value, metadata, expiration) VALUES (?,"
                    + " ?, ?, ?, ?)",
                ns,
                key,
                value,
                metadata,
                stored));
  }

  void kvDelete(String ns, String key) throws SQLException {
    tx(c -> update(c, "DELETE FROM kv WHERE namespace = ? AND key = ?", ns, key));
  }

  JsonObject kvList(String ns, String prefix, String cursor, int limit) throws SQLException {
    return tx(
        c -> {
          List<JsonValue> keys = new ArrayList<>();
          boolean complete = true;
          String next = null;
          try (PreparedStatement ps =
                  prepare(
                      c,
                      "SELECT key, metadata, expiration FROM kv WHERE namespace = ? AND substr(key,"
                          + " 1, length(?)) = ? AND key > ? AND (expiration IS NULL OR expiration >"
                          + " ?) ORDER BY key LIMIT ?",
                      ns,
                      prefix,
                      prefix,
                      cursor,
                      seconds(),
                      limit + 1);
              ResultSet rs = ps.executeQuery()) {
            String lastName = null;
            while (rs.next()) {
              String name = rs.getString(1);
              String meta = rs.getString(2);
              long exp = rs.getLong(3);
              boolean noExp = rs.wasNull();
              if (keys.size() == limit) {
                complete = false;
                next = lastName;
                break;
              }
              JsonObject.Builder k = JsonObject.builder().put("name", name);
              if (!noExp) {
                k.put("expiration", exp);
              }
              if (meta != null) {
                JsonValue parsed;
                try {
                  parsed = Json.parse(meta);
                } catch (JsonException e) {
                  parsed = JsonNull.INSTANCE;
                }
                k.put("metadata", parsed);
              }
              keys.add(k.build());
              lastName = name;
            }
          }
          return JsonObject.builder()
              .put("keys", new JsonArray(keys))
              .put("list_complete", complete)
              .put("cursor", next)
              .build();
        });
  }

  // --- queues ----------------------------------------------------------------------------------

  /** A queue's consumer settings that apply to every delivery, pushed or pulled. */
  record QueueSettings(int retries, long retryDelayMs, String deadLetter, long deliveryDelayMs) {}

  private static byte[] encodeBody(JsonValue m) {
    JsonValue body = m.get("body");
    String type = m.get("content_type") instanceof JsonString s ? s.value() : "";
    switch (type) {
      case "json", "" -> {
        return Json.writeBytes(body == null ? JsonNull.INSTANCE : body);
      }
      case "text" -> {
        if (!(body instanceof JsonString s)) {
          throw Fail.invalid("a text message has a string body");
        }
        return s.value().getBytes(StandardCharsets.UTF_8);
      }
      case "bytes" -> {
        if (!(body instanceof JsonString s)) {
          throw Fail.invalid("a bytes message has a base64 body");
        }
        try {
          return Base64.getDecoder().decode(s.value());
        } catch (IllegalArgumentException e) {
          throw Fail.invalid("a bytes message has a base64 body");
        }
      }
      default -> throw Fail.invalid("content_type is json, text or bytes");
    }
  }

  private static JsonValue decodeBody(String type, byte[] body) {
    return switch (type) {
      case "text" -> new JsonString(new String(body, StandardCharsets.UTF_8));
      case "bytes" -> new JsonString(Base64.getEncoder().encodeToString(body));
      default -> {
        try {
          yield Json.parse(body);
        } catch (JsonException e) {
          yield JsonNull.INSTANCE;
        }
      }
    };
  }

  /** An optional whole number of a JSON object; {@code null} when absent or null. */
  static Long optionalLong(JsonValue v, String name, String message) {
    JsonValue x = v.get(name);
    if (x == null || x.isNull()) {
      return null;
    }
    if (x instanceof JsonNumber n) {
      try {
        return Long.parseLong(n.text());
      } catch (NumberFormatException e) {
        throw Fail.invalid(message);
      }
    }
    throw Fail.invalid(message);
  }

  List<String> queueSend(String queue, List<JsonValue> messages, QueueSettings settings)
      throws SQLException {
    if (messages.isEmpty() || messages.size() > QUEUE_MAX_BATCH) {
      throw Fail.invalid("1 to 100 messages");
    }
    List<byte[]> bodies = new ArrayList<>();
    List<Long> delays = new ArrayList<>();
    long total = 0;
    for (JsonValue m : messages) {
      if (!(m instanceof JsonObject)) {
        throw Fail.invalid("a message is an object");
      }
      byte[] b = encodeBody(m);
      if (b.length > QUEUE_MAX_MESSAGE) {
        throw new Fail(413, "too_large", "a message has at most 128 KiB");
      }
      Long delay = optionalLong(m, "delay_seconds", "delay_seconds is 0 to 43200");
      if (delay != null && (delay < 0 || delay > QUEUE_MAX_DELAY)) {
        throw Fail.invalid("delay_seconds is 0 to 43200");
      }
      total += b.length;
      bodies.add(b);
      delays.add(delay);
    }
    if (total > QUEUE_MAX_BYTES) {
      throw new Fail(413, "too_large", "a batch has at most 256 KiB");
    }
    return tx(
        c -> {
          long now = ms();
          List<String> ids = new ArrayList<>();
          for (int i = 0; i < messages.size(); i++) {
            long delay = delays.get(i) != null ? delays.get(i) * 1000 : settings.deliveryDelayMs();
            String type =
                messages.get(i).get("content_type") instanceof JsonString s && !s.value().isEmpty()
                    ? s.value()
                    : "json";
            String id = Util.uuid4();
            update(
                c,
                "INSERT INTO messages (queue, id, body, content_type, attempts, enqueued_at,"
                    + " visible_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                queue,
                id,
                bodies.get(i),
                type,
                now,
                now + delay);
            ids.add(id);
          }
          return ids;
        });
  }

  /**
   * Moves dead messages (whose lease ran out after their last allowed attempt) to the dead-letter
   * queue or deletes them, and frees the other expired leases.
   */
  private void settle(Connection c, String queue, QueueSettings settings, long now)
      throws SQLException {
    List<String> dead = new ArrayList<>();
    List<String> free = new ArrayList<>();
    try (PreparedStatement ps =
            prepare(
                c,
                "SELECT id, attempts FROM messages WHERE queue = ? AND lease IS NOT NULL AND"
                    + " lease_until <= ?",
                queue,
                now);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        (rs.getInt(2) >= settings.retries() + 1 ? dead : free).add(rs.getString(1));
      }
    }
    for (String id : free) {
      update(c, "UPDATE messages SET lease = NULL, lease_until = NULL WHERE id = ?", id);
    }
    for (String id : dead) {
      bury(c, id, settings, now);
    }
  }

  /** Moves a dead message to the dead-letter queue (same id, attempts reset) or deletes it. */
  private static void bury(Connection c, String id, QueueSettings settings, long now)
      throws SQLException {
    if (settings.deadLetter() == null || settings.deadLetter().isEmpty()) {
      update(c, "DELETE FROM messages WHERE id = ?", id);
      return;
    }
    update(
        c,
        "UPDATE messages SET queue = ?, attempts = 0, visible_at = ?, lease = NULL, lease_until ="
            + " NULL WHERE id = ?",
        settings.deadLetter(),
        now,
        id);
  }

  /** Leases up to {@code batchSize} visible messages: {@code [{id, lease_id, …}]}. */
  List<JsonObject> queuePull(String queue, int batchSize, long visibilityMs, QueueSettings settings)
      throws SQLException {
    return tx(
        c -> {
          long now = ms();
          settle(c, queue, settings, now);
          List<JsonObject> out = new ArrayList<>();
          List<Object[]> leases = new ArrayList<>();
          long bodies = 0;
          try (PreparedStatement ps =
                  prepare(
                      c,
                      "SELECT id, body, content_type, attempts, enqueued_at FROM messages WHERE"
                          + " queue = ? AND lease IS NULL AND visible_at <= ? ORDER BY seq LIMIT ?",
                      queue,
                      now,
                      batchSize);
              ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              byte[] body = rs.getBytes(2);
              if (body == null) {
                body = new byte[0];
              }
              if (!out.isEmpty() && bodies + body.length > 640 << 10) {
                break;
              }
              bodies += body.length;
              String id = rs.getString(1);
              String type = rs.getString(3);
              int attempts = rs.getInt(4) + 1;
              String lease = Util.randomId();
              out.add(
                  JsonObject.builder()
                      .put("id", id)
                      .put("lease_id", lease)
                      .put("timestamp", rs.getLong(5))
                      .put("attempts", attempts)
                      .put("content_type", type)
                      .put("body", decodeBody(type, body))
                      .build());
              leases.add(new Object[] {attempts, lease, id});
            }
          }
          for (Object[] l : leases) {
            update(
                c,
                "UPDATE messages SET attempts = ?, lease = ?, lease_until = ? WHERE id = ?",
                l[0],
                l[1],
                now + visibilityMs,
                l[2]);
          }
          return out;
        });
  }

  /** A retry of a lease, with its own delay or {@code null}. */
  record LeaseRetry(String leaseId, Long delaySeconds) {}

  /**
   * Settles leases: acknowledged messages are deleted, retried ones become visible after their
   * delay, or are dead after their last allowed attempt. A lease that ran out settles nothing.
   * Returns {acked, retried}.
   */
  int[] queueAck(String queue, List<String> acks, List<LeaseRetry> retries, QueueSettings settings)
      throws SQLException {
    return tx(
        c -> {
          long now = ms();
          int acked = 0;
          int retried = 0;
          for (String lease : acks) {
            acked +=
                update(
                    c,
                    "DELETE FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?",
                    queue,
                    lease,
                    now);
          }
          for (LeaseRetry r : retries) {
            String id;
            int attempts;
            try (PreparedStatement ps =
                    prepare(
                        c,
                        "SELECT id, attempts FROM messages WHERE queue = ? AND lease = ? AND"
                            + " lease_until > ?",
                        queue,
                        r.leaseId(),
                        now);
                ResultSet rs = ps.executeQuery()) {
              if (!rs.next()) {
                continue;
              }
              id = rs.getString(1);
              attempts = rs.getInt(2);
            }
            retried++;
            if (attempts >= settings.retries() + 1) {
              bury(c, id, settings, now);
              continue;
            }
            long delay =
                r.delaySeconds() != null ? r.delaySeconds() * 1000 : settings.retryDelayMs();
            update(
                c,
                "UPDATE messages SET lease = NULL, lease_until = NULL, visible_at = ? WHERE id = ?",
                now + delay,
                id);
          }
          return new int[] {acked, retried};
        });
  }

  /** When the next message of a queue becomes visible or its lease runs out; {@code null}. */
  Long queueNext(String queue) throws SQLException {
    return tx(
        c -> {
          try (PreparedStatement ps =
                  prepare(
                      c,
                      "SELECT min(CASE WHEN lease IS NULL THEN visible_at ELSE lease_until END)"
                          + " FROM messages WHERE queue = ?",
                      queue);
              ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
              return null;
            }
            long v = rs.getLong(1);
            return rs.wasNull() ? null : v;
          }
        });
  }
}
