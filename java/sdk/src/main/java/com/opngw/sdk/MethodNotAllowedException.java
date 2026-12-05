package com.opngw.sdk;

import java.util.Optional;

/**
 * The path exists, the method does not ({@code 405 method_not_allowed}); {@link #allow()} is the
 * answer's {@code Allow} header.
 */
public class MethodNotAllowedException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final String allow;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status
   * @param binding the binding's name, {@code null} for none
   * @param allow the methods the path allows ({@code GET, HEAD}), {@code null} when unknown
   */
  public MethodNotAllowedException(
      String code, String message, int status, String binding, String allow) {
    super(code, message, status, binding);
    this.allow = allow;
  }

  /** The methods the path allows ({@code Allow}), when the answer said them. */
  public Optional<String> allow() {
    return Optional.ofNullable(allow);
  }
}
