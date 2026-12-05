package com.opngw.sdk;

import java.net.http.HttpHeaders;

/**
 * A quick action's raw answer ({@link Browser#quickAction(String, Object)}): Cloudflare's JSON
 * envelope, or a screenshot's or PDF's bytes.
 *
 * @param status the HTTP status
 * @param headers the answer's headers ({@code content-type}, {@code x-browser-ms-used}, …)
 * @param body the answer's bytes
 */
public record QuickActionResponse(int status, HttpHeaders headers, byte[] body) {}
