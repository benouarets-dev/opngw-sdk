package com.opngw.sdk.objects;

import com.opngw.sdk.Env;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * A scripted stand-in for the bindings proxy: tests register answers per method and path prefix and
 * read back the requests the SDK sent (like python/tests/conftest.py).
 */
final class FakeProxy implements AutoCloseable {
  /** A request the SDK sent. */
  record Request(String method, String path, Map<String, String> headers, byte[] body) {
    JsonValue json() {
      return Json.parse(body);
    }

    String header(String name) {
      return headers.get(name.toLowerCase(Locale.ROOT));
    }

    String text() {
      return new String(body, StandardCharsets.UTF_8);
    }

    boolean chunked() {
      String te = header("transfer-encoding");
      return te != null && te.toLowerCase(Locale.ROOT).contains("chunked");
    }
  }

  /** An answer: a status, a body (bytes, text or a JSON tree) and headers. */
  record Answer(int status, Object body, Map<String, String> headers) {
    static Answer json(JsonValue body) {
      return new Answer(200, body, Map.of());
    }

    static Answer json(String body) {
      return new Answer(200, Json.parse(body), Map.of());
    }

    static Answer status(int status, Map<String, String> headers) {
      return new Answer(status, new byte[0], headers);
    }
  }

  private record Route(String method, String path, Function<Request, Answer> responder) {}

  final List<Request> requests = new CopyOnWriteArrayList<>();
  private final List<Route> routes = Collections.synchronizedList(new ArrayList<>());
  private final HttpServer server;
  final String url;

  FakeProxy() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  /** An error answer with the JSON envelope and the header. */
  static Answer error(int status, String code, String message) {
    JsonObject body =
        JsonObject.builder()
            .put(
                "error",
                JsonObject.builder()
                    .put("code", code)
                    .put("message", message.isEmpty() ? code : message)
                    .build())
            .build();
    return new Answer(status, body, Map.of("x-opngw-error", code));
  }

  static Answer error(int status, String code) {
    return error(status, code, "");
  }

  /** Answers requests whose path (with query) starts with {@code path}; the latest wins. */
  void on(String method, String path, Function<Request, Answer> responder) {
    routes.add(0, new Route(method, path, responder));
  }

  void on(String method, String path, Answer answer) {
    on(method, path, r -> answer);
  }

  Request last() {
    return requests.get(requests.size() - 1);
  }

  /** An environment with these bindings (as OPNGW_BINDINGS JSON) on this proxy. */
  Env env(String bindingsJson) {
    return Env.builder()
        .environment(Map.of("OPNGW_BINDINGS_URL", url, "OPNGW_BINDINGS", bindingsJson))
        .build();
  }

  private void handle(HttpExchange ex) throws IOException {
    try (ex) {
      byte[] body;
      try (InputStream in = ex.getRequestBody()) {
        body = in.readAllBytes();
      }
      Map<String, String> headers = new TreeMap<>();
      ex.getRequestHeaders()
          .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(", ", v)));
      String path = ex.getRequestURI().getRawPath();
      if (ex.getRequestURI().getRawQuery() != null) {
        path += "?" + ex.getRequestURI().getRawQuery();
      }
      Request request = new Request(ex.getRequestMethod(), path, headers, body);
      requests.add(request);
      Answer answer = answer(request);
      byte[] data =
          switch (answer.body()) {
            case byte[] b -> b;
            case String s -> s.getBytes(StandardCharsets.UTF_8);
            case JsonValue v -> Json.writeBytes(v);
            default -> throw new IllegalStateException("answer body " + answer.body());
          };
      answer.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
      if (answer.body() instanceof JsonValue) {
        ex.getResponseHeaders().putIfAbsent("content-type", List.of("application/json"));
      }
      boolean noBody =
          ex.getRequestMethod().equals("HEAD")
              || answer.status() == 204
              || answer.status() == 304
              || data.length == 0;
      ex.sendResponseHeaders(answer.status(), noBody ? -1 : data.length);
      if (!noBody) {
        try (OutputStream out = ex.getResponseBody()) {
          out.write(data);
        }
      }
    }
  }

  private Answer answer(Request request) {
    List<Route> snapshot;
    synchronized (routes) {
      snapshot = new ArrayList<>(routes);
    }
    for (Route r : snapshot) {
      if ((r.method().equals(request.method()) || r.method().equals("*"))
          && request.path().startsWith(r.path())) {
        return r.responder().apply(request);
      }
    }
    return error(404, "unknown_call");
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
