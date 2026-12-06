package com.opngw.sdk;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** A multipart/form-data body (stream watermarks and media inputs). */
final class Multipart {
  private final String boundary = "opngw-" + UUID.randomUUID().toString().replace("-", "");
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  /** A text field. */
  Multipart field(String name, String value) {
    head(name, null, null);
    out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
    out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
    return this;
  }

  /** A file part. */
  Multipart file(String name, String contentType, byte[] data) {
    head(name, name, contentType);
    out.writeBytes(data);
    out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
    return this;
  }

  private void head(String name, String filename, String contentType) {
    StringBuilder head = new StringBuilder("--").append(boundary);
    head.append("\r\nContent-Disposition: form-data; name=\"").append(name).append('"');
    if (filename != null) {
      head.append("; filename=\"").append(filename).append('"');
    }
    if (contentType != null) {
      head.append("\r\nContent-Type: ").append(contentType);
    }
    head.append("\r\n\r\n");
    out.writeBytes(head.toString().getBytes(StandardCharsets.UTF_8));
  }

  /** The body's content type. */
  String contentType() {
    return "multipart/form-data; boundary=" + boundary;
  }

  /** The body, closed. */
  byte[] bytes() {
    out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    return out.toByteArray();
  }
}
