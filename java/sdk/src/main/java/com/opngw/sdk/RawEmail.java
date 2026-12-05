package com.opngw.sdk;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * A raw MIME message (Cloudflare's {@code EmailMessage(from, to, raw)}) for {@link
 * EmailBinding#send(RawEmail)}.
 *
 * @param from the envelope sender; must equal the address of the {@code From} header
 * @param to the envelope recipients
 * @param raw the MIME text
 * @param idempotencyKey 1–255 characters, {@code null} for none
 */
public record RawEmail(String from, List<String> to, String raw, String idempotencyKey) {
  /** A raw message to one recipient. */
  public static RawEmail of(String from, String to, String raw) {
    return new RawEmail(from, List.of(to), raw, null);
  }

  /** A raw message to one recipient, its bytes read as UTF-8. */
  public static RawEmail of(String from, String to, byte[] raw) {
    return new RawEmail(from, List.of(to), new String(raw, StandardCharsets.UTF_8), null);
  }

  /** This message with an idempotency key. */
  public RawEmail withIdempotencyKey(String key) {
    return new RawEmail(from, to, raw, key);
  }
}
