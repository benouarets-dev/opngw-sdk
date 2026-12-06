package com.opngw.sdk;

/**
 * The size of a media transformation's output ({@code transform} in Cloudflare's binding); null
 * members are not sent. Start from {@link #defaults()}.
 *
 * @param width 10–2000 pixels
 * @param height 10–2000 pixels
 * @param fit {@code contain}, {@code cover} or {@code scale-down}
 */
public record MediaTransform(Integer width, Integer height, String fit) {

  /** The input's size. */
  public static MediaTransform defaults() {
    return new MediaTransform(null, null, null);
  }

  /** With this width. */
  public MediaTransform withWidth(int v) {
    return new MediaTransform(v, height, fit);
  }

  /** With this height. */
  public MediaTransform withHeight(int v) {
    return new MediaTransform(width, v, fit);
  }

  /** With this fit. */
  public MediaTransform withFit(String v) {
    return new MediaTransform(width, height, v);
  }
}
