package com.opngw.sdk.objects;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** One live object of a class host: its instance, state, events in flight and eviction timer. */
final class Instance {
  final String key;
  final ObjectHost host;
  final ReentrantLock lock = new ReentrantLock();
  final CountDownLatch ready = new CountDownLatch(1);
  volatile Throwable error;
  volatile DurableObject object;
  volatile State state;
  volatile CountDownLatch gate;
  private int active;
  private int busy;
  private boolean dead;
  private ScheduledFuture<?> timer;

  Instance(String key, ObjectHost host) {
    this.key = key;
    this.host = host;
  }

  /** Counts an event in, unless the instance is gone; stops its eviction timer. */
  boolean enter() {
    lock.lock();
    try {
      if (dead) {
        return false;
      }
      active++;
      if (timer != null) {
        timer.cancel(false);
        timer = null;
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  boolean dead() {
    lock.lock();
    try {
      return dead;
    } finally {
      lock.unlock();
    }
  }

  /** Counts an event out. */
  void release() {
    lock.lock();
    try {
      active--;
    } finally {
      lock.unlock();
    }
    idle();
  }

  /** Counts work of waitUntil in. */
  void busy() {
    lock.lock();
    try {
      busy++;
    } finally {
      lock.unlock();
    }
  }

  /** Counts work of waitUntil out. */
  void done() {
    lock.lock();
    try {
      busy--;
    } finally {
      lock.unlock();
    }
    idle();
  }

  /** With nothing in flight: closes a dead instance's storage, or starts the eviction timer. */
  void idle() {
    boolean close;
    lock.lock();
    try {
      if (active > 0 || busy > 0) {
        return;
      }
      close = dead;
      if (!dead) {
        if (timer != null) {
          timer.cancel(false);
        }
        timer = host.schedule(this::evict, host.evictAfter().toNanos(), TimeUnit.NANOSECONDS);
      }
    } finally {
      lock.unlock();
    }
    if (close) {
      closeStorage();
    }
  }

  /** Evicts the instance when it is still idle (workerd's 10 s after its last event). */
  void evict() {
    lock.lock();
    try {
      if (active > 0 || busy > 0 || dead) {
        return;
      }
      dead = true;
    } finally {
      lock.unlock();
    }
    host.drop(this);
    closeStorage();
  }

  /** Drops the instance (a failed blockConcurrencyWhile); its storage closes when it is idle. */
  void reset() {
    lock.lock();
    try {
      dead = true;
    } finally {
      lock.unlock();
    }
    host.drop(this);
    idle();
  }

  /** Closes the instance at once (the host closes). */
  void close() {
    lock.lock();
    try {
      dead = true;
      if (timer != null) {
        timer.cancel(false);
        timer = null;
      }
    } finally {
      lock.unlock();
    }
    closeStorage();
  }

  private void closeStorage() {
    State s = state;
    if (s != null) {
      s.storage().close();
    }
  }
}
