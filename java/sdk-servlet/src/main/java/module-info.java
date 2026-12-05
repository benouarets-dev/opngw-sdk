/**
 * opngw's invocations as a Jakarta Servlet filter ({@link
 * com.opngw.sdk.servlet.InvocationsFilter}), for applications in a servlet container (Tomcat,
 * Jetty, Undertow, Spring Boot, …).
 */
module com.opngw.sdk.servlet {
  requires transitive com.opngw.sdk;
  requires transitive jakarta.servlet;

  exports com.opngw.sdk.servlet;
}
