package com.opngw.sdk;

import com.opngw.sdk.json.JsonObject;
import java.util.List;

/**
 * What {@link EmailBinding#status(String)} returns (opngw's): the message's view with its events.
 *
 * @param id opngw's id of the message
 * @param status {@code queued}, {@code deferred}, {@code sent} or {@code failed}
 * @param from the sender
 * @param recipients the envelope recipients
 * @param size the MIME message's size in bytes
 * @param attempts the delivery attempts so far
 * @param lastError the last delivery error, {@code null} without
 * @param createdAt when it was queued (RFC 3339)
 * @param sentAt when it was sent, {@code null} before
 * @param events the delivery events, oldest first
 * @param view the whole view without its events (newer fields too)
 */
public record EmailStatus(
    String id,
    String status,
    String from,
    List<String> recipients,
    long size,
    long attempts,
    String lastError,
    String createdAt,
    String sentAt,
    List<EmailEvent> events,
    JsonObject view) {
  /** A status; the lists are copied. */
  public EmailStatus {
    recipients = List.copyOf(recipients);
    events = List.copyOf(events);
  }
}
