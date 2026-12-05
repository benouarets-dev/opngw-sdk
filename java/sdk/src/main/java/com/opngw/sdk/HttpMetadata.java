package com.opngw.sdk;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The HTTP headers stored with an object (R2's {@code httpMetadata}); {@code null} for a header
 * that is not set.
 *
 * <pre>{@code
 * HttpMetadata.none().withContentType("application/pdf").withCacheControl("max-age=60")
 * }</pre>
 *
 * @param contentType {@code content-type}
 * @param contentLanguage {@code content-language}
 * @param contentDisposition {@code content-disposition}
 * @param contentEncoding {@code content-encoding} (bodies come back as stored, not decoded)
 * @param cacheControl {@code cache-control}
 */
public record HttpMetadata(
    String contentType,
    String contentLanguage,
    String contentDisposition,
    String contentEncoding,
    String cacheControl) {
  private static final HttpMetadata NONE = new HttpMetadata(null, null, null, null, null);

  /** No headers. */
  public static HttpMetadata none() {
    return NONE;
  }

  /** This metadata with a content type. */
  public HttpMetadata withContentType(String value) {
    return new HttpMetadata(
        value, contentLanguage, contentDisposition, contentEncoding, cacheControl);
  }

  /** This metadata with a content language. */
  public HttpMetadata withContentLanguage(String value) {
    return new HttpMetadata(contentType, value, contentDisposition, contentEncoding, cacheControl);
  }

  /** This metadata with a content disposition. */
  public HttpMetadata withContentDisposition(String value) {
    return new HttpMetadata(contentType, contentLanguage, value, contentEncoding, cacheControl);
  }

  /** This metadata with a content encoding. */
  public HttpMetadata withContentEncoding(String value) {
    return new HttpMetadata(contentType, contentLanguage, contentDisposition, value, cacheControl);
  }

  /** This metadata with a cache control. */
  public HttpMetadata withCacheControl(String value) {
    return new HttpMetadata(
        contentType, contentLanguage, contentDisposition, contentEncoding, value);
  }

  /** The metadata as response headers (those set, not empty), e.g. to serve the object. */
  public Map<String, String> headers() {
    Map<String, String> out = new LinkedHashMap<>();
    put(out, "Content-Type", contentType);
    put(out, "Content-Language", contentLanguage);
    put(out, "Content-Disposition", contentDisposition);
    put(out, "Content-Encoding", contentEncoding);
    put(out, "Cache-Control", cacheControl);
    return out;
  }

  private static void put(Map<String, String> out, String name, String value) {
    if (value != null && !value.isEmpty()) {
      out.put(name, value);
    }
  }
}
