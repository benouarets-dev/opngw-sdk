package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

/**
 * A stored value with its metadata ({@link Kv#get}), readable as Workers KV's types: {@link
 * #bytes()} ({@code arrayBuffer}), {@link #text()}, {@link #json()} and {@link #stream()}.
 *
 * @param value the value's bytes (do not change them)
 * @param metadata the JSON stored with the value; {@code null} without
 * @param expiration when the key expires; {@code null} without
 */
public record KvValue(byte[] value, JsonValue metadata, Instant expiration) {
  /** Checks the value. */
  public KvValue {
    Objects.requireNonNull(value, "value");
  }

  /** The value's bytes. */
  public byte[] bytes() {
    return value;
  }

  /** The value as UTF-8 text. */
  public String text() {
    return new String(value, StandardCharsets.UTF_8);
  }

  /**
   * The value as JSON.
   *
   * @throws com.opngw.sdk.json.JsonException when it is not JSON
   */
  public JsonValue json() {
    return Json.parse(value);
  }

  /**
   * The value as JSON converted to {@code type} (records, lists, maps, ...; see {@link Json#to}).
   *
   * @throws com.opngw.sdk.json.JsonException when it is not JSON of that shape
   */
  public <T> T json(Class<T> type) {
    return Json.to(json(), type);
  }

  /** The value as a stream. */
  public InputStream stream() {
    return new ByteArrayInputStream(value);
  }

  /** The metadata converted to {@code type}; {@code null} without metadata. */
  public <T> T metadata(Class<T> type) {
    return metadata == null ? null : Json.to(metadata, type);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof KvValue v
        && Arrays.equals(value, v.value)
        && Objects.equals(metadata, v.metadata)
        && Objects.equals(expiration, v.expiration);
  }

  @Override
  public int hashCode() {
    return Objects.hash(Arrays.hashCode(value), metadata, expiration);
  }

  @Override
  public String toString() {
    return "KvValue["
        + value.length
        + " bytes, metadata="
        + metadata
        + ", expiration="
        + expiration
        + "]";
  }
}
