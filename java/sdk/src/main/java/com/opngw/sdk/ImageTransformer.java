package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A chain of transformations on one input (Cloudflare's {@code ImageTransformer}): {@link
 * ImagesBinding#input(byte[])}, then {@link #transform}, {@link #draw} and {@link #output}.
 *
 * <pre>{@code
 * ImageResult result = images.input(data)
 *     .transform(Map.of("width", 200, "fit", "cover"))
 *     .draw(logo, ImageDrawOptions.defaults().withOpacity(0.5).withBottom(10))
 *     .output(ImageOutput.of("webp").withQuality(80));
 * }</pre>
 *
 * <p>Build a chain on one thread; an input stream is read once, when the chain is output.
 */
public final class ImageTransformer {
  private static final Map<String, String> FORMATS =
      Map.of(
          "avif", "image/avif",
          "webp", "image/webp",
          "jpeg", "image/jpeg",
          "jpg", "image/jpeg",
          "png", "image/png",
          "gif", "image/gif");

  private record Draw(Object source, ImageDrawOptions options) {}

  private final ImagesBinding binding;
  private final ReentrantLock lock = new ReentrantLock();
  private Object input;
  private byte[] data;
  private final List<JsonValue> transforms = new ArrayList<>();
  private final List<Draw> draws = new ArrayList<>();

  ImageTransformer(ImagesBinding binding, Object input) {
    this.binding = binding;
    this.input = Objects.requireNonNull(input, "image");
  }

  /**
   * Adds a transformation with Cloudflare's options ({@code width}, {@code fit}, {@code rotate},
   * …): a map {@link Json#from(Object)} takes.
   *
   * @throws com.opngw.sdk.json.JsonException when the options have no JSON form
   */
  public ImageTransformer transform(Map<String, ?> options) {
    if (!(Json.from(Objects.requireNonNull(options, "options")) instanceof JsonObject o)) {
      throw new IllegalArgumentException("transform options are an object");
    }
    return transform(o);
  }

  /** Adds a transformation with Cloudflare's options as a JSON object. */
  public ImageTransformer transform(JsonObject options) {
    transforms.add(Objects.requireNonNull(options, "options"));
    return this;
  }

  /** Draws an image over this one at the top left. */
  public ImageTransformer draw(byte[] image) {
    return draw(image, null);
  }

  /** Draws an image over this one. */
  public ImageTransformer draw(byte[] image, ImageDrawOptions options) {
    draws.add(new Draw(Objects.requireNonNull(image, "image"), options));
    return this;
  }

  /** Draws an image read from a stream over this one. */
  public ImageTransformer draw(InputStream image, ImageDrawOptions options) {
    draws.add(new Draw(Objects.requireNonNull(image, "image"), options));
    return this;
  }

  /** Draws another chain (its input with its transformations) at the top left. */
  public ImageTransformer draw(ImageTransformer image) {
    return draw(image, null);
  }

  /**
   * Draws another chain over this one: its input with its transformations (a chain with draws of
   * its own is refused with 9432 at {@link #output}).
   */
  public ImageTransformer draw(ImageTransformer image, ImageDrawOptions options) {
    draws.add(new Draw(Objects.requireNonNull(image, "image"), options));
    return this;
  }

  /** Runs the chain; the image in {@code format} ({@link #output(ImageOutput)}). */
  public ImageResult output(String format) {
    return output(ImageOutput.of(format));
  }

  /**
   * Runs the chain and returns the image.
   *
   * @throws ImagesException with Cloudflare's code: 9401 for a missing or unknown format, 9432 for
   *     {@code rgb}/{@code rgba}, a composite other than {@code over} or a drawn chain with draws
   *     (all before a call), others from the engine
   * @throws UncheckedIOException when an input stream fails
   */
  public ImageResult output(ImageOutput output) {
    String mime = mimeType(binding.name(), output == null ? null : output.format());
    JsonObject.Builder out = JsonObject.builder().put("format", mime);
    if (output.quality() != null) {
      out.put("quality", output.quality().longValue());
    }
    if (output.background() != null) {
      out.put("background", output.background());
    }
    if (output.anim() != null) {
      out.put("anim", output.anim().booleanValue());
    }
    List<JsonValue> wireDraws = new ArrayList<>();
    List<byte[]> parts = new ArrayList<>();
    for (int i = 0; i < draws.size(); i++) {
      Draw d = draws.get(i);
      ImageDrawOptions o = d.options() == null ? ImageDrawOptions.defaults() : d.options();
      if (o.composite() != null && !o.composite().equals("over")) {
        throw new ImagesException(
            9432, "composite " + o.composite() + " is not supported", 0, binding.name());
      }
      List<JsonValue> drawTransforms = List.of();
      if (d.source() instanceof ImageTransformer chain) {
        if (!chain.draws.isEmpty()) {
          throw new ImagesException(9432, "nested draws are not supported", 0, binding.name());
        }
        drawTransforms = List.copyOf(chain.transforms);
        parts.add(chain.bytes());
      } else {
        parts.add(read(d.source()));
      }
      JsonObject.Builder draw =
          JsonObject.builder()
              .put("image", "draw-" + i)
              .put("transforms", new JsonArray(drawTransforms));
      if (o.opacity() != null) {
        draw.put("opacity", JsonNumber.of(o.opacity().doubleValue()));
      }
      draw.putIfNotNull("repeat", o.repeat());
      if (o.top() != null) {
        draw.put("top", o.top().longValue());
      }
      if (o.left() != null) {
        draw.put("left", o.left().longValue());
      }
      if (o.bottom() != null) {
        draw.put("bottom", o.bottom().longValue());
      }
      if (o.right() != null) {
        draw.put("right", o.right().longValue());
      }
      wireDraws.add(draw.build());
    }
    JsonObject wire =
        JsonObject.builder()
            .put("transforms", new JsonArray(List.copyOf(transforms)))
            .put("draws", new JsonArray(wireDraws))
            .put("output", out.build())
            .build();
    return binding.transform(wire, bytes(), parts, mime);
  }

  /** The MIME type of an output format; {@code rgb}, {@code rgba} and unknown ones are refused. */
  static String mimeType(String binding, String format) {
    if (format == null || format.isEmpty()) {
      throw new ImagesException(9401, "output format is missing", 0, binding);
    }
    String f = format.toLowerCase(Locale.ROOT);
    if (FORMATS.containsKey(f)) {
      return FORMATS.get(f);
    }
    if (FORMATS.containsValue(f)) {
      return f;
    }
    if (f.equals("rgb") || f.equals("rgba")) {
      throw new ImagesException(9432, "output format " + format + " is not supported", 0, binding);
    }
    throw new ImagesException(9401, "unknown output format " + format, 0, binding);
  }

  /** The input's bytes, read once. */
  byte[] bytes() {
    lock.lock();
    try {
      if (data == null) {
        data = read(input);
        input = null;
      }
      return data;
    } finally {
      lock.unlock();
    }
  }

  static byte[] read(Object image) {
    if (image instanceof byte[] b) {
      return b;
    }
    try (InputStream in = (InputStream) image) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the image", e);
    }
  }
}
