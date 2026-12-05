package com.opngw.sdk;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * The client's end of a WebSocket that {@link DurableObjectStub#forwardWebSocket} passes to an
 * object: the socket the application accepted on its own server stack (a Jakarta WebSocket {@code
 * Session}, a Spring {@code WebSocketSession}, …). The object's messages and its close arrive here.
 */
public interface WebSocketPeer {
  /**
   * Sends a text message the object sent.
   *
   * @throws IOException when the client cannot be reached (the object's socket is then aborted)
   */
  void sendText(String text) throws IOException;

  /**
   * Sends a binary message the object sent.
   *
   * @throws IOException when the client cannot be reached (the object's socket is then aborted)
   */
  void sendBinary(ByteBuffer data) throws IOException;

  /**
   * Closes the client's socket: the object closed it ({@code code} and {@code reason} as sent), the
   * object did not accept it or its connection failed ({@code 1011}).
   *
   * @throws IOException when the client cannot be reached
   */
  void close(int code, String reason) throws IOException;
}
