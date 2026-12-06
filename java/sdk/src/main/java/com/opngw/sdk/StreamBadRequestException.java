package com.opngw.sdk;

/**
 * Cloudflare's {@code BadRequestError} of a stream binding: {@code stream_bad_request}, or a
 * request refused before a call.
 */
public class StreamBadRequestException extends StreamException {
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
  public StreamBadRequestException(
      String code, int streamCode, String message, int status, String binding) {
    super("BadRequestError", code, streamCode, message, status, binding);
  }
}
