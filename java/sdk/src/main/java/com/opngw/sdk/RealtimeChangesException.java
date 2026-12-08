package com.opngw.sdk;

/**
 * An error of a realtime connection or channel (opngw ADR-0170 §7). {@link #kind()} is {@code
 * heartbeat_timeout}, {@code kicked}, {@code key_rotated}, {@code slow_consumer}, {@code
 * join_timeout}, {@code connection_lost} (socket closes), a join error's reason prefix ({@code
 * unknown_table}, {@code rate_limited}, …) or the code of the notice before the server closed a
 * channel.
 */
public final class RealtimeChangesException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final boolean fatal;
  private final Integer closeCode;

  /**
   * An error.
   *
   * @param kind what happened
   * @param message the details
   * @param fatal the client does not reconnect
   * @param closeCode the WebSocket close code, {@code null} when no close caused it
   */
  public RealtimeChangesException(String kind, String message, boolean fatal, Integer closeCode) {
    super(kind, message, 0, null);
    this.fatal = fatal;
    this.closeCode = closeCode;
  }

  /** What happened; the same as {@link #code()}. */
  public String kind() {
    return code();
  }

  /** The client does not reconnect ({@code kicked}, {@code key_rotated}). */
  public boolean fatal() {
    return fatal;
  }

  /** The WebSocket close code; {@code null} when no close caused it. */
  public Integer closeCode() {
    return closeCode;
  }
}
