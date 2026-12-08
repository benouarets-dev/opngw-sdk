package com.opngw.sdk;

/**
 * A component that called with a verified caller token, named by its SPIFFE ID; see {@link
 * CallerIdentity}. Over mTLS ({@link CallerIdentity#peerCaller(javax.net.ssl.SSLSession)}) it may
 * also be one of the tenant's gateways: then {@link #isGateway()} holds, {@code id} is {@code
 * spiffe://opngw/gateway/<node>} or {@code spiffe://opngw/edge/<node>} and the other fields are
 * empty.
 *
 * @param id {@code spiffe://opngw/component/<application>/<environment>/<component>}
 * @param application the application's id
 * @param environment the environment's name
 * @param component the component's name
 */
public record Caller(String id, String application, String environment, String component) {
  static final String GATEWAY_PREFIX = "spiffe://opngw/gateway/";
  static final String EDGE_PREFIX = "spiffe://opngw/edge/";

  /**
   * Whether the caller is one of the tenant's gateways (a certificate of the tenant mTLS CA).
   *
   * @return {@code true} for a gateway or edge node
   */
  public boolean isGateway() {
    return id.startsWith(GATEWAY_PREFIX) || id.startsWith(EDGE_PREFIX);
  }
}
