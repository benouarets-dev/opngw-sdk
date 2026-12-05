package com.opngw.sdk;

/** The proxy does not know the call ({@code 404 unknown_call}): an SDK newer than the proxy. */
public class UnknownCallException extends OpngwException {
  private static final long serialVersionUID = 1L;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   */
  public UnknownCallException(String code, String message, int status, String binding) {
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
  public UnknownCallException(
      String code, String message, int status, String binding, Throwable cause) {
    super(code, message, status, binding, cause);
  }
}
