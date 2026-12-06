package com.opngw.sdk;

/**
 * A watermark profile (Cloudflare's {@code StreamWatermark}); a video's {@code watermark} carries
 * the id only.
 *
 * @param id the profile's id
 * @param name its name
 * @param size the image's bytes
 * @param width the image's width
 * @param height the image's height
 * @param opacity 0–1
 * @param padding 0–1
 * @param scale 0–1
 * @param position {@code upperRight}, {@code upperLeft}, {@code lowerLeft}, {@code lowerRight} or
 *     {@code center}
 * @param downloadedFrom the image's URL, or null
 * @param created when it was created
 */
public record StreamWatermark(
    String id,
    String name,
    Long size,
    Long width,
    Long height,
    Double opacity,
    Double padding,
    Double scale,
    String position,
    String downloadedFrom,
    String created) {}
