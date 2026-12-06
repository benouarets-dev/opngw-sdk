package com.opngw.sdk;

/**
 * An error of a media transformation, like Cloudflare's {@code MediaError} (opngw ADR-0131 §7).
 * {@link #mediaCode()} is Cloudflare's number (9401 options, 9402 too large, 9523 the job failed,
 * …) and {@link #code()} the RPC's {@code media_<number>}.
 */
public class MediaException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final int mediaCode;

  /**
   * An error.
   *
   * @param mediaCode Cloudflare's number
   * @param message what happened
   * @param status the HTTP status, 0 for refusals before a call
   * @param binding the binding's name, {@code null} for none
   */
  public MediaException(int mediaCode, String message, int status, String binding) {
    super("media_" + mediaCode, message, status, binding);
    this.mediaCode = mediaCode;
  }

  /** Cloudflare's number (9401, 9402, 9523, …). */
  public int mediaCode() {
    return mediaCode;
  }
}
