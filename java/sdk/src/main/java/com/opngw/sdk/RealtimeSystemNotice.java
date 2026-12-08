package com.opngw.sdk;

import com.opngw.sdk.json.JsonObject;

/**
 * A {@code system} notice of the realtime listener (opngw ADR-0170 §7): {@code code} {@code
 * subscribed}, {@code refetch} ({@code reason}; reload the data), {@code token_expired}, {@code
 * rate_limited} ({@code dropped}), {@code checks_behind}, …
 *
 * @param status {@code ok} or {@code error}
 * @param code what happened
 * @param message a text for people
 * @param reason why a refetch is needed, {@code null} when not given
 * @param dropped how many changes were dropped, {@code null} when not given
 * @param payload every field as the server sent it
 */
public record RealtimeSystemNotice(
    String status, String code, String message, String reason, Long dropped, JsonObject payload) {}
