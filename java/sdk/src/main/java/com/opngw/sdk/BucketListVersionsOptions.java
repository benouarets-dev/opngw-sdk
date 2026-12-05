package com.opngw.sdk;

/**
 * Options of {@link Bucket#listVersions(BucketListVersionsOptions)}.
 *
 * @param prefix only keys that start with it
 * @param cursor continues an earlier listing
 * @param limit how many keys a page has, 1 to 1000 ({@code null} for 1000); a page ends after a
 *     key's last version
 */
public record BucketListVersionsOptions(String prefix, String cursor, Integer limit) {
  /** No options. */
  public static BucketListVersionsOptions defaults() {
    return new BucketListVersionsOptions(null, null, null);
  }

  /** These options with a prefix. */
  public BucketListVersionsOptions withPrefix(String value) {
    return new BucketListVersionsOptions(value, cursor, limit);
  }

  /** These options with a cursor. */
  public BucketListVersionsOptions withCursor(String value) {
    return new BucketListVersionsOptions(prefix, value, limit);
  }

  /** These options with a page size in keys. */
  public BucketListVersionsOptions withLimit(int value) {
    return new BucketListVersionsOptions(prefix, cursor, value);
  }
}
