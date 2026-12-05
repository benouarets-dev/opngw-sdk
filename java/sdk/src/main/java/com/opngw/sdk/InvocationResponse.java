package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * An answer to an invocation ({@link Invocations#handle(String, String, Map, byte[])}).
 *
 * @param status the HTTP status
 * @param headers the header fields (for invocations {@code content-type: application/json})
 * @param body the body
 */
public record InvocationResponse(int status, Map<String, List<String>> headers, byte[] body) {
  /** Copies the headers and the body. */
  public InvocationResponse {
    Map<String, List<String>> copy = new LinkedHashMap<>();
    if (headers != null) {
      headers.forEach((k, v) -> copy.put(k, List.copyOf(v)));
    }
    headers = java.util.Collections.unmodifiableMap(copy);
    body = body == null ? new byte[0] : body.clone();
  }

  /** A JSON answer. */
  public static InvocationResponse json(int status, JsonValue body) {
    return new InvocationResponse(
        status, Map.of("content-type", List.of("application/json")), Json.writeBytes(body));
  }

  /** The body (a copy). */
  @Override
  public byte[] body() {
    return body.clone();
  }

  /** The first value of a header field (case-insensitive), {@code null} without. */
  public String header(String name) {
    for (Map.Entry<String, List<String>> h : headers.entrySet()) {
      if (h.getKey().equalsIgnoreCase(name) && !h.getValue().isEmpty()) {
        return h.getValue().get(0);
      }
    }
    return null;
  }

  /**
   * The body as JSON.
   *
   * @throws com.opngw.sdk.json.JsonException when it is not JSON
   */
  public JsonValue json() {
    return Json.parse(body);
  }

  /** The body as UTF-8 text. */
  public String text() {
    return new String(body, StandardCharsets.UTF_8);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof InvocationResponse r
        && status == r.status
        && headers.equals(r.headers)
        && Arrays.equals(body, r.body);
  }

  @Override
  public int hashCode() {
    return Objects.hash(status, headers, Arrays.hashCode(body));
  }

  @Override
  public String toString() {
    return "InvocationResponse[status=" + status + ", body=" + text() + "]";
  }
}
