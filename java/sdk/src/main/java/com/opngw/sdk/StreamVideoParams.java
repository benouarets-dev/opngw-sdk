package com.opngw.sdk;

import java.util.List;
import java.util.Map;

/**
 * Settings of a video for {@code upload}, {@code createDirectUpload}, {@code clip} and {@code
 * update} (Cloudflare's parameters); null members are not sent. Start from {@link #defaults()}.
 *
 * @param allowedOrigins origins allowed to embed the video
 * @param creator the creator's id
 * @param meta metadata
 * @param requireSignedURLs whether playback needs a signed token
 * @param scheduledDeletion when it is deleted (RFC 3339)
 * @param thumbnailTimestampPct the thumbnail's position (0–1)
 * @param maxDurationSeconds the longest upload (required for a direct upload)
 * @param expiry until when a direct upload may happen (RFC 3339)
 * @param watermarkId a watermark profile's id
 */
public record StreamVideoParams(
    List<String> allowedOrigins,
    String creator,
    Map<String, String> meta,
    Boolean requireSignedURLs,
    String scheduledDeletion,
    Double thumbnailTimestampPct,
    Long maxDurationSeconds,
    String expiry,
    String watermarkId) {

  /** No settings. */
  public static StreamVideoParams defaults() {
    return new StreamVideoParams(null, null, null, null, null, null, null, null, null);
  }

  /** With these allowed origins. */
  public StreamVideoParams withAllowedOrigins(List<String> v) {
    return new StreamVideoParams(
        v,
        creator,
        meta,
        requireSignedURLs,
        scheduledDeletion,
        thumbnailTimestampPct,
        maxDurationSeconds,
        expiry,
        watermarkId);
  }

  /** With this creator. */
  public StreamVideoParams withCreator(String v) {
    return new StreamVideoParams(
        allowedOrigins,
        v,
        meta,
        requireSignedURLs,
        scheduledDeletion,
        thumbnailTimestampPct,
        maxDurationSeconds,
        expiry,
        watermarkId);
  }

  /** With this metadata. */
  public StreamVideoParams withMeta(Map<String, String> v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        v,
        requireSignedURLs,
        scheduledDeletion,
        thumbnailTimestampPct,
        maxDurationSeconds,
        expiry,
        watermarkId);
  }

  /** With signed URLs required or not. */
  public StreamVideoParams withRequireSignedURLs(boolean v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        meta,
        v,
        scheduledDeletion,
        thumbnailTimestampPct,
        maxDurationSeconds,
        expiry,
        watermarkId);
  }

  /** With this deletion time (RFC 3339). */
  public StreamVideoParams withScheduledDeletion(String v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        meta,
        requireSignedURLs,
        v,
        thumbnailTimestampPct,
        maxDurationSeconds,
        expiry,
        watermarkId);
  }

  /** With this thumbnail position (0–1). */
  public StreamVideoParams withThumbnailTimestampPct(double v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        meta,
        requireSignedURLs,
        scheduledDeletion,
        v,
        maxDurationSeconds,
        expiry,
        watermarkId);
  }

  /** With this longest duration. */
  public StreamVideoParams withMaxDurationSeconds(long v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        meta,
        requireSignedURLs,
        scheduledDeletion,
        thumbnailTimestampPct,
        v,
        expiry,
        watermarkId);
  }

  /** With this upload expiry (RFC 3339; direct uploads). */
  public StreamVideoParams withExpiry(String v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        meta,
        requireSignedURLs,
        scheduledDeletion,
        thumbnailTimestampPct,
        maxDurationSeconds,
        v,
        watermarkId);
  }

  /** With this watermark profile. */
  public StreamVideoParams withWatermarkId(String v) {
    return new StreamVideoParams(
        allowedOrigins,
        creator,
        meta,
        requireSignedURLs,
        scheduledDeletion,
        thumbnailTimestampPct,
        maxDurationSeconds,
        expiry,
        v);
  }
}
