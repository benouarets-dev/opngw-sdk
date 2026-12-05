package com.opngw.sdk;

import java.util.OptionalLong;

/**
 * The range lies outside the object ({@code 416 range_not_satisfiable}); {@link #size()} is its
 * size when the answer said it.
 */
public class RangeNotSatisfiableException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final Long size;

  /**
   * An error.
   *
   * @param code the RPC code
   * @param message what happened
   * @param status the HTTP status
   * @param binding the binding's name, {@code null} for none
   * @param size the object's size ({@code Content-Range: bytes *}{@code /<size>}), {@code null}
   *     when unknown
   */
  public RangeNotSatisfiableException(
      String code, String message, int status, String binding, Long size) {
    super(code, message, status, binding);
    this.size = size;
  }

  /** The object's size, when the answer said it. */
  public OptionalLong size() {
    return size == null ? OptionalLong.empty() : OptionalLong.of(size);
  }
}
