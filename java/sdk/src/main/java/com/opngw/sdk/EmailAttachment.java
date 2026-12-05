package com.opngw.sdk;

/**
 * An attachment of a received message (its content is in {@link EmailMessage#raw()}).
 *
 * @param contentType its MIME type
 * @param size its size in bytes
 * @param filename its file name, {@code null} without one
 */
public record EmailAttachment(String contentType, long size, String filename) {}
