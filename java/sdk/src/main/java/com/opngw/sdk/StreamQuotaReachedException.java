package com.opngw.sdk;

/** Cloudflare's {@code QuotaReachedError} of a stream binding: the storage quota is used up. */
public class StreamQuotaReachedException extends StreamException {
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
  public StreamQuotaReachedException(
      String code, int streamCode, String message, int status, String binding) {
    super("QuotaReachedError", code, streamCode, message, status, binding);
  }
}
