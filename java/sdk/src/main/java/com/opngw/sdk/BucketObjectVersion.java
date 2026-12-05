package com.opngw.sdk;

import java.time.Instant;

/**
 * One version of an object in {@link Bucket#listVersions}, or a delete marker.
 *
 * @param key the object's key
 * @param versionId the version ({@code "null"} in a bucket without versioning)
 * @param latest whether it is the current version of its key
 * @param deleteMarker whether it is a delete of a versioned bucket (no size, no entity tag)
 * @param size the size in bytes
 * @param etag the entity tag without quotes; {@code null} for a delete marker
 * @param uploaded when it was written; {@code null} when unknown
 */
public record BucketObjectVersion(
    String key,
    String versionId,
    boolean latest,
    boolean deleteMarker,
    long size,
    String etag,
    Instant uploaded) {}
