package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Caller tokens between the components of an application (opngw ADR-0162, addendum 2026-12-08): a
 * component signs a short-lived token for one target with the key of its identity ({@code
 * OPNGW_IDENTITY_DIR}: {@code tls.crt}, {@code tls.key}, {@code ca.pem}), and the target verifies
 * it against the installation root and its {@code OPNGW_CALLERS}. Re-reads the identity's files
 * when they change and accepts a token once. Thread-safe.
 *
 * <pre>{@code
 * request.header("Authorization", CallerIdentity.authorization(CallerIdentity.callerToken("pay")));
 * Caller caller = CallerIdentity.verifyCaller(CallerIdentity.parseAuthorization(header));
 * }</pre>
 */
public final class CallerIdentity {
  /** The Authorization scheme of a caller token on HTTP: {@code Opngw-Identity <token>}. */
  public static final String AUTHORIZATION_SCHEME = "Opngw-Identity";

  /** The gRPC metadata key of a caller token. */
  public static final String METADATA_KEY = "opngw-identity";

  private static final String CALLERS_VARIABLE = "OPNGW_CALLERS";
  private static final String ID_PREFIX = "spiffe://opngw/component/";
  private static final String WORKLOAD_CA_NAME = "opngw workload CA";
  private static final long LIFETIME = 300;
  private static final long SKEW = 60;
  private static final int REPLAY_CAPACITY = 100_000;
  private static final String[] FILES = {"tls.crt", "tls.key", "ca.pem"};
  private static final Pattern PEM =
      Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

  private final Path dir;
  private final Clock clock;
  private final Map<String, String> env;
  private final Map<String, Long> seen = new HashMap<>();
  private List<String> stamp;
  private Loaded loaded;

  private CallerIdentity(Builder b) {
    this.clock = b.clock != null ? b.clock : Clock.systemUTC();
    this.env = b.env;
    Path d = b.dir;
    if (d == null) {
      String v = lookup("OPNGW_IDENTITY_DIR");
      d = Path.of(v == null || v.isEmpty() ? "/etc/opngw-identity" : v);
    }
    this.dir = d;
  }

  /**
   * A builder; every option defaults to the environment.
   *
   * @return the builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * A caller identity from the environment ({@code OPNGW_IDENTITY_DIR}, else {@code
   * /etc/opngw-identity}).
   *
   * @return the caller identity
   */
  public static CallerIdentity fromEnv() {
    return builder().build();
  }

  private static final class Shared {
    static final CallerIdentity INSTANCE = fromEnv();
  }

  /**
   * Signs a token for {@code audience} with the identity in {@code OPNGW_IDENTITY_DIR} (one shared
   * instance).
   *
   * @param audience a sibling component's name or a full SPIFFE ID
   * @return the token
   */
  public static String callerToken(String audience) {
    return Shared.INSTANCE.token(audience);
  }

  /**
   * Verifies a caller token for this component (one shared instance).
   *
   * @param token the token
   * @return the caller
   * @throws RejectedException (code {@code unauthorized}) when the token is refused
   */
  public static Caller verifyCaller(String token) {
    return Shared.INSTANCE.verify(token);
  }

  /**
   * The Authorization header value for a caller token.
   *
   * @param token the token
   * @return {@code Opngw-Identity <token>}
   */
  public static String authorization(String token) {
    return AUTHORIZATION_SCHEME + " " + token;
  }

  /**
   * The token of an {@code Opngw-Identity <token>} Authorization header value (the scheme in any
   * case).
   *
   * @param value the header's value, {@code null} for none
   * @return the token, {@code null} for any other value
   */
  public static String parseAuthorization(String value) {
    String text = value == null ? "" : value.strip();
    int space = text.indexOf(' ');
    if (space < 0 || !text.substring(0, space).equalsIgnoreCase(AUTHORIZATION_SCHEME)) {
      return null;
    }
    String token = text.substring(space + 1).replaceFirst("^[ \\t]+", "");
    return token.isEmpty() || token.indexOf(' ') >= 0 || token.indexOf('\t') >= 0 ? null : token;
  }

