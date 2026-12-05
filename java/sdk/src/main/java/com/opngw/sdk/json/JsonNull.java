package com.opngw.sdk.json;

/** JSON {@code null}. */
public enum JsonNull implements JsonValue {
  /** The one {@code null}. */
  INSTANCE;

  @Override
  public String toString() {
    return "null";
  }
}
