/**
 * The opngw SDK for Java (opngw ADR-0132): an application's bindings through opngw's bindings proxy
 * ({@link com.opngw.sdk.Env}), workflows ({@link com.opngw.sdk.Workflow}), invocations ({@link
 * com.opngw.sdk.Invocations}), Durable Object clients, the identity verifier and the SDK's own JSON
 * ({@link com.opngw.sdk.json.Json}). The JDK's HTTP server (module {@code jdk.httpserver}) is
 * needed only for {@link com.opngw.sdk.InvocationsHttpHandler}.
 */
module com.opngw.sdk {
  requires transitive java.net.http;
  requires transitive java.sql;
  requires static transitive jdk.httpserver;

  exports com.opngw.sdk;
  exports com.opngw.sdk.json;

  uses com.opngw.sdk.LocalTargets;
}
