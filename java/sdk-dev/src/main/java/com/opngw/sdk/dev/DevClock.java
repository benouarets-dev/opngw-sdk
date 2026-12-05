package com.opngw.sdk.dev;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The dev runtime's time: the real clock ({@link #real()}), or a virtual one ({@link
 * #virtual(Instant)}) that moves only with {@link #set(Instant)} and {@link #advance(Duration)}.
 * Safe for concurrent use.
 */
public final class DevClock {
  private final ReentrantLock lock = new ReentrantLock();
  private final boolean real;
  private Instant now;

  private DevClock(Instant start) {
    this.real = start == null;
    this.now = start;
  }

  /** The wall clock. */
  public static DevClock real() {
    return new DevClock(null);
  }

  /** A virtual clock that starts at {@code start} and moves only when told to. */
  public static DevClock virtual(Instant start) {
    return new DevClock(Objects.requireNonNull(start, "start"));
  }

  /** The clock's time. */
  public Instant now() {
    if (real) {
      return Instant.now();
    }
    lock.lock();
    try {
      return now;
    } finally {
      lock.unlock();
    }
  }

  /** The clock's time in milliseconds since the epoch. */
  public long millis() {
    return now().toEpochMilli();
  }

  /** Whether the clock moves only with {@link #set(Instant)} and {@link #advance(Duration)}. */
  public boolean isVirtual() {
    return !real;
  }

  /** Moves a virtual clock to {@code t} (never backwards); does nothing to the real clock. */
  public void set(Instant t) {
    if (real) {
      return;
    }
    lock.lock();
    try {
      if (t.isAfter(now)) {
        now = t;
      }
    } finally {
      lock.unlock();
    }
  }

  /** Moves a virtual clock by {@code d}. */
  public void advance(Duration d) {
    if (real) {
      return;
    }
    lock.lock();
    try {
      Instant t = now.plus(d);
      if (t.isAfter(now)) {
        now = t;
      }
    } finally {
      lock.unlock();
    }
  }

  @Override
  public String toString() {
    return real ? "DevClock[real]" : "DevClock[" + now() + "]";
  }
}
