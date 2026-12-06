package com.opngw.sdk;

import com.opngw.sdk.internal.Transport;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;

/** A stream binding's watermark profiles ({@code watermarks} in Cloudflare's binding). */
public final class StreamWatermarks {
  private final StreamBinding stream;

  StreamWatermarks(StreamBinding stream) {
    this.stream = stream;
  }

  /** A watermark profile from an image. */
  public StreamWatermark generate(byte[] image, StreamWatermarkParams params) {
    Multipart form =
        new Multipart().file("file", "application/octet-stream", Objects.requireNonNull(image));
    if (params != null) {
      field(form, "name", params.name());
      field(form, "opacity", params.opacity());
      field(form, "padding", params.padding());
      field(form, "scale", params.scale());
      field(form, "position", params.position());
    }
    var response = stream.send("POST", "watermarks", form.contentType(), form.bytes());
    return stream.convert(Transport.json(response, stream.name()), StreamWatermark.class);
  }

  /**
   * A watermark profile from an image read from a stream (closed afterwards).
   *
   * @throws UncheckedIOException when the stream fails
   */
  public StreamWatermark generate(InputStream image, StreamWatermarkParams params) {
    try (InputStream in = Objects.requireNonNull(image)) {
      return generate(in.readAllBytes(), params);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Watermarks from a URL are not supported on opngw: upload the image.
   *
   * @throws StreamBadRequestException always, before a call
   */
  public StreamWatermark generate(String url, StreamWatermarkParams params) {
    throw stream.refused("watermarks from a URL are not supported on opngw; upload the image");
  }

  private static void field(Multipart form, String name, Object value) {
    if (value != null) {
      form.field(name, value.toString());
    }
  }

  /** Every watermark profile. */
  public List<StreamWatermark> list() {
    return stream.list(stream.call("GET", "watermarks", null), StreamWatermark.class);
  }

  /**
   * One watermark profile.
   *
   * @throws StreamNotFoundException when there is none
   */
  public StreamWatermark get(String watermarkId) {
    return stream.convert(
        stream.call("GET", "watermarks/" + Transport.segment(watermarkId), null),
        StreamWatermark.class);
  }

  /** Deletes a watermark profile. */
  public void delete(String watermarkId) {
    stream.call("DELETE", "watermarks/" + Transport.segment(watermarkId), null);
  }
}
