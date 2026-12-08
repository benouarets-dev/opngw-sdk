package com.opngw.sdk;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/** The default socket of a {@link RealtimeClient}: {@code java.net.http.WebSocket}, text frames. */
final class RealtimeWebSocket implements RealtimeSocket, WebSocket.Listener {
  private static final class Client {
    static final HttpClient HTTP =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
  }

  private final RealtimeSocket.Listener listener;
  private final StringBuilder partial = new StringBuilder();
  private final Object lock = new Object();
  private CompletableFuture<?> sending = CompletableFuture.completedFuture(null);
  private boolean closed;
  private WebSocket ws;

  private RealtimeWebSocket(RealtimeSocket.Listener listener) {
    this.listener = listener;
  }

  static CompletionStage<RealtimeSocket> open(String url, RealtimeSocket.Listener listener) {
    RealtimeWebSocket socket = new RealtimeWebSocket(listener);
    return Client.HTTP
        .newWebSocketBuilder()
        .connectTimeout(Duration.ofSeconds(30))
        .buildAsync(URI.create(url), socket)
        .thenApply(
            ws -> {
              synchronized (socket.lock) {
                socket.ws = ws;
              }
              return socket;
            });
  }

  @Override
  public void send(String text) {
    synchronized (lock) {
      WebSocket w = ws;
      // One send at a time: java.net.http.WebSocket refuses a send before the last completed.
      sending = sending.handle((r, e) -> null).thenCompose(x -> w.sendText(text, true));
    }
  }

  @Override
  public void close(int code, String reason) {
    synchronized (lock) {
      WebSocket w = ws;
      sending =
          sending
              .handle((r, e) -> null)
              .thenCompose(x -> w.sendClose(code, reason))
              .whenComplete(
                  (r, e) ->
                      // The peer's close ends the socket; one that never comes does not keep it.
                      CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute(w::abort));
    }
  }

  @Override
  public void onOpen(WebSocket webSocket) {
    webSocket.request(1);
  }

  @Override
  public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
    partial.append(data);
    if (last) {
      String text = partial.toString();
      partial.setLength(0);
      listener.onText(text);
    }
    webSocket.request(1);
    return null;
  }

  @Override
  public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
    webSocket.request(1);
    return null;
  }

  @Override
  public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
    report(statusCode, reason);
    return null;
  }

  @Override
  public void onError(WebSocket webSocket, Throwable error) {
    report(1006, error.getMessage() == null ? "" : error.getMessage());
  }

  private void report(int code, String reason) {
    synchronized (lock) {
      if (closed) {
        return;
      }
      closed = true;
    }
    listener.onClose(code, reason);
  }
}
