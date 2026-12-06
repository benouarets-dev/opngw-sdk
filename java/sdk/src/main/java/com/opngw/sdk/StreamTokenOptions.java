package com.opngw.sdk;

import com.opngw.sdk.json.JsonValue;
import java.time.Instant;

/**
 * Options of {@code generateToken}; null members are not sent. Start from {@link #defaults()}.
 *
 * @param signingKeyId a signing key's id (with {@code signingKeyPem}), or null for opngw's
 * @param signingKeyPem the signing key's PEM
 * @param expiresAt when the token expires
 * @param notBefore when the token starts to work
 * @param downloadable whether the token allows downloads
 * @param accessRules Cloudflare's access rules (a JSON array)
 * @param flags Cloudflare's flags
 */
public record StreamTokenOptions(
    String signingKeyId,
    String signingKeyPem,
    Instant expiresAt,
    Instant notBefore,
    Boolean downloadable,
    JsonValue accessRules,
    JsonValue flags) {

  /** No options: opngw's key and default lifetime. */
  public static StreamTokenOptions defaults() {
    return new StreamTokenOptions(null, null, null, null, null, null, null);
  }

  /** With this signing key. */
  public StreamTokenOptions withSigningKey(String id, String pem) {
    return new StreamTokenOptions(id, pem, expiresAt, notBefore, downloadable, accessRules, flags);
  }

  /** With this expiry. */
  public StreamTokenOptions withExpiresAt(Instant v) {
    return new StreamTokenOptions(
        signingKeyId, signingKeyPem, v, notBefore, downloadable, accessRules, flags);
  }

  /** With this start. */
  public StreamTokenOptions withNotBefore(Instant v) {
    return new StreamTokenOptions(
        signingKeyId, signingKeyPem, expiresAt, v, downloadable, accessRules, flags);
  }

  /** With downloads allowed or not. */
  public StreamTokenOptions withDownloadable(boolean v) {
    return new StreamTokenOptions(
        signingKeyId, signingKeyPem, expiresAt, notBefore, v, accessRules, flags);
  }

  /** With these access rules (a JSON array). */
  public StreamTokenOptions withAccessRules(JsonValue v) {
    return new StreamTokenOptions(
        signingKeyId, signingKeyPem, expiresAt, notBefore, downloadable, v, flags);
  }

  /** With these flags. */
  public StreamTokenOptions withFlags(JsonValue v) {
    return new StreamTokenOptions(
        signingKeyId, signingKeyPem, expiresAt, notBefore, downloadable, accessRules, v);
  }
}
