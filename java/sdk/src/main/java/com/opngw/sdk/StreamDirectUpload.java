package com.opngw.sdk;

/**
 * A one-time upload URL ({@code createDirectUpload}).
 *
 * @param uploadURL where the client uploads the video
 * @param id the new video's id
 * @param watermark the watermark, or null
 * @param scheduledDeletion when it is deleted, or null
 */
public record StreamDirectUpload(
    String uploadURL, String id, StreamWatermark watermark, String scheduledDeletion) {}
