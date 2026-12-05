package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;

/**
 * The caller as the gateway authenticated it, from the signed {@code X-Opngw-Identity} header
 * (opngw ADR-0011).
 *
 * <p>On routes that are not public the gateway replaces the caller's credential with a compact JWS
 * ({@code alg: EdDSA}, {@code typ: opngw-identity+jwt}) that names the caller, is meant for one
 * target pool ({@code aud}) and is valid for 60 seconds. Every gateway publishes its public keys at
 * {@code /.well-known/opngw/jwks.json}:
 *
 * <pre>{@code
 * IdentityKeys keys = new RemoteIdentityKeys("https://shop.example/.well-known/opngw/jwks.json");
 * Identity caller = Identity.verify(request.getHeader(Identity.HEADER),
 *     VerifyIdentityOptions.of(keys, System.getenv("IDENTITY_AUDIENCE")));
 * }</pre>
 *
 * <p>Ed25519 is the JDK's own.
 *
 * @param subject {@code key:<id>} for API keys, the subject in the directory otherwise
 * @param authMethod {@code api_key}, {@code oauth} or {@code zero_trust}
 * @param tenant the tenant, {@code null} when the token names none
 * @param issuer the identity provider, {@code null} when the token names none
 * @param organization the organization, {@code null} when the token names none
 * @param keyId the API key's id, {@code null} when the token names none
 * @param clientId the OAuth client, {@code null} when the token names none
 * @param scopes granted scopes; on Zero Trust routes the person's groups
 * @param permissions permissions; on Zero Trust routes the person's roles
 * @param tokenId {@code jti}, for replay detection
 * @param requestId the gateway's request id
 */
