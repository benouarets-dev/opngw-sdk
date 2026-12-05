package com.opngw.sdk;

import com.opngw.sdk.internal.Response;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;

/**
 * The target's answer to {@link Service#fetch}, with a streamed body: read it or close it (or use
 * try-with-resources) so the connection goes back to the pool.
 */
public final class ServiceResponse implements AutoCloseable {
  private final int status;
  private final HttpHeaders headers;
  private final InputStream body;
  private final String binding;

  ServiceResponse(int status, HttpHeaders headers, InputStream body, String binding) {
    this.status = status;
    this.headers = headers;
    this.body = body;
    this.binding = binding;
  }

  /** The HTTP status. */
  public int status() {
    return status;
  }

  /** The headers (names case-insensitive). */
  public HttpHeaders headers() {
    return headers;
  }

  /** The header {@code name}'s first value, or {@code null}. */
  public String header(String name) {
    return headers.firstValue(name).orElse(null);
  }

  /** The body as it streams; reading it may throw {@link IOException}s. */
  public InputStream body() {
    return body;
  }

  /** Reads the whole body and closes it. */
  public byte[] bytes() {
    try (InputStream in = body) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw Response.readError(binding, e);
    }
  }

  /** Reads the whole body as UTF-8 text. */
  public String text() {
    return new String(bytes(), StandardCharsets.UTF_8);
  }

  /**
   * Reads the whole body as JSON.
   *
   * @throws com.opngw.sdk.json.JsonException when it is not JSON
   */
  public JsonValue json() {
    return Json.parse(bytes());
  }

  /** Reads the whole body as JSON converted to {@code type}. */
  public <T> T json(Class<T> type) {
    return Json.to(json(), type);
  }

  /** Drops the rest of the body. */
  @Override
  public void close() {
    try {
      body.close();
    } catch (IOException e) {
      // the connection is dropped
    }
  }

  @Override
  public String toString() {
    return "ServiceResponse(" + status + ")";
  }
}
