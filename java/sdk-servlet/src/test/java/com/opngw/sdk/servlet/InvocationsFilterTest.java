package com.opngw.sdk.servlet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.opngw.sdk.Invocations;
import com.opngw.sdk.json.Json;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The servlet filter on requests and responses made of dynamic proxies (no container needed). */
class InvocationsFilterTest {
  static final String WORKFLOW_CALL =
      "{\"version\": 1, \"workflow\": \"checkout\", \"instance\": {\"id\": \"i1\", \"params\": 2,"
          + " \"created_at\": \"2026-12-04T09:00:00Z\"}, \"steps\": {}}";

  /** What the filter wrote. */
  static final class Written {
    final AtomicInteger status = new AtomicInteger(200);
    final Map<String, List<String>> headers = new LinkedHashMap<>();
    final ByteArrayOutputStream body = new ByteArrayOutputStream();

    String text() {
      return body.toString(StandardCharsets.UTF_8);
    }
  }

  static HttpServletRequest request(
      String method,
      String context,
      String uri,
      String query,
      Map<String, String> headers,
      String body) {
    ByteArrayInputStream in = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
    ServletInputStream stream =
        new ServletInputStream() {
          @Override
          public boolean isFinished() {
            return in.available() == 0;
          }

          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setReadListener(ReadListener listener) {}

          @Override
          public int read() {
            return in.read();
          }
        };
    return (HttpServletRequest)
        Proxy.newProxyInstance(
            InvocationsFilterTest.class.getClassLoader(),
            new Class<?>[] {HttpServletRequest.class},
            (proxy, m, args) ->
                switch (m.getName()) {
                  case "getMethod" -> method;
                  case "getContextPath" -> context;
                  case "getRequestURI" -> uri;
                  case "getQueryString" -> query;
                  case "getHeaderNames" -> Collections.enumeration(headers.keySet());
                  case "getHeaders" -> {
                    String v = headers.get((String) args[0]);
                    yield Collections.enumeration(v == null ? List.<String>of() : List.of(v));
                  }
                  case "getInputStream" -> stream;
                  case "toString" -> "request";
                  case "hashCode" -> 1;
                  case "equals" -> proxy == args[0];
                  default -> throw new UnsupportedOperationException(m.getName());
                });
  }

  static HttpServletResponse response(Written out) {
    ServletOutputStream stream =
        new ServletOutputStream() {
          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setWriteListener(WriteListener listener) {}

          @Override
          public void write(int b) {
            out.body.write(b);
          }
        };
    return (HttpServletResponse)
        Proxy.newProxyInstance(
            InvocationsFilterTest.class.getClassLoader(),
            new Class<?>[] {HttpServletResponse.class},
            (proxy, m, args) -> {
              switch (m.getName()) {
                case "setStatus" -> out.status.set((Integer) args[0]);
                case "addHeader" ->
                    out.headers
                        .computeIfAbsent((String) args[0], k -> new ArrayList<>())
                        .add((String) args[1]);
                case "setContentLength" -> {}
                case "getOutputStream" -> {
                  return stream;
                }
                case "toString" -> {
                  return "response";
                }
                case "hashCode" -> {
                  return 2;
                }
                case "equals" -> {
                  return proxy == args[0];
                }
                default -> throw new UnsupportedOperationException(m.getName());
              }
              return null;
            });
  }

  @Test
  void answersInvocationsAndPassesTheRest() throws Exception {
    Invocations invocations =
        Invocations.builder()
            .workflow((event, step) -> step.run("triple", () -> event.payloadAs(Long.class) * 3))
            .objectHost(
                (method, target, headers, body) ->
                    com.opngw.sdk.InvocationResponse.json(
                        200,
                        Json.from(
                            Map.of(
                                "target",
                                target,
                                "body",
                                new String(body, StandardCharsets.UTF_8)))))
            .token("s3cret")
            .build();
    InvocationsFilter filter = new InvocationsFilter(invocations);
    AtomicBoolean passed = new AtomicBoolean();
    FilterChain chain = (req, res) -> passed.set(true);

    Written out = new Written();
    filter.doFilter(
        request(
            "POST",
            "/shop",
            "/shop" + Invocations.WORKFLOW_PATH,
            null,
            Map.of("Authorization", "Bearer s3cret"),
            WORKFLOW_CALL),
        response(out),
        chain);
    assertFalse(passed.get());
    assertEquals(200, out.status.get());
    assertEquals(List.of("application/json"), out.headers.get("content-type"));
    assertEquals(
        Json.parse("{\"kind\": \"complete\", \"output\": 6}"), Json.parse(out.text()).get("next"));

    out = new Written();
    filter.doFilter(
        request("POST", "", Invocations.WORKFLOW_PATH, null, Map.of(), WORKFLOW_CALL),
        response(out),
        chain);
    assertEquals(401, out.status.get());

    out = new Written();
    filter.doFilter(
        request(
            "PUT",
            "",
            "/.opngw/v1/objects/Counter/x/fetch",
            "a=1",
            Map.of("authorization", "Bearer s3cret"),
            "hi"),
        response(out),
        chain);
    assertEquals(
        Json.parse("{\"target\": \"/.opngw/v1/objects/Counter/x/fetch?a=1\", \"body\": \"hi\"}"),
        Json.parse(out.text()));
    assertFalse(passed.get());

    filter.doFilter(request("GET", "", "/", null, Map.of(), ""), response(new Written()), chain);
    assertTrue(passed.get());
    passed.set(false);
    filter.doFilter(
        request(
            "GET",
            "",
            "/.opngw/v1/objects/Counter/x/fetch",
            null,
            Map.of("authorization", "Bearer wrong"),
            ""),
        response(new Written()),
        chain);
    assertTrue(passed.get());
    assertEquals(invocations, filter.invocations());
  }
}
