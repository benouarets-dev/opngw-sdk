package com.opngw.sdk;

import com.opngw.sdk.internal.Response;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * An object with its streamed body (R2's {@code R2ObjectBody}), from {@link Bucket#get}. Read the
 * body or close it (try-with-resources) so the connection goes back to the pool:
 *
 * <pre>{@code
 * try (BucketObjectBody obj = files.get("receipts/1.pdf")) {
 *   obj.body().transferTo(out);
 * }
 * }</pre>
 */
public final class BucketObjectBody extends BucketObject implements AutoCloseable {
  private final InputStream body;
  private final String binding;

  BucketObjectBody(BucketObject meta, InputStream body, String binding) {
    super(meta);
    this.body = body;
    this.binding = binding;
  }

  /** The body as it streams (as stored: a {@code content-encoding} is not decoded). */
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
}
