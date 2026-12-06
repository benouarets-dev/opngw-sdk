package com.opngw.sdk;

/**
 * Cloudflare's {@code ForbiddenError} of a stream binding: {@code stream_forbidden} or {@code
 * denied}.
 */
public class StreamForbiddenException extends StreamException {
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
  public StreamForbiddenException(
      String code, int streamCode, String message, int status, String binding) {
    super("ForbiddenError", code, streamCode, message, status, binding);
  }
}
