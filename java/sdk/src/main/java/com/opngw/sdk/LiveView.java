package com.opngw.sdk;

/**
 * A signed Live View URL of a browser session (opngw ADR-0130 L2, Cloudflare's {@code getLiveView}
 * shape): the console's page that shows it; treat it as a credential.
 *
 * @param liveViewUrl the page that shows the session
 * @param devtoolsFrontendUrl the DevTools front end of the session
 * @param expiresAt milliseconds since the epoch until which it may be used to connect
 */
public record LiveView(String liveViewUrl, String devtoolsFrontendUrl, long expiresAt) {}
