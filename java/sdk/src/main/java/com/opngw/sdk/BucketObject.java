package com.opngw.sdk;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * An object's metadata (R2's {@code R2Object}), from {@link Bucket#head}, {@link Bucket#put} and
 * {@link Bucket#list}; {@link BucketObjectBody} adds the body.
 */
public sealed class BucketObject permits BucketObjectBody {
  private final String key;
  private final long size;
  private final String etag;
  private final Instant uploaded;
  private final HttpMetadata httpMetadata;
  private final Map<String, String> customMetadata;
  private final ObjectRange range;
  private final String versionId;

  BucketObject(
      String key,
      long size,
      String etag,
      Instant uploaded,
      HttpMetadata httpMetadata,
      Map<String, String> customMetadata,
      ObjectRange range,
      String versionId) {
    this.key = key;
    this.size = size;
    this.etag = etag;
    this.uploaded = uploaded;
    this.httpMetadata = httpMetadata == null ? HttpMetadata.none() : httpMetadata;
    this.customMetadata = customMetadata == null ? Map.of() : Map.copyOf(customMetadata);
    this.range = range;
    this.versionId = versionId;
  }

  BucketObject(BucketObject o) {
    this(o.key, o.size, o.etag, o.uploaded, o.httpMetadata, o.customMetadata, o.range, o.versionId);
  }

  /** The key. */
  public String key() {
    return key;
  }

  /** The whole object's size in bytes (also for a ranged get). */
  public long size() {
    return size;
  }

  /** The entity tag without quotes. */
  public String etag() {
    return etag;
  }

  /** The entity tag in quotes, as in the {@code ETag} header. */
  public String httpEtag() {
    return "\"" + etag + "\"";
  }

  /** When it was uploaded (to the second for get and head); {@code null} when unknown. */
  public Instant uploaded() {
    return uploaded;
  }

  /** The HTTP headers stored with it. */
  public HttpMetadata httpMetadata() {
    return httpMetadata;
  }

  /**
   * The {@code x-opngw-meta-<name>} values, names in lower case (empty for objects of a listing).
   */
  public Map<String, String> customMetadata() {
    return customMetadata;
  }

  /** The part a ranged get returned; {@code null} for the whole object. */
  public ObjectRange range() {
    return range;
  }

  /**
   * The version (opngw ADR-0107) from get, head and put once the bucket has had versioning; {@code
   * null} otherwise.
   */
  public String versionId() {
    return versionId;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof BucketObject b
        && b.getClass() == getClass()
        && key.equals(b.key)
        && size == b.size
        && etag.equals(b.etag)
        && Objects.equals(uploaded, b.uploaded)
        && httpMetadata.equals(b.httpMetadata)
        && customMetadata.equals(b.customMetadata)
        && Objects.equals(range, b.range)
        && Objects.equals(versionId, b.versionId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(key, size, etag, uploaded, httpMetadata, customMetadata, range, versionId);
  }

  @Override
  public String toString() {
    return getClass().getSimpleName()
        + "[key="
        + key
        + ", size="
        + size
        + ", etag="
        + etag
        + ", uploaded="
        + uploaded
        + (range == null ? "" : ", range=" + range)
        + (versionId == null ? "" : ", versionId=" + versionId)
        + "]";
  }
}
