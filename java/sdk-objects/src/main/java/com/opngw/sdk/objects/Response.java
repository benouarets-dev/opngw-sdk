package com.opngw.sdk.objects;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The answer of a fetch event; after an accepted WebSocket it is ignored.
 *
 * @param status the HTTP status
 * @param headers the header fields
 * @param body the body
 */
public record Response(int status, Map<String, List<String>> headers, byte[] body) {
  /** Copies the headers and the body. */
  public Response {
    Map<String, List<String>> copy = new LinkedHashMap<>();
    if (headers != null) {
      headers.forEach((k, v) -> copy.put(k, List.copyOf(v)));
    }
    headers = Collections.unmodifiableMap(copy);
    body = body == null ? new byte[0] : body.clone();
  }

  /** {@code 200} without a body. */
  public static Response empty() {
    return new Response(200, Map.of(), null);
  }

  /** {@code 200} with text ({@code text/plain; charset=utf-8}). */
  public static Response text(String text) {
    return text(text, 200);
  }

  /** {@code status} with text ({@code text/plain; charset=utf-8}). */
  public static Response text(String text, int status) {
    return new Response(
        status,
        Map.of("content-type", List.of("text/plain; charset=utf-8")),
        text.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * {@code 200} with JSON: a {@link JsonValue} or a Java value ({@link Json#from(Object)}).
   *
   * @throws com.opngw.sdk.json.JsonException for a value without a JSON form
   */
  public static Response json(Object value) {
    return json(value, 200);
  }

  /**
   * {@code status} with JSON: a {@link JsonValue} or a Java value ({@link Json#from(Object)}).
   *
   * @throws com.opngw.sdk.json.JsonException for a value without a JSON form
   */
  public static Response json(Object value, int status) {
    JsonValue tree = value instanceof JsonValue v ? v : Json.from(value);
    return new Response(
        status, Map.of("content-type", List.of("application/json")), Json.writeBytes(tree));
  }

  /** The body (a copy). */
  @Override
  public byte[] body() {
    return body.clone();
  }

  /** The body as UTF-8 text. */
  public String text() {
    return new String(body, StandardCharsets.UTF_8);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Response r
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
    return "Response(" + status + ", " + body.length + " bytes)";
  }
}
