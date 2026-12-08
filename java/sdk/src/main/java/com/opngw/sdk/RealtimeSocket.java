package com.opngw.sdk;

import java.util.concurrent.CompletionStage;

/**
 * The WebSocket a {@link RealtimeClient} talks over (opngw ADR-0170 §7). A {@link Factory} opens
 * one and reports its frames and its close to a {@link Listener}; the default uses {@code
 * java.net.http.WebSocket}.
 */
public interface RealtimeSocket {
  /** Sends a text frame; frames go out in the order of the calls. Must not block for long. */
  void send(String text);

  /** Closes the socket with a code and reason (after the frames sent before). */
  void close(int code, String reason);

  /** What a socket reports to its client. */
  interface Listener {
    /** A whole text frame arrived. */
    void onText(String text);

    /**
     * The socket closed: by the peer (its code and reason) or by a network error (1006).
     *
     * @param code the close code
     * @param reason the close reason, {@code ""} for none
     */
    void onClose(int code, String reason);
  }

  /** Opens a socket. */
  @FunctionalInterface
  interface Factory {
    /**
     * Opens a WebSocket to {@code url}.
     *
     * @param url the socket URL with {@code apikey} and {@code vsn}
     * @param listener gets the frames and the close once the socket is open
     * @return the socket once it is open; a failed stage counts as a close with 1006
     */
    CompletionStage<RealtimeSocket> open(String url, Listener listener);
  }
}
