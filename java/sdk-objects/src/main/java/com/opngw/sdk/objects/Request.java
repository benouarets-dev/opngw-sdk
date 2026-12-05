package com.opngw.sdk.objects;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The request of a fetch event (opngw ADR-0121 §4): the caller's method, URL, headers (its {@code
 * authorization} included, none of opngw's {@code x-opngw-*}) and body.
 */
public final class Request {
  private final String method;
  private final String url;
  private final HttpHeaders headers;
  private final byte[] body;
  private final String webSocketId;
  private WebSocket accepted;

  /**
   * A request (for tests; the host builds the requests of fetch events).
   *
   * @param method the method
   * @param url the caller's URL
   * @param headers the header fields
   * @param body the body, {@code null} for none
   */
  public Request(String method, String url, Map<String, List<String>> headers, byte[] body) {
    this(method, url, headers, body, null);
  }

  Request(
      String method,
      String url,
      Map<String, List<String>> headers,
      byte[] body,
      String webSocketId) {
    this.method = method;
    this.url = url;
    this.headers = HttpHeaders.of(headers == null ? Map.of() : headers, (k, v) -> true);
    this.body = body == null ? new byte[0] : body.clone();
    this.webSocketId = webSocketId;
  }

  /** The method ({@code GET}, {@code POST}, …). */
  public String method() {
    return method;
  }

  /** The URL the caller used. */
  public String url() {
    return url;
  }

  /** The header fields (names compared without case). */
  public HttpHeaders headers() {
    return headers;
  }

  /** The first value of a header field, {@code null} without. */
  public String header(String name) {
    return headers.firstValue(name).orElse(null);
  }

  /** The body (a copy). */
  public byte[] body() {
    return body.clone();
  }

  /** The body as UTF-8 text. */
  public String text() {
    return new String(body, StandardCharsets.UTF_8);
  }

  /**
   * The body as JSON.
   *
   * @throws com.opngw.sdk.json.JsonException when it is not JSON
   */
  public JsonValue json() {
    return Json.parse(body);
  }

  String webSocketId() {
    return webSocketId;
  }

  WebSocket accepted() {
    return accepted;
  }

  void accept(WebSocket ws) {
    accepted = ws;
  }

  @Override
  public String toString() {
    return "Request(" + method + " " + url + ")";
  }
}
