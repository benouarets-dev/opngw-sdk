package com.opngw.sdk;

import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.util.ArrayList;
import java.util.List;

/**
 * A public key of the gateways' key set (Ed25519: {@code kty} {@code OKP}, {@code crv} {@code
 * Ed25519}, the raw key base64url in {@code x}).
 *
 * @param kty the key type
 * @param crv the curve
 * @param x the public key, base64url
 * @param kid the key's id
 * @param alg the algorithm ({@code EdDSA})
 * @param use the use ({@code sig})
 */
public record Jwk(String kty, String crv, String x, String kid, String alg, String use) {
  /** A key from its JSON form; members that are not strings count as absent. */
  public static Jwk fromJson(JsonValue value) {
    if (!(value instanceof JsonObject o)) {
      return new Jwk(null, null, null, null, null, null);
    }
    return new Jwk(
        o.getString("kty"),
        o.getString("crv"),
        o.getString("x"),
        o.getString("kid"),
        o.getString("alg"),
        o.getString("use"));
  }

  /**
   * The keys of a key set ({@code {"keys": [...]}}) or of an array of keys; objects only, other
   * elements are skipped.
   */
  public static List<Jwk> parseSet(JsonValue set) {
    JsonValue keys = set instanceof JsonObject o ? o.get("keys") : set;
    List<Jwk> out = new ArrayList<>();
    if (keys instanceof JsonArray a) {
      for (JsonValue k : a.elements()) {
        if (k instanceof JsonObject) {
          out.add(fromJson(k));
        }
      }
    }
    return out;
  }
}
