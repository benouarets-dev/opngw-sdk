package com.opngw.sdk.dev;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A request's conditions on an object ({@code if-match}, {@code if-none-match}, {@code
 * if-unmodified-since}, {@code if-modified-since}), checked like the bindings proxy: RFC 9110's
 * order, dates to the second, a date condition needs an object.
 */
record Conditions(
    String ifMatch, String ifNoneMatch, String ifUnmodifiedSince, String ifModifiedSince) {
  private static final Pattern RANGE = Pattern.compile("^bytes=(\\d*)-(\\d*)$");

  static Conditions of(Map<String, String> headers) {
    return new Conditions(
        headers.getOrDefault("if-match", ""),
        headers.getOrDefault("if-none-match", ""),
        headers.getOrDefault("if-unmodified-since", ""),
        headers.getOrDefault("if-modified-since", ""));
  }

  boolean empty() {
    return ifMatch.isEmpty()
        && ifNoneMatch.isEmpty()
        && ifUnmodifiedSince.isEmpty()
        && ifModifiedSince.isEmpty();
  }

  static boolean etagListed(String list, String etag) {
    for (String item : list.split(",", -1)) {
      String t = item.trim();
      if (t.startsWith("W/")) {
        t = t.substring(2);
      }
      if (item.trim().equals("*") || strip(t).equals(etag)) {
        return true;
      }
    }
    return false;
  }

  private static String strip(String t) {
    int a = 0;
    int b = t.length();
    while (a < b && t.charAt(a) == '"') {
      a++;
    }
    while (b > a && t.charAt(b - 1) == '"') {
      b--;
    }
    return t.substring(a, b);
  }

  /**
   * 0 when the conditions hold, else 412, or 304 on a read.
   *
   * @param current the object's current version ({@code null} for none)
   * @param write whether the request writes (a failed if-none-match is then 412)
   */
  int evaluate(State.Obj current, boolean write) {
    long unmodified = -1;
    long modified = -1;
    if (!ifUnmodifiedSince.isEmpty()) {
      unmodified = Util.httpSeconds(ifUnmodifiedSince, "if-unmodified-since");
    }
    if (!ifModifiedSince.isEmpty()) {
      modified = Util.httpSeconds(ifModifiedSince, "if-modified-since");
    }
    long uploaded = current == null ? 0 : Math.floorDiv(current.uploaded(), 1000);
    if (!ifMatch.isEmpty()) {
      if (current == null || !etagListed(ifMatch, current.etag())) {
        return 412;
      }
    } else if (unmodified >= 0 && (current == null || uploaded > unmodified)) {
      return 412;
    }
    int notModified = write ? 412 : 304;
    if (!ifNoneMatch.isEmpty()) {
      if (current != null && etagListed(ifNoneMatch, current.etag())) {
        return notModified;
      }
    } else if (modified >= 0 && (current == null || uploaded <= modified)) {
      return notModified;
    }
    return 0;
  }

  /**
   * Reads {@code bytes=a-b}, {@code bytes=a-} or {@code bytes=-n} against a size: {start, end}, or
   * {@code null} when it cannot be satisfied.
   */
  static long[] parseRange(String header, long size) {
    Matcher m = RANGE.matcher(header.trim());
    if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) {
      return null;
    }
    long start;
    long end;
    try {
      if (m.group(1).isEmpty()) {
        start = Math.max(0, size - Long.parseLong(m.group(2)));
        end = size - 1;
      } else {
        start = Long.parseLong(m.group(1));
        end = m.group(2).isEmpty() ? size - 1 : Math.min(Long.parseLong(m.group(2)), size - 1);
      }
    } catch (NumberFormatException e) {
      return null;
    }
    if (start >= size || end < start) {
      return null;
    }
    return new long[] {start, end};
  }
}
