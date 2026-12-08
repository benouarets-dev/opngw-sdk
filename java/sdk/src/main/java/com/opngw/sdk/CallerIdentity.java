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
import java.net.http.HttpClient;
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
import java.security.cert.CertificateParsingException;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;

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
 *
 * <p>The same identity serves mTLS between components (opngw ADR-0162 §3): with {@code OPNGW_MTLS}
 * set ({@link #mtlsMode()}), {@link #serverContext()} and {@link #configureServer(SSLParameters,
 * MtlsMode)} make the server, {@link #peerCaller(SSLSession)} names the caller, and {@link
 * #httpClient(String)} or {@link #clientContext(String)} call a sibling whose {@link
 * Component#tls()} is set.
 */
public final class CallerIdentity {
  /** The Authorization scheme of a caller token on HTTP: {@code Opngw-Identity <token>}. */
  public static final String AUTHORIZATION_SCHEME = "Opngw-Identity";

  /** The gRPC metadata key of a caller token. */
  public static final String METADATA_KEY = "opngw-identity";

  private static final String CALLERS_VARIABLE = "OPNGW_CALLERS";
  private static final String ID_PREFIX = "spiffe://opngw/component/";
  private static final String WORKLOAD_CA_NAME = "opngw workload CA";
  private static final String MTLS_VARIABLE = "OPNGW_MTLS";
  private static final String TENANT_MTLS_PREFIX = "opngw tenant mtls";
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
  private long generation;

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
      if (!allowed(patterns, caller.id())) {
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

  private static boolean allowed(List<String> patterns, String id) {
    for (String p : patterns) {
      if (p.equals(id) || (p.endsWith("/") && id.startsWith(p))) {
        return true;
      }
    }
    return false;
  }

  // ---- mTLS between components (opngw ADR-0162 §3, addendum 2026-12-08) ----

  /**
   * {@code OPNGW_MTLS} with the shared instance's environment; see {@link #mtlsMode()}.
   *
   * @return the mode, empty when unset
   * @throws ConfigurationException (code {@code invalid}) for any other value
   */
  public static Optional<MtlsMode> mtls() {
    return Shared.INSTANCE.mtlsMode();
  }

  /**
   * {@link #serverContext()} of the identity in {@code OPNGW_IDENTITY_DIR} (one shared instance).
   *
   * @return the server context
   */
  public static SSLContext mtlsServerContext() {
    return Shared.INSTANCE.serverContext();
  }

  /**
   * {@link #clientContext(String)} of the identity in {@code OPNGW_IDENTITY_DIR} (one shared
   * instance).
   *
   * @param component the sibling component's name
   * @return the client context
   */
  public static SSLContext mtlsClientContext(String component) {
    return Shared.INSTANCE.clientContext(component);
  }

  /**
   * {@link #httpClient(String)} of the identity in {@code OPNGW_IDENTITY_DIR} (one shared
   * instance).
   *
   * @param component the sibling component's name
   * @return the HTTP client
   */
  public static HttpClient mtlsHttpClient(String component) {
    return Shared.INSTANCE.httpClient(component);
  }

  /**
   * {@link #peerCaller(SSLSession)} of the identity in {@code OPNGW_IDENTITY_DIR} (one shared
   * instance).
   *
   * @param session the server side's session of the connection
   * @return the caller, empty without a client certificate
   */
  public static Optional<Caller> mtlsPeerCaller(SSLSession session) {
    return Shared.INSTANCE.peerCaller(session);
  }

  /**
   * {@code OPNGW_MTLS}: {@code optional} or {@code required} when this component serves mTLS
   * ({@code components.<c>.mtls}).
   *
   * @return the mode, empty when unset (plain HTTP)
   * @throws ConfigurationException (code {@code invalid}) for any other value
   */
  public Optional<MtlsMode> mtlsMode() {
    String v = lookup(MTLS_VARIABLE);
    String text = v == null ? "" : v.strip();
    return switch (text) {
      case "" -> Optional.empty();
      case "optional" -> Optional.of(MtlsMode.OPTIONAL);
      case "required" -> Optional.of(MtlsMode.REQUIRED);
      default ->
          throw new ConfigurationException(
              "invalid", MTLS_VARIABLE + ": must be optional or required, not " + v, 0, null);
    };
  }

  /**
   * Sets the server side's parameters for {@code mode}: TLS 1.3 and 1.2, a client certificate asked
   * for ({@link MtlsMode#OPTIONAL}) or required ({@link MtlsMode#REQUIRED}). Apply them to every
   * {@code SSLServerSocket} or server {@code SSLEngine} of {@link #serverContext()}.
   *
   * @param params the parameters to change, e.g. {@code engine.getSSLParameters()}
   * @param mode the mode
   * @return {@code params}
   */
  public static SSLParameters configureServer(SSLParameters params, MtlsMode mode) {
    Objects.requireNonNull(mode, "mode");
    params.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
    if (mode == MtlsMode.REQUIRED) {
      params.setNeedClientAuth(true);
    } else {
      params.setWantClientAuth(true);
    }
    return params;
  }

  /**
   * A server context that presents {@code tls.crt} and {@code tls.key} and accepts a client
   * certificate only when its chain leads to {@code ca.pem} through the workload CA (a component,
   * with its SPIFFE ID) or through the tenant mTLS CA (a gateway, with {@code
   * spiffe://opngw/gateway|edge/<node>}), and only with clientAuth in its extended key usage. Every
   * new handshake uses the files as they are then, so a renewed certificate takes effect without
   * touching established connections. Whether a client certificate is asked for or required is set
   * by {@link #configureServer(SSLParameters, MtlsMode)}; {@link #peerCaller(SSLSession)} tells who
   * called. gRPC (grpc-java): pass the context to Netty through {@code GrpcSslContexts}' {@code
   * JdkSslContext} or to an OkHttp/Netty server builder that takes an {@code SSLContext}; no gRPC
   * dependency is needed here.
   *
   * @return the server context
   * @throws ConfigurationException (code {@code identity_unavailable}) when the identity cannot be
   *     read
   */
  public SSLContext serverContext() {
    return Mtls.context(this, null);
  }

  /**
   * A client context for the sibling component of that name: presents {@code tls.crt} and {@code
   * tls.key} (re-read for new connections when they change), trusts only {@code ca.pem} and accepts
   * the server only with a chain through the workload CA, the component's name among its DNS names
   * and serverAuth in its extended key usage. For gRPC (grpc-java), hand it to the channel
   * builder's TLS settings (for Netty wrap it in a {@code JdkSslContext}).
   *
   * @param component the sibling component's name
   * @return the client context
   * @throws ConfigurationException (code {@code identity_unavailable}) when the identity cannot be
   *     read
   */
  public SSLContext clientContext(String component) {
    if (component == null || component.isEmpty()) {
      throw new ConfigurationException("invalid", "mtls: the component name is empty", 0, null);
    }
    return Mtls.context(this, component);
  }

  /**
   * An HTTP client that calls the sibling component of that name over mTLS, e.g. {@code
   * client.send(HttpRequest.newBuilder(URI.create(Components.get("pay").url() + "/v1")).build(),
   * ...)}; the component's URL is {@code https://} when its {@link Component#tls()} is set.
   *
   * @param component the sibling component's name
   * @return the HTTP client
   */
  public HttpClient httpClient(String component) {
    SSLContext context = clientContext(component);
    SSLParameters params = new SSLParameters();
    params.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
    return HttpClient.newBuilder().sslContext(context).sslParameters(params).build();
  }

  /**
   * Who is on the other end of a connection the {@link #serverContext()} accepted: empty without a
   * client certificate; a gateway ({@link Caller#isGateway()}); or a component, admitted by {@code
   * OPNGW_CALLERS} as in {@link #verify(String)}.
   *
   * @param session the server side's session ({@code SSLSocket.getSession()}, {@code
   *     SSLEngine.getSession()})
   * @return the caller, empty without a client certificate
   * @throws RejectedException (code {@code unauthorized}) for a component not among the callers and
   *     a certificate the server context would not accept
   */
  public Optional<Caller> peerCaller(SSLSession session) {
    if (session == null) {
      return Optional.empty();
    }
    java.security.cert.Certificate[] peer;
    try {
      peer = session.getPeerCertificates();
    } catch (SSLPeerUnverifiedException e) {
      return Optional.empty();
    }
    if (peer == null || peer.length == 0) {
      return Optional.empty();
    }
    X509Certificate[] chain = new X509Certificate[peer.length];
    for (int i = 0; i < peer.length; i++) {
      if (!(peer[i] instanceof X509Certificate x)) {
        throw mtlsRefused("the peer's certificate is not X.509");
      }
      chain[i] = x;
    }
    Caller caller = checkPeer(chain, true, null);
    if (caller.isGateway()) {
      return Optional.of(caller);
    }
    List<String> patterns = parseCallers(lookup(CALLERS_VARIABLE));
    if (patterns == null) {
      throw mtlsRefused(CALLERS_VARIABLE + " is not set");
    }
    if (!allowed(patterns, caller.id())) {
      throw mtlsRefused(caller.id() + " is not among the callers");
    }
    return Optional.of(caller);
  }

  /** The identity as it is now, with its key; for the key manager. */
  synchronized Loaded snapshot() {
    Loaded id = load();
    if (id.key == null) {
      throw id.keyError;
    }
    return id;
  }

  /**
   * Checks a presented chain (leaf first, then its intermediate) against {@code ca.pem}: a
   * component through the workload CA; with {@code client}, also a gateway through the tenant mTLS
   * CA; with a server name, the leaf must carry it as a DNS name. The leaf's extended key usage
   * must contain clientAuth ({@code client}) or serverAuth (a server).
   */
  Caller checkPeer(X509Certificate[] chain, boolean client, String serverName) {
    if (chain == null || chain.length < 2) {
      throw mtlsRefused("the peer must present its certificate and the intermediate");
    }
    X509Certificate leaf = chain[0];
    X509Certificate inter = chain[1];
    Loaded id;
    synchronized (this) {
      id = load();
    }
    if (inter.getBasicConstraints() < 0) {
      throw mtlsRefused("the intermediate is no CA");
    }
    boolean trusted = false;
    for (X509Certificate root : id.roots) {
      if (sameName(inter, root) && signedBy(inter, root.getPublicKey())) {
        trusted = true;
        break;
      }
    }
    if (!trusted) {
      throw mtlsRefused("the chain does not lead to the installation root");
    }
    if (!sameName(leaf, inter) || !signedBy(leaf, inter.getPublicKey())) {
      throw mtlsRefused("the certificate is not signed by the intermediate");
    }
    // Gateway leaves carry clientAuth only, server-profile leaves (internal ACME) serverAuth only.
    if (!hasUsage(leaf, client ? CLIENT_AUTH : SERVER_AUTH)) {
      throw mtlsRefused(
          client
              ? "the client's certificate does not allow clientAuth"
              : "the server's certificate does not allow serverAuth");
    }
    Instant now = clock.instant();
    for (X509Certificate cert : new X509Certificate[] {leaf, inter}) {
      if (now.isBefore(cert.getNotBefore().toInstant())
          || now.isAfter(cert.getNotAfter().toInstant())) {
        throw mtlsRefused("a certificate is not valid now (" + now + ")");
      }
    }
    String cn = commonName(inter);
    if (WORKLOAD_CA_NAME.equals(cn)) {
      Caller caller = componentId(leaf);
      if (caller == null) {
        throw mtlsRefused("the certificate names no component");
      }
      if (serverName != null && !sanNames(leaf, 2).contains(serverName)) {
        throw mtlsRefused("the server's certificate is not for " + serverName);
      }
      return caller;
    }
    if (client && cn != null && cn.toLowerCase(Locale.ROOT).startsWith(TENANT_MTLS_PREFIX)) {
      List<String> uris = sanNames(leaf, 6);
      if (uris.size() == 1) {
        String u = uris.get(0);
        for (String prefix : new String[] {Caller.GATEWAY_PREFIX, Caller.EDGE_PREFIX}) {
          if (u.startsWith(prefix)
              && u.length() > prefix.length()
              && u.indexOf('/', prefix.length()) < 0) {
            return new Caller(u, "", "", "");
          }
        }
      }
      throw mtlsRefused("the tenant certificate names no gateway");
    }
    throw mtlsRefused("the intermediate is neither the workload CA nor the tenant mTLS CA");
  }

  private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";
  private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";

  private static boolean hasUsage(X509Certificate cert, String oid) {
    try {
      List<String> usages = cert.getExtendedKeyUsage();
      return usages != null && usages.contains(oid);
    } catch (CertificateParsingException e) {
      return false;
    }
  }

  private static List<String> sanNames(X509Certificate cert, int type) {
    List<String> out = new ArrayList<>();
    try {
      Collection<List<?>> names = cert.getSubjectAlternativeNames();
      if (names != null) {
        for (List<?> name : names) {
          if (name.size() >= 2 && Integer.valueOf(type).equals(name.get(0))) {
            out.add(String.valueOf(name.get(1)));
          }
        }
      }
    } catch (java.security.cert.CertificateParsingException e) {
      return List.of();
    }
    return out;
  }

  private static RejectedException mtlsRefused(String reason) {
    return new RejectedException("unauthorized", "mtls: " + reason, 0, null);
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
    X509Certificate inter = parseCertificate(chain.get(1));
    if (inter == null) {
      throw unavailable(crtPath + " holds no valid workload CA certificate");
    }
    return new Loaded(
        leaf, chain.get(1), inter, key, keyError, List.copyOf(roots), own, ++generation);
  }

  record Loaded(
      X509Certificate leaf,
      byte[] intermediate,
      X509Certificate inter,
      PrivateKey key,
      ConfigurationException keyError,
      List<X509Certificate> roots,
      Caller caller,
      long generation) {}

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