  /**
   * Parses {@code OPNGW_CALLERS}: {@code {"version": 1, "callers": [...]}}; a pattern ending in
   * {@code /} matches every ID it prefixes, any other one ID.
   *
   * @param text the variable's value, {@code null} for none
   * @return the patterns; {@code null} for empty text (no callers)
   * @throws ConfigurationException (code {@code invalid}) on malformed JSON or a version newer than
   *     1
   */
  public static List<String> parseCallers(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    JsonValue raw;
    try {
      raw = Json.parse(text);
    } catch (JsonException e) {
      throw callersError("not a valid JSON object");
    }
    if (!(raw instanceof JsonObject doc)) {
      throw callersError("not a valid JSON object");
    }
    JsonValue version = doc.members().get("version");
    if (version != null && !(version instanceof JsonNull)) {
      long v;
      try {
        v = version instanceof JsonNumber n && n.isInteger() ? n.longValue() : Long.MIN_VALUE;
      } catch (JsonException e) {
        v = Long.MIN_VALUE;
      }
      if (v == Long.MIN_VALUE) {
        throw callersError("version must be an integer");
      }
      if (v > 1) {
        throw callersError("version " + v + " is newer than this SDK understands (1)");
      }
    }
    List<String> out = new ArrayList<>();
    JsonValue callers = doc.members().get("callers");
    if (callers == null || callers instanceof JsonNull) {
      return out;
    }
    if (!(callers instanceof JsonArray list)) {
      throw callersError("callers must be an array of strings");
    }
    for (JsonValue c : list.elements()) {
      if (!(c instanceof JsonString s)) {
        throw callersError("callers must be an array of strings");
      }
      out.add(s.value());
    }
    return List.copyOf(out);
  }

  /**
   * This component's own SPIFFE ID, from {@code tls.crt}.
   *
   * @return the ID
   */
  public synchronized String id() {
    return load().caller.id();
  }

  /**
   * Signs a token for {@code audience}, valid for 300 seconds.
   *
   * @param audience a sibling component's name (in {@code OPNGW_APPLICATION} and {@code
   *     OPNGW_ENVIRONMENT}, else this component's own) or a full SPIFFE ID
   * @return the token
   * @throws ConfigurationException with the code {@code identity_unavailable} when the identity
   *     cannot be read or expired, {@code invalid} for a bad audience
   */
  public String token(String audience) {
    Loaded id;
    synchronized (this) {
      id = load();
    }
    if (id.key == null) {
      throw id.keyError;
    }
    Instant now = clock.instant();
    if (now.isAfter(id.leaf.getNotAfter().toInstant())) {
      throw unavailable(
          "the certificate in " + dir.resolve("tls.crt") + " expired at " + id.leaf.getNotAfter());
    }
    String target = audience(audience, id.caller);
    byte[] jti = new byte[16];
    RANDOM.nextBytes(jti);
    long iat = now.getEpochSecond();
    try {
      JsonObject header =
          JsonObject.builder()
              .put("alg", "ES256")
              .put("typ", "JWT")
              .put(
                  "x5c",
                  JsonArray.of(
                      JsonString.of(Base64.getEncoder().encodeToString(id.leaf.getEncoded())),
                      JsonString.of(Base64.getEncoder().encodeToString(id.intermediate))))
              .build();
      JsonObject claims =
          JsonObject.builder()
              .put("iss", id.caller.id())
              .put("sub", id.caller.id())
              .put("aud", target)
              .put("iat", iat)
              .put("exp", iat + LIFETIME)
              .put("jti", B64URL.encodeToString(jti))
              .build();
      String input =
          B64URL.encodeToString(Json.writeBytes(header))
              + "."
              + B64URL.encodeToString(Json.writeBytes(claims));
      Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
      s.initSign(id.key);
      s.update(input.getBytes(StandardCharsets.US_ASCII));
      return input + "." + B64URL.encodeToString(s.sign());
    } catch (GeneralSecurityException e) {
      throw new ConfigurationException(
          "identity_unavailable", "identity: signing failed: " + e.getMessage(), 0, null, e);
    }
  }

