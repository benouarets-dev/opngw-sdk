package com.opngw.sdk;

/**
 * What {@link SQLite#exec(String)} reports.
 *
 * @param count the number of statements it ran
 * @param durationMs how long the database took for all of them, in milliseconds
 */
public record ExecResult(int count, double durationMs) {}
