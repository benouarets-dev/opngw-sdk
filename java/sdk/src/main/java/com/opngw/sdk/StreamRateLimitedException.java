package com.opngw.sdk;

/** Cloudflare's {@code RateLimitedError} of a stream binding: {@code stream_rate_limited}. */
public class StreamRateLimitedException extends StreamException {
  private static final long serialVersionUID = 1L;

  /**
   * An error.
   *
   * @param code the RPC's code
   * @param streamCode Cloudflare's number
   * @param message what happened
   * @param status the HTTP status
   * @param binding the binding's name, {@code null} for none
   */
  public StreamRateLimitedException(
      String code, int streamCode, String message, int status, String binding) {
    super("RateLimitedError", code, streamCode, message, status, binding);
  }
}
