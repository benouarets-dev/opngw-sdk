package com.opngw.sdk;

/**
 * One component of the environment's private network (opngw ADR-0162 §1), as the runner names it in
 * {@code OPNGW_COMPONENTS}; see {@link Components}. The names resolve only inside that network,
 * never from a browser.
 *
 * @param host host name inside the private network, e.g. {@code api}
 * @param port port the component listens on
 * @param protocol {@code http}, {@code http2}, {@code grpc} or {@code tcp}
 * @param url base URL ({@code http://api:8080}, {@code https://api:8080} with TLS); {@code null}
 *     for {@code tcp}
 * @param tls whether the component serves mTLS ({@code components.<c>.mtls}, opngw ADR-0162 §3):
 *     call it with {@link CallerIdentity#httpClient(String)} or {@link
 *     CallerIdentity#clientContext(String)}
 */
public record Component(String host, int port, String protocol, String url, boolean tls) {
  /**
   * A component without TLS.
   *
   * @param host host name inside the private network
   * @param port port the component listens on
   * @param protocol {@code http}, {@code http2}, {@code grpc} or {@code tcp}
   * @param url base URL; {@code null} for {@code tcp}
   */
  public Component(String host, int port, String protocol, String url) {
    this(host, port, protocol, url, false);
  }

  /**
   * {@code host:port}, e.g. the target of a gRPC channel.
   *
   * @return the address
   */
  public String address() {
    return host + ":" + port;
  }
}
