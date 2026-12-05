package com.opngw.sdk;

/**
 * JavaScript's {@code undefined} among the values of Durable Object RPC (opngw ADR-0121 §4): what a
 * method without a result returns, and a value of its own in arrays and maps. Its only value is
 * {@link #INSTANCE}.
 */
public final class Undefined {
  /** JavaScript's {@code undefined}. */
  public static final Undefined INSTANCE = new Undefined();

  private Undefined() {}

  @Override
  public String toString() {
    return "undefined";
  }
}
