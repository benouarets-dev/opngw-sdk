package com.opngw.sdk.objects;

import java.util.Objects;

/**
 * An automatic answer of the proxy to an object's WebSockets ({@link
 * State#setWebSocketAutoResponse(WebSocketRequestResponsePair)}): a text message equal to {@code
 * request} is answered with {@code response} without waking the object.
 *
 * @param request the message that is answered
 * @param response the answer
 */
public record WebSocketRequestResponsePair(String request, String response) {
  /** Checks that both are set. */
  public WebSocketRequestResponsePair {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(response, "response");
  }
}
