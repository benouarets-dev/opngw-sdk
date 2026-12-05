package com.opngw.sdk;

/**
 * The part of an object a ranged get returned ({@link BucketObject#range()}).
 *
 * @param offset the first byte
 * @param length the number of bytes
 */
public record ObjectRange(long offset, long length) {}
