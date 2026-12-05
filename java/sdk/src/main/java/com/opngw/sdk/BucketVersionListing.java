package com.opngw.sdk;

import java.util.List;

/**
 * One page of {@link Bucket#listVersions}: keys ascending, newest version first within a key.
 *
 * @param versions the versions and delete markers
 * @param truncated whether more follow
 * @param cursor continues the listing while {@code truncated}; {@code null} otherwise
 */
public record BucketVersionListing(
    List<BucketObjectVersion> versions, boolean truncated, String cursor) {
  /** Copies the list. */
  public BucketVersionListing {
    versions = List.copyOf(versions);
  }
}
