package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;

/**
 * One Durable Object (opngw ADR-0121 §6): {@link #call(String, Object...)} its methods and {@link
 * #fetch(HttpRequest)} its {@code fetch} handler through the bindings proxy. Safe for concurrent
 * use; the proxy delivers its calls to the object one at a time.
 */
public final class DurableObjectStub {
  /** Codes only the proxy answers on an object's fetch; every other answer is the object's. */
  private static final Set<String> FAILURES =
      Set.of(
          "binding_not_found",
          "wrong_kind",
          "unknown_call",
          "invalid",
          "unavailable",
          "timeout",
          "overloaded");

  /** Headers the JDK's client sets itself and refuses from callers. */
  private static final Set<String> RESTRICTED =
      Set.of("connection", "content-length", "expect", "host", "upgrade");

  private final DurableObjectNamespace namespace;
  private final DurableObjectId id;

  DurableObjectStub(DurableObjectNamespace namespace, DurableObjectId id) {
    this.namespace = namespace;
    this.id = id;
  }

  /** The object's id. */
  public DurableObjectId id() {
    return id;
  }

  /** The name of an object reached by name, else {@code null}. */
  public String name() {
    return id.name();
  }

  /** The namespace. */
  public DurableObjectNamespace namespace() {
    return namespace;
  }

  /**
   * Calls the object's method with {@code args} (each encoded by {@link RpcValues#encode(Object)})
   * and returns its result as {@link RpcValues#decode(JsonValue)} reads it ({@link
   * Undefined#INSTANCE} for a method without one).
   *
   * @throws ObjectException when the method threw, with the remote name and message
   * @throws UnsupportedException for an argument §4 cannot carry
   * @throws UnavailableException when the host is not running or overloaded
   * @throws OpngwException for other failures of the call ({@link BindingNotFoundException}, {@link
   *     InvalidRequestException}, {@link TimeoutException})
   */
  public Object call(String method, Object... args) {
    return RpcValues.decode(rpc(method, args));
  }

  /**
   * {@link #call(String, Object...)} with the result as {@code type} (see {@link
   * RpcValues#decode(JsonValue, Class)}).
   *
   * @throws com.opngw.sdk.json.JsonException when the result does not fit the type
   */
  public <T> T callAs(Class<T> type, String method, Object... args) {
    return RpcValues.decode(rpc(method, args), type);
  }

  private JsonValue rpc(String method, Object... args) {
    String binding = namespace.name();
    List<JsonValue> encoded = new ArrayList<>();
    for (Object a : args == null ? new Object[] {null} : args) {
      encoded.add(RpcValues.encode(a, binding));
    }
    JsonObject body = JsonObject.builder().put("args", new JsonArray(encoded)).build();
    Call call =
        new Call("POST", namespace.endpoint(id) + "/rpc/" + Transport.segment(method))
            .binding(binding)
            .json(body);
    namespace.headers(id).forEach(call::header);
    JsonValue answer = namespace.env().transport().sendJson(call);
    JsonObject o = answer instanceof JsonObject a ? a : JsonObject.EMPTY;
    if (o.get("exception") instanceof JsonObject e) {
      String name =
          e.get("name") instanceof JsonString s && !s.value().isEmpty() ? s.value() : "Error";
      String message = e.get("message") instanceof JsonString s ? s.value() : "";
      throw new ObjectException(name, message);
    }
    if (!o.has("result")) {
      return JsonObject.builder().put("$opngw", "undefined").build();
    }
    return o.get("result");
  }

  /** Sends a {@code GET} for {@code url} to the object's {@code fetch}. */
  public ServiceResponse fetch(String url) {
    return fetch("GET", url, null, Map.of());
  }

  /**
   * Sends {@code request} (its method, URL, headers and body) to the object's {@code fetch}: the
   * URL's path and query route it, the whole URL reaches the object.
   */
  public ServiceResponse fetch(HttpRequest request) {
    RequestBody body = request.bodyPublisher().map(RequestBody::of).orElse(null);
    return send(request.method(), request.uri(), body, request.headers().map());
  }

