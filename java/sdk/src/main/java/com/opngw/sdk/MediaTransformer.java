package com.opngw.sdk;

import com.opngw.sdk.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One input of a media binding (Cloudflare's {@code MediaTransformer}): {@link
 * #transform(MediaTransform)} then {@link #output(MediaOutput)}. Single use, like Cloudflare's: a
 * second output is refused with 9401.
 */
public final class MediaTransformer {
  /** The largest input, 100 MB (Cloudflare's limit). */
  static final int MAX_INPUT = 100_000_000;

  private static final Set<String> MODES = Set.of("video", "frame", "spritesheet", "audio");
  private static final Set<String> FITS = Set.of("contain", "cover", "scale-down");

  private final MediaBinding binding;
  private final byte[] bytes;
  private final InputStream stream;
  private final AtomicBoolean used = new AtomicBoolean();
  private volatile MediaTransform transform = MediaTransform.defaults();

  MediaTransformer(MediaBinding binding, byte[] bytes, InputStream stream) {
    this.binding = binding;
    this.bytes = bytes;
    this.stream = stream;
  }

  /** Sets the output's size. */
  public MediaTransformer transform(MediaTransform transform) {
    this.transform = transform == null ? MediaTransform.defaults() : transform;
    return this;
  }

  /** Makes a video of the input (Cloudflare's default output). */
  public MediaResult output() {
    return output(MediaOutput.defaults());
  }

  /**
   * Runs the transformation; the options are checked before the call.
   *
   * @throws MediaException 9401 for options Cloudflare refuses or a used input, 9402 for an input
   *     over 100 MB, the control plane's code otherwise
   */
  public MediaResult output(MediaOutput output) {
    MediaOutput out = output == null ? MediaOutput.defaults() : output;
    if (used.getAndSet(true)) {
      throw refused(9401, "the input was already used; call input() again");
    }
    JsonObject options = options(transform, out);
    byte[] input = bytes != null ? bytes : read();
    if (input.length > MAX_INPUT) {
      throw refused(9402, "the input is larger than 100 MB");
    }
    return binding.transform(options, input);
  }

  private MediaException refused(int code, String message) {
    return new MediaException(code, message, 0, binding.name());
  }

  private byte[] read() {
    try (InputStream in = stream) {
      return in.readNBytes(MAX_INPUT + 1);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Cloudflare's checks (9401) and the wire form {@code {transform, output}}. */
  private JsonObject options(MediaTransform t, MediaOutput o) {
    JsonObject.Builder tj = JsonObject.builder();
    side(tj, "width", t.width());
    side(tj, "height", t.height());
    if (t.fit() != null) {
      if (!FITS.contains(t.fit())) {
        throw refused(9401, "fit must be contain, cover or scale-down");
      }
      tj.put("fit", t.fit());
    }
    String mode = o.mode() == null ? "video" : o.mode();
    if (!MODES.contains(mode)) {
      throw refused(9401, "mode must be video, frame, spritesheet or audio");
    }
    if (o.format() != null) {
      boolean ok =
          mode.equals("frame")
              ? o.format().equals("jpg") || o.format().equals("png")
              : mode.equals("audio") && o.format().equals("m4a");
      if (!ok) {
        throw refused(9401, "format is jpg or png for frames and m4a for audio");
      }
    }
    if (Boolean.FALSE.equals(o.audio()) && mode.equals("audio")) {
      throw refused(9401, "audio cannot be false in audio mode");
    }
    if (o.imageCount() != null && (o.imageCount() < 1 || o.imageCount() > 100)) {
      throw refused(9401, "imageCount must be 1–100");
    }
    JsonObject.Builder oj = JsonObject.builder();
    oj.putIfNotNull("mode", o.mode());
    oj.putIfNotNull("time", o.time());
    oj.putIfNotNull("duration", o.duration());
    if (o.imageCount() != null) {
      oj.put("imageCount", o.imageCount());
    }
    oj.putIfNotNull("format", o.format());
    if (o.audio() != null) {
      oj.put("audio", o.audio());
    }
    return JsonObject.builder().put("transform", tj.build()).put("output", oj.build()).build();
  }

  private void side(JsonObject.Builder out, String name, Integer value) {
    if (value == null) {
      return;
    }
    if (value < 10 || value > 2000) {
      throw refused(9401, name + " must be 10–2000");
    }
    out.put(name, value);
  }
}
