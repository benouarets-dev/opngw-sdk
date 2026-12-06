package com.opngw.sdk;

/**
 * Parameters of {@code watermarks().generate}; null members are not sent. Start from {@link
 * #defaults()}.
 *
 * @param name the profile's name
 * @param opacity 0–1
 * @param padding 0–1
 * @param scale 0–1
 * @param position {@code upperRight}, {@code upperLeft}, {@code lowerLeft}, {@code lowerRight} or
 *     {@code center}
 */
public record StreamWatermarkParams(
    String name, Double opacity, Double padding, Double scale, String position) {

  /** Cloudflare's defaults. */
  public static StreamWatermarkParams defaults() {
    return new StreamWatermarkParams(null, null, null, null, null);
  }

  /** With this name. */
  public StreamWatermarkParams withName(String v) {
    return new StreamWatermarkParams(v, opacity, padding, scale, position);
  }

  /** With this opacity. */
  public StreamWatermarkParams withOpacity(double v) {
    return new StreamWatermarkParams(name, v, padding, scale, position);
  }

  /** With this padding. */
  public StreamWatermarkParams withPadding(double v) {
    return new StreamWatermarkParams(name, opacity, v, scale, position);
  }

  /** With this scale. */
  public StreamWatermarkParams withScale(double v) {
    return new StreamWatermarkParams(name, opacity, padding, v, position);
  }

  /** With this position. */
  public StreamWatermarkParams withPosition(String v) {
    return new StreamWatermarkParams(name, opacity, padding, scale, v);
  }
}
