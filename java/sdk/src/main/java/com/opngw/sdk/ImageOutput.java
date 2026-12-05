package com.opngw.sdk;

/**
 * What {@link ImageTransformer#output(ImageOutput)} produces, as Cloudflare's output options.
 *
 * <pre>{@code
 * ImageOutput.of("webp").withQuality(80)
 * }</pre>
 *
 * @param format a MIME type ({@code image/avif}, {@code image/webp}, {@code image/jpeg}, {@code
 *     image/png}, {@code image/gif}) or a short name ({@code avif}, {@code webp}, {@code jpeg},
 *     {@code jpg}, {@code png}, {@code gif})
 * @param quality 1–100 for lossy formats, {@code null} for the default
 * @param background a CSS color behind transparent parts, {@code null} for none
 * @param anim whether animations are kept, {@code null} for the default
 */
public record ImageOutput(String format, Integer quality, String background, Boolean anim) {
  /** Output in that format. */
  public static ImageOutput of(String format) {
    return new ImageOutput(format, null, null, null);
  }

  /** This output with a quality. */
  public ImageOutput withQuality(int value) {
    return new ImageOutput(format, value, background, anim);
  }

  /** This output with a background color. */
  public ImageOutput withBackground(String value) {
    return new ImageOutput(format, quality, value, anim);
  }

  /** This output keeping animations or not. */
  public ImageOutput withAnim(boolean value) {
    return new ImageOutput(format, quality, background, value);
  }
}