public record Identity(
    String subject,
    String authMethod,
    String tenant,
    String issuer,
    String organization,
    String keyId,
    String clientId,
    List<String> scopes,
    List<String> permissions,
    String tokenId,
    String requestId) {

  /** The header's name. */
  public static final String HEADER = "X-Opngw-Identity";

  /** The default clock skew tolerated for {@code exp}, {@code nbf} and {@code iat}. */
  public static final Duration LEEWAY = Duration.ofSeconds(5);

  private static final String ISSUER = "opngw";
  private static final String TYPE = "opngw-identity+jwt";

  /** The SubjectPublicKeyInfo prefix of a raw Ed25519 key (RFC 8410). */
  private static final byte[] ED25519_SPKI = {
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
  };

  /** Copies the lists. */
  public Identity {
    scopes = List.copyOf(scopes);
    permissions = List.copyOf(permissions);
  }

  /**
   * Verifies an {@code X-Opngw-Identity} value: EdDSA and the token type, the signature with the
   * key named by {@code kid} (the key source fetches its set once more for an unknown {@code kid}),
   * issuer {@code opngw}, the audience (the target pool's id), and {@code exp}, {@code nbf} and
   * {@code iat} with a small leeway.
   *
   * @throws IdentityException with the reason the token was rejected
   * @throws RuntimeException the key source's error when it cannot load keys
   */
  public static Identity verify(String token, VerifyIdentityOptions options) {
    if (token == null || token.isBlank()) {
      throw new IdentityException("missing");
    }
    String[] parts = token.strip().split("\\.", -1);
    if (parts.length != 3) {
      throw new IdentityException("malformed");
    }
    JsonObject header = object(parts[0]);
    String kid = header.getString("kid");
    if (!"EdDSA".equals(header.getString("alg"))
        || !TYPE.equals(header.getString("typ"))
        || kid == null) {
      throw new IdentityException("malformed");
    }
    JsonObject claims = object(parts[1]);
    byte[] signature = segment(parts[2]);
    byte[] key = find(options.keys().keys(false), kid);
    if (key == null) {
      key = find(options.keys().keys(true), kid);
    }
    if (key == null) {
      throw new IdentityException("unknown_key");
    }
    byte[] signed =
        (parts[0] + "." + parts[1]).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    if (!ed25519(key, signed, signature)) {
      throw new IdentityException("invalid");
    }
    if (!ISSUER.equals(claims.getString("iss"))
        || !options.audience().equals(claims.getString("aud"))) {
      throw new IdentityException("invalid");
    }
    JsonNumber iat = claims.getNumber("iat");
    JsonNumber exp = claims.getNumber("exp");
    JsonNumber nbf = claims.getNumber("nbf");
    String subject = claims.getString("sub");
    String method = claims.getString("auth_method");
    if (iat == null
        || exp == null
        || subject == null
        || subject.isEmpty()
        || method == null
        || method.isEmpty()) {
      throw new IdentityException("malformed");
    }
    Instant now = options.now() != null ? options.now() : Instant.now();
    Duration leeway = options.leeway() != null ? options.leeway() : LEEWAY;
    double t = now.getEpochSecond();
    double skew = leeway.toNanos() / 1e9;
    if (t > exp.doubleValue() + skew
        || iat.doubleValue() > t + skew
        || (nbf != null && nbf.doubleValue() > t + skew)) {
      throw new IdentityException("expired");
    }
    return new Identity(
        subject,
        method,
        claims.getString("tenant"),
        claims.getString("issuer"),
        claims.getString("organization"),
        claims.getString("key_id"),
        claims.getString("client_id"),
        strings(claims.get("scopes")),
        strings(claims.get("permissions")),
        claims.getString("jti"),
        claims.getString("request_id"));
  }

  /**
   * Verifies the {@code X-Opngw-Identity} header of a request, read with {@code header}: {@code
   * Identity.of(request::getHeader, options)} for a servlet request, {@code
   * Identity.of(exchange.getRequestHeaders()::getFirst, options)} for the JDK's HTTP server.
   *
   * @throws IdentityException with the reason the header was rejected
   */
  public static Identity of(Function<String, String> header, VerifyIdentityOptions options) {
    return verify(header.apply(HEADER), options);
  }

  private static byte[] segment(String part) {
    if (part.length() % 4 == 1) {
      throw new IdentityException("malformed");
    }
    for (int i = 0; i < part.length(); i++) {
      char c = part.charAt(i);
      boolean ok =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '-'
              || c == '_';
      if (!ok) {
        throw new IdentityException("malformed");
      }
    }
    try {
      return Base64.getUrlDecoder().decode(part);
    } catch (IllegalArgumentException e) {
      throw new IdentityException("malformed");
    }
  }

  private static JsonObject object(String part) {
    try {
      if (Json.parse(segment(part)) instanceof JsonObject o) {
        return o;
      }
    } catch (JsonException e) {
      // falls through
    }
    throw new IdentityException("malformed");
  }

  private static byte[] find(List<Jwk> keys, String kid) {
    if (keys == null) {
      return null;
    }
    for (Jwk k : keys) {
      if (!kid.equals(k.kid()) || !"OKP".equals(k.kty()) || !"Ed25519".equals(k.crv())) {
        continue;
      }
      if (k.x() == null) {
        continue;
      }
      try {
        String x = k.x();
        while (x.endsWith("=")) {
          x = x.substring(0, x.length() - 1);
        }
        byte[] raw = Base64.getUrlDecoder().decode(x);
        if (raw.length == 32) {
          return raw;
        }
      } catch (IllegalArgumentException e) {
        // not base64url: another key may fit
      }
    }
    return null;
  }

  private static boolean ed25519(byte[] raw, byte[] message, byte[] signature) {
    byte[] spki = new byte[ED25519_SPKI.length + raw.length];
    System.arraycopy(ED25519_SPKI, 0, spki, 0, ED25519_SPKI.length);
    System.arraycopy(raw, 0, spki, ED25519_SPKI.length, raw.length);
    try {
      PublicKey key =
          KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
      Signature verifier = Signature.getInstance("Ed25519");
      verifier.initVerify(key);
      verifier.update(message);
      return verifier.verify(signature);
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      return false; // not a key on the curve, or not a signature of its length
    }
  }

  private static List<String> strings(JsonValue value) {
    List<String> out = new ArrayList<>();
    if (value instanceof JsonArray a) {
      for (JsonValue v : a.elements()) {
        if (v instanceof JsonString s) {
          out.add(s.value());
        }
      }
    }
    return out;
  }
}
