package com.opngw.sdk;

/**
 * The email binding's policy or the sending setup refused the message: {@code 403
 * from_not_allowed}, {@code destination_not_allowed}, {@code 422 domain_not_verified}, {@code
 * recipient_suppressed}; {@link #code()} says which.
 */
public class RejectedException extends OpngwException {
  private static final long serialVersionUID = 1L;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   */
  public RejectedException(String code, String message, int status, String binding) {
    super(code, message, status, binding);
  }

  /**
   * An error with its cause.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   * @param cause what caused it
   */
  public RejectedException(
      String code, String message, int status, String binding, Throwable cause) {
    super(code, message, status, binding, cause);
  }
}
