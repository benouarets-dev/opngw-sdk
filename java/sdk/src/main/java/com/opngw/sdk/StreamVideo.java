package com.opngw.sdk;

import java.util.List;
import java.util.Map;

/**
 * A video as a stream binding returns it (Cloudflare's {@code StreamVideo}, opngw ADR-0131 §7).
 * Times are RFC 3339 text; members the answer lacks are null.
 *
 * @param id the video's id
 * @param creator the creator's id, or null
 * @param meta the video's metadata
 * @param allowedOrigins origins allowed to embed it
 * @param requireSignedURLs whether playback needs a signed token
 * @param scheduledDeletion when it is deleted, or null
 * @param created when it was created
 * @param modified when it was changed last
 * @param uploaded when it was uploaded, or null
 * @param thumbnail the thumbnail's URL
 * @param thumbnailTimestampPct the thumbnail's position (0–1)
 * @param preview the watch page's URL
 * @param hlsPlaybackUrl the HLS manifest's URL
 * @param dashPlaybackUrl the DASH manifest's URL
 * @param readyToStream whether it plays
 * @param readyToStreamAt since when it plays, or null
 * @param status the processing state
 * @param duration seconds (-1 while unknown)
 * @param size bytes
 * @param input the input's dimensions
 * @param maxDurationSeconds the upload's limit (-1 for none)
 * @param maxSizeBytes the upload's size limit, or null
 * @param uploadExpiry until when a direct upload may happen, or null
 * @param clippedFromId the video it was clipped from, or null
 * @param watermark the watermark (its id), or null
 */
public record StreamVideo(
    String id,
    String creator,
    Map<String, Object> meta,
    List<String> allowedOrigins,
    Boolean requireSignedURLs,
    String scheduledDeletion,
    String created,
    String modified,
    String uploaded,
    String thumbnail,
    Double thumbnailTimestampPct,
    String preview,
    String hlsPlaybackUrl,
    String dashPlaybackUrl,
    boolean readyToStream,
    String readyToStreamAt,
    Status status,
    Double duration,
    Long size,
    Input input,
    Long maxDurationSeconds,
    Long maxSizeBytes,
    String uploadExpiry,
    String clippedFromId,
    StreamWatermark watermark) {

  /**
   * A video's processing state.
   *
   * @param state {@code pendingupload}, {@code queued}, {@code inprogress}, {@code ready} or {@code
   *     error}
   * @param pctComplete the progress in percent, as text
   * @param errorReasonCode the error's code, empty for none
   * @param errorReasonText the error's text, empty for none
   */
  public record Status(
      String state, String pctComplete, String errorReasonCode, String errorReasonText) {}

  /**
   * The input's dimensions.
   *
   * @param width pixels, or null while unknown
   * @param height pixels, or null while unknown
   */
  public record Input(Long width, Long height) {}
}
