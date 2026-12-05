package com.opngw.sdk;

import java.util.List;

/**
 * One page of a bucket's objects ({@link Bucket#list}).
 *
 * @param objects the objects (without custom metadata)
 * @param delimitedPrefixes the common prefixes up to the delimiter ("folders")
 * @param truncated whether more objects follow
 * @param cursor continues the listing while {@code truncated}; {@code null} otherwise
 */
public record BucketListing(
    List<BucketObject> objects, List<String> delimitedPrefixes, boolean truncated, String cursor) {
  /** Copies the lists. */
  public BucketListing {
    objects = List.copyOf(objects);
    delimitedPrefixes = List.copyOf(delimitedPrefixes);
  }
}
