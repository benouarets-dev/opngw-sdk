package com.opngw.sdk.internal;

import com.opngw.sdk.BindingNotFoundException;
import com.opngw.sdk.ObjectNotFoundException;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.TimeoutException;
import com.opngw.sdk.UnavailableException;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP/1.1 for the bindings RPC on the JDK's {@link HttpClient}. The proxy sits in the
 * environment's network ({@code http://opngw-bindings}): no HTTP proxy from the environment
 * applies, bodies are not decompressed (objects stored with {@code content-encoding} come back as
 * stored), redirects are not followed, and connections are pooled. Calls block; they are meant for
 * virtual threads. Safe for concurrent use.
 */
public final class Transport implements AutoCloseable {
  /** The header that carries an error's code (all a {@code HEAD} answer has). */
  public static final String ERROR_HEADER = "x-opngw-error";

  private static final int MAX_ERROR_BODY = 64 << 10;

  private final HttpClient client;
  private final boolean owned;
  private final Duration timeout;

  /**
   * A transport.
   *
   * @param client the client to send with, {@code null} for one of its own (closed with it)
   * @param timeout how long a call may wait for its answer's headers, {@code null} for no limit
   */
  public Transport(HttpClient client, Duration timeout) {
    this.owned = client == null;
    this.client = client != null ? client : defaultClient(timeout);
    this.timeout = timeout;
  }

  /** A client like the transport's own: HTTP/1.1, no proxy, no redirects. */
  public static HttpClient defaultClient(Duration connectTimeout) {
    HttpClient.Builder b =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER);
    if (connectTimeout != null) {
      b.connectTimeout(connectTimeout);
    }
    return b.build();
  }

  /** The client. */
  public HttpClient client() {
    return client;
  }

  /**
   * Sends the call and returns the answer, whatever its status.
   *
   * @throws UnavailableException when the server was not reached
   * @throws TimeoutException when the answer did not come in time
   * @throws OpngwException with code {@code canceled} when the thread was interrupted
   */
  public Response send(Call call) {
    URI uri;
    try {
      uri = URI.create(call.url());
    } catch (IllegalArgumentException e) {
      throw notHttp(call);
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null) {
      throw notHttp(call);
    }
    HttpRequest.Builder b = HttpRequest.newBuilder(uri);
    HttpRequest.BodyPublisher body = call.bodyPublisher();
    b.method(call.method(), body == null ? HttpRequest.BodyPublishers.noBody() : body);
    try {
      for (Map.Entry<String, List<String>> h : call.headers().entrySet()) {
        for (String value : h.getValue()) {
          b.header(h.getKey(), value);
        }
      }
    } catch (IllegalArgumentException e) {
      throw Errors.invalid(call.binding(), "cannot build the request: " + e.getMessage());
    }
    if (call.waitsForContinue()) {
      b.expectContinue(true);
    }
    if (timeout != null) {
      b.timeout(timeout);
    }
    HttpResponse<InputStream> r;
    try {
      r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
    } catch (HttpTimeoutException e) {
      throw new TimeoutException(
          "timeout", "the call timed out: " + e.getMessage(), 0, call.binding(), e);
    } catch (IOException e) {
      throw new UnavailableException(
          "unavailable", "the bindings proxy was not reached: " + e, 0, call.binding(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new OpngwException("canceled", "the call was interrupted", 0, call.binding(), e);
    } catch (IllegalStateException e) {
      throw new UnavailableException(
          "unavailable", "the environment is closed: " + e.getMessage(), 0, call.binding(), e);
    }
    return new Response(
        r.statusCode(), new Response.Headers(r.headers().map()), r.body(), call.binding());
  }

  /** Sends the call and fails with its error unless the status is {@code 2xx}. */
  public Response sendOk(Call call) {
    Response response = send(call);
    if (response.status() < 200 || response.status() > 299) {
      throw error(response, call);
    }
    return response;
  }

  /** Sends the call and reads its JSON answer; fails with its error unless the status is 200. */
  public JsonValue sendJson(Call call) {
    Response response = send(call);
    if (response.status() != 200) {
      throw error(response, call);
    }
    return json(response, call.binding());
  }

  /** Turns an answer that is not a success into its error, and closes its body. */
  public static OpngwException error(Response response, Call call) {
    String code = "";
    String message = "";
    try (response) {
      if (!call.method().equals("HEAD")) {
        byte[] data = response.readUpTo(MAX_ERROR_BODY);
        try {
          if (Json.parse(data) instanceof JsonObject o && o.getObject("error") != null) {
            JsonObject error = o.getObject("error");
            code = text(error.get("code"));
            message = text(error.get("message"));
          }
        } catch (JsonException e) {
          // not the JSON error envelope: the header or the status names the code
        }
      }
    } catch (OpngwException e) {
      // the body broke off: the header or the status names the code
    }
    if (code.isEmpty()) {
      String header = response.header(ERROR_HEADER);
      code =
          header != null && !header.isEmpty()
              ? header
              : Errors.codeOfStatus(response.status(), call);
    }
    if (message.isEmpty()) {
      message = Errors.statusText(response.status());
    }
    if (code.equals("not_found")) {
      // Proxies before the codes of ADR-0083 answered not_found for a missing binding and a
      // missing object alike; only object calls have objects.
      if (call.isObject() && !message.toLowerCase(Locale.ROOT).contains("binding")) {
        return new ObjectNotFoundException(code, message, response.status(), call.binding());
      }
      return new BindingNotFoundException(code, message, response.status(), call.binding());
    }
    return Errors.of(
        code, message, response.status(), call.binding(), call.isSqlite(), response.headers());
  }

  /** Reads a JSON answer. */
  public static JsonValue json(Response response, String binding) {
    byte[] data = response.readAll();
    try {
      return Json.parse(data);
    } catch (JsonException e) {
      throw new UnavailableException(
          "unavailable",
          "the answer is not the expected JSON: " + e.getMessage(),
          response.status(),
          binding,
          e);
    }
  }

  /** Text of a code or message member: a string, or a number's text; "" otherwise. */
  private static String text(JsonValue value) {
    if (value instanceof JsonString s) {
      return s.value();
    }
    if (value instanceof JsonNumber n) {
      return n.text();
    }
    return "";
  }

  /** Percent-encodes one path segment (RFC 3986 unreserved characters stay). */
  public static String segment(String s) {
    byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
    StringBuilder out = new StringBuilder(bytes.length);
    for (byte raw : bytes) {
      int c = raw & 0xff;
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '.'
          || c == '_'
          || c == '~') {
        out.append((char) c);
      } else {
        out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)));
        out.append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
      }
    }
    return out.toString();
  }

  private static UnavailableException notHttp(Call call) {
    return new UnavailableException(
        "unavailable", "not an http(s) URL: " + call.url(), 0, call.binding());
  }

  /** Closes the client when the transport made it. */
  @Override
  public void close() {
    if (owned) {
      client.close();
    }
  }
}
