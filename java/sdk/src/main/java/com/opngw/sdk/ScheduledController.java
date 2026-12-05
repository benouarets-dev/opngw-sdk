package com.opngw.sdk;

import java.time.Instant;

/**
 * A cron fire, like {@code ScheduledController} on Workers.
 *
 * @param cron the trigger's expression, e.g. {@code "*}{@code /15 * * * *"}
 * @param scheduledTime the minute the fire was due
 */
public record ScheduledController(String cron, Instant scheduledTime) {}
