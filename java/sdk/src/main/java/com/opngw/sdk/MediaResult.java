package com.opngw.sdk;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

/** The output {@link MediaTransformer#output(MediaOutput)} returns. */
public final class MediaResult {
  private final byte[] data;
  private final String contentType;

  MediaResult(byte[] data, String contentType) {
    this.data = data;
    this.contentType = contentType;
  }

  /** The output's MIME type ({@code video/mp4}, {@code image/jpeg}, {@code audio/mp4}, …). */
  public String contentType() {
    return contentType;
  }

  /** The output as a stream. */
  public InputStream media() {
    return new ByteArrayInputStream(data);
  }

  /** The output's bytes (a copy). */
  public byte[] bytes() {
    return data.clone();
  }

  @Override
  public String toString() {
    return "MediaResult(" + contentType + ", " + data.length + " bytes)";
  }
}
