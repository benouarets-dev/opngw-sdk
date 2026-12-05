package com.opngw.sdk;

/** {@code ifMatch} or {@code uploadedBefore} did not hold ({@code 412 precondition_failed}). */
public class PreconditionFailedException extends OpngwException {
  private static final long serialVersionUID = 1L;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   */
  public PreconditionFailedException(String code, String message, int status, String binding) {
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
  public PreconditionFailedException(
      String code, String message, int status, String binding, Throwable cause) {
    super(code, message, status, binding, cause);
  }
}
