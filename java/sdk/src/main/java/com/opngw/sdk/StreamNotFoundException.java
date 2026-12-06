package com.opngw.sdk;

/**
 * Cloudflare's {@code NotFoundError} of a stream binding: a missing video, watermark, caption or
 * binding.
 */
public class StreamNotFoundException extends StreamException {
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
  public StreamNotFoundException(
      String code, int streamCode, String message, int status, String binding) {
    super("NotFoundError", code, streamCode, message, status, binding);
  }
}
