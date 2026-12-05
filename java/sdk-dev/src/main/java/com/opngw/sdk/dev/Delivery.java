package com.opngw.sdk.dev;

/**
 * What one queue batch came to ({@link DevRuntime#deliverQueue(String)}).
 *
 * @param messages the messages delivered (0 when none was visible)
 * @param acked the messages acknowledged
 * @param retried the messages retried (or dead after their last attempt)
 * @param error the handler's error, or why the call failed; {@code null} for none
 */
public record Delivery(int messages, int acked, int retried, String error) {
  static final Delivery NONE = new Delivery(0, 0, 0, null);
}
