package com.opngw.sdk;

import java.time.Duration;
import java.util.Optional;

/**
 * The email service refused a message sent through an email binding (opngw ADR-0117 §3), like the
 * errors of Cloudflare's {@code send_email} binding: {@link #code()} is one of Cloudflare's {@code
 * E_*} codes ({@code E_VALIDATION_ERROR}, {@code E_TOO_MANY_RECIPIENTS}, {@code
 * E_SENDER_NOT_VERIFIED}, {@code E_RATE_LIMIT_EXCEEDED}, {@code E_HEADER_NOT_ALLOWED}, …); {@link
 * #retryAfter()} is the answer's {@code Retry-After}.
 */
public class EmailSendException extends OpngwException {
  private static final long serialVersionUID = 1L;

  private final Duration retryAfter;

  /**
   * An error.
   *
   * @param code the email service's code
   * @param message what happened
   * @param status the HTTP status
   * @param binding the binding's name, {@code null} for none
   * @param retryAfter how long to wait before retrying, {@code null} when the answer did not say
   */
  public EmailSendException(
      String code, String message, int status, String binding, Duration retryAfter) {
    super(code, message, status, binding);
    this.retryAfter = retryAfter;
  }

  /** How long to wait before retrying ({@code Retry-After}), when the answer said it. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }
}
