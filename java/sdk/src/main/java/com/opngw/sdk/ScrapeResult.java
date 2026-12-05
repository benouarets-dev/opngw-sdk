package com.opngw.sdk;

import java.util.List;

/**
 * What one of {@link Browser#scrape(Object)}'s selectors matched.
 *
 * @param selector the selector
 * @param results the elements it matched
 */
public record ScrapeResult(String selector, List<ScrapedElement> results) {
  /** A result; the list is copied. */
  public ScrapeResult {
    results = List.copyOf(results);
  }
}
