package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An images binding (kind {@code images}) like Cloudflare's images binding (opngw ADR-0131 §2):
 * {@link #info} and the chain {@code input(image).transform(…).draw(…).output(…)}. opngw's control
 * plane runs the image engine; the runner's bindings proxy forwards the calls.
 *
 * <pre>{@code
 * ImagesBinding images = env.images("media");
 * images.info(data); // ImageInfo[format=image/png, fileSize=…, width=…, height=…]
 * ImageResult result = images.input(data).transform(Map.of("width", 200)).output("webp");
 * result.contentType(); result.bytes();
 * }</pre>
 *
 * <p>Refusals of the engine throw {@link ImagesException} with Cloudflare's numeric code; text
 * overlays, {@code rgb}/{@code rgba} output, composites other than {@code over} and nested draws
 * are refused with 9432 before a call. Safe for concurrent use.
 */
public final class ImagesBinding {
  private static final Pattern IMAGES_CODE = Pattern.compile("images_(\\d{1,9})");

  private final Env env;
  private final String name;
  private final BindingConfig config;

  ImagesBinding(Env env, String name, BindingConfig config) {
    this.env = env;
    this.name = name;
    this.config = config;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /**
   * Format, size and dimensions of an image (SVG: the format only).
   *
   * @throws ImagesException with Cloudflare's code (9412 not an image, 9413 too large, …)
   */
  public ImageInfo info(byte[] image) {
    Response response = post("info", "application/octet-stream", Objects.requireNonNull(image));
    JsonValue answer = Transport.json(response, name);
    if (!(answer instanceof JsonObject o) || o.getString("format") == null) {
      throw Errors.unexpected(
          name, response.status(), "the answer is not the expected JSON object");
    }
    return new ImageInfo(
        o.getString("format"),
        integer(o.getNumber("fileSize")),
        integer(o.getNumber("width")),
        integer(o.getNumber("height")));
  }

  /**
   * Format, size and dimensions of an image read from a stream (closed afterwards).
   *
   * @throws java.io.UncheckedIOException when the stream fails
   */
  public ImageInfo info(InputStream image) {
    return info(ImageTransformer.read(Objects.requireNonNull(image)));
  }

  /** Starts a chain of transformations on an image. */
  public ImageTransformer input(byte[] image) {
    return new ImageTransformer(this, image);
  }

  /** Starts a chain of transformations on an image read from a stream when it is output. */
  public ImageTransformer input(InputStream image) {
    return new ImageTransformer(this, image);
  }

  /**
   * Text overlays are not supported on opngw.
   *
   * @throws ImagesException always, with 9432
   */
  public ImageTransformer text(String content) {
    throw new ImagesException(9432, "text overlays are not supported", 0, name);
  }

  private static Long integer(JsonNumber n) {
    if (n == null || !n.isInteger()) {
      return null;
    }
    try {
      return n.longValue();
    } catch (RuntimeException e) {
      return null;
    }
  }

  ImageResult transform(JsonObject wire, byte[] image, List<byte[]> draws, String mime) {
    String boundary = "opngw-" + UUID.randomUUID().toString().replace("-", "");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    part(out, boundary, "options", "application/json", Json.writeBytes(wire), false);
    part(out, boundary, "image", "application/octet-stream", image, true);
    for (int i = 0; i < draws.size(); i++) {
      part(out, boundary, "draw-" + i, "application/octet-stream", draws.get(i), true);
    }
    out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    Response response =
        post("transform", "multipart/form-data; boundary=" + boundary, out.toByteArray());
    String type = response.header("content-type");
    byte[] data = response.readAll();
    return new ImageResult(data, type == null || type.isEmpty() ? mime : type);
  }

  private static void part(
      ByteArrayOutputStream out,
      String boundary,
      String name,
      String contentType,
      byte[] data,
      boolean filename) {
    String disposition = "form-data; name=\"" + name + "\"";
    if (filename) {
      disposition += "; filename=\"" + name + "\"";
    }
    String head =
        "--"
            + boundary
            + "\r\nContent-Disposition: "
            + disposition
            + "\r\nContent-Type: "
            + contentType
            + "\r\n\r\n";
    out.writeBytes(head.getBytes(StandardCharsets.UTF_8));
    out.writeBytes(data);
    out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
  }

  private Response post(String op, String contentType, byte[] data) {
    String url =
        env.baseUrl(name, config.url()) + "/v1/images/" + Transport.segment(name) + "/" + op;
    Call call = new Call("POST", url).binding(name).header("Content-Type", contentType).body(data);
    Response response = env.transport().send(call);
    if (response.status() < 200 || response.status() > 299) {
      OpngwException error = Transport.error(response, call);
      Matcher m = IMAGES_CODE.matcher(error.code());
      if (m.matches()) {
        throw new ImagesException(
            Integer.parseInt(m.group(1)), error.message(), error.status(), name);
      }
      throw error;
    }
    return response;
  }

  @Override
  public String toString() {
    return "ImagesBinding(" + name + ")";
  }
}
