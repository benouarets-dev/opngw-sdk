package com.opngw.sdk;

/**
 * A recent session of a {@link Browser} that has ended; times in milliseconds since the epoch.
 *
 * @param sessionId the session's id
 * @param startTime when it started
 * @param endTime when it ended
 * @param closeReason Cloudflare's reason code
 * @param closeReasonText the reason ({@code BrowserIdle}, …)
 */
public record BrowserHistoryEntry(
    String sessionId, long startTime, long endTime, long closeReason, String closeReasonText) {}
