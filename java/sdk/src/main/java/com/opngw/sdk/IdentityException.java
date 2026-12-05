package com.opngw.sdk;

/**
 * Why an {@code X-Opngw-Identity} header was rejected; every reason is a 401 for the caller. {@link
 * #reason()} is {@code missing}, {@code malformed}, {@code unknown_key}, {@code invalid} or {@code
 * expired}.
 */
public class IdentityException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  private final String reason;

  /**
   * An exception.
   *
   * @param reason {@code missing}, {@code malformed}, {@code unknown_key}, {@code invalid} or
   *     {@code expired}
   */
  public IdentityException(String reason) {
    super("opngw: identity header: " + reason);
    this.reason = reason;
  }

  /** Why the header was rejected. */
  public String reason() {
    return reason;
  }
}
