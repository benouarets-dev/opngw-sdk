package com.opngw.sdk;

import java.time.Duration;

/**
 * Options of {@link Kv#get(String, KvGetOptions)}.
 *
 * @param cacheTtl at least 30 seconds: the runner's proxy may serve the value (or its absence) from
 *     its cache that long (Workers KV's {@code cacheTtl}); {@code null}: strongly consistent
 */
public record KvGetOptions(Duration cacheTtl) {
  /** No options. */
  public static KvGetOptions defaults() {
    return new KvGetOptions(null);
  }

  /** These options reading through the proxy's cache for {@code ttl} (at least 30 seconds). */
  public KvGetOptions withCacheTtl(Duration ttl) {
    return new KvGetOptions(ttl);
  }
}
