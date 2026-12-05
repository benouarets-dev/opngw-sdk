package com.opngw.sdk;

import com.opngw.sdk.json.JsonValue;
import java.time.Instant;

/**
 * One key of a {@link KvList}.
 *
 * @param name the key
 * @param expiration when it expires; {@code null} without
 * @param metadata the JSON stored with its value; {@code null} without
 */
public record KvKey(String name, Instant expiration, JsonValue metadata) {}
