package com.opngw.sdk;

import com.opngw.sdk.json.JsonBoolean;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;

/**
 * How {@link ImageTransformer#draw(byte[], ImageDrawOptions)} places an overlay, as Cloudflare's
 * draw options. Unset ({@code null}) options are not sent.
 *
 * <pre>{@code
 * ImageDrawOptions.defaults().withOpacity(0.5).withBottom(10).withRight(10)
 * }</pre>
 *
 * @param opacity 0 to 1
 * @param repeat {@code true}, {@code "x"} or {@code "y"} to tile the overlay
 * @param top the distance from the top edge in pixels
 * @param left the distance from the left edge in pixels
 * @param bottom the distance from the bottom edge in pixels
 * @param right the distance from the right edge in pixels
 * @param composite only {@code over} (the default); others are refused with 9432
 */
public record ImageDrawOptions(
    Double opacity,
    JsonValue repeat,
    Integer top,
    Integer left,
    Integer bottom,
    Integer right,
    String composite) {
  /** No options: the overlay drawn at the top left, opaque. */
  public static ImageDrawOptions defaults() {
    return new ImageDrawOptions(null, null, null, null, null, null, null);
  }

  /** These options with an opacity (0 to 1). */
  public ImageDrawOptions withOpacity(double value) {
    return new ImageDrawOptions(value, repeat, top, left, bottom, right, composite);
  }

  /** These options tiling the overlay ({@code true}) or not. */
  public ImageDrawOptions withRepeat(boolean value) {
    return new ImageDrawOptions(
        opacity, JsonBoolean.of(value), top, left, bottom, right, composite);
  }

  /** These options tiling the overlay along one axis ({@code "x"} or {@code "y"}). */
  public ImageDrawOptions withRepeat(String value) {
    return new ImageDrawOptions(
        opacity, new JsonString(value), top, left, bottom, right, composite);
  }

  /** These options with a distance from the top edge. */
  public ImageDrawOptions withTop(int value) {
    return new ImageDrawOptions(opacity, repeat, value, left, bottom, right, composite);
  }

  /** These options with a distance from the left edge. */
  public ImageDrawOptions withLeft(int value) {
    return new ImageDrawOptions(opacity, repeat, top, value, bottom, right, composite);
  }

  /** These options with a distance from the bottom edge. */
  public ImageDrawOptions withBottom(int value) {
    return new ImageDrawOptions(opacity, repeat, top, left, value, right, composite);
  }

  /** These options with a distance from the right edge. */
  public ImageDrawOptions withRight(int value) {
    return new ImageDrawOptions(opacity, repeat, top, left, bottom, value, composite);
  }

  /** These options with a composite operation (only {@code over} is supported). */
  public ImageDrawOptions withComposite(String value) {
    return new ImageDrawOptions(opacity, repeat, top, left, bottom, right, value);
  }
}
