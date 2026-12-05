package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The client of a Durable Object namespace (kind {@code durable_object}, opngw ADR-0091, ADR-0121
 * §6), the same for classes in isolates and in class hosts: ids computed from the namespace's
 * {@link #uniqueKey()} as workerd computes them, and stubs whose {@code fetch} and RPC calls go
 * through the bindings proxy ({@code /v1/objects/{binding}/{id}/…}).
 *
 * <pre>{@code
 * DurableObjectNamespace counters = env.durableObject("counters");
 * DurableObjectStub stub = counters.getByName("lobby");
 * long n = stub.callAs(Long.class, "increment", 1);
 * try (ServiceResponse res = stub.fetch("http://counters/state")) { … }
 * }</pre>
 *
 * <p>Safe for concurrent use. Location hints and jurisdictions do not apply.
 */
public final class DurableObjectNamespace {
  static final String NAME_HEADER = "x-opngw-object-name";
  static final String CHAIN_HEADER = "x-opngw-object-chain";
  static final String URL_HEADER = "x-opngw-object-url";

  private static final ThreadLocal<String> CHAIN = new ThreadLocal<>();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final Env env;
  private final String name;
  private final BindingConfig config;
  private final byte[] key;

  DurableObjectNamespace(Env env, String name, BindingConfig config) {
    String uniqueKey = config.uniqueKey();
    if (uniqueKey == null || uniqueKey.isEmpty()) {
      throw Errors.configuration(
          name,
          "not_configured",
          "OPNGW_BINDINGS has no unique_key for this namespace (the runner's agent is older than"
              + " 0.1.6)");
    }
    this.env = env;
    this.name = name;
    this.config = config;
    try {
      this.key =
          MessageDigest.getInstance("SHA-256").digest(uniqueKey.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 is missing", e);
    }
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** The class the namespace runs. */
  public String className() {
    return config.className();
  }

  /** The component whose class it is. */
  public String component() {
    return config.component();
  }

  /** Where the class runs: {@code isolate} (workerd) or {@code container} (a class host). */
  public String runtime() {
    return config.runtime();
  }

  /** The namespace's storage key ({@code <application id>-<environment>-<class>}). */
  public String uniqueKey() {
    return config.uniqueKey();
  }

  // --- ids -------------------------------------------------------------------------------------

  private byte[] mac(byte[] data) {
    try {
      Mac m = Mac.getInstance("HmacSHA256");
      m.init(new SecretKeySpec(key, "HmacSHA256"));
      return Arrays.copyOf(m.doFinal(data), 16);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA256 is missing", e);
    }
  }

  private DurableObjectId idOf(byte[] first, String objectName) {
    byte[] raw = Arrays.copyOf(first, 32);
    System.arraycopy(mac(first), 0, raw, 16, 16);
    return DurableObjectId.of(HEX.formatHex(raw), objectName);
  }

  /** The id of the object with that name, the same id workerd computes. */
  public DurableObjectId idFromName(String objectName) {
    return idOf(mac(objectName.getBytes(StandardCharsets.UTF_8)), objectName);
  }

  /** The id of a new object: 16 random bytes and their check. */
  public DurableObjectId newUniqueId() {
    byte[] first = new byte[16];
    RANDOM.nextBytes(first);
    return idOf(first, null);
  }

  /**
   * Parses an id's hex form (from {@link DurableObjectId#toString()}) and checks that it belongs to
   * this namespace.
   *
   * @throws InvalidRequestException for another text or another namespace's id
   */
  public DurableObjectId idFromString(String hexId) {
    String text = hexId == null ? "" : hexId.toLowerCase(Locale.ROOT);
    byte[] raw;
    try {
      raw = text.length() == 64 ? HEX.parseHex(text) : new byte[0];
    } catch (IllegalArgumentException e) {
      raw = new byte[0];
    }
    if (raw.length != 32) {
      throw Errors.invalid(name, "an object id is 64 hex digits");
    }
    if (!MessageDigest.isEqual(
        Arrays.copyOfRange(raw, 16, 32), mac(Arrays.copyOfRange(raw, 0, 16)))) {
      throw Errors.invalid(name, "the id does not belong to this namespace");
    }
    return DurableObjectId.of(text, null);
  }

  // --- stubs -----------------------------------------------------------------------------------

  /** The stub of the object with that id. It makes no call. */
  public DurableObjectStub get(DurableObjectId id) {
    return new DurableObjectStub(this, java.util.Objects.requireNonNull(id, "id"));
  }

  /** The stub of the object with that name: {@code get(idFromName(name))}. */
  public DurableObjectStub getByName(String objectName) {
    return get(idFromName(objectName));
  }

  /**
   * The proxy's URL of an object, {@code /v1/objects/{binding}/{id}}: the root of its fetch and RPC
   * routes and of a class host's WebSocket callbacks (opngw ADR-0121 §7).
   */
  public String endpoint(DurableObjectId id) {
    return env.baseUrl(name, config.url()) + "/v1/objects/" + Transport.segment(name) + "/" + id;
  }

  /**
   * The headers of a call to an object: its name ({@code x-opngw-object-name}, percent-encoded) and
   * the current event's chain ({@code x-opngw-object-chain}).
   */
  public Map<String, String> headers(DurableObjectId id) {
    Map<String, String> out = new LinkedHashMap<>();
    if (id.name() != null) {
      out.put(NAME_HEADER, encodeObjectName(id.name()));
    }
    String chain = CHAIN.get();
    if (chain != null && !chain.isEmpty()) {
      out.put(CHAIN_HEADER, chain);
    }
    return out;
  }

  /**
   * A class host's call to the proxy about one of its own objects (opngw ADR-0121 §7: its
   * WebSockets and auto-response): {@code method} on {@link #endpoint(DurableObjectId)} followed by
   * {@code rest}. {@code com.opngw:sdk-objects} makes these calls; applications use the stubs.
   *
   * @param id the object
   * @param method the HTTP method
   * @param rest the path after the object's endpoint, with its query ({@code /websockets?tag=a})
   * @param body the body, {@code null} for none
   * @param contentType the body's type, {@code null} for none
   * @return the answer's body
   * @throws OpngwException with the proxy's error unless it answers {@code 2xx}
   */
  public byte[] callback(
      DurableObjectId id, String method, String rest, byte[] body, String contentType) {
    Call call = new Call(method, endpoint(id) + rest).binding(name);
    if (contentType != null) {
      call.header("content-type", contentType);
    }
    if (body != null) {
      call.body(body);
    }
    try (Response response = env.transport().sendOk(call)) {
      return response.readAll();
    }
  }

  Env env() {
    return env;
  }

  @Override
  public String toString() {
    return "DurableObjectNamespace(" + name + ")";
  }

  // --- the object chain ------------------------------------------------------------------------

  /**
   * The chain of the object event the current thread runs in ({@code x-opngw-object-chain}, opngw
   * ADR-0121 §3), {@code null} outside one. Class hosts set it; stubs send it.
   */
  public static String objectChain() {
    return CHAIN.get();
  }

  /**
   * Runs {@code body} with {@code chain} as the current thread's object chain, then restores the
   * previous one.
   *
   * @throws Exception what {@code body} throws
   */
  public static <T> T withObjectChain(String chain, Callable<T> body) throws Exception {
    String previous = CHAIN.get();
    CHAIN.set(chain);
    try {
      return body.call();
    } finally {
      if (previous == null) {
        CHAIN.remove();
      } else {
        CHAIN.set(previous);
      }
    }
  }

  /** Percent-encodes every UTF-8 byte outside RFC 3986's unreserved characters. */
  public static String encodeObjectName(String objectName) {
    return Transport.segment(objectName);
  }
}
