package com.opngw.sdk;

/**
 * Cloudflare's {@code InternalError} of a stream binding: any failure without a class of its own.
 */
public class StreamInternalException extends StreamException {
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
  public StreamInternalException(
      String code, int streamCode, String message, int status, String binding) {
    super("InternalError", code, streamCode, message, status, binding);
  }
}
