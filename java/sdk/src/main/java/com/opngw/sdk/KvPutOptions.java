package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.time.Duration;
import java.time.Instant;

/**
 * Options of {@link Kv#put(String, byte[], KvPutOptions)}, like Workers KV's.
 *
 * <pre>{@code
 * config.put("flags", "{\"beta\":true}",
 *     KvPutOptions.defaults().withExpirationTtl(Duration.ofHours(1)).withMetadata(Map.of("v", 2)));
 * }</pre>
 *
 * @param expiration when the key expires, at least 60 seconds ahead (to the second); {@code null}
 *     for never
 * @param expirationTtl how long from now the key lives, at least 60 seconds; {@code null} for ever
 * @param metadata JSON stored with the value (at most 1024 bytes as JSON); {@code null} for none
 *     ({@link com.opngw.sdk.json.JsonNull} stores JSON {@code null})
 */
public record KvPutOptions(Instant expiration, Duration expirationTtl, JsonValue metadata) {
  /** No options. */
  public static KvPutOptions defaults() {
    return new KvPutOptions(null, null, null);
  }

  /** These options with an expiration time. */
  public KvPutOptions withExpiration(Instant at) {
    return new KvPutOptions(at, expirationTtl, metadata);
  }

  /** These options with a time to live. */
  public KvPutOptions withExpirationTtl(Duration ttl) {
    return new KvPutOptions(expiration, ttl, metadata);
  }

  /**
   * These options with metadata: any value {@link Json#from(Object)} takes ({@code null} is JSON
   * {@code null}).
   *
   * @throws com.opngw.sdk.json.JsonException when the value has no JSON form
   */
  public KvPutOptions withMetadata(Object value) {
    return new KvPutOptions(expiration, expirationTtl, Json.from(value));
  }
}
