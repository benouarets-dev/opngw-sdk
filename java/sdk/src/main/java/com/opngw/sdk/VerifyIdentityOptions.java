package com.opngw.sdk;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * What {@link Identity#verify} checks a token against.
 *
 * @param keys the gateways' keys ({@link RemoteIdentityKeys}, {@link IdentityKeys#of})
 * @param audience the target pool's id ({@code ${OPNGW_IDENTITY_AUDIENCE}} in opngw.yaml)
 * @param now the time to check against; {@code null} for the current time
 * @param leeway the clock skew tolerated for {@code exp}, {@code nbf} and {@code iat}; {@code null}
 *     for {@link Identity#LEEWAY}
 */
public record VerifyIdentityOptions(
    IdentityKeys keys, String audience, Instant now, Duration leeway) {
  /** Checks the keys and the audience. */
  public VerifyIdentityOptions {
    Objects.requireNonNull(keys, "keys");
    Objects.requireNonNull(audience, "audience");
  }

  /** Options with these keys and audience, the current time and the default leeway. */
  public static VerifyIdentityOptions of(IdentityKeys keys, String audience) {
    return new VerifyIdentityOptions(keys, audience, null, null);
  }

  /** These options checking against {@code time}. */
  public VerifyIdentityOptions withNow(Instant time) {
    return new VerifyIdentityOptions(keys, audience, time, leeway);
  }

  /** These options with another leeway. */
  public VerifyIdentityOptions withLeeway(Duration value) {
    return new VerifyIdentityOptions(keys, audience, now, value);
  }
}
