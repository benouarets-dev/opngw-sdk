package com.opngw.sdk.objects;

/**
 * The argument of {@link DurableObject#alarm(AlarmInfo)}.
 *
 * @param retryCount how often this alarm was retried before ({@code 0} on its first run)
 * @param isRetry whether this run is a retry after {@code alarm} failed
 */
public record AlarmInfo(int retryCount, boolean isRetry) {}
