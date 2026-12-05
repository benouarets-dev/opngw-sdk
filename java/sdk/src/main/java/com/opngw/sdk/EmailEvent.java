package com.opngw.sdk;

/**
 * A delivery event of a message ({@code queued}, {@code sent}, {@code deferred}, {@code failed},
 * {@code delivered}, {@code bounced}, …).
 *
 * @param id the event's id
 * @param type what happened
 * @param createdAt when (RFC 3339)
 * @param recipient the recipient it concerns, {@code null} for the whole message
 * @param detail the server's answer or the reason, {@code null} without
 */
public record EmailEvent(
    String id, String type, String createdAt, String recipient, String detail) {}
