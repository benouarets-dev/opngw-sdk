package com.opngw.sdk;

/**
 * An exception a Durable Object's method raised (opngw ADR-0121 §6): the remote {@link #name()}
 * ({@code Error}, {@code TypeError}, a class of the application, …) and {@link #message()}. It is
 * also what an error value decodes to; a method that throws one sends that name.
 */
public class ObjectException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final String name;
  private final String detail;

  /**
   * An exception.
   *
   * @param name the remote error's name ({@code Error}, {@code TypeError}, …)
   * @param message its message
   */
  public ObjectException(String name, String message) {
    super(name == null || name.isEmpty() ? message : name + ": " + message);
    this.name = name == null ? "" : name;
    this.detail = message == null ? "" : message;
  }

  /** The remote error's name. */
  public String name() {
    return name;
  }

  /** The remote error's message. */
  public String message() {
    return detail;
  }
}
