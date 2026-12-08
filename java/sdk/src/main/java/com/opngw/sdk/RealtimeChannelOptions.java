package com.opngw.sdk;

/**
 * Options of a {@link RealtimeChannel}.
 *
 * @param database the database resource, {@code null} for the only one; needed only when the
 *     environment has more than one realtime database
 * @param after a cursor to resume after (a {@link DatabaseChange#cursor()} of an earlier session),
 *     {@code null} for none
 */
public record RealtimeChannelOptions(String database, String after) {
  /** No options. */
  public static RealtimeChannelOptions defaults() {
    return new RealtimeChannelOptions(null, null);
  }

  /** These options with a database. */
  public RealtimeChannelOptions withDatabase(String database) {
    return new RealtimeChannelOptions(database, after);
  }

  /** These options with a cursor to resume after. */
  public RealtimeChannelOptions withAfter(String after) {
    return new RealtimeChannelOptions(database, after);
  }
}
