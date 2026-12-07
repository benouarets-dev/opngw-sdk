package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Errors;
import com.opngw.sdk.internal.Response;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.Json;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * An Analytics Engine dataset (opngw ADR-0140): data points written into a dataset of the tenant,
 * like Cloudflare Workers Analytics Engine's {@code analytics_engine_datasets}. Data is read with
 * the control plane's SQL API, never through the binding. Safe for concurrent use.
 *
 * <p>{@link #writeDataPoint} is fire-and-forget: it checks the point with Cloudflare's limits, then
 * sends it on a virtual thread together with the other points written meanwhile (at most 250 per
 * request). Failed sends are logged ({@code System.Logger} {@code com.opngw.sdk}), never thrown.
 * {@link #flush} waits for everything written so far.
 *
 * <pre>{@code
 * AnalyticsEngineDataset events = env.analyticsEngine("events");
 * events.writeDataPoint(DataPoint.builder().index("user-1").blob("GET").addDouble(12.5).build());
 * events.flush();
 * }</pre>
 */
public final class AnalyticsEngineDataset {
  private static final int MAX_BLOBS = 20;
  private static final int MAX_DOUBLES = 20;
  private static final int MAX_INDEXES = 1;
  private static final int MAX_INDEX_BYTES = 96;
  private static final int MAX_BLOB_BYTES = 16_000;
  private static final int MAX_POINTS = 250;
  private static final System.Logger LOG = System.getLogger("com.opngw.sdk");

  private final Env env;
  private final String name;
  private final BindingConfig config;
  private final Executor executor;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition idle = lock.newCondition();
  private final List<Map<String, Object>> pending = new ArrayList<>();
  private boolean running;

  AnalyticsEngineDataset(Env env, String name, BindingConfig config) {
    this(env, name, config, r -> Thread.ofVirtual().name("opngw-analytics-engine").start(r));
  }

  AnalyticsEngineDataset(Env env, String name, BindingConfig config, Executor executor) {
    this.env = env;
    this.name = name;
    this.config = config;
    this.executor = executor;
  }

  /** The binding's name. */
  public String name() {
    return name;
  }

  /**
   * Checks the point and sends it in the background; failed sends are logged.
   *
   * @throws InvalidRequestException with Cloudflare's message when the point breaks a limit
   */
  public void writeDataPoint(DataPoint point) {
    Map<String, Object> wire = check(point);
    boolean start;
    lock.lock();
    try {
      pending.add(wire);
      start = !running;
      running = true;
    } finally {
      lock.unlock();
    }
    if (start) {
      try {
        executor.execute(this::drain);
      } catch (RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "opngw: analytics engine " + name + ": " + e, e);
        lock.lock();
        try {
          pending.clear();
          running = false;
          idle.signalAll();
        } finally {
          lock.unlock();
        }
      }
    }
  }

  /** Waits until every point written so far is sent (or its failure logged). */
  public void flush() {
    lock.lock();
    try {
      while (running) {
        idle.awaitUninterruptibly();
      }
    } finally {
      lock.unlock();
    }
  }

  private void drain() {
    while (true) {
      List<Map<String, Object>> batch;
      lock.lock();
      try {
        if (pending.isEmpty()) {
          running = false;
          idle.signalAll();
          return;
        }
        List<Map<String, Object>> head = pending.subList(0, Math.min(MAX_POINTS, pending.size()));
        batch = new ArrayList<>(head);
        head.clear();
      } finally {
        lock.unlock();
      }
      try {
        send(batch);
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "opngw: analytics engine "
                + name
                + ": "
                + batch.size()
                + " data points not written: "
                + e.getMessage());
      }
    }
  }

  private void send(List<Map<String, Object>> points) {
    String url =
        env.baseUrl(name, config.url())
            + "/v1/analytics_engine/"
            + Transport.segment(name)
            + "/write";
    Call call = new Call("POST", url).binding(name).json(Json.from(Map.of("data_points", points)));
    try (Response response = env.transport().sendOk(call)) {
      response.status();
    }
  }

  private Map<String, Object> check(DataPoint point) {
    if (point == null) {
      point = new DataPoint(null, null, null);
    }
    List<Object> blobs = point.blobs() == null ? List.of() : point.blobs();
    List<Double> doubles = point.doubles() == null ? List.of() : point.doubles();
    List<Object> indexes = point.indexes() == null ? List.of() : point.indexes();
    if (doubles.size() > MAX_DOUBLES) {
      throw invalid("writeDataPoint(): Maximum of " + MAX_DOUBLES + " doubles supported.");
    }
    if (blobs.size() > MAX_BLOBS) {
      throw invalid("writeDataPoint(): Maximum of " + MAX_BLOBS + " blobs supported.");
    }
    if (indexes.size() > MAX_INDEXES) {
      throw invalid("writeDataPoint(): Maximum of " + MAX_INDEXES + " indexes supported.");
    }
    int size = 0;
    for (Object blob : blobs) {
      size += size(blob, "a blob");
    }
    if (size > MAX_BLOB_BYTES) {
      throw invalid(
          "writeDataPoint(): Cumulative size of blobs exceeds " + MAX_BLOB_BYTES + " bytes).");
    }
    if (!indexes.isEmpty() && size(indexes.get(0), "an index") > MAX_INDEX_BYTES) {
      throw invalid("writeDataPoint(): Size of indexes[0] exceeds " + MAX_INDEX_BYTES + " bytes).");
    }
    for (Double d : doubles) {
      if (d == null || !Double.isFinite(d)) {
        throw invalid("writeDataPoint(): doubles are finite numbers");
      }
    }
    Map<String, Object> out = new LinkedHashMap<>();
    if (point.blobs() != null) {
      out.put("blobs", wire(blobs));
    }
    if (point.doubles() != null) {
      out.put("doubles", new ArrayList<>(doubles));
    }
    if (point.indexes() != null) {
      out.put("indexes", wire(indexes));
    }
    return out;
  }

  private int size(Object value, String what) {
    return switch (value) {
      case null -> 0;
      case String s -> s.getBytes(StandardCharsets.UTF_8).length;
      case byte[] b -> b.length;
      default -> throw invalid("writeDataPoint(): " + what + " is a string, bytes or null");
    };
  }

  private static List<Object> wire(List<Object> values) {
    List<Object> out = new ArrayList<>(values.size());
    for (Object v : values) {
      out.add(v instanceof byte[] b ? Map.of("base64", Base64.getEncoder().encodeToString(b)) : v);
    }
    return out;
  }

  private InvalidRequestException invalid(String message) {
    return Errors.invalid(name, message);
  }
}
