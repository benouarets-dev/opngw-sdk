package com.opngw.sdk;

/** Cloudflare's {@code InvalidURLError} of a stream binding: an invalid URL. */
public class StreamInvalidUrlException extends StreamException {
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
  public StreamInvalidUrlException(
      String code, int streamCode, String message, int status, String binding) {
    super("InvalidURLError", code, streamCode, message, status, binding);
  }
}
