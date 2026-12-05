/**
 * The opngw SDK for Java (opngw ADR-0132): an application's bindings through opngw's bindings proxy
 * ({@link com.opngw.sdk.Env}), the identity verifier and the SDK's own JSON ({@link
 * com.opngw.sdk.json.Json}).
 */
module com.opngw.sdk {
  requires transitive java.net.http;
  requires transitive java.sql;

  exports com.opngw.sdk;
  exports com.opngw.sdk.json;
}
