package com.opngw.sdk;

import java.util.Objects;

/**
 * A Durable Object's id: 64 lowercase hex digits ({@link #toString()}), and the name it was made
 * from. Ids are made by {@link DurableObjectNamespace#idFromName(String)}, {@link
 * DurableObjectNamespace#newUniqueId()} and {@link DurableObjectNamespace#idFromString(String)};
 * two ids are equal when their hex forms are.
 */
public final class DurableObjectId {
  private final String hex;
  private final String name;

  private DurableObjectId(String hex, String name) {
    this.hex = hex;
    this.name = name;
  }

  /**
   * An id from its hex form and name without checking it; class hosts use it for the ids the proxy
   * delivers. Clients use the namespace's {@code idFromName}, {@code newUniqueId} and {@code
   * idFromString}.
   *
   * @param hex the id's 64 hex digits
   * @param name the name it was made from, {@code null} for none
   */
  public static DurableObjectId of(String hex, String name) {
    return new DurableObjectId(Objects.requireNonNull(hex, "hex"), name);
  }

  /** The name the id was made from, {@code null} for ids not made by name. */
  public String name() {
    return name;
  }

  /** Whether both are the same object's id (Cloudflare's {@code equals}). */
  public boolean equals(DurableObjectId other) {
    return other != null && hex.equals(other.hex);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof DurableObjectId other && equals(other);
  }

  @Override
  public int hashCode() {
    return hex.hashCode();
  }

  /** The id's 64 lowercase hex digits. */
  @Override
  public String toString() {
    return hex;
  }
}
