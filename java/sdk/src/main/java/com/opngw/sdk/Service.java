package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A service binding (kind {@code service}), like a Workers service binding (opngw ADR-0087): an
 * HTTP request to another application's component of the same tenant, without a public route. It
 * goes through the bindings proxy ({@code ANY /v1/service/{name}/{path}}) to a ready instance of
 * the target, which sees {@code host: <component>} and {@code x-opngw-caller: <application
 * id>/<environment>}.
 *
 * <pre>{@code
 * Service payments = env.service("payments");
 * HttpRequest request = HttpRequest.newBuilder(URI.create("http://payments/charges"))
 *     .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":7}"))
 *     .header("content-type", "application/json")
 *     .build();
 * try (ServiceResponse res = payments.fetch(request)) {
 *   int status = res.status();
 *   JsonValue body = res.json();
 * }
 * }</pre>
 *
 * <p>Only the path and query of a URL count ({@code http://payments/charges} is the usual form; a
 * bare {@code /charges} works too). Redirects are not followed. The target's answers, error
 * statuses included, come back as they are; failures of the binding itself throw {@link
 * BindingNotFoundException}, {@link WrongKindException}, or {@link UnavailableException} when no
 * instance of the target became ready within 30 seconds or the proxy was not reached. A binding
 * with a {@code target} ({@link BindingConfig#target()}) sends to that server directly. Safe for
 * concurrent use.
 */
public final class Service {
  /** Codes only the proxy answers on a service call; every other answer is the target's. */
  private static final Set<String> FAILURES =
      Set.of(
          "binding_not_found", "wrong_kind", "unknown_call", "invalid", "unavailable", "timeout");

  private final Env env;
  private final String name;
  private final BindingConfig config;
  private final String target;

  Service(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
    String t = config.target();
    if (t != null && !t.isEmpty()) {
      URI uri;
      try {
        uri = URI.create(t);
      } catch (IllegalArgumentException e) {
        uri = null;
      }
      String scheme = uri == null || uri.getScheme() == null ? "" : uri.getScheme();
      if (!(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
          || uri.getRawAuthority() == null) {
        throw Errors.configuration(
            name, "invalid", "the service binding's target is not an absolute URL");
      }
      while (t.endsWith("/")) {
        t = t.substring(0, t.length() - 1);
      }
      this.target = t;
    } else {
      this.target = null;
    }
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /** Sends a {@code GET} for {@code url} to the bound component. */
  public ServiceResponse fetch(String url) {
    return fetch("GET", url, null, Map.of());
  }

  /**
   * Sends {@code request} (its method, path and query, headers and body) to the bound component and
   * returns its answer.
   */
  public ServiceResponse fetch(HttpRequest request) {
    URI uri = request.uri();
    String path = uri.getRawPath();
    String query = uri.getRawQuery();
    String rest = (path == null ? "" : path) + (query == null ? "" : "?" + query);
    RequestBody body = request.bodyPublisher().map(RequestBody::of).orElse(null);
    return send(request.method(), rest, body, request.headers().map(), request.expectContinue());
  }

  /**
   * Sends a request to the bound component and returns its answer.
   *
   * @param method the method ({@code GET}, {@code POST}, ...)
   * @param url the URL whose path and query count
   * @param body the body; {@code null} for none
   * @param headers the headers (the client sets {@code host}, {@code content-length} and other
   *     hop-by-hop headers itself)
   */
  public ServiceResponse fetch(
      String method, String url, RequestBody body, Map<String, List<String>> headers) {
    String rest;
    try {
      URI uri = URI.create(url);
      rest =
          (uri.getRawPath() == null ? "" : uri.getRawPath())
              + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    } catch (IllegalArgumentException e) {
      throw Errors.invalid(name, "not a URL: " + url);
    }
    return send(method, rest, body, headers, false);
  }

  private ServiceResponse send(
      String method,
      String pathAndQuery,
      RequestBody body,
      Map<String, List<String>> headers,
      boolean expectContinue) {
    String rest = pathAndQuery.startsWith("/") ? pathAndQuery : "/" + pathAndQuery;
    String url =
        target != null
            ? target + rest
            : env.baseUrl(name, config.url()) + "/v1/service/" + Transport.segment(name) + rest;
    Call call = new Call(method.toUpperCase(Locale.ROOT), url).binding(name);
    for (Map.Entry<String, List<String>> h : headers.entrySet()) {
      if (RESTRICTED.contains(h.getKey().toLowerCase(Locale.ROOT))) {
        continue;
      }
      for (String value : h.getValue()) {
        call.addHeader(h.getKey(), value);
      }
    }
    if (body != null) {
      call.body(body.publisher());
    }
    if (expectContinue) {
      call.expectContinue();
    }
    Response response = env.transport().send(call);
    String code = response.header(Transport.ERROR_HEADER);
    if (target == null && code != null && FAILURES.contains(code)) {
      throw Transport.error(response, call);
    }
    return new ServiceResponse(
        response.status(),
        HttpHeaders.of(response.headers().map(), (k, v) -> true),
        response.body(),
        name);
  }

  /** Headers the JDK's client sets itself and refuses from callers. */
  private static final Set<String> RESTRICTED =
      Set.of("connection", "content-length", "expect", "host", "upgrade");

  @Override
  public String toString() {
    return "Service(" + name + ")";
  }
}
