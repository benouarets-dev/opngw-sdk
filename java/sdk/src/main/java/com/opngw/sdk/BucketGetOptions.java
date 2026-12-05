package com.opngw.sdk;

import java.time.Instant;

/**
 * Options of {@link Bucket#get(String, BucketGetOptions)}: a range, conditions (R2's {@code
 * onlyIf}) and a version.
 *
 * <pre>{@code
 * files.get("a.txt", BucketGetOptions.defaults().withRange(BucketRange.suffix(4)).withIfNoneMatch(etag))
 * }</pre>
 *
 * @param range part of the object; {@code null} for all of it
 * @param ifMatch read only if the entity tag is this one ({@code *}: any); else {@link
 *     PreconditionFailedException}
 * @param ifNoneMatch read only if the entity tag is not this one; else {@link NotModifiedException}
 * @param uploadedBefore read only if it was uploaded at or before this time (to the second); else
 *     {@link PreconditionFailedException}
 * @param uploadedAfter read only if it was uploaded after this time (to the second); else {@link
 *     NotModifiedException}
 * @param versionId read this version instead of the current one (opngw ADR-0107)
 */
public record BucketGetOptions(
    BucketRange range,
    String ifMatch,
    String ifNoneMatch,
    Instant uploadedBefore,
    Instant uploadedAfter,
    String versionId) {
  /** No options: the current object, all of it. */
  public static BucketGetOptions defaults() {
    return new BucketGetOptions(null, null, null, null, null, null);
  }

  /** These options with a range. */
  public BucketGetOptions withRange(BucketRange value) {
    return new BucketGetOptions(
        value, ifMatch, ifNoneMatch, uploadedBefore, uploadedAfter, versionId);
  }

  /** These options with an {@code if-match} condition. */
  public BucketGetOptions withIfMatch(String etag) {
    return new BucketGetOptions(range, etag, ifNoneMatch, uploadedBefore, uploadedAfter, versionId);
  }

  /** These options with an {@code if-none-match} condition. */
  public BucketGetOptions withIfNoneMatch(String etag) {
    return new BucketGetOptions(range, ifMatch, etag, uploadedBefore, uploadedAfter, versionId);
  }

  /** These options with an {@code if-unmodified-since} condition. */
  public BucketGetOptions withUploadedBefore(Instant at) {
    return new BucketGetOptions(range, ifMatch, ifNoneMatch, at, uploadedAfter, versionId);
  }

  /** These options with an {@code if-modified-since} condition. */
  public BucketGetOptions withUploadedAfter(Instant at) {
    return new BucketGetOptions(range, ifMatch, ifNoneMatch, uploadedBefore, at, versionId);
  }

  /** These options reading a version. */
  public BucketGetOptions withVersionId(String id) {
    return new BucketGetOptions(range, ifMatch, ifNoneMatch, uploadedBefore, uploadedAfter, id);
  }
}
