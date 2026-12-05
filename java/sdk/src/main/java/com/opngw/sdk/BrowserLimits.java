package com.opngw.sdk;

import java.util.List;

/**
 * A {@link Browser} binding's limits now.
 *
 * @param activeSessions the ids of the open sessions
 * @param maxConcurrentSessions the most sessions open at once
 * @param allowedBrowserAcquisitions the sessions that can be acquired now
 * @param timeUntilNextAllowedBrowserAcquisition milliseconds until a session can be acquired; 0
 *     when one can now
 */
public record BrowserLimits(
    List<String> activeSessions,
    long maxConcurrentSessions,
    long allowedBrowserAcquisitions,
    long timeUntilNextAllowedBrowserAcquisition) {
  /** Limits; the list is copied. */
  public BrowserLimits {
    activeSessions = List.copyOf(activeSessions);
  }
}
