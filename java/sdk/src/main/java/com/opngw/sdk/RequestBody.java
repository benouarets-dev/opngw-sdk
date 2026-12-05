package com.opngw.sdk;

import com.opngw.sdk.internal.Errors;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;

/**
 * What an upload sends ({@link Bucket#put}, {@link Service#fetch}): bytes, text, a file or a
 * stream. A body with a known length goes in one request with {@code content-length}; a stream
 * without one is sent chunked (a bucket's proxy then stores a long body in parts of 8 MiB, a
 * multipart upload).
 *
 * <pre>{@code
 * files.put("big.bin", RequestBody.of(Files.newInputStream(path)));        // chunked
 * files.put("big.bin", RequestBody.of(in, size));                          // one request
 * files.put("report.pdf", RequestBody.of(Path.of("report.pdf")));          // the file's size
 * }</pre>
 *
 * <p>A stream is read once, to its end, and closed; send a body only once.
 */
public final class RequestBody {
  private static final RequestBody EMPTY = new RequestBody(new byte[0], null, 0);

  private final byte[] bytes;
  private final HttpRequest.BodyPublisher publisher;
  private final long length;

  private RequestBody(byte[] bytes, HttpRequest.BodyPublisher publisher, long length) {
    this.bytes = bytes;
    this.publisher = publisher;
    this.length = length;
  }

  /** No body (an empty object). */
  public static RequestBody empty() {
    return EMPTY;
  }

  /** These bytes (not copied: do not change them while the call runs). */
  public static RequestBody of(byte[] data) {
    Objects.requireNonNull(data, "data");
    return new RequestBody(data, null, data.length);
  }

  /** Text in UTF-8. */
  public static RequestBody of(String text) {
    return of(text.getBytes(StandardCharsets.UTF_8));
  }

  /** A stream of unknown length, sent chunked; read to its end and closed. */
  public static RequestBody of(InputStream in) {
    Objects.requireNonNull(in, "in");
    return new RequestBody(null, HttpRequest.BodyPublishers.ofInputStream(() -> in), -1);
  }

  /**
   * A stream of {@code length} bytes, sent in one request; read to its end and closed.
   *
   * @throws InvalidRequestException for a negative length
   */
  public static RequestBody of(InputStream in, long length) {
    Objects.requireNonNull(in, "in");
    if (length < 0) {
      throw Errors.invalid(null, "size must not be negative");
    }
    return new RequestBody(
        null,
        HttpRequest.BodyPublishers.fromPublisher(
            HttpRequest.BodyPublishers.ofInputStream(() -> in), length),
        length);
  }

  /**
   * A file, streamed with its size.
   *
   * @throws InvalidRequestException when it cannot be read
   */
  public static RequestBody of(Path file) {
    try {
      HttpRequest.BodyPublisher p = HttpRequest.BodyPublishers.ofFile(file);
      return new RequestBody(null, p, p.contentLength());
    } catch (FileNotFoundException e) {
      throw Errors.invalid(null, "cannot read " + file + ": " + e.getMessage());
    }
  }

  /** A body publisher of the JDK's HTTP client (its {@code contentLength()}; -1 is chunked). */
  public static RequestBody of(HttpRequest.BodyPublisher publisher) {
    Objects.requireNonNull(publisher, "publisher");
    return new RequestBody(null, publisher, publisher.contentLength());
  }

  /** The length, or -1 when it is sent chunked. */
  public long length() {
    return length;
  }

  /** The publisher that sends it. */
  HttpRequest.BodyPublisher publisher() {
    return bytes != null ? HttpRequest.BodyPublishers.ofByteArray(bytes) : publisher;
  }

  @Override
  public String toString() {
    return length < 0 ? "RequestBody(chunked)" : "RequestBody(" + length + " bytes)";
  }
}