  /**
   * Verifies a caller token for this component: the chain to the installation root through the
   * workload CA, the signature, {@code sub} = {@code iss} = the certificate's SPIFFE ID, {@code
   * aud} = this component's ID, the lifetime (±60 s), a {@code jti} not seen before and {@code
   * OPNGW_CALLERS}.
   *
   * @param token the token
   * @return the caller
   * @throws RejectedException (code {@code unauthorized}) when the token is refused
   * @throws ConfigurationException when the identity cannot be read or {@code OPNGW_CALLERS} is
   *     invalid
   */
  public Caller verify(String token) {
    String[] parts = (token == null ? "" : token).split("\\.", -1);
    if (parts.length != 3) {
      throw refused("not a compact JWS");
    }
    JsonObject header = segment(parts[0]);
    if (header == null) {
      throw refused("malformed header");
    }
    if (!"ES256".equals(header.getString("alg"))) {
      throw refused("alg must be ES256");
    }
    JsonArray x5c = header.getArray("x5c");
    if (x5c == null || x5c.size() != 2) {
      throw refused("x5c must hold the certificate and the workload CA");
    }
    X509Certificate[] certs = new X509Certificate[2];
    for (int i = 0; i < 2; i++) {
      if (!(x5c.elements().get(i) instanceof JsonString s)) {
        throw refused("x5c must hold the certificate and the workload CA");
      }
      byte[] der;
      try {
        der = Base64.getDecoder().decode(s.value());
      } catch (IllegalArgumentException e) {
        throw refused("x5c is not base64");
      }
      certs[i] = parseCertificate(der);
      if (certs[i] == null) {
        throw refused("x5c holds no valid certificate");
      }
    }
    X509Certificate leaf = certs[0];
    X509Certificate inter = certs[1];

    synchronized (this) {
      Loaded id = load();
      Instant now = clock.instant();
      if (!WORKLOAD_CA_NAME.equals(commonName(inter)) || inter.getBasicConstraints() < 0) {
        throw refused("the intermediate is not the workload CA");
      }
      boolean trusted = false;
      for (X509Certificate root : id.roots) {
        if (sameName(inter, root) && signedBy(inter, root.getPublicKey())) {
          trusted = true;
          break;
        }
      }
      if (!trusted) {
        throw refused("the chain does not lead to the installation root");
      }
      if (!sameName(leaf, inter) || !signedBy(leaf, inter.getPublicKey())) {
        throw refused("the certificate is not signed by the workload CA");
      }
      for (X509Certificate cert : certs) {
        if (now.plusSeconds(SKEW).isBefore(cert.getNotBefore().toInstant())
            || now.minusSeconds(SKEW).isAfter(cert.getNotAfter().toInstant())) {
          throw refused("a certificate is not valid now");
        }
      }
      if (!(leaf.getPublicKey() instanceof ECPublicKey pub)
          || pub.getParams().getCurve().getField().getFieldSize() != 256) {
        throw refused("the certificate's key is not P-256");
      }
      byte[] sig;
      try {
        sig = Base64.getUrlDecoder().decode(parts[2]);
      } catch (IllegalArgumentException e) {
        sig = null;
      }
      if (sig == null || sig.length != 64 || parts[2].contains("=")) {
        throw refused("malformed signature");
      }
      boolean valid;
      try {
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initVerify(pub);
        s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        valid = s.verify(sig);
      } catch (GeneralSecurityException e) {
        valid = false;
      }
      if (!valid) {
        throw refused("invalid signature");
      }
      Caller caller = componentId(leaf);
      if (caller == null) {
        throw refused("the certificate names no component");
      }
      JsonObject claims = segment(parts[1]);
      if (claims == null) {
        throw refused("malformed claims");
      }
      if (!caller.id().equals(claims.getString("sub"))
          || !caller.id().equals(claims.getString("iss"))) {
        throw refused("sub and iss must be the certificate's SPIFFE ID");
      }
      if (!id.caller.id().equals(claims.getString("aud"))) {
        throw refused("the token is for another component");
      }
      Long iat = integer(claims, "iat");
      Long exp = integer(claims, "exp");
      if (iat == null || exp == null) {
        throw refused("iat and exp must be integers");
      }
      long t = now.getEpochSecond();
      if (exp < iat || exp - iat > LIFETIME) {
        throw refused("the token lives longer than 300 seconds");
      }
      if (iat > t + SKEW) {
        throw refused("the token is issued in the future");
      }
      if (exp < t - SKEW) {
        throw refused("the token expired");
      }
      String jti = claims.getString("jti");
      if (jti == null || jti.isEmpty()) {
        throw refused("no jti");
      }
      List<String> patterns = parseCallers(lookup(CALLERS_VARIABLE));
      if (patterns == null) {
        throw refused(CALLERS_VARIABLE + " is not set");
      }
      boolean allowed = false;
      for (String p : patterns) {
        if (p.equals(caller.id()) || (p.endsWith("/") && caller.id().startsWith(p))) {
          allowed = true;
          break;
        }
      }
      if (!allowed) {
        throw refused(caller.id() + " is not among the callers");
      }
      Long forget = seen.get(jti);
      if (forget != null && forget >= t) {
        throw refused("the token was used before");
      }
      if (seen.size() >= REPLAY_CAPACITY) {
        seen.values().removeIf(f -> f < t);
        if (seen.size() >= REPLAY_CAPACITY) {
          throw refused("too many tokens to remember");
        }
      }
      seen.put(jti, exp + SKEW);
      return caller;
    }
  }

