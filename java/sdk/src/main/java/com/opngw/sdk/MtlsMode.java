package com.opngw.sdk;

/**
 * The value of {@code OPNGW_MTLS} (opngw ADR-0162 §3): whether this component's server asks for or
 * requires a client certificate; see {@link CallerIdentity#mtlsMode()}.
 */
public enum MtlsMode {
  /** Asks for a client certificate and accepts a handshake without one. */
  OPTIONAL,
  /** Refuses a handshake without a client certificate. */
  REQUIRED
}
