package com.opngw.sdk;

/** The state of a realtime subscription, as realtime-js names it (opngw ADR-0170 §7). */
public enum RealtimeChannelStatus {
  /** The join succeeded. */
  SUBSCRIBED,
  /** The server refused the join. */
  CHANNEL_ERROR,
  /** The channel ended (or waits for a rejoin). */
  CLOSED
}