  private String lookup(String name) {
    return env == null ? System.getenv(name) : env.get(name);
  }

  private String audience(String audience, Caller own) {
    Objects.requireNonNull(audience, "audience");
    if (audience.startsWith("spiffe://")) {
      if (parseId(audience) == null) {
        throw new ConfigurationException(
            "invalid",
            "caller token: audience " + audience + " is not a component's SPIFFE ID",
            0,
            null);
      }
      return audience;
    }
    if (audience.isEmpty() || audience.contains("/")) {
      throw new ConfigurationException(
          "invalid", "caller token: audience must be a component name or a SPIFFE ID", 0, null);
    }
    String app = lookup("OPNGW_APPLICATION");
    String environment = lookup("OPNGW_ENVIRONMENT");
    return ID_PREFIX
        + (app == null || app.isEmpty() ? own.application() : app)
        + "/"
        + (environment == null || environment.isEmpty() ? own.environment() : environment)
        + "/"
        + audience;
  }

  private static Caller parseId(String id) {
    if (!id.startsWith(ID_PREFIX)) {
      return null;
    }
    String[] p = id.substring(ID_PREFIX.length()).split("/", -1);
    if (p.length != 3 || p[0].isEmpty() || p[1].isEmpty() || p[2].isEmpty()) {
      return null;
    }
    return new Caller(id, p[0], p[1], p[2]);
  }

  private static Caller componentId(X509Certificate cert) {
    Collection<List<?>> names;
    try {
      names = cert.getSubjectAlternativeNames();
    } catch (java.security.cert.CertificateParsingException e) {
      return null;
    }
    if (names == null) {
      return null;
    }
    Caller found = null;
    int count = 0;
    for (List<?> name : names) {
      if (name.size() < 2 || !Integer.valueOf(6).equals(name.get(0))) {
        continue;
      }
      String uri = String.valueOf(name.get(1));
      Caller c = parseId(uri);
      if (c != null) {
        found = c;
        count++;
      } else if (uri.startsWith(ID_PREFIX)) {
        return null;
      }
    }
    return count == 1 ? found : null;
  }

  private static String commonName(X509Certificate cert) {
    String cn = null;
    for (String part : cert.getSubjectX500Principal().getName("RFC2253").split(",")) {
      if (part.startsWith("CN=")) {
        cn = part.substring(3);
      }
    }
    return cn;
  }

  private static boolean sameName(X509Certificate child, X509Certificate parent) {
    return Arrays.equals(
        child.getIssuerX500Principal().getEncoded(), parent.getSubjectX500Principal().getEncoded());
  }

