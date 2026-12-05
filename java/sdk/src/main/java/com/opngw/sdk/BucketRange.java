package com.opngw.sdk;

/**
 * Part of an object to read ({@link BucketGetOptions#withRange}): {@code length} bytes from {@code
 * offset} ({@code null}: to the end), or the last {@code suffix} bytes. A range outside the object
 * fails with {@link RangeNotSatisfiableException} (with the object's size).
 *
 * @param offset the first byte
 * @param length how many bytes; {@code null} for the rest
 * @param suffix the last bytes instead of an offset and length; {@code null} for none
 */
public record BucketRange(long offset, Long length, Long suffix) {
  /** The object from {@code offset} to its end. */
  public static BucketRange from(long offset) {
    return new BucketRange(offset, null, null);
  }

  /** {@code length} bytes from {@code offset}. */
  public static BucketRange of(long offset, long length) {
    return new BucketRange(offset, length, null);
  }

  /** The last {@code length} bytes. */
  public static BucketRange suffix(long length) {
    return new BucketRange(0, null, length);
  }

  /**
   * The {@code Range} header.
   *
   * @throws IllegalArgumentException for negative numbers, an empty range, or a suffix with an
   *     offset or length
   */
  public String header() {
    if (offset < 0 || (length != null && length < 0) || (suffix != null && suffix < 0)) {
      throw new IllegalArgumentException("a range has no negative numbers");
    }
    if (suffix != null) {
      if (offset != 0 || length != null) {
        throw new IllegalArgumentException("a suffix range has no offset or length");
      }
      return "bytes=-" + suffix;
    }
    if (length == null) {
      return "bytes=" + offset + "-";
    }
    if (length == 0) {
      throw new IllegalArgumentException("a range has at least one byte");
    }
    return "bytes=" + offset + "-" + (offset + length - 1);
  }
}
