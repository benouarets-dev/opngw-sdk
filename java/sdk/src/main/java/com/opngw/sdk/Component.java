package com.opngw.sdk;

/**
 * One component of the environment's private network (opngw ADR-0162 §1), as the runner names it in
 * {@code OPNGW_COMPONENTS}; see {@link Components}. The names resolve only inside that network,
 * never from a browser.
 *
 * @param host host name inside the private network, e.g. {@code api}
 * @param port port the component listens on
 * @param protocol {@code http}, {@code http2}, {@code grpc} or {@code tcp}
 * @param url base URL ({@code http://api:8080}); {@code null} for {@code tcp}
 */
public record Component(String host, int port, String protocol, String url) {
  /**
   * {@code host:port}, e.g. the target of a gRPC channel.
   *
   * @return the address
   */
  public String address() {
    return host + ":" + port;
  }
}
