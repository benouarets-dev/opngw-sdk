package com.opngw.sdk;

/**
 * Options of {@link Bucket#list(BucketListOptions)} and {@link Bucket#listAll(BucketListOptions)}.
 *
 * @param prefix only keys that start with it
 * @param delimiter groups keys up to it into {@link BucketListing#delimitedPrefixes()} ("folders")
 * @param cursor continues an earlier listing
 * @param limit the page size, 1 to 1000; {@code null} for 1000
 */
public record BucketListOptions(String prefix, String delimiter, String cursor, Integer limit) {
  /** No options: the first 1000 objects. */
  public static BucketListOptions defaults() {
    return new BucketListOptions(null, null, null, null);
  }

  /** These options with a prefix. */
  public BucketListOptions withPrefix(String value) {
    return new BucketListOptions(value, delimiter, cursor, limit);
  }

  /** These options with a delimiter. */
  public BucketListOptions withDelimiter(String value) {
    return new BucketListOptions(prefix, value, cursor, limit);
  }

  /** These options with a cursor. */
  public BucketListOptions withCursor(String value) {
    return new BucketListOptions(prefix, delimiter, value, limit);
  }

  /** These options with a page size. */
  public BucketListOptions withLimit(int value) {
    return new BucketListOptions(prefix, delimiter, cursor, value);
  }
}
