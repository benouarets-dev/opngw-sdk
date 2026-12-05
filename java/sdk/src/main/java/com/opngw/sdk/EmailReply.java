package com.opngw.sdk;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * A reply to a received message's envelope sender ({@link EmailMessage#reply(EmailReply)}): either
 * {@link #raw()}, a whole MIME message whose From is the original recipient, or the structured
 * fields from which opngw writes the message.
 *
 * <pre>{@code
 * message.reply(EmailReply.of("Re: " + message.subject(), "Thanks, got it.")
 *     .withHeaders(Map.of("X-Ticket", "42")));
 * message.reply(EmailReply.raw("From: orders@example.com\r\nSubject: Re\r\n\r\nThanks"));
 * }</pre>
 *
 * @param subject the subject, {@code null} for opngw's
 * @param text the plain text body, {@code null} for none
 * @param html the HTML body, {@code null} for none
 * @param headers extra header fields, {@code null} for none
 * @param raw a whole MIME message (sent base64-encoded); when set, the other fields are ignored
 */
public record EmailReply(
    String subject, String text, String html, Map<String, String> headers, byte[] raw) {
  /** Copies the headers and the raw message. */
  public EmailReply {
    headers = headers == null ? null : Map.copyOf(headers);
    raw = raw == null ? null : raw.clone();
  }

  /** A structured reply with a subject and a text body (either may be {@code null}). */
  public static EmailReply of(String subject, String text) {
    return new EmailReply(subject, text, null, null, null);
  }

  /** A whole MIME message as the reply. */
  public static EmailReply raw(byte[] message) {
    return new EmailReply(null, null, null, null, Objects.requireNonNull(message, "message"));
  }

  /** A whole MIME message (UTF-8) as the reply. */
  public static EmailReply raw(String message) {
    return raw(message.getBytes(StandardCharsets.UTF_8));
  }

  /** This reply with an HTML body. */
  public EmailReply withHtml(String value) {
    return new EmailReply(subject, text, value, headers, raw);
  }

  /** This reply with extra header fields. */
  public EmailReply withHeaders(Map<String, String> value) {
    return new EmailReply(subject, text, html, value, raw);
  }

  /** The raw message (a copy), {@code null} for a structured reply. */
  @Override
  public byte[] raw() {
    return raw == null ? null : raw.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof EmailReply r
        && Objects.equals(subject, r.subject)
        && Objects.equals(text, r.text)
        && Objects.equals(html, r.html)
        && Objects.equals(headers, r.headers)
        && Arrays.equals(raw, r.raw);
  }

  @Override
  public int hashCode() {
    return Objects.hash(subject, text, html, headers, Arrays.hashCode(raw));
  }

  @Override
  public String toString() {
    return raw != null
        ? "EmailReply[raw=" + raw.length + " bytes]"
        : "EmailReply[subject="
            + subject
            + ", text="
            + text
            + ", html="
            + html
            + ", headers="
            + headers
            + "]";
  }
}
