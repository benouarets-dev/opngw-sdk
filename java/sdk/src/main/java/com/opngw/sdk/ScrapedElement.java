package com.opngw.sdk;

import java.util.List;

/**
 * One element a selector of {@link Browser#scrape(Object)} matched.
 *
 * @param text its text
 * @param html its inner HTML
 * @param attributes its attributes
 * @param height its height in pixels
 * @param width its width in pixels
 * @param top its distance from the top in pixels
 * @param left its distance from the left in pixels
 */
public record ScrapedElement(
    String text,
    String html,
    List<ScrapedAttribute> attributes,
    double height,
    double width,
    double top,
    double left) {
  /** An element; the list is copied. */
  public ScrapedElement {
    attributes = List.copyOf(attributes);
  }
}
