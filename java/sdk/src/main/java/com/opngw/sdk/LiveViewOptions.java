package com.opngw.sdk;

/**
 * Options of {@link Browser#liveViewUrl(String, LiveViewOptions)}, like Cloudflare's {@code
 * getLiveView}.
 *
 * <pre>{@code
 * LiveViewOptions.defaults().withMode(LiveViewOptions.INTERACTIVE).withExpiresInMs(60_000)
 * }</pre>
 *
 * @param targetId the page (CDP target) to show; {@code null} for the session's first
 * @param mode {@link #VIEW} (the default) or {@link #INTERACTIVE}, which lets its holder drive the
 *     page (audited)
 * @param expiresInMs how long it may be used to connect, 1–3 600 000 ms; {@code null} for 5 minutes
 */
public record LiveViewOptions(String targetId, String mode, Long expiresInMs) {
  /** The mode that only shows the page. */
  public static final String VIEW = "view";

  /** The mode that lets the holder drive the page. */
  public static final String INTERACTIVE = "interactive";

  /** The first page, view only, 5 minutes to connect. */
  public static LiveViewOptions defaults() {
    return new LiveViewOptions(null, VIEW, null);
  }

  /** These options for another page. */
  public LiveViewOptions withTargetId(String value) {
    return new LiveViewOptions(value, mode, expiresInMs);
  }

  /** These options in another mode ({@link #VIEW} or {@link #INTERACTIVE}). */
  public LiveViewOptions withMode(String value) {
    return new LiveViewOptions(targetId, value, expiresInMs);
  }

  /** These options with another lifetime to connect. */
  public LiveViewOptions withExpiresInMs(long value) {
    return new LiveViewOptions(targetId, mode, value);
  }
}
