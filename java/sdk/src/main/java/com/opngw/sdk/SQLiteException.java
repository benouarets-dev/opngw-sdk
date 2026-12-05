package com.opngw.sdk;

/**
 * An error of the SQLite query API, passed on by the proxy ({@code 400 sql}, {@code denied}, …): on
 * a SQLite call every code without a category of its own.
 */
public class SQLiteException extends OpngwException {
  private static final long serialVersionUID = 1L;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   */
  public SQLiteException(String code, String message, int status, String binding) {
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
  public SQLiteException(String code, String message, int status, String binding, Throwable cause) {
    super(code, message, status, binding, cause);
  }
}
