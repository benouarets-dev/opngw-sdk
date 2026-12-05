package com.opngw.sdk.objects;

/**
 * What {@link Storage#list(ListOptions)} returns: keys in UTF-8 byte order, as workerd.
 *
 * @param start the first key (inclusive), {@code null} for none
 * @param startAfter the key after which to start (exclusive), {@code null} for none
 * @param end the key to stop before (exclusive), {@code null} for none
 * @param prefix only keys with this prefix, {@code null} for all
 * @param reverse descending order
 * @param limit at most this many entries, {@code null} for all
 */
public record ListOptions(
    String start, String startAfter, String end, String prefix, boolean reverse, Integer limit) {

  /** Every entry, ascending. */
  public static ListOptions defaults() {
    return new ListOptions(null, null, null, null, false, null);
  }

  /** With the first key (inclusive). */
  public ListOptions withStart(String value) {
    return new ListOptions(value, startAfter, end, prefix, reverse, limit);
  }

  /** With the key after which to start (exclusive). */
  public ListOptions withStartAfter(String value) {
    return new ListOptions(start, value, end, prefix, reverse, limit);
  }

  /** With the key to stop before (exclusive). */
  public ListOptions withEnd(String value) {
    return new ListOptions(start, startAfter, value, prefix, reverse, limit);
  }

  /** With a prefix. */
  public ListOptions withPrefix(String value) {
    return new ListOptions(start, startAfter, end, value, reverse, limit);
  }

  /** In descending order. */
  public ListOptions withReverse(boolean value) {
    return new ListOptions(start, startAfter, end, prefix, value, limit);
  }

  /** With a limit. */
  public ListOptions withLimit(Integer value) {
    return new ListOptions(start, startAfter, end, prefix, reverse, value);
  }
}
