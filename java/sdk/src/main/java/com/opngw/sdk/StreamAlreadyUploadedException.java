package com.opngw.sdk;

/**
 * Cloudflare's {@code AlreadyUploadedError} of a stream binding: the video was uploaded already.
 */
public class StreamAlreadyUploadedException extends StreamException {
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
  public StreamAlreadyUploadedException(
      String code, int streamCode, String message, int status, String binding) {
    super("AlreadyUploadedError", code, streamCode, message, status, binding);
  }
}
