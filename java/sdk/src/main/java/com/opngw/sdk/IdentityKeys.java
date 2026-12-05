package com.opngw.sdk;

import com.opngw.sdk.json.JsonValue;
import java.util.List;

/**
 * Hands out the gateways' keys for {@link Identity#verify}; {@code refresh} asks for a fresh set (a
 * token named an unknown key). {@link RemoteIdentityKeys} fetches and caches them; {@link
 * #of(List)} is a fixed set.
 */
@FunctionalInterface
public interface IdentityKeys {
  /**
   * The keys.
   *
   * @param refresh whether a token named a key the last set did not have
   */
  List<Jwk> keys(boolean refresh);

  /** A fixed key set. */
  static IdentityKeys of(List<Jwk> keys) {
    List<Jwk> fixed = List.copyOf(keys);
    return refresh -> fixed;
  }

  /** A fixed key set from its JSON form ({@code {"keys": [...]}} or an array of keys). */
  static IdentityKeys of(JsonValue jwks) {
    return of(Jwk.parseSet(jwks));
  }
}
