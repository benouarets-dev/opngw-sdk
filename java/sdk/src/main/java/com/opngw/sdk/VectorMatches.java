package com.opngw.sdk;

import java.util.List;

/**
 * What a query found, best first.
 *
 * @param count the number of matches
 * @param matches the matches
 */
public record VectorMatches(long count, List<VectorMatch> matches) {
  /** Matches; the list is copied. */
  public VectorMatches {
    matches = List.copyOf(matches);
  }
}
