package com.opngw.sdk;

/**
 * An address with a display name, as Cloudflare's {@code EmailAddress} (sent as {@code {address,
 * name}}). Plain addresses ({@code "a@example.com"}, {@code "Shop <a@example.com>"}) are strings.
 *
 * @param email the address
 * @param name the display name (may be empty)
 */
public record EmailAddress(String email, String name) {}
