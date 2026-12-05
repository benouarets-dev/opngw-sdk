/**
 * Durable Object classes in Java, run in a class host (opngw ADR-0121): {@link
 * com.opngw.sdk.objects.ObjectHost} serves the object protocol where the application answers
 * invocations; classes extend {@link com.opngw.sdk.objects.DurableObject}. Storage is SQLite in
 * workerd's layout (org.xerial:sqlite-jdbc).
 */
module com.opngw.sdk.objects {
  requires transitive com.opngw.sdk;
  requires java.sql;
  requires org.xerial.sqlitejdbc;

  exports com.opngw.sdk.objects;
}
