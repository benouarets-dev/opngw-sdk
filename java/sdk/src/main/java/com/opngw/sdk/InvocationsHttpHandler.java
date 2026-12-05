package com.opngw.sdk;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link Invocations} in front of an application on the JDK's HTTP server ({@code
 * com.sun.net.httpserver}, module {@code jdk.httpserver}): it answers opngw's invocations and the
 * object protocol of a class host, and passes every other request to {@code next} (404 without
 * one).
 *
 * <pre>{@code
 * HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
 * server.createContext("/", new InvocationsHttpHandler(invocations, app));
 * server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
 * server.start();
 * }</pre>
 */
public final class InvocationsHttpHandler implements HttpHandler {
  private final Invocations invocations;
  private final HttpHandler next;

  /**
   * A handler.
   *
   * @param invocations what answers the invocations
   * @param next the application, {@code null} to answer every other request 404
   */
  public InvocationsHttpHandler(Invocations invocations, HttpHandler next) {
    this.invocations = Objects.requireNonNull(invocations, "invocations");
    this.next = next;
  }

  @Override
  public void handle(HttpExchange exchange) throws IOException {
    URI uri = exchange.getRequestURI();
    String path = uri.getRawPath() == null ? "" : uri.getRawPath();
    String target = uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    String method = exchange.getRequestMethod();
    Map<String, List<String>> headers = exchange.getRequestHeaders();
    byte[] body;
    if (invocations.isObjectCall(path, headers)) {
      body = read(exchange, -1);
    } else if (Invocations.isInvocation(method, path)) {
      body = read(exchange, Invocations.MAX_INVOCATION_BODY + 1);
    } else if (next != null) {
      next.handle(exchange);
      return;
    } else {
      respond(
          exchange,
          new InvocationResponse(
              404,
              Map.of("content-type", List.of("text/plain")),
              "not found".getBytes(StandardCharsets.UTF_8)));
      return;
    }
    respond(exchange, invocations.handle(method, target, headers, body));
  }

  private static byte[] read(HttpExchange exchange, int limit) throws IOException {
    try (InputStream in = exchange.getRequestBody()) {
      return limit < 0 ? in.readAllBytes() : in.readNBytes(limit);
    }
  }

  private static void respond(HttpExchange exchange, InvocationResponse answer) throws IOException {
    try (exchange) {
      answer.headers().forEach((k, v) -> exchange.getResponseHeaders().put(k, v));
      byte[] data = answer.body();
      boolean empty = data.length == 0 || answer.status() == 204 || answer.status() == 304;
      exchange.sendResponseHeaders(answer.status(), empty ? -1 : data.length);
      if (!empty) {
        try (OutputStream out = exchange.getResponseBody()) {
          out.write(data);
        }
      }
    }
  }
}
