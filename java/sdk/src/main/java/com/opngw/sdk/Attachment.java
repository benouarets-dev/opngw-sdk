package com.opngw.sdk;

import java.util.Base64;

/**
 * A file attached to an {@link EmailMessageBuilder}, as Cloudflare's: the content is base64. An
 * {@code inline} part needs a content id (the HTML references it as {@code cid:}).
 *
 * <pre>{@code
 * Attachment.of(pdf, "receipt.pdf", "application/pdf");
 * Attachment.inline(png, "logo.png", "image/png", "logo");
 * }</pre>
 *
 * @param content the content, base64-encoded
 * @param filename the file's name
 * @param type the media type ({@code image/png}, …)
 * @param disposition {@link #ATTACHMENT} or {@link #INLINE}
 * @param contentId the content id; required for {@code inline}, {@code null} for none
 */
public record Attachment(
    String content, String filename, String type, String disposition, String contentId) {
  /** The disposition of a regular attachment. */
  public static final String ATTACHMENT = "attachment";

  /** The disposition of a part the HTML shows ({@code cid:}). */
  public static final String INLINE = "inline";

  /** An attachment of these bytes. */
  public static Attachment of(byte[] content, String filename, String type) {
    return new Attachment(
        Base64.getEncoder().encodeToString(content), filename, type, ATTACHMENT, null);
  }

  /** An attachment of base64 text (Cloudflare's string content). */
  public static Attachment base64(String content, String filename, String type) {
    return new Attachment(content, filename, type, ATTACHMENT, null);
  }

  /** An inline part of these bytes with its content id. */
  public static Attachment inline(byte[] content, String filename, String type, String contentId) {
    return new Attachment(
        Base64.getEncoder().encodeToString(content), filename, type, INLINE, contentId);
  }
}
