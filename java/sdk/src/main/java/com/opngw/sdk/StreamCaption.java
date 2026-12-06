package com.opngw.sdk;

/**
 * A video's caption (Cloudflare's {@code StreamCaption}).
 *
 * @param language the BCP 47 language tag
 * @param label its label
 * @param generated whether it was generated (never on opngw)
 * @param status {@code ready}, {@code inprogress} or {@code error}
 */
public record StreamCaption(String language, String label, Boolean generated, String status) {}
