package com.opngw.sdk;

/**
 * An open session of a {@link Browser}; times in milliseconds since the epoch.
 *
 * @param sessionId the session's id
 * @param startTime when it started
 * @param connectionId the connected client, {@code null} while none is
 * @param connectionStartTime when the client connected, {@code null} while none is
 */
public record BrowserSession(
    String sessionId, long startTime, String connectionId, Long connectionStartTime) {}