  /**
   * Sends a request to the object's {@code fetch} and returns its answer. The object's answers,
   * error statuses included, come back as they are; failures of the call itself throw.
   *
   * @param method the method ({@code GET}, {@code POST}, ...)
   * @param url the URL: its path and query route it; one without a scheme and host reaches the
   *     object as {@code http://<binding><path>}
   * @param body the body; {@code null} for none
   * @param headers the headers (the client sets {@code host}, {@code content-length} and other
   *     hop-by-hop headers itself)
   */
  public ServiceResponse fetch(
      String method, String url, RequestBody body, Map<String, List<String>> headers) {
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw Errors.invalid(namespace.name(), "not a URL: " + url);
    }
    return send(method, uri, body, headers);
  }

  private ServiceResponse send(
      String method, URI uri, RequestBody body, Map<String, List<String>> headers) {
    String binding = namespace.name();
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    if (!path.startsWith("/")) {
      path = "/" + path;
    }
    String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
    String full = uri.getScheme() != null ? uri.toString() : "http://" + binding + path + query;
    Call call =
        new Call(method.toUpperCase(Locale.ROOT), namespace.endpoint(id) + "/fetch" + path + query)
            .binding(binding);
    for (Map.Entry<String, List<String>> h : headers.entrySet()) {
      if (RESTRICTED.contains(h.getKey().toLowerCase(Locale.ROOT))) {
        continue;
      }
      for (String value : h.getValue()) {
        call.addHeader(h.getKey(), value);
      }
    }
    call.header(DurableObjectNamespace.URL_HEADER, full);
    namespace.headers(id).forEach(call::header);
    if (body != null) {
      call.body(body.publisher());
    }
    Response response = namespace.env().transport().send(call);
    String code = response.header(Transport.ERROR_HEADER);
    if (code != null && FAILURES.contains(code)) {
      throw Transport.error(response, call);
    }
    return new ServiceResponse(
        response.status(),
        HttpHeaders.of(response.headers().map(), (k, v) -> true),
        response.body(),
        binding);
  }

  /**
   * Passes a client's WebSocket to the object (opngw ADR-0121 §7): the upgrade goes through the
   * bindings proxy to the object's {@code fetch} (which accepts it with {@code acceptWebSocket});
   * when it accepts, the object's messages and its close go to {@code client}, and the application
   * sends the client's messages and close on the returned socket. The client's socket is accepted
   * by the application's own server stack, so this works with every one of them.
   *
   * <p>In a Jakarta WebSocket endpoint, for example: open the object's end in the {@code OnOpen}
   * method, pass the client's messages in {@code OnMessage} and its close in {@code OnClose}:
   *
   * <pre>{@code
   * RemoteEndpoint.Basic remote = session.getBasicRemote();
   * object = env.durableObject("ROOMS").getByName(room).forwardWebSocket(
   *     session.getRequestURI().toString(), Map.of(), new WebSocketPeer() {
   *       public void sendText(String text) throws IOException { remote.sendText(text); }
   *       public void sendBinary(ByteBuffer data) throws IOException { remote.sendBinary(data); }
   *       public void close(int code, String reason) throws IOException {
   *         session.close(new CloseReason(CloseReason.CloseCodes.getCloseCode(code), reason));
   *       }
   *     });
   * // OnMessage: object.sendText(text, true).join();
   * // OnClose:   object.sendClose(reason.getCloseCode().getCode(), "");
   * }</pre>
   *
   * <p>Extensions and subprotocols are not negotiated. Only {@code http://} and {@code https://}
   * proxies are supported (the environment's network).
   *
   * @param url the client's URL: its path and query route the upgrade, the whole URL reaches the
   *     object; one without a scheme and host reaches it as {@code http://<binding><path>}
   * @param headers further headers for the object ({@code host}, {@code connection}, {@code
   *     upgrade} and {@code sec-websocket-*} are the client's own and left out)
   * @param client the client's end
   * @return the object's end, open
   * @throws OpngwException when the object did not accept the socket (with the proxy's code, or
   *     {@code websocket_refused} with the object's status) or the proxy was not reached ({@link
   *     UnavailableException}); the client's socket is then closed with {@code 1011}
   */
  public WebSocket forwardWebSocket(
      String url, Map<String, List<String>> headers, WebSocketPeer client) {
    String binding = namespace.name();
    URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw Errors.invalid(binding, "not a URL: " + url);
    }
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    if (!path.startsWith("/")) {
      path = "/" + path;
    }
    String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
    String full = uri.getScheme() != null ? uri.toString() : "http://" + binding + path + query;
    String target = namespace.endpoint(id) + "/fetch" + path + query;
    if (!target.startsWith("http")) {
      throw Errors.invalid(binding, "the bindings proxy is not reached over HTTP: " + target);
    }
    WebSocket.Builder builder = namespace.env().transport().client().newWebSocketBuilder();
    for (Map.Entry<String, List<String>> h : headers.entrySet()) {
      String name = h.getKey().toLowerCase(Locale.ROOT);
      if (RESTRICTED.contains(name) || name.startsWith("sec-websocket-")) {
        continue;
      }
      for (String value : h.getValue()) {
        try {
          builder.header(h.getKey(), value);
        } catch (IllegalArgumentException e) {
          // a header the JDK's client sets itself
        }
      }
    }
    builder.header(DurableObjectNamespace.URL_HEADER, full);
    namespace.headers(id).forEach(builder::header);
    try {
      return builder
          .buildAsync(URI.create("ws" + target.substring(4)), new Forwarder(client))
          .get();
    } catch (ExecutionException e) {
      OpngwException error = refused(e.getCause(), binding);
      closeQuietly(client);
      throw error;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      closeQuietly(client);
      throw new OpngwException("canceled", "the call was interrupted", 0, binding, e);
    }
  }

  private static OpngwException refused(Throwable cause, String binding) {
    WebSocketHandshakeException handshake = null;
    for (Throwable c = cause; c != null && handshake == null; c = c.getCause()) {
      if (c instanceof WebSocketHandshakeException h) {
        handshake = h;
      }
    }
    if (handshake != null) {
      WebSocketHandshakeException h = handshake;
      HttpResponse<?> response = h.getResponse();
      int status = response.statusCode();
      String code = response.headers().firstValue(Transport.ERROR_HEADER).orElse(null);
      if (code != null) {
        return Errors.of(
            code,
            "the proxy refused the WebSocket (HTTP " + status + ")",
            status,
            binding,
            false,
            new Response.Headers(response.headers().map()));
      }
      return new OpngwException(
          "websocket_refused",
          "the object answered HTTP " + status + " instead of accepting the WebSocket",
          status,
          binding);
    }
    return new UnavailableException(
        "unavailable", "the bindings proxy was not reached: " + cause, 0, binding, cause);
  }

  private static void closeQuietly(WebSocketPeer client) {
    try {
      client.close(1011, "");
    } catch (IOException | RuntimeException e) {
      // the client is gone already
    }
  }

  /** Passes the object's messages and close to the client, assembling fragments. */
  private static final class Forwarder implements WebSocket.Listener {
    private final WebSocketPeer client;
    private final StringBuilder text = new StringBuilder();
    private final ByteArrayOutputStream binary = new ByteArrayOutputStream();

    Forwarder(WebSocketPeer client) {
      this.client = client;
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
      text.append(data);
      if (last) {
        String message = text.toString();
        text.setLength(0);
        pass(ws, () -> client.sendText(message));
      }
      ws.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
      byte[] part = new byte[data.remaining()];
      data.get(part);
      binary.writeBytes(part);
      if (last) {
        ByteBuffer message = ByteBuffer.wrap(binary.toByteArray());
        binary.reset();
        pass(ws, () -> client.sendBinary(message));
      }
      ws.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
      pass(ws, () -> client.close(statusCode, reason));
      return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
      closeQuietly(client);
    }

    private static void pass(WebSocket ws, PeerCall call) {
      try {
        call.run();
      } catch (IOException | RuntimeException e) {
        ws.abort();
      }
    }
  }

  @FunctionalInterface
  private interface PeerCall {
    void run() throws IOException;
  }

  @Override
  public String toString() {
    return "DurableObjectStub(" + namespace.name() + ", " + id + ")";
  }
}
