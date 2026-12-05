package com.opngw.sdk;

/**
 * Options of {@link Kv#list(KvListOptions)}.
 *
 * @param prefix only keys that start with it; {@code null} for all
 * @param cursor continues an earlier list; {@code null} to start
 * @param limit the page size, 1 to 1000; {@code null} for 1000
 */
public record KvListOptions(String prefix, String cursor, Integer limit) {
  /** No options: the first 1000 keys. */
  public static KvListOptions defaults() {
    return new KvListOptions(null, null, null);
  }

  /** These options with a prefix. */
  public KvListOptions withPrefix(String value) {
    return new KvListOptions(value, cursor, limit);
  }

  /** These options with a cursor. */
  public KvListOptions withCursor(String value) {
    return new KvListOptions(prefix, value, limit);
  }

  /** These options with a page size. */
  public KvListOptions withLimit(int value) {
    return new KvListOptions(prefix, cursor, value);
  }
}
