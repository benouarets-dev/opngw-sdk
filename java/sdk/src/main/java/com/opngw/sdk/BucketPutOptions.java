package com.opngw.sdk;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Options of {@link Bucket#put(String, RequestBody, BucketPutOptions)}: HTTP and custom metadata
 * and conditions on the object the upload replaces (R2's {@code onlyIf}). When a condition does not
 * hold, nothing is stored and the put fails with {@link PreconditionFailedException}, also when the
 * object changes while the upload runs.
 *
 * @param httpMetadata the HTTP headers stored with the object; {@code null} for none
 * @param customMetadata {@code x-opngw-meta-<name>} values (names HTTP tokens, stored in lower
 *     case; values printable ASCII without surrounding spaces; at most 2 KiB together)
 * @param ifMatch the current entity tag is this one ({@code *}: an object exists)
 * @param ifNoneMatch it is not this one ({@code *}: no object exists)
 * @param uploadedBefore the current object was uploaded at or before this time (to the second)
 * @param uploadedAfter the current object was uploaded after this time (to the second)
 */
public record BucketPutOptions(
    HttpMetadata httpMetadata,
    Map<String, String> customMetadata,
    String ifMatch,
    String ifNoneMatch,
    Instant uploadedBefore,
    Instant uploadedAfter) {
  /** Copies the custom metadata (in its order). */
  public BucketPutOptions {
    customMetadata =
        customMetadata == null
            ? Map.of()
            : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(customMetadata));
  }

  /** No options. */
  public static BucketPutOptions defaults() {
    return new BucketPutOptions(null, null, null, null, null, null);
  }

  /** These options with HTTP metadata. */
  public BucketPutOptions withHttpMetadata(HttpMetadata value) {
    return new BucketPutOptions(
        value, customMetadata, ifMatch, ifNoneMatch, uploadedBefore, uploadedAfter);
  }

  /** These options with custom metadata. */
  public BucketPutOptions withCustomMetadata(Map<String, String> value) {
    return new BucketPutOptions(
        httpMetadata, value, ifMatch, ifNoneMatch, uploadedBefore, uploadedAfter);
  }

  /** These options with an {@code if-match} condition. */
  public BucketPutOptions withIfMatch(String etag) {
    return new BucketPutOptions(
        httpMetadata, customMetadata, etag, ifNoneMatch, uploadedBefore, uploadedAfter);
  }

  /** These options with an {@code if-none-match} condition. */
  public BucketPutOptions withIfNoneMatch(String etag) {
    return new BucketPutOptions(
        httpMetadata, customMetadata, ifMatch, etag, uploadedBefore, uploadedAfter);
  }

  /** These options with an {@code if-unmodified-since} condition. */
  public BucketPutOptions withUploadedBefore(Instant at) {
    return new BucketPutOptions(
        httpMetadata, customMetadata, ifMatch, ifNoneMatch, at, uploadedAfter);
  }

  /** These options with an {@code if-modified-since} condition. */
  public BucketPutOptions withUploadedAfter(Instant at) {
    return new BucketPutOptions(
        httpMetadata, customMetadata, ifMatch, ifNoneMatch, uploadedBefore, at);
  }
}
