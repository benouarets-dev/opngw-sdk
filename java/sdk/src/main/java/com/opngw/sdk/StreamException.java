package com.opngw.sdk;

/**
 * An error of a stream binding, like Cloudflare's {@code StreamError} (opngw ADR-0131 §7). {@link
 * #streamCode()} is Cloudflare's number (the envelope's {@code status}), {@link #statusCode()} the
 * HTTP status, {@link #errorName()} Cloudflare's class name ({@code BadRequestError}, …) and {@link
 * #code()} the RPC's code ({@code stream_bad_request}, …). The subclasses are Cloudflare's classes.
 */
public class StreamException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final int streamCode;
  private final String errorName;

  /**
   * An error.
   *
   * @param errorName Cloudflare's class name
   * @param code the RPC's code
   * @param streamCode Cloudflare's number
   * @param message what happened
   * @param status the HTTP status
   * @param binding the binding's name, {@code null} for none
   */
  public StreamException(
      String errorName, String code, int streamCode, String message, int status, String binding) {
    super(code, message, status, binding);
    this.errorName = errorName;
    this.streamCode = streamCode;
  }

  /** Cloudflare's number (10005 not found, 10006 bad request, …). */
  public int streamCode() {
    return streamCode;
  }

  /** The HTTP status. */
  public int statusCode() {
    return status();
  }

  /** Cloudflare's class name: {@code BadRequestError}, {@code NotFoundError}, …. */
  public String errorName() {
    return errorName;
  }

  /**
   * The error of a failed stream call: the RPC's code picks Cloudflare's class.
   *
   * @param code the RPC's code
   * @param message what happened
   * @param number Cloudflare's number
   * @param status the HTTP status
   * @param binding the binding's name
   * @return the error
   */
  public static StreamException of(
      String code, String message, int number, int status, String binding) {
    return switch (code) {
      case "stream_bad_request" ->
          new StreamBadRequestException(code, number, message, status, binding);
      case "stream_not_found", "binding_not_found", "unknown_call" ->
          new StreamNotFoundException(code, number, message, status, binding);
      case "stream_forbidden", "denied" ->
          new StreamForbiddenException(code, number, message, status, binding);
      case "stream_rate_limited" ->
          new StreamRateLimitedException(code, number, message, status, binding);
      case "stream_max_file_size" ->
          new StreamMaxFileSizeException(code, number, message, status, binding);
      default -> new StreamInternalException(code, number, message, status, binding);
    };
  }
}