  private static boolean signedBy(X509Certificate cert, PublicKey key) {
    String alg = cert.getSigAlgOID();
    if (!"1.2.840.10045.4.3.2".equals(alg) && !"1.2.840.10045.4.3.3".equals(alg)) {
      return false;
    }
    try {
      cert.verify(key);
      return true;
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private static Long integer(JsonObject claims, String name) {
    JsonNumber n = claims.getNumber(name);
    if (n == null || !n.isInteger()) {
      return null;
    }
    try {
      return n.longValue();
    } catch (JsonException e) {
      return null;
    }
  }

  private static JsonObject segment(String part) {
    try {
      if (part.contains("=")) {
        return null;
      }
      return Json.parse(Base64.getUrlDecoder().decode(part)) instanceof JsonObject o ? o : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static X509Certificate parseCertificate(byte[] der) {
    try {
      return (X509Certificate)
          CertificateFactory.getInstance("X.509")
              .generateCertificate(new ByteArrayInputStream(der));
    } catch (GeneralSecurityException | ClassCastException e) {
      return null;
    }
  }

  private static ConfigurationException callersError(String message) {
    return new ConfigurationException("invalid", CALLERS_VARIABLE + ": " + message, 0, null);
  }

  private static ConfigurationException unavailable(String message) {
    return new ConfigurationException("identity_unavailable", "identity: " + message, 0, null);
  }

  private static RejectedException refused(String reason) {
    return new RejectedException("unauthorized", "caller token: " + reason, 0, null);
  }

  private List<String> stampNow() {
    List<String> out = new ArrayList<>();
    for (String f : FILES) {
      try {
        BasicFileAttributes a = Files.readAttributes(dir.resolve(f), BasicFileAttributes.class);
        out.add(a.lastModifiedTime().toMillis() + ":" + a.size());
      } catch (IOException e) {
        out.add("-");
      }
    }
    return out;
  }

  // Returns the identity, re-reading the files when one of them changed; the monitor is held.
  private Loaded load() {
    List<String> now = stampNow();
    if (loaded != null && now.equals(stamp)) {
      return loaded;
    }
    loaded = null;
    Loaded l = read();
    loaded = l;
    stamp = now;
    return l;
  }

  private static List<byte[]> pemBlocks(String text, String label) {
    List<byte[]> out = new ArrayList<>();
    Matcher m = PEM.matcher(text);
    while (m.find()) {
      if (m.group(1).equals(label)) {
        out.add(Base64.getMimeDecoder().decode(m.group(2)));
      }
    }
    return out;
  }

  private String readText(Path path, String what) {
    try {
      return Files.readString(path, StandardCharsets.US_ASCII);
    } catch (IOException e) {
      throw new ConfigurationException(
          "identity_unavailable", "identity: cannot read " + path + what, 0, null, e);
    }
  }

  private Loaded read() {
    Path crtPath = dir.resolve("tls.crt");
    List<byte[]> chain = pemBlocks(readText(crtPath, " (OPNGW_IDENTITY_DIR)"), "CERTIFICATE");
    if (chain.size() < 2) {
      throw unavailable(crtPath + " must hold the certificate and the workload CA");
    }
    X509Certificate leaf = parseCertificate(chain.get(0));
    if (leaf == null) {
      throw unavailable(crtPath + " holds no valid certificate");
    }
    Caller own = componentId(leaf);
    if (own == null) {
      throw unavailable(crtPath + " names no component (spiffe://opngw/component/…)");
    }
    Path caPath = dir.resolve("ca.pem");
    List<X509Certificate> roots = new ArrayList<>();
    for (byte[] der : pemBlocks(readText(caPath, ""), "CERTIFICATE")) {
      X509Certificate root = parseCertificate(der);
      if (root != null) {
        roots.add(root);
      }
    }
    if (roots.isEmpty()) {
      throw unavailable(caPath + " holds no certificate");
    }
    // The key is needed only to sign; a receiver may verify without it.
    Path keyPath = dir.resolve("tls.key");
    PrivateKey key = null;
    ConfigurationException keyError = null;
    try {
      List<byte[]> blocks = pemBlocks(Files.readString(keyPath), "PRIVATE KEY");
      if (blocks.isEmpty()) {
        keyError = unavailable(keyPath + " holds no PKCS#8 private key");
      } else {
        PrivateKey k =
            KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(blocks.get(0)));
        if (k instanceof ECPrivateKey ec
            && ec.getParams().getCurve().getField().getFieldSize() == 256) {
          key = k;
        } else {
          keyError = unavailable(keyPath + " is not a P-256 key");
        }
      }
    } catch (IOException | GeneralSecurityException e) {
      keyError = unavailable("cannot read " + keyPath + ": " + e.getMessage());
    }
    return new Loaded(leaf, chain.get(1), key, keyError, List.copyOf(roots), own);
  }

  private record Loaded(
      X509Certificate leaf,
      byte[] intermediate,
      PrivateKey key,
      ConfigurationException keyError,
      List<X509Certificate> roots,
      Caller caller) {}

  /** Options of a {@link CallerIdentity}; every one defaults to the environment. */
  public static final class Builder {
    private Path dir;
    private Clock clock;
    private Map<String, String> env;

    private Builder() {}

    /**
     * The directory with {@code tls.crt}, {@code tls.key} and {@code ca.pem}; default {@code
     * OPNGW_IDENTITY_DIR}, else {@code /etc/opngw-identity}.
     *
     * @param dir the directory
     * @return this builder
     */
    public Builder dir(Path dir) {
      this.dir = dir;
      return this;
    }

    /**
     * The clock; default the system clock.
     *
     * @param clock the clock
     * @return this builder
     */
    public Builder clock(Clock clock) {
      this.clock = clock;
      return this;
    }

    /**
     * The variables {@code OPNGW_CALLERS}, {@code OPNGW_APPLICATION}, {@code OPNGW_ENVIRONMENT}
     * (and {@code OPNGW_IDENTITY_DIR}) are read from; default the process environment.
     *
     * @param env the variables
     * @return this builder
     */
    public Builder env(Map<String, String> env) {
      this.env = env == null ? null : Map.copyOf(env);
      return this;
    }

    /**
     * The caller identity.
     *
     * @return the caller identity
     */
    public CallerIdentity build() {
      return new CallerIdentity(this);
    }
  }
}
