package com.opngw.sdk;

/**
 * One retried message of a {@link QueueAnswer}.
 *
 * @param id the message's id
 * @param delaySeconds the delay before it is delivered again; {@code null} for the consumer's
 *     {@code retry_delay}
 */
public record QueueRetry(String id, Long delaySeconds) {}
