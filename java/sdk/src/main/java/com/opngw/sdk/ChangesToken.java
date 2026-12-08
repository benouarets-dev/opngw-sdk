package com.opngw.sdk;

/**
 * A changes token for a subscriber of realtime database changes (opngw ADR-0170): an HS256 JWT
 * ({@code aud realtime-changes}) the subscriber passes as its access token.
 *
 * @param token the token
 * @param expiresAt the RFC 3339 time it expires (JSON {@code expires_at})
 * @param publicKey the environment's realtime public key ({@code rtpk_…}), the API key of a {@link
 *     RealtimeClient} (JSON {@code public_key})
 */
public record ChangesToken(String token, String expiresAt, String publicKey) {}
