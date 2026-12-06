package com.opngw.sdk;

/** Cloudflare's {@code TooManyWatermarksError} of a stream binding: too many watermark profiles. */
public class StreamTooManyWatermarksException extends StreamException {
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
  public StreamTooManyWatermarksException(
      String code, int streamCode, String message, int status, String binding) {
    super("TooManyWatermarksError", code, streamCode, message, status, binding);
  }
}
