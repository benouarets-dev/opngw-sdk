package com.opngw.sdk;

/** The data service or the bindings proxy was not reached ({@code 502 unavailable}, network). */
public class UnavailableException extends OpngwException {
  private static final long serialVersionUID = 1L;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   */
  public UnavailableException(String code, String message, int status, String binding) {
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
  public UnavailableException(
      String code, String message, int status, String binding, Throwable cause) {
    super(code, message, status, binding, cause);
  }
}
