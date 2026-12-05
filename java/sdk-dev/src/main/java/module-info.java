/**
 * The opngw dev runtime for Java ({@link com.opngw.sdk.dev.DevRuntime}): a local opngw behind a
 * bindings RPC server, and what serves the SDK's {@code file} and {@code memory} bindings.
 */
module com.opngw.sdk.dev {
  requires transitive com.opngw.sdk;
  requires java.sql;
  requires jdk.httpserver;
  requires org.xerial.sqlitejdbc;

  exports com.opngw.sdk.dev;

  provides com.opngw.sdk.LocalTargets with
      com.opngw.sdk.dev.internal.LocalTargetsProvider;
}
