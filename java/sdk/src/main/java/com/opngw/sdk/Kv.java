package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Text;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A KV namespace (kind {@code kv}), like Workers KV (opngw ADR-0090). Values by key with metadata
 * and an expiration, listed in the order of their bytes. Reads are strongly consistent on opngw
 * (one database per namespace); {@link KvGetOptions#cacheTtl()} lets the runner's proxy keep a
 * value that long.
 *
 * <pre>{@code
 * Kv config = env.kv("config");
 * config.put("flags", "{\"beta\": true}",
 *     KvPutOptions.defaults().withExpirationTtl(Duration.ofHours(1)));
 * JsonValue flags = config.get("flags").json(); // KeyNotFoundException when missing
 * }</pre>
 *
 * <p>Keys have 1 to 512 bytes of UTF-8 and no NUL, values at most 2 MiB, metadata at most 1024
 * bytes as JSON; the SDK checks these before a call. Safe for concurrent use.
 */
public final class Kv {
  /** The longest key in UTF-8 bytes. */
  public static final int MAX_KEY = 512;

  /** The largest value in bytes. */
  public static final int MAX_VALUE = 2 << 20;

  /** The largest metadata in bytes of JSON. */
  public static final int MAX_METADATA = 1024;

  /** The most keys {@link #getMany} reads at once. */
  public static final int MAX_MANY = 100;

  private static final String METADATA_HEADER = "x-opngw-kv-metadata";
  private static final String EXPIRATION_HEADER = "x-opngw-kv-expiration";

  private final Env env;
  private final String name;
  private final BindingConfig config;

  Kv(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  private void checkKey(String key) {
    if (key == null || key.isEmpty()) {
      throw Errors.invalid(name, "a key is not empty");
    }
    if (key.indexOf('\0') >= 0) {
      throw Errors.invalid(name, "a key has no NUL");
    }
    if (!Text.validUtf16(key)) {
      throw Errors.invalid(name, "a key is valid Unicode (no lone surrogates)");
    }
    if (Text.utf8Length(key) > MAX_KEY) {
      throw Errors.tooLarge(name, "a key has at most 512 bytes");
    }
  }

  private String url(String rest) {
    return env.baseUrl(name, config.url()) + "/v1/kv/" + Transport.segment(name) + "/" + rest;
  }

  private Response send(Call call) {
    return env.transport().sendOk(call.binding(name));
  }

  /**
   * Reads a value.
   *
   * @throws KeyNotFoundException for a missing or expired key
   */
  public KvValue get(String key) {
    return get(key, null);
  }

  /**
   * Reads a value.
   *
   * @param options {@code cacheTtl}; {@code null} for none
   * @throws KeyNotFoundException for a missing or expired key
   * @throws InvalidRequestException for a cache TTL under 30 seconds
   */
  public KvValue get(String key, KvGetOptions options) {
    checkKey(key);
    String query = "";
    if (options != null && options.cacheTtl() != null) {
      long ttl = options.cacheTtl().toSeconds();
      if (ttl < 30) {
        throw Errors.invalid(name, "cacheTtl is at least 30 seconds");
      }
      query = "?cache_ttl=" + ttl;
    }
    Response response =
        send(new Call("GET", url("values/" + Transport.segment(key) + query)).key());
    byte[] value = response.readAll();
    JsonValue metadata = null;
    String raw = response.header(METADATA_HEADER);
    if (raw != null && !raw.isEmpty()) {
      String text = Text.percentDecode(raw, true);
      if (text != null) {
        try {
          metadata = Json.parse(text);
        } catch (JsonException e) {
          metadata = null;
        }
      }
    }
    return new KvValue(value, metadata, epoch(response.header(EXPIRATION_HEADER)));
  }

  /**
   * Reads up to 100 keys at once, concurrently (Workers KV's {@code get} with a list of keys). The
   * map keeps the order of {@code keys}; a missing or expired key maps to {@code null}. Any other
   * error fails the call.
   *
   * @throws InvalidRequestException for more than 100 keys
   */
  public Map<String, KvValue> getMany(Collection<String> keys) {
    return getMany(keys, null);
  }

  /** {@link #getMany(Collection)} with options for every read. */
  public Map<String, KvValue> getMany(Collection<String> keys, KvGetOptions options) {
    if (keys.size() > MAX_MANY) {
      throw Errors.invalid(name, "getMany takes at most 100 keys");
    }
    List<String> order = List.copyOf(keys);
    for (String key : order) {
      checkKey(key);
    }
    Map<String, KvValue> out = new LinkedHashMap<>();
    if (order.size() == 1) {
      out.put(order.get(0), getOrNull(order.get(0), options));
      return out;
    }
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<KvValue>> reads = new ArrayList<>(order.size());
      for (String key : order) {
        reads.add(pool.submit(() -> getOrNull(key, options)));
      }
      for (int i = 0; i < order.size(); i++) {
        try {
          out.put(order.get(i), reads.get(i).get());
        } catch (ExecutionException e) {
          reads.forEach(f -> f.cancel(true));
          if (e.getCause() instanceof RuntimeException r) {
            throw r;
          }
          throw new OpngwException("unavailable", String.valueOf(e.getCause()), 0, name, e);
        } catch (InterruptedException e) {
          reads.forEach(f -> f.cancel(true));
          Thread.currentThread().interrupt();
          throw new OpngwException("canceled", "the call was interrupted", 0, name, e);
        }
      }
    }
    return out;
  }

  private KvValue getOrNull(String key, KvGetOptions options) {
    try {
      return get(key, options);
    } catch (KeyNotFoundException e) {
      return null;
    }
  }

  /** Stores text (UTF-8) under {@code key}; the last write wins. */
  public void put(String key, String value) {
    put(key, value.getBytes(StandardCharsets.UTF_8), null);
  }

  /** Stores bytes under {@code key}; the last write wins. */
  public void put(String key, byte[] value) {
    put(key, value, null);
  }

  /** Stores text (UTF-8) under {@code key} with options. */
  public void put(String key, String value, KvPutOptions options) {
    put(key, value.getBytes(StandardCharsets.UTF_8), options);
  }

  /**
   * Stores a stream's bytes (read to the end and closed; at most 2 MiB) under {@code key}.
   *
   * @throws TooLargeException for more than 2 MiB
   */
  public void put(String key, InputStream value, KvPutOptions options) {
    checkKey(key);
    byte[] data;
    try (InputStream in = value) {
      data = in.readNBytes(MAX_VALUE + 1);
    } catch (IOException e) {
      throw Errors.invalid(name, "cannot read the value: " + e.getMessage());
    }
    put(key, data, options);
  }

  /**
   * Stores {@code value} (at most 2 MiB) under {@code key}; the last write wins.
   *
   * @param options expiration, TTL and metadata; {@code null} for none
   * @throws TooLargeException for a value over 2 MiB or metadata over 1024 bytes
   * @throws InvalidRequestException for an expiration less than 60 seconds ahead (from the proxy)
   */
  public void put(String key, byte[] value, KvPutOptions options) {
    checkKey(key);
    if (value.length > MAX_VALUE) {
      throw Errors.tooLarge(name, "a value has at most 2 MiB");
    }
    Map<String, String> query = new LinkedHashMap<>();
    String metadata = null;
    if (options != null) {
      if (options.expiration() != null) {
        query.put("expiration", Long.toString(options.expiration().getEpochSecond()));
      }
      if (options.expirationTtl() != null) {
        query.put("expiration_ttl", Long.toString(options.expirationTtl().toSeconds()));
      }
      if (options.metadata() != null) {
        String text = Json.write(options.metadata());
        if (Text.utf8Length(text) > MAX_METADATA) {
          throw Errors.tooLarge(name, "metadata has at most 1024 bytes as JSON");
        }
        metadata = Transport.segment(text);
      }
    }
    Call call =
        new Call("PUT", url("values/" + Transport.segment(key) + Text.query(query)))
            .header("Content-Type", "application/octet-stream")
            .body(value);
    if (metadata != null) {
      call.header(METADATA_HEADER, metadata);
    }
    send(call).readAll();
  }

  /** Removes {@code key}; a missing key is no error. */
  public void delete(String key) {
    checkKey(key);
    send(new Call("DELETE", url("values/" + Transport.segment(key)))).readAll();
  }

  /** The first page of keys (up to 1000). */
  public KvList list() {
    return list(null);
  }

  /**
   * A page of keys in the order of their bytes.
   *
   * @param options prefix, cursor and limit (1 to 1000); {@code null} for none
   * @throws InvalidRequestException for a limit outside 1 to 1000
   */
  public KvList list(KvListOptions options) {
    Map<String, String> query = new LinkedHashMap<>();
    if (options != null) {
      if (options.prefix() != null && !options.prefix().isEmpty()) {
        query.put("prefix", options.prefix());
      }
      if (options.cursor() != null && !options.cursor().isEmpty()) {
        query.put("cursor", options.cursor());
      }
      if (options.limit() != null) {
        if (options.limit() < 1 || options.limit() > 1000) {
          throw Errors.invalid(name, "limit is 1 to 1000");
        }
        query.put("limit", options.limit().toString());
      }
    }
    Call call = new Call("GET", url("keys" + Text.query(query))).binding(name);
    JsonValue body = Transport.json(send(call), name);
    JsonObject page = body instanceof JsonObject o ? o : JsonObject.EMPTY;
    List<KvKey> keys = new ArrayList<>();
    JsonArray entries = page.getArray("keys");
    if (entries != null) {
      for (JsonValue entry : entries.elements()) {
        if (entry instanceof JsonObject k) {
          String keyName = k.getString("name");
          keys.add(
              new KvKey(
                  keyName == null ? "" : keyName, epoch(k.get("expiration")), k.get("metadata")));
        }
      }
    }
    String cursor = page.getString("cursor");
    return new KvList(
        keys,
        Boolean.TRUE.equals(page.getBoolean("list_complete")),
        cursor == null || cursor.isEmpty() ? null : cursor);
  }

  private static Instant epoch(String seconds) {
    if (seconds == null || seconds.isEmpty()) {
      return null;
    }
    try {
      return Instant.ofEpochSecond(Long.parseLong(seconds.trim()));
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Instant epoch(JsonValue value) {
    if (value instanceof JsonNumber n) {
      try {
        return Instant.ofEpochSecond(n.longValue());
      } catch (JsonException e) {
        return null;
      }
    }
    return value instanceof JsonString s ? epoch(s.value()) : null;
  }

  @Override
  public String toString() {
    return "Kv(" + name + ")";
  }
}
