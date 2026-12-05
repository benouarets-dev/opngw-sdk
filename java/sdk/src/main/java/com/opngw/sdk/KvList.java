package com.opngw.sdk;

import java.util.List;

/**
 * A page of keys ({@link Kv#list}), in the order of their UTF-8 bytes.
 *
 * @param keys the keys
 * @param listComplete whether the list ends here
 * @param cursor continues the list while it is not complete ({@code null} once it is)
 */
public record KvList(List<KvKey> keys, boolean listComplete, String cursor) {
  /** Copies the keys. */
  public KvList {
    keys = List.copyOf(keys);
  }
}
