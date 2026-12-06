package com.opngw.sdk;

/** Cloudflare's {@code MaxFileSizeError} of a stream binding: {@code stream_max_file_size}. */
public class StreamMaxFileSizeException extends StreamException {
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
  public StreamMaxFileSizeException(
      String code, int streamCode, String message, int status, String binding) {
    super("MaxFileSizeError", code, streamCode, message, status, binding);
  }
}
