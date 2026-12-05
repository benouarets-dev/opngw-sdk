package com.opngw.sdk;

/**
 * What {@link Queue#ack(java.util.List, java.util.List)} settled; leases that ran out count in
 * neither.
 *
 * @param acked how many messages it acknowledged
 * @param retried how many it returned to the queue
 */
public record QueueAckResult(int acked, int retried) {}
