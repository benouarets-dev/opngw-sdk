package com.opngw.sdk;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

/** The image {@link ImageTransformer#output(ImageOutput)} returns. */
public final class ImageResult {
  private final byte[] data;
  private final String contentType;

  ImageResult(byte[] data, String contentType) {
    this.data = data;
    this.contentType = contentType;
  }

  /** The image's MIME type ({@code image/webp}, …). */
  public String contentType() {
    return contentType;
  }

  /** The image as a stream. */
  public InputStream image() {
    return new ByteArrayInputStream(data);
  }

  /** The image's bytes (a copy). */
  public byte[] bytes() {
    return data.clone();
  }

  @Override
  public String toString() {
    return "ImageResult(" + contentType + ", " + data.length + " bytes)";
  }
}
