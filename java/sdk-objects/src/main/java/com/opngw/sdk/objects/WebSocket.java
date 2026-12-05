package com.opngw.sdk.objects;

import com.opngw.sdk.DurableObjectNamespace;
import com.opngw.sdk.ObjectException;
import com.opngw.sdk.RpcValues;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * A hibernatable WebSocket the object accepted (opngw ADR-0121 §7). The socket lives in the
 * bindings proxy; {@link #send}, {@link #close} and {@link #serializeAttachment} call it.
 */
public final class WebSocket {
  static final int MAX_ATTACHMENT = 2048;

  private final State state;
  private final String id;
  private final List<String> tags;
  private JsonValue attachment;
  private boolean pending;

  WebSocket(State state, String id, List<String> tags, JsonValue attachment, boolean pending) {
    this.state = state;
    this.id = id;
    this.tags = List.copyOf(tags);
    this.attachment = attachment == null || attachment.isNull() ? null : attachment;
    this.pending = pending;
  }

  /** The socket's id (assigned by the proxy). */
  public String id() {
    return id;
  }

  /** The socket's tags. */
  public List<String> tags() {
    return tags;
  }

  /**
   * Sends a text message.
   *
   * @throws com.opngw.sdk.OpngwException when the proxy refuses the call
   */
  public void send(String message) {
    state.callback(
        "POST",
        path("/send"),
        message.getBytes(StandardCharsets.UTF_8),
        "text/plain; charset=utf-8");
  }

  /**
   * Sends a binary message.
   *
   * @throws com.opngw.sdk.OpngwException when the proxy refuses the call
   */
  public void send(byte[] message) {
    state.callback("POST", path("/send"), message.clone(), "application/octet-stream");
  }

  /** Closes the socket with {@code 1000}. */
  public void close() {
    close(1000, "");
  }

  /**
   * Closes the socket.
   *
   * @param code the close code
   * @param reason the reason
   */
  public void close(int code, String reason) {
    JsonObject body =
        JsonObject.builder().put("code", code).put("reason", reason == null ? "" : reason).build();
    state.callback("POST", path("/close"), Json.writeBytes(body), "application/json");
  }

  /**
   * Keeps a value with the socket (at most 2 KiB of ADR-0121 §4's JSON, see {@link RpcValues}); it
   * survives the object's eviction.
   *
   * @throws ObjectException when the value is larger than 2 KiB
   * @throws com.opngw.sdk.UnsupportedException for a value §4 cannot carry
   */
  public void serializeAttachment(Object value) {
    JsonValue wire = RpcValues.encode(value);
    byte[] data = Json.writeBytes(wire);
    if (data.length > MAX_ATTACHMENT) {
      throw new ObjectException("Error", "a WebSocket attachment has at most 2 KiB");
    }
    attachment = wire;
    if (pending) {
      return;
    }
    state.callback("PUT", path("/attachment"), data, "application/json");
  }

  /** The value {@link #serializeAttachment} kept, {@code null} without. */
  public Object deserializeAttachment() {
    return attachment == null ? null : RpcValues.decode(attachment);
  }

  /**
   * The value {@link #serializeAttachment} kept as {@code type}, {@code null} without.
   *
   * @throws com.opngw.sdk.json.JsonException when it does not fit the type
   */
  public <T> T deserializeAttachment(Class<T> type) {
    return attachment == null ? null : RpcValues.decode(attachment, type);
  }

  JsonValue attachmentWire() {
    return attachment;
  }

  void accepted() {
    pending = false;
  }

  private String path(String rest) {
    return "/websockets/" + DurableObjectNamespace.encodeObjectName(id) + rest;
  }

  @Override
  public String toString() {
    return "WebSocket(" + id + ", " + tags + ")";
  }
}
