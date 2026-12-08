package com.opngw.sdk;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Options of a {@link RealtimeClient}.
 *
 * @param accessToken a directory access token or a changes token ({@link
 *     RealtimeBinding#createChangesToken(java.util.Map, int)}), {@code null} for none
 * @param getAccessToken asked (off the client's loop; it may block) for a token before every
 *     connect, 60 s before the token's {@code exp} and on a {@code token_expired} notice; an
 *     exception keeps the current token; {@code null} for none
 * @param vsn the Phoenix serializer: {@code 1.0.0} (JSON objects) or {@code 2.0.0} (JSON arrays,
 *     the default)
 * @param heartbeatInterval default 25 s
 * @param socketFactory opens a WebSocket; {@code null} for {@code java.net.http.WebSocket}
 * @param onError gets the errors of the connection: a close of the socket, a missed heartbeat.
 *     Fatal ones ({@code kicked}, {@code key_rotated}) end every channel and nothing reconnects
 */
public record RealtimeClientOptions(
    String accessToken,
    Supplier<String> getAccessToken,
    String vsn,
    Duration heartbeatInterval,
    RealtimeSocket.Factory socketFactory,
    Consumer<RealtimeChangesException> onError) {

  /** Fills in the defaults and checks {@code vsn}. */
  public RealtimeClientOptions {
    vsn = vsn == null ? "2.0.0" : vsn;
    if (!vsn.equals("1.0.0") && !vsn.equals("2.0.0")) {
      throw new IllegalArgumentException("vsn is 1.0.0 or 2.0.0");
    }
    heartbeatInterval = heartbeatInterval == null ? Duration.ofSeconds(25) : heartbeatInterval;
  }

  /** The defaults. */
  public static RealtimeClientOptions defaults() {
    return new RealtimeClientOptions(null, null, null, null, null, null);
  }

  /** These options with a fixed token. */
  public RealtimeClientOptions withAccessToken(String token) {
    return new RealtimeClientOptions(
        token, getAccessToken, vsn, heartbeatInterval, socketFactory, onError);
  }

  /** These options with a token source. */
  public RealtimeClientOptions withGetAccessToken(Supplier<String> source) {
    return new RealtimeClientOptions(
        accessToken, source, vsn, heartbeatInterval, socketFactory, onError);
  }

  /** These options with a serializer version. */
  public RealtimeClientOptions withVsn(String version) {
    return new RealtimeClientOptions(
        accessToken, getAccessToken, version, heartbeatInterval, socketFactory, onError);
  }

  /** These options with a heartbeat interval. */
  public RealtimeClientOptions withHeartbeatInterval(Duration interval) {
    return new RealtimeClientOptions(
        accessToken, getAccessToken, vsn, interval, socketFactory, onError);
  }

  /** These options with a socket factory. */
  public RealtimeClientOptions withSocketFactory(RealtimeSocket.Factory factory) {
    return new RealtimeClientOptions(
        accessToken, getAccessToken, vsn, heartbeatInterval, factory, onError);
  }

  /** These options with an error callback. */
  public RealtimeClientOptions withOnError(Consumer<RealtimeChangesException> callback) {
    return new RealtimeClientOptions(
        accessToken, getAccessToken, vsn, heartbeatInterval, socketFactory, callback);
  }
}
