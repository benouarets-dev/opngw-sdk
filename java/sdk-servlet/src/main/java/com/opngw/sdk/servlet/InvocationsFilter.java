package com.opngw.sdk.servlet;

import com.opngw.sdk.InvocationResponse;
import com.opngw.sdk.Invocations;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A Jakarta Servlet filter that answers opngw's invocations ({@link Invocations}: cron fires, queue
 * batches, received mail, workflow calls and a class host's object protocol) and passes every other
 * request on along the chain.
 *
 * <pre>{@code
 * Invocations invocations = Invocations.builder().scheduled(c -> cleanUp()).build();
 * // Servlet 3+: in a ServletContainerInitializer or ServletContextListener
 * context.addFilter("opngw", new InvocationsFilter(invocations)).addMappingForUrlPatterns(null, false, "/*");
 * // Spring Boot: @Bean FilterRegistrationBean<InvocationsFilter> opngw() { … }
 * }</pre>
 *
 * <p>The paths are matched within the application's context path ({@code /.opngw/v1/…}); opngw
 * calls the component's root, so deploy the application at the root context or map the filter
 * there.
 */
public class InvocationsFilter implements Filter {
  private final Invocations invocations;

  /**
   * A filter.
   *
   * @param invocations what answers the invocations
   */
  public InvocationsFilter(Invocations invocations) {
    this.invocations = Objects.requireNonNull(invocations, "invocations");
  }

  /** What answers the invocations. */
  public Invocations invocations() {
    return invocations;
  }

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    if (!(request instanceof HttpServletRequest http)
        || !(response instanceof HttpServletResponse out)) {
      chain.doFilter(request, response);
      return;
    }
    String path = path(http);
    String target = http.getQueryString() == null ? path : path + "?" + http.getQueryString();
    Map<String, List<String>> headers = headers(http);
    byte[] body;
    if (invocations.isObjectCall(path, headers)) {
      try (InputStream in = http.getInputStream()) {
        body = in.readAllBytes();
      }
    } else if (Invocations.isInvocation(http.getMethod(), path)) {
      try (InputStream in = http.getInputStream()) {
        body = in.readNBytes(Invocations.MAX_INVOCATION_BODY + 1);
      }
    } else {
      chain.doFilter(request, response);
      return;
    }
    InvocationResponse answer = invocations.handle(http.getMethod(), target, headers, body);
    if (answer == null) {
      chain.doFilter(request, response);
      return;
    }
    out.setStatus(answer.status());
    answer.headers().forEach((k, values) -> values.forEach(v -> out.addHeader(k, v)));
    byte[] data = answer.body();
    out.setContentLength(data.length);
    try (OutputStream stream = out.getOutputStream()) {
      stream.write(data);
    }
  }

  /** The request's path within the application (undecoded), without the context path. */
  private static String path(HttpServletRequest request) {
    String uri = request.getRequestURI() == null ? "" : request.getRequestURI();
    String context = request.getContextPath();
    if (context != null && !context.isEmpty() && uri.startsWith(context)) {
      uri = uri.substring(context.length());
    }
    return uri.isEmpty() ? "/" : uri;
  }

  private static Map<String, List<String>> headers(HttpServletRequest request) {
    Map<String, List<String>> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    if (request.getHeaderNames() == null) {
      return out;
    }
    for (String name : Collections.list(request.getHeaderNames())) {
      List<String> values = new ArrayList<>();
      if (request.getHeaders(name) != null) {
        values.addAll(Collections.list(request.getHeaders(name)));
      }
      out.computeIfAbsent(name, k -> new ArrayList<>()).addAll(values);
    }
    return out;
  }
}
