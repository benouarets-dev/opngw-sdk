package com.opngw.sdk;

/**
 * An error of a binding call (opngw ADR-0083, ADR-0090, ADR-0091). Its subclass is the category,
 * like Go's {@code errors.Is} sentinels and Python's classes: {@code catch (ObjectNotFoundException
 * e)} matches {@code 404 object_not_found}. Every error carries the RPC {@link #code()}, the HTTP
 * {@link #status()} (0 before or without an answer) and the {@link #binding()}.
 *
 * <p>The code comes from the answer's JSON body, else from its {@code x-opngw-error} header, else
 * from the status. Codes without a category of their own are plain {@code OpngwException}s (on a
 * SQLite call: {@link SQLiteException}s).
 */
public class OpngwException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final String code;
  private final String detail;
  private final int status;
  private final String binding;

  /**
   * An error.
   *
   * @param code the RPC code ({@code binding_not_found}, {@code invalid}, …)
   * @param message what happened
   * @param status the HTTP status, 0 before or without an answer
   * @param binding the binding's name, {@code null} for none
   */
  public OpngwException(String code, String message, int status, String binding) {
    this(code, message, status, binding, null);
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
  public OpngwException(String code, String message, int status, String binding, Throwable cause) {
    super(format(code, message, binding), cause);
    this.code = code == null || code.isEmpty() ? "error" : code;
    this.detail = message == null ? "" : message;
    this.status = status;
    this.binding = binding == null || binding.isEmpty() ? null : binding;
  }

  private static String format(String code, String message, String binding) {
    String text = message == null || message.isEmpty() ? code : message;
    if (binding != null && !binding.isEmpty()) {
      return "opngw: binding " + binding + ": " + text + " (" + code + ")";
    }
    return "opngw: " + text + " (" + code + ")";
  }

  /** The RPC code ({@code binding_not_found}, {@code sql}, {@code http_418}, …). */
  public String code() {
    return code;
  }

  /** What happened, as the answer (or the SDK) said it; {@link #getMessage()} adds the rest. */
  public String message() {
    return detail;
  }

  /** The HTTP status; 0 before or without an answer. */
  public int status() {
    return status;
  }

  /** The binding's name; {@code null} for calls of no binding. */
  public String binding() {
    return binding;
  }
}
