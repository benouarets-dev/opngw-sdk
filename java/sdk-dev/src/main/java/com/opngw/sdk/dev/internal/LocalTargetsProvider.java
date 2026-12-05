package com.opngw.sdk.dev.internal;

import com.opngw.sdk.BindingConfig;
import com.opngw.sdk.Kind;
import com.opngw.sdk.LocalTargets;
import com.opngw.sdk.dev.DevBinding;
import com.opngw.sdk.dev.DevRuntime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serves a binding configured with {@code file} (SQLite) or {@code memory} (bucket, KV, queue) on a
 * dev runtime of its own, for the life of the process (the SDK's {@link LocalTargets} service).
 */
public final class LocalTargetsProvider implements LocalTargets {
  private static final ReentrantLock LOCK = new ReentrantLock();
  private static final List<DevRuntime> RUNNING = new ArrayList<>();

  /** The service's provider. */
  public LocalTargetsProvider() {}

  @Override
  public String serve(String name, BindingConfig config) {
    DevBinding binding;
    String kind = config.kind();
    if (kind.equals(Kind.SQLITE) && config.file() != null && !config.file().isEmpty()) {
      binding = DevBinding.builder(Kind.SQLITE).file(config.file()).build();
    } else if ((kind.equals(Kind.BUCKET) || kind.equals(Kind.KV) || kind.equals(Kind.QUEUE))
        && config.memory()) {
      binding = DevBinding.of(kind);
    } else {
      throw new IllegalArgumentException(
          "dev: a "
              + kind
              + " binding has no local target (file is for sqlite, memory for bucket, kv and"
              + " queue)");
    }
    DevRuntime runtime = DevRuntime.builder().binding(name, binding).start();
    LOCK.lock();
    try {
      RUNNING.add(runtime);
    } finally {
      LOCK.unlock();
    }
    return runtime.url();
  }
}
