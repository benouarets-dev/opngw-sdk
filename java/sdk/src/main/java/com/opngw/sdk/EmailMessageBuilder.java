package com.opngw.sdk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cloudflare's message builder for {@link EmailBinding#send(EmailMessageBuilder)}: opngw builds,
 * signs and sends the MIME message. At least one recipient in {@code to}, {@code cc} or {@code bcc}
 * (together at most 50), {@code text}, {@code html} or both, at most 32 attachments, custom headers
 * by Cloudflare's rules (opngw ADR-0117 §5). Addresses are strings ({@code "a@example.com"}, {@code
 * "Shop <a@example.com>"}) or {@link EmailAddress}es.
 *
 * <pre>{@code
 * mail.send(new EmailMessageBuilder()
 *     .from(new EmailAddress("noreply@example.com", "Shop"))
 *     .to("ada@example.com")
 *     .subject("Receipt")
 *     .text("Thanks"));
 * }</pre>
 *
 * <p>Not safe for concurrent changes; the binding checks it when it is sent.
 */
public final class EmailMessageBuilder {
  Object from;
  final List<Object> to = new ArrayList<>();
  final List<Object> cc = new ArrayList<>();
  final List<Object> bcc = new ArrayList<>();
  Object replyTo;
  String subject;
  String text;
  String html;
  final Map<String, String> headers = new LinkedHashMap<>();
  final List<Attachment> attachments = new ArrayList<>();
  boolean unsubscribe;
  String idempotencyKey;

  /** An empty message. */
  public EmailMessageBuilder() {}

  /** The sender. */
  public EmailMessageBuilder from(String address) {
    this.from = address;
    return this;
  }

  /** The sender with its display name. */
  public EmailMessageBuilder from(EmailAddress address) {
    this.from = address;
    return this;
  }

  /** Adds recipients. */
  public EmailMessageBuilder to(String... addresses) {
    Collections.addAll(to, addresses);
    return this;
  }

  /** Adds recipients with display names. */
  public EmailMessageBuilder to(EmailAddress... addresses) {
    Collections.addAll(to, addresses);
    return this;
  }

  /** Adds copy recipients. */
  public EmailMessageBuilder cc(String... addresses) {
    Collections.addAll(cc, addresses);
    return this;
  }

  /** Adds copy recipients with display names. */
  public EmailMessageBuilder cc(EmailAddress... addresses) {
    Collections.addAll(cc, addresses);
    return this;
  }

  /** Adds blind copy recipients. */
  public EmailMessageBuilder bcc(String... addresses) {
    Collections.addAll(bcc, addresses);
    return this;
  }

  /** Adds blind copy recipients with display names. */
  public EmailMessageBuilder bcc(EmailAddress... addresses) {
    Collections.addAll(bcc, addresses);
    return this;
  }

  /** The {@code Reply-To} address. */
  public EmailMessageBuilder replyTo(String address) {
    this.replyTo = address;
    return this;
  }

  /** The {@code Reply-To} address with its display name. */
  public EmailMessageBuilder replyTo(EmailAddress address) {
    this.replyTo = address;
    return this;
  }

  /** The subject (1–998 characters). */
  public EmailMessageBuilder subject(String value) {
    this.subject = value;
    return this;
  }

  /** The plain text body. */
  public EmailMessageBuilder text(String value) {
    this.text = value;
    return this;
  }

  /** The HTML body. */
  public EmailMessageBuilder html(String value) {
    this.html = value;
    return this;
  }

  /** Sets a custom header (Cloudflare's rules: {@code X-…}, {@code List-Unsubscribe}, …). */
  public EmailMessageBuilder header(String name, String value) {
    headers.put(name, value);
    return this;
  }

  /** Adds attachments (at most 32). */
  public EmailMessageBuilder attachment(Attachment... values) {
    Collections.addAll(attachments, values);
    return this;
  }

  /** opngw: one-click unsubscribe (RFC 8058) for a message with exactly one recipient. */
  public EmailMessageBuilder unsubscribe(boolean value) {
    this.unsubscribe = value;
    return this;
  }

  /**
   * opngw: 1–255 characters; a repeated send with the same key and body within 24 hours answers the
   * first message.
   */
  public EmailMessageBuilder idempotencyKey(String key) {
    this.idempotencyKey = key;
    return this;
  }

  @Override
  public String toString() {
    return "EmailMessageBuilder(from=" + from + ", to=" + to + ", subject=" + subject + ")";
  }
}
