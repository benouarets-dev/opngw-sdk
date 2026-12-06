package com.opngw.sdk.dev;

import com.opngw.sdk.BindingConfig;
import com.opngw.sdk.Env;
import com.opngw.sdk.Invocations;
import com.opngw.sdk.Kind;
import com.opngw.sdk.OpngwException;
import com.opngw.sdk.Workflow;
import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonArray;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNull;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonString;
import com.opngw.sdk.json.JsonValue;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A local opngw for development and tests: SQLite bindings on files or in memory (D1's semantics,
 * sessions on the one file), buckets with conditions, ranges, metadata and versions, KV with
 * expiration, queues with consumers, retries and dead-letter queues, cron, workflows on a {@link
 * WorkflowEngine}, email kept as {@code .eml} files, vector indexes, low-fidelity images, service
 * and PostgreSQL bindings, all behind a bindings RPC server (version 1), so the SDK in this process
 * ({@link #env()}), any other SDK, or a container ({@link #environ()}) uses it unchanged. Cron
 * fires and queue batches reach an {@link InvocationTarget} in this process or a component's URL,
 * on a real or virtual {@link DevClock} ({@link #tick()}, {@link #drain()}, {@link #run()}).
 *
 * <pre>{@code
 * try (DevRuntime dev = DevRuntime.builder()
 *     .dir(".opngw/dev")
 *     .binding("db", DevBinding.of(Kind.SQLITE))
 *     .binding("jobs", DevBinding.builder(Kind.QUEUE).consumer(DevConsumer.defaults()).build())
 *     .invocations(target)
 *     .start()) {
 *   Env env = dev.env();
 *   env.queue("jobs").send(Map.of("id", 1));
 *   dev.drain();
 * }
 * }</pre>
 *
 * <p>Workflows run in this process when the {@link Invocations} given to {@link
 * Builder#invocations(Invocations)} has them (on the runtime's clock), else each call goes to the
 * invocations target ({@code POST /.opngw/v1/workflow}). Browser, stream and media bindings are
 * listed (for discovery) and their calls answer 501 {@code unsupported_in_dev}: browsers run on
 * opngw runners only, stream and media bindings on opngw's control plane (ADR-0131). Safe for
 * concurrent use.
 */
public final class DevRuntime implements AutoCloseable {
  /** The largest object the dev runtime keeps (it holds bodies in SQLite). */
  static final int MAX_OBJECT = 512 << 20;

  /** The invocation token variable of a component. */
  static final String TOKEN_VARIABLE = "OPNGW_INVOCATION_TOKEN";

  private static final Map<String, String> AREAS =
      Map.ofEntries(
          Map.entry("sqlite", Kind.SQLITE),
          Map.entry("buckets", Kind.BUCKET),
          Map.entry("postgres", Kind.POSTGRES),
          Map.entry("service", Kind.SERVICE),
          Map.entry("kv", Kind.KV),
          Map.entry("queue", Kind.QUEUE),
          Map.entry("workflow", Kind.WORKFLOW),
          Map.entry("email", Kind.EMAIL),
          Map.entry("vectorize", Kind.VECTORIZE),
          Map.entry("images", Kind.IMAGES),
          Map.entry("analytics_engine", Kind.ANALYTICS_ENGINE));

  private static final Set<String> SERVED =
      Set.of(
          Kind.SQLITE,
          Kind.BUCKET,
          Kind.KV,
          Kind.QUEUE,
          Kind.SERVICE,
          Kind.POSTGRES,
          Kind.WORKFLOW,
          Kind.EMAIL,
          Kind.VECTORIZE,
          Kind.IMAGES,
          Kind.BROWSER,
          Kind.STREAM,
          Kind.MEDIA,
          Kind.REALTIME,
          Kind.ANALYTICS_ENGINE);

  private static final Set<String> HOP_BY_HOP =
      Set.of("host", "connection", "transfer-encoding", "content-length", "expect", "upgrade");

  /** A binding with what the runtime keeps for it. */
  private record Bound(
      String name,
      DevBinding config,
      SqliteDb sqlite,
      State.QueueSettings queue,
      WorkflowEngine engine,
      Mail mail,
      VectorIndex vectors) {}

  /** An answer of the bindings RPC. */
  record Reply(int status, Map<String, String> headers, byte[] body) {}

  private final String dir;
  private final DevClock clock;
  private final String token;
  private final List<Cron> crons;
  private final InvocationTarget invocations;
  private final Invocations sdkInvocations;
  private final String target;
  private final State state;
  private final HttpClient http;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<String, Bound> bindings = new TreeMap<>();
  private final Map<String, Instant> fired = new HashMap<>();
  private final BlockingQueue<Boolean> kick = new ArrayBlockingQueue<>(1);
  private final HttpServer server;
  private final ExecutorService executor;
  private final String url;
  private volatile boolean closed;

  private DevRuntime(Builder b) {
    this.dir = b.dir;
    this.clock = b.clock != null ? b.clock : DevClock.real();
    List<Cron> parsed = new ArrayList<>();
    for (String expr : b.crons) {
      parsed.add(Cron.parse(expr));
    }
    this.crons = List.copyOf(parsed);
    this.invocations = b.invocations;
    this.sdkInvocations = b.sdkInvocations;
    this.target = b.target;
    String t = b.token;
    if (t == null || t.isEmpty()) {
      t = System.getenv(TOKEN_VARIABLE);
    }
    if (t == null || t.isEmpty()) {
      t = Util.hex(24);
    }
    this.token = t;
    this.http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .proxy(HttpClient.Builder.NO_PROXY)
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    this.state = new State(dir, clock);
    try {
      for (Map.Entry<String, DevBinding> e : new TreeMap<>(b.bindings).entrySet()) {
        add(e.getKey(), e.getValue());
      }
      this.server = HttpServer.create(new InetSocketAddress(b.host, b.port), 0);
    } catch (IOException | RuntimeException e) {
      closeStores();
      if (e instanceof IOException io) {
        throw new UncheckedIOException("dev: listen " + b.host + ":" + b.port, io);
      }
      throw (RuntimeException) e;
    }
    this.executor = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(executor);
    server.createContext("/", this::exchange);
    server.start();
    String host = b.host.equals("0.0.0.0") || b.host.isEmpty() ? "127.0.0.1" : b.host;
    if (host.contains(":") && !host.startsWith("[")) {
      host = "[" + host + "]";
    }
    this.url = "http://" + host + ":" + server.getAddress().getPort();
  }

  /** A builder for a runtime. */
  public static Builder builder() {
    return new Builder();
  }

  private void add(String name, DevBinding b) {
    if (name == null || name.isEmpty()) {
      throw new IllegalArgumentException("dev: a binding needs a name");
    }
    if (!SERVED.contains(b.kind())) {
      throw new IllegalArgumentException(
          "dev: binding " + name + ": kind \"" + b.kind() + "\" is not served by the dev runtime");
    }
    if (b.consumer() != null && !b.kind().equals(Kind.QUEUE)) {
      throw new IllegalArgumentException("dev: binding " + name + ": only a queue has a consumer");
    }
    SqliteDb sqlite = null;
    WorkflowEngine engine = null;
    Mail mail = null;
    VectorIndex vectors = null;
    switch (b.kind()) {
      case Kind.WORKFLOW -> engine = engine(name, b);
      case Kind.EMAIL -> {
        Mail.checkBinding(name, b);
        mail = new Mail(name, b, dir, clock);
      }
      case Kind.VECTORIZE -> {
        VectorIndex.checkBinding(name, b);
        vectors = new VectorIndex(state, name, b);
      }
      default -> {
        // no state of its own
      }
    }
    if (b.kind().equals(Kind.SQLITE)) {
      String file = b.file();
      if (file == null && dir != null) {
        file = Path.of(dir, name + ".sqlite").toString();
      }
      sqlite = new SqliteDb(file);
    }
    DevConsumer c = b.consumer();
    State.QueueSettings settings =
        new State.QueueSettings(
            c != null ? c.retries() : 3,
            c != null ? c.retryDelay().toMillis() : 0,
            c != null ? c.deadLetter() : null,
            b.deliveryDelay().toMillis());
    lock.lock();
    try {
      bindings.put(name, new Bound(name, b, sqlite, settings, engine, mail, vectors));
    } finally {
      lock.unlock();
    }
  }

  /**
   * A workflow binding's engine: the workflow in this process when the SDK's {@link Invocations}
   * has it, else calls of the invocations target.
   */
  private WorkflowEngine engine(String name, DevBinding b) {
    String workflow = b.workflow() != null ? b.workflow() : name;
    WorkflowEngine.Builder e =
        WorkflowEngine.builder().name(workflow).retries(b.retries()).clock(clock);
    Workflow found = sdkInvocations != null ? sdkInvocations.workflowFor(workflow) : null;
    if (found != null) {
      return e.workflow(found).build();
    }
    return e.caller(body -> invoke(InvocationTarget.WORKFLOW_PATH, body)).build();
  }

  /**
   * The engine of a workflow binding.
   *
   * @throws IllegalArgumentException when there is no workflow binding {@code name}
   */
  public WorkflowEngine workflow(String name) {
    Bound b;
    lock.lock();
    try {
      b = bindings.get(name);
    } finally {
      lock.unlock();
    }
    if (b == null || b.engine() == null) {
      throw new IllegalArgumentException("dev: " + name + " is not a workflow binding");
    }
    return b.engine();
  }

  // --- what other processes need -----------------------------------------------------------------

  /** The bindings RPC endpoint ({@code OPNGW_BINDINGS_URL}). */
  public String url() {
    return url;
  }

  /** The invocation token the runtime sends ({@code OPNGW_INVOCATION_TOKEN} of the target). */
  public String token() {
    return token;
  }

  /** The runtime's clock. */
  public DevClock clock() {
    return clock;
  }

  private List<Bound> bound() {
    lock.lock();
    try {
      return List.copyOf(bindings.values());
    } finally {
      lock.unlock();
    }
  }

  private JsonObject discovery() {
    JsonObject.Builder out = JsonObject.builder();
    for (Bound b : bound()) {
      Map<String, JsonValue> fields = new TreeMap<>();
      fields.put("kind", new JsonString(b.config().kind()));
      if (b.engine() != null) {
        fields.put("workflow", new JsonString(b.engine().name()));
      }
      if (b.config().kind().equals(Kind.VECTORIZE)) {
        Integer d = b.config().dimensions();
        fields.put("dimensions", d == null ? JsonNull.INSTANCE : JsonNumber.of(d.longValue()));
        fields.put(
            "metric", new JsonString(b.config().metric() != null ? b.config().metric() : "cosine"));
      }
      if (b.config().kind().equals(Kind.ANALYTICS_ENGINE)) {
        fields.put("dataset", new JsonString(AnalyticsEngine.dataset(b.name(), b.config())));
      }
      out.put(b.name(), new JsonObject(fields));
    }
    return out.build();
  }

  /** The value for {@code OPNGW_BINDINGS}: the bindings' kinds, compact JSON with sorted keys. */
  public String bindingsJson() {
    return Json.write(discovery());
  }

  /**
   * The variables a component (a container, another process) needs to use the runtime: {@code
   * OPNGW_BINDINGS_URL}, {@code OPNGW_BINDINGS} and {@code OPNGW_INVOCATION_TOKEN}. A container
   * reaches a runtime on the host through host.docker.internal: start it on {@code 0.0.0.0} and
   * replace the host of the URL.
   */
  public Map<String, String> environ() {
    Map<String, String> out = new LinkedHashMap<>();
    out.put("OPNGW_BINDINGS_URL", url);
    out.put("OPNGW_BINDINGS", bindingsJson());
    out.put(TOKEN_VARIABLE, token);
    return out;
  }

  /** An SDK environment whose bindings are the runtime's (close it when done). */
  public Env env() {
    Env.Builder b = Env.builder().url(url).environment(Map.of());
    for (Bound x : bound()) {
      BindingConfig.Builder c = BindingConfig.builder(x.config().kind());
      if (x.config().kind().equals(Kind.POSTGRES)) {
        c.connectionString(x.config().connectionString());
      }
      if (x.config().kind().equals(Kind.WORKFLOW)) {
        c.workflow(x.config().workflow() != null ? x.config().workflow() : x.name());
      }
      b.binding(x.name(), c.build());
    }
    return b.build();
  }

  // --- invocations -------------------------------------------------------------------------------

  /** Sends an invocation to the target: the {@link InvocationTarget} or the target URL. */
  private InvocationTarget.Answer invoke(String path, byte[] body) throws Exception {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    headers.put("content-type", List.of("application/json"));
    headers.put("authorization", List.of("Bearer " + token));
    if (invocations != null) {
      return Objects.requireNonNull(
          invocations.invoke(path, Map.copyOf(headers), body.clone()), "the target's answer");
    }
    if (target == null || target.isEmpty()) {
      throw new IllegalStateException(
          "dev: no invocations target (DevRuntime.Builder.invocations or target)");
    }
    String base = target;
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofMinutes(15))
            .header("content-type", "application/json")
            .header("authorization", "Bearer " + token)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    HttpResponse<InputStream> response =
        http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream in = response.body()) {
      return new InvocationTarget.Answer(response.statusCode(), in.readNBytes(4 << 20));
    }
  }

  /**
   * Fires a cron trigger now, as opngw's scheduler does ({@code POST /.opngw/v1/scheduled} with the
   * start of the current minute).
   *
   * @throws IllegalStateException when the target fails or answers anything but 200
   */
  public void scheduled(String cron) {
    fire(cron, clock.now().truncatedTo(ChronoUnit.MINUTES));
  }

  private void fire(String cron, Instant at) {
    byte[] body =
        Json.writeBytes(
            JsonObject.builder()
                .put("cron", cron)
                .put("scheduled_time", at.toEpochMilli())
                .build());
    InvocationTarget.Answer answer;
    try {
      answer = invoke(InvocationTarget.SCHEDULED_PATH, body);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("dev: cron \"" + cron + "\": interrupted", e);
    } catch (Exception e) {
      throw new IllegalStateException("dev: cron \"" + cron + "\": " + e.getMessage(), e);
    }
    if (answer.status() != 200) {
      throw new IllegalStateException(
          "dev: cron \""
              + cron
              + "\": status "
              + answer.status()
              + ": "
              + new String(answer.body(), StandardCharsets.UTF_8));
    }
  }

  private Bound lookupQueue(String name) {
    Bound b;
    lock.lock();
    try {
      b = bindings.get(name);
    } finally {
      lock.unlock();
    }
    if (b == null || !b.config().kind().equals(Kind.QUEUE)) {
      throw new IllegalArgumentException("dev: no queue " + name);
    }
    return b;
  }

  /**
   * Hands one batch of a queue with a consumer to the invocations target, with opngw's semantics:
   * ids neither acknowledged nor retried are acknowledged, any answer but 200 retries the whole
   * batch, a message retried after its last allowed attempt moves to the dead-letter queue (or is
   * deleted). Without visible messages it returns a delivery of 0 messages.
   *
   * @throws IllegalArgumentException when there is no such queue or it has no consumer
   */
  public Delivery deliverQueue(String name) {
    Bound b = lookupQueue(name);
    DevConsumer consumer = b.config().consumer();
    if (consumer == null) {
      throw new IllegalArgumentException("dev: queue " + name + " has no consumer");
    }
    try {
      List<JsonObject> messages =
          state.queuePull(name, consumer.batchSize(), 15 * 60_000L, b.queue());
      if (messages.isEmpty()) {
        return Delivery.NONE;
      }
      Map<String, String> leases = new LinkedHashMap<>();
      List<JsonValue> wire = new ArrayList<>();
      for (JsonObject m : messages) {
        leases.put(m.getString("id"), m.getString("lease_id"));
        Map<String, JsonValue> members = new LinkedHashMap<>(m.members());
        members.remove("lease_id");
        wire.add(new JsonObject(members));
      }
      byte[] body =
          Json.writeBytes(
              JsonObject.builder()
                  .put("version", 1)
                  .put("queue", name)
                  .put("messages", new JsonArray(wire))
                  .build());
      String error = null;
      JsonObject answer = null;
      try {
        InvocationTarget.Answer a = invoke(InvocationTarget.QUEUE_PATH, body);
        if (a.status() != 200) {
          error = "status " + a.status() + ": " + new String(a.body(), StandardCharsets.UTF_8);
        } else {
          try {
            if (Json.parse(a.body()) instanceof JsonObject o) {
              answer = o;
            }
          } catch (JsonException e) {
            // not an answer
          }
          if (answer == null) {
            error = "the answer is not a queue answer";
          }
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        error = "interrupted";
      } catch (Exception e) {
        error = e.getMessage() != null ? e.getMessage() : e.toString();
      }
      List<String> acks = new ArrayList<>();
      List<State.LeaseRetry> retries = new ArrayList<>();
      if (answer == null) {
        for (String lease : leases.values()) {
          retries.add(new State.LeaseRetry(lease, null));
        }
      } else {
        error = answer.get("error") instanceof JsonString s ? s.value() : null;
        Map<String, Boolean> retried = new HashMap<>();
        if (answer.get("retry") instanceof JsonArray list) {
          for (JsonValue r : list.elements()) {
            String id = r.get("id") instanceof JsonString s ? s.value() : null;
            if (id != null && leases.containsKey(id) && !retried.containsKey(id)) {
              retried.put(id, true);
              Long delay;
              try {
                delay = State.optionalLong(r, "delay_seconds", "delay_seconds");
              } catch (Fail f) {
                delay = null;
              }
              retries.add(new State.LeaseRetry(leases.get(id), delay));
            }
          }
        }
        leases.forEach(
            (id, lease) -> {
              if (!retried.containsKey(id)) {
                acks.add(lease);
              }
            });
      }
      int[] settled = state.queueAck(name, acks, retries, b.queue());
      return new Delivery(messages.size(), settled[0], settled[1], error);
    } catch (SQLException e) {
      throw new IllegalStateException("dev: queue " + name + ": " + e.getMessage(), e);
    }
  }

  /**
   * Does the work that is due at the runtime's time, once: cron fires of the current minute (the
   * first tick only notes the minute; fires of the last five minutes are caught up), one batch per
   * queue with a consumer and visible messages, and a call of every due workflow instance. A failed
   * fire or batch does not stop the others.
   *
   * @return whether it did anything
   * @throws IllegalStateException after all the work, when something failed (the first failure as
   *     the cause, the others suppressed)
   */
  public boolean tick() {
    List<RuntimeException> errors = new ArrayList<>();
    boolean did = tick(errors);
    throwAll("tick", errors);
    return did;
  }

  private boolean tick(List<RuntimeException> errors) {
    boolean did = false;
    Instant minute = clock.now().truncatedTo(ChronoUnit.MINUTES);
    for (Cron c : crons) {
      Instant last;
      lock.lock();
      try {
        last = fired.put(c.expression(), minute);
      } finally {
        lock.unlock();
      }
      if (last == null) {
        continue;
      }
      for (Instant t = last.plus(1, ChronoUnit.MINUTES);
          !t.isAfter(minute);
          t = t.plus(1, ChronoUnit.MINUTES)) {
        if (Duration.between(t, minute).compareTo(Duration.ofMinutes(5)) > 0) {
          continue;
        }
        if (c.matches(t)) {
          did = true;
          try {
            fire(c.expression(), t);
          } catch (RuntimeException e) {
            errors.add(e);
          }
        }
      }
    }
    for (Bound b : bound()) {
      if (b.config().consumer() != null) {
        try {
          if (deliverQueue(b.name()).messages() > 0) {
            did = true;
          }
        } catch (RuntimeException e) {
          errors.add(e);
        }
      }
      if (b.engine() != null && b.engine().runDue() > 0) {
        did = true;
      }
    }
    return did;
  }

  private static void throwAll(String what, List<RuntimeException> errors) {
    if (errors.isEmpty()) {
      return;
    }
    IllegalStateException e =
        new IllegalStateException(
            "dev: " + what + ": " + errors.get(0).getMessage(), errors.get(0));
    for (int i = 1; i < errors.size(); i++) {
      e.addSuppressed(errors.get(i));
    }
    throw e;
  }

  /**
   * The earliest time something becomes due (a delayed or retried message, a workflow's sleep or
   * retry), if any.
   */
  private Instant nextDue() {
    Instant next = null;
    for (Bound b : bound()) {
      if (b.engine() != null) {
        for (DevWorkflowInstance i : b.engine().instances()) {
          String s = i.status();
          Instant t = i.nextAt().orElse(null);
          if (t == null || i.ended() || s.equals("paused") || s.equals("waiting")) {
            continue;
          }
          if (next == null || t.isBefore(next)) {
            next = t;
          }
        }
      }
      if (b.config().consumer() == null) {
        continue;
      }
      Long at;
      try {
        at = state.queueNext(b.name());
      } catch (SQLException e) {
        throw new IllegalStateException("dev: queue " + b.name() + ": " + e.getMessage(), e);
      }
      if (at != null) {
        Instant t = Instant.ofEpochMilli(at);
        if (next == null || t.isBefore(next)) {
          next = t;
        }
      }
    }
    return next;
  }

  /** {@link #drain(int)} with at most 10,000 ticks. */
  public void drain() {
    drain(10_000);
  }

  /**
   * Does all work until nothing is left but waits for events and future cron fires: it ticks, and
   * on a virtual clock moves the clock to the next delayed or retried message, workflow sleep or
   * retry. On the real clock it stops when nothing is due now.
   *
   * @param maxTicks bounds the loop
   * @throws IllegalStateException when something failed (after the loop) or the work did not settle
   *     within {@code maxTicks}
   */
  public void drain(int maxTicks) {
    List<RuntimeException> errors = new ArrayList<>();
    for (int n = 0; n < maxTicks; n++) {
      if (tick(errors)) {
        continue;
      }
      Instant next = nextDue();
      if (next == null || !clock.isVirtual() || !next.isAfter(clock.now())) {
        throwAll("drain", errors);
        return;
      }
      clock.set(next);
    }
    errors.add(
        new IllegalStateException("dev: drain did not settle within " + maxTicks + " ticks"));
    throwAll("drain", errors);
  }

  private void wake() {
    kick.offer(Boolean.TRUE);
  }

  /**
   * Ticks every 250 ms (and at once after a send) until the runtime is closed or the thread is
   * interrupted: what opngw's control plane and runners do, in this process. Failures are printed
   * to standard error.
   */
  public void run() {
    while (!closed) {
      try {
        tick();
      } catch (RuntimeException e) {
        if (!closed) {
          System.err.println("opngw dev: " + e.getMessage());
        }
      }
      try {
        kick.poll(250, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** Runs {@link #run()} on a virtual thread; interrupt it or close the runtime to stop it. */
  public Thread spawn() {
    return Thread.ofVirtual().name("opngw-dev-runtime").start(this::run);
  }

  /** Stops the server and closes the databases. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    wake();
    server.stop(0);
    executor.shutdownNow();
    http.shutdownNow();
    closeStores();
  }

  private void closeStores() {
    for (Bound b : bound()) {
      if (b.sqlite() != null) {
        b.sqlite().close();
      }
    }
    state.close();
  }

  @Override
  public String toString() {
    return "DevRuntime[" + url + "]";
  }

  // --- the bindings RPC --------------------------------------------------------------------------

  private void exchange(HttpExchange ex) throws IOException {
    try {
      String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
      byte[] body;
      try (InputStream in = ex.getRequestBody()) {
        body = in.readNBytes(MAX_OBJECT + 1);
      }
      Map<String, String> headers = new HashMap<>();
      ex.getRequestHeaders()
          .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(", ", v)));
      URI uri = ex.getRequestURI();
      String raw = uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
      Reply r = answer(method, raw, headers, body);
      r.headers().forEach((k, v) -> ex.getResponseHeaders().set(k, v));
      int status = r.status();
      boolean noBody = method.equals("HEAD") || status == 204 || status == 304 || status < 200;
      if (noBody || r.body().length == 0) {
        ex.sendResponseHeaders(status, -1);
      } else {
        ex.sendResponseHeaders(status, r.body().length);
        try (OutputStream out = ex.getResponseBody()) {
          out.write(r.body());
        }
      }
    } finally {
      ex.close();
    }
  }

  private static Reply json(int status, JsonValue value, Map<String, String> extra) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("content-type", "application/json");
    if (extra != null) {
      h.putAll(extra);
    }
    return new Reply(status, h, Json.writeBytes(value));
  }

  private static Reply json(int status, JsonValue value) {
    return json(status, value, null);
  }

  /**
   * Answers one call of the bindings RPC: {@code target} is the raw path and query, {@code headers}
   * have lower-case names.
   */
  Reply answer(String method, String target, Map<String, String> headers, byte[] body) {
    try {
      return route(method, target, headers, body);
    } catch (OpngwException e) {
      int status = e.status() != 0 ? e.status() : 400;
      Map<String, String> h = new LinkedHashMap<>();
      h.put("x-opngw-error", e.code());
      Reply error =
          json(
              status,
              JsonObject.builder()
                  .put(
                      "error",
                      JsonObject.builder()
                          .put("code", e.code())
                          .put("message", e.message())
                          .build())
                  .build(),
              h);
      return method.equals("HEAD") ? new Reply(status, error.headers(), new byte[0]) : error;
    } catch (Fail f) {
      Map<String, String> h = new LinkedHashMap<>(f.headers);
      if (f.status == 304) {
        return new Reply(304, h, new byte[0]);
      }
      h.put("x-opngw-error", f.code);
      Reply error =
          json(
              f.status,
              JsonObject.builder()
                  .put(
                      "error",
                      JsonObject.builder()
                          .put("code", f.code)
                          .put("message", f.getMessage())
                          .build())
                  .build(),
              h);
      return method.equals("HEAD") ? new Reply(f.status, error.headers(), new byte[0]) : error;
    } catch (RuntimeException | SQLException e) {
      String message = e.getMessage() != null ? e.getMessage() : e.toString();
      return json(
          502,
          JsonObject.builder()
              .put(
                  "error",
                  JsonObject.builder().put("code", "unavailable").put("message", message).build())
              .build(),
          Map.of("x-opngw-error", "unavailable"));
    }
  }

  private static JsonValue body(byte[] body) {
    if (body.length == 0) {
      return JsonObject.EMPTY;
    }
    try {
      return Json.parse(body);
    } catch (JsonException e) {
      throw Fail.invalid("the body is not valid JSON");
    }
  }

  static void allow(String method, String allowed) {
    if (!List.of(allowed.split(", ")).contains(method)) {
      throw Fail.methodNotAllowed(allowed);
    }
  }

  private static int limit(Map<String, String> query) {
    String text = query.get("limit");
    if (text == null || text.isEmpty()) {
      return 1000;
    }
    int n;
    try {
      n = Integer.parseInt(text);
    } catch (NumberFormatException e) {
      n = 0;
    }
    if (n < 1 || n > 1000) {
      throw Fail.invalid("limit must be 1-1000");
    }
    return n;
  }

  private Bound lookup(String name, String kind) {
    Bound b;
    lock.lock();
    try {
      b = bindings.get(name);
    } finally {
      lock.unlock();
    }
    if (b == null) {
      throw new Fail(404, "binding_not_found", "no binding " + name);
    }
    if (!b.config().kind().equals(kind)) {
      throw new Fail(409, "wrong_kind", name + " is a " + b.config().kind() + " binding");
    }
    return b;
  }

  /** Routes a call of the bindings RPC to its kind. */
  private Reply route(String method, String target, Map<String, String> headers, byte[] body)
      throws SQLException {
    int q = target.indexOf('?');
    String path = q < 0 ? target : target.substring(0, q);
    String rawQuery = q < 0 ? "" : target.substring(q + 1);
    Map<String, String> query = Util.query(rawQuery);
    if (!path.startsWith("/v1/")) {
      throw Fail.unknownCall();
    }
    String rest = path.substring(4);
    if (rest.equals("bindings")) {
      allow(method, "GET");
      return json(200, JsonObject.builder().put("version", 1).put("bindings", discovery()).build());
    }
    int slash = rest.indexOf('/');
    String area = slash < 0 ? rest : rest.substring(0, slash);
    rest = slash < 0 ? "" : rest.substring(slash + 1);
    if (area.equals("browser")) {
      // Browsers run on opngw runners only (ADR-0130).
      throw new Fail(
          501,
          "unsupported_in_dev",
          "browsers run on opngw runners (ADR-0130); use a deployed environment");
    }
    if (area.equals("realtime")) {
      // TURN, the SFU and meetings run on opngw (ADR-0156).
      throw new Fail(
          501,
          "unsupported_in_dev",
          "realtime bindings run on opngw (ADR-0156); use a deployed environment");
    }
    if (area.equals("stream") || area.equals("media")) {
      // Videos and media jobs live on opngw's control plane (ADR-0131 §7): low fidelity.
      throw new Fail(
          501,
          "unsupported_in_dev",
          area + " bindings run on opngw's control plane (ADR-0131); use a deployed environment");
    }
    String kind = AREAS.get(area);
    if (kind == null) {
      throw Fail.unknownCall();
    }
    slash = rest.indexOf('/');
    String rawName = slash < 0 ? rest : rest.substring(0, slash);
    String tail = slash < 0 ? null : rest.substring(slash + 1);
    String name = Util.pathUnescape(rawName);
    if (name == null) {
      throw Fail.invalid("the binding name is not valid");
    }
    Bound b = lookup(name, kind);
    return switch (kind) {
      case Kind.SQLITE -> sqlite(method, b, tail, headers, body);
      case Kind.BUCKET -> bucket(method, b, tail, query, headers, body);
      case Kind.POSTGRES -> postgres(method, b, tail, query);
      case Kind.SERVICE -> service(method, b, tail, rawQuery, headers, body);
      case Kind.KV -> kv(method, b, tail, query, headers, body);
      case Kind.QUEUE -> queue(method, b, tail, body);
      case Kind.WORKFLOW -> workflow(method, b, tail, body);
      case Kind.EMAIL -> b.mail().serve(method, tail, headers, body);
      case Kind.VECTORIZE -> json(200, b.vectors().serve(method, tail == null ? "" : tail, body));
      case Kind.IMAGES -> images(method, tail, headers, body);
      case Kind.ANALYTICS_ENGINE ->
          AnalyticsEngine.serve(
              state, AnalyticsEngine.dataset(b.name(), b.config()), method, tail, body);
      default ->
          throw new Fail(
              501,
              "unsupported_in_dev",
              "the Java dev runtime does not serve " + kind + " bindings yet");
    };
  }

  private Reply sqlite(
      String method, Bound b, String tail, Map<String, String> headers, byte[] body)
      throws SQLException {
    if (!"query".equals(tail)) {
      throw Fail.unknownCall();
    }
    allow(method, "POST");
    String session = headers.get("x-opngw-session");
    if (session != null && !SqliteDb.validSession(session)) {
      throw Fail.invalid("x-opngw-session is first-primary, first-unconstrained or a bookmark");
    }
    JsonValue data = body(body);
    List<JsonValue> statements =
        data.get("batch") instanceof JsonArray a ? a.elements() : List.of(data);
    if (statements.isEmpty() || statements.size() > 100) {
      throw Fail.invalid("1 to 100 statements");
    }
    for (JsonValue s : statements) {
      if (!(s.get("sql") instanceof JsonString sql) || sql.value().isBlank()) {
        throw Fail.invalid("sql is missing");
      }
      JsonValue params = s.get("params");
      if (params != null && !params.isNull() && !(params instanceof JsonArray)) {
        throw Fail.invalid("params is an array");
      }
    }
    return json(200, b.sqlite().query(statements));
  }

  private Reply bucket(
      String method,
      Bound b,
      String tail,
      Map<String, String> query,
      Map<String, String> headers,
      byte[] body)
      throws SQLException {
    if ("objects".equals(tail) || "versions".equals(tail)) {
      allow(method, "GET");
      int limit = limit(query);
      String prefix = query.getOrDefault("prefix", "");
      String cursor = query.getOrDefault("cursor", "");
      if (tail.equals("objects")) {
        return json(
            200,
            state.bucketList(b.name(), prefix, query.getOrDefault("delimiter", ""), cursor, limit));
      }
      return json(200, state.bucketVersions(b.name(), prefix, cursor, limit));
    }
    if (tail == null || !tail.startsWith("objects/")) {
      throw Fail.unknownCall();
    }
    String key = Util.pathUnescape(tail.substring("objects/".length()));
    if (key == null) {
      throw Fail.invalid("the key is not valid percent-encoding");
    }
    int size = key.getBytes(StandardCharsets.UTF_8).length;
    if (size == 0 || size > 1024) {
      throw Fail.invalid("a key has 1 to 1024 bytes");
    }
    String version = query.get("version_id");
    if (version != null && (version.isEmpty() || version.length() > 1024)) {
      throw Fail.invalid("version_id is 1 to 1024 bytes");
    }
    boolean versioned = b.config().versioning();
    switch (method) {
      case "GET", "HEAD" -> {
        State.Got got =
            state.bucketGet(
                b.name(), key, version, headers.get("range"), Conditions.of(headers), versioned);
        State.Obj o = got.object();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("etag", "\"" + o.etag() + "\"");
        h.put("last-modified", Util.httpDate(o.uploaded()));
        h.put("content-length", Integer.toString(got.body().length));
        h.put("accept-ranges", "bytes");
        for (String name : State.HTTP_METADATA) {
          String v = o.http().get(name);
          if (v != null && !v.isEmpty()) {
            h.put(name, v);
          }
        }
        o.custom().forEach((k, v) -> h.put("x-opngw-meta-" + k, v));
        if (got.versioned()) {
          h.put("x-opngw-version-id", o.versionId());
        }
        int status = 200;
        if (got.ranged()) {
          status = 206;
          h.put("content-range", "bytes " + got.start() + "-" + got.end() + "/" + o.size());
        }
        return new Reply(status, h, got.body());
      }
      case "PUT" -> {
        Map<String, String> http = new LinkedHashMap<>();
        for (String name : State.HTTP_METADATA) {
          String v = headers.get(name);
          if (v != null && !v.isEmpty()) {
            http.put(name, v);
          }
        }
        Map<String, String> custom = new TreeMap<>();
        int metaSize = 0;
        for (Map.Entry<String, String> e : headers.entrySet()) {
          if (e.getKey().startsWith("x-opngw-meta-")) {
            String v = e.getValue();
            for (int i = 0; i < v.length(); i++) {
              char c = v.charAt(i);
              if (c > 0x7e || (c < 0x20 && c != '\t')) {
                throw Fail.invalid("metadata values are ASCII");
              }
            }
            String meta = e.getKey().substring("x-opngw-meta-".length());
            custom.put(meta, v);
            metaSize += meta.length() + v.length();
          }
        }
        if (metaSize > 2048) {
          throw new Fail(413, "too_large", "custom metadata has at most 2 KiB");
        }
        if (body.length > MAX_OBJECT) {
          throw new Fail(413, "too_large", "the dev runtime keeps objects of at most 512 MiB");
        }
        JsonObject stored =
            state.bucketPut(b.name(), key, body, http, custom, Conditions.of(headers), versioned);
        Map<String, String> extra = new LinkedHashMap<>();
        if (stored.get("version_id") instanceof JsonString v) {
          extra.put("x-opngw-version-id", v.value());
        }
        return json(200, stored, extra);
      }
      case "DELETE" -> {
        Object[] removed = state.bucketDelete(b.name(), key, version, versioned);
        Map<String, String> h = new LinkedHashMap<>();
        if (removed[0] != null) {
          h.put("x-opngw-version-id", (String) removed[0]);
        }
        if (Boolean.TRUE.equals(removed[1])) {
          h.put("x-opngw-delete-marker", "true");
        }
        return new Reply(204, h, new byte[0]);
      }
      default -> throw Fail.methodNotAllowed("GET, HEAD, PUT, DELETE");
    }
  }

  private static final Map<String, String> WIRE_STATUS =
      Map.of("retrying", "running", "sleeping", "waiting");

  private static String wireStatus(String status) {
    return WIRE_STATUS.getOrDefault(status, status);
  }

  /** {@code /v1/workflow/{name}/instances[/{id}[/{action}]]} on the binding's engine. */
  private Reply workflow(String method, Bound b, String tail, byte[] body) {
    WorkflowEngine engine = b.engine();
    String[] parts = (tail == null ? "" : tail).split("/", -1);
    if (!parts[0].equals("instances")) {
      throw Fail.unknownCall();
    }
    if (parts.length == 1) {
      allow(method, "POST");
      JsonValue data = body(body);
      JsonValue params = data.get("params");
      if (params != null && Json.write(params).getBytes(StandardCharsets.UTF_8).length > 1 << 20) {
        throw new Fail(413, "too_large", "params have at most 1 MiB");
      }
      JsonValue id = data.get("id");
      if (id != null && !id.isNull() && !(id instanceof JsonString)) {
        throw Fail.invalid("id is a string");
      }
      DevWorkflowInstance instance =
          engine.create(id instanceof JsonString s ? s.value() : null, params);
      wake();
      return json(
          201, JsonObject.builder().put("id", instance.id()).put("status", "queued").build());
    }
    String instanceId = Util.pathUnescape(parts[1]);
    if (instanceId == null) {
      throw Fail.invalid("the instance id is not valid");
    }
    DevWorkflowInstance found = engine.instance(instanceId);
    if (found == null) {
      throw new Fail(404, "instance_not_found", "no instance " + instanceId);
    }
    if (parts.length == 2) {
      allow(method, "GET");
      String status = found.status();
      JsonObject.Builder out =
          JsonObject.builder().put("id", instanceId).put("status", wireStatus(status));
      if (status.equals("complete")) {
        out.put("output", found.output());
      }
      if (status.equals("errored")) {
        String error = found.error();
        out.put(
            "error",
            JsonObject.builder()
                .put("name", "Error")
                .put("message", error != null && !error.isEmpty() ? error : "failed")
                .build());
      }
      return json(200, out.build());
    }
    if (parts.length != 3) {
      throw Fail.unknownCall();
    }
    allow(method, "POST");
    String action = parts[2];
    if (action.equals("events")) {
      JsonValue data = body(body);
      if (!(data.get("type") instanceof JsonString type)
          || type.value().isEmpty()
          || type.value().length() > 256) {
        throw Fail.invalid("type has 1 to 256 characters");
      }
      found.sendEvent(type.value(), data.get("payload"));
      wake();
      return new Reply(204, Map.of(), new byte[0]);
    }
    switch (action) {
      case "pause" -> found.pause();
      case "resume" -> found.resume();
      case "terminate" -> found.terminate();
      case "restart" -> found.restart();
      default -> throw Fail.unknownCall();
    }
    wake();
    return json(
        200,
        JsonObject.builder()
            .put("id", instanceId)
            .put("status", wireStatus(found.status()))
            .build());
  }

  /** {@code POST /v1/images/{name}/{info,transform}}, low fidelity (ADR-0131 §2). */
  private static Reply images(
      String method, String tail, Map<String, String> headers, byte[] body) {
    if (!"info".equals(tail) && !"transform".equals(tail)) {
      throw Fail.unknownCall();
    }
    allow(method, "POST");
    return Images.serve(tail, headers, body);
  }

  private Reply postgres(String method, Bound b, String tail, Map<String, String> query) {
    if (tail != null) {
      throw Fail.unknownCall();
    }
    allow(method, "GET");
    String role = query.getOrDefault("role", "");
    String text = b.config().connectionString();
    switch (role) {
      case "", "app" -> {
        // the application's role
      }
      case "owner" -> {
        if (b.config().ownerConnectionString() != null
            && !b.config().ownerConnectionString().isEmpty()) {
          text = b.config().ownerConnectionString();
        }
      }
      default -> throw Fail.invalid("role is app or owner");
    }
    if (text == null || text.isEmpty()) {
      throw new Fail(502, "unavailable", "the binding has no connection string");
    }
    URI u;
    try {
      u = URI.create(text);
    } catch (IllegalArgumentException e) {
      throw new Fail(502, "unavailable", "the connection string is not a URL");
    }
    String user = "";
    String password = "";
    String info = u.getRawUserInfo();
    if (info != null) {
      int colon = info.indexOf(':');
      user =
          Objects.requireNonNullElse(
              Util.pathUnescape(colon < 0 ? info : info.substring(0, colon)), "");
      password =
          colon < 0
              ? ""
              : Objects.requireNonNullElse(Util.pathUnescape(info.substring(colon + 1)), "");
    }
    String database = u.getRawPath() == null ? "" : u.getRawPath();
    if (database.startsWith("/")) {
      database = database.substring(1);
    }
    return json(
        200,
        JsonObject.builder()
            .put("connection_string", text)
            .put("host", u.getHost())
            .put("port", u.getPort() > 0 ? u.getPort() : 5432)
            .put("database", database)
            .put("user", user)
            .put("password", password)
            .build());
  }

  private Reply service(
      String method,
      Bound b,
      String tail,
      String rawQuery,
      Map<String, String> headers,
      byte[] body) {
    String base = b.config().target();
    if (base == null || base.isEmpty()) {
      throw new Fail(503, "unavailable", "the service binding has no target");
    }
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    String target =
        base + "/" + (tail == null ? "" : tail) + (rawQuery.isEmpty() ? "" : "?" + rawQuery);
    HttpRequest.Builder request;
    try {
      request = HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofMinutes(5));
    } catch (IllegalArgumentException e) {
      throw new Fail(503, "unavailable", e.getMessage());
    }
    headers.forEach(
        (k, v) -> {
          if (!HOP_BY_HOP.contains(k) && !k.equals("x-opngw-caller")) {
            try {
              request.header(k, v);
            } catch (IllegalArgumentException e) {
              // a header the JDK client sets itself
            }
          }
        });
    request.header("x-opngw-caller", "dev/local");
    request.method(
        method,
        body.length == 0
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(body));
    HttpResponse<byte[]> response;
    try {
      response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw new Fail(503, "unavailable", e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Fail(503, "unavailable", "interrupted");
    }
    Map<String, String> back = new LinkedHashMap<>();
    response
        .headers()
        .map()
        .forEach(
            (k, v) -> {
              String lower = k.toLowerCase(Locale.ROOT);
              if (!lower.equals("connection")
                  && !lower.equals("transfer-encoding")
                  && !lower.equals("content-length")
                  && !lower.startsWith(":")) {
                back.put(lower, String.join(", ", v));
              }
            });
    return new Reply(response.statusCode(), back, response.body());
  }

  private Reply kv(
      String method,
      Bound b,
      String tail,
      Map<String, String> query,
      Map<String, String> headers,
      byte[] body)
      throws SQLException {
    if ("keys".equals(tail)) {
      allow(method, "GET");
      return json(
          200,
          state.kvList(
              b.name(),
              query.getOrDefault("prefix", ""),
              query.getOrDefault("cursor", ""),
              limit(query)));
    }
    if (tail == null || !tail.startsWith("values/")) {
      throw Fail.unknownCall();
    }
    String key = Util.pathUnescape(tail.substring("values/".length()));
    int size = key == null ? 0 : key.getBytes(StandardCharsets.UTF_8).length;
    if (key == null || size == 0 || size > 512 || key.indexOf('\0') >= 0) {
      throw Fail.invalid("a key has 1 to 512 bytes of UTF-8 and no NUL");
    }
    switch (method) {
      case "GET" -> {
        State.KvEntry e = state.kvGet(b.name(), key);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("content-type", "application/octet-stream");
        if (e.metadata() != null) {
          h.put("x-opngw-kv-metadata", Util.quote(e.metadata()));
        }
        if (e.expiration() != null) {
          h.put("x-opngw-kv-expiration", Long.toString(e.expiration()));
        }
        return new Reply(200, h, e.value());
      }
      case "PUT" -> {
        long expiration = seconds(query, "expiration");
        long ttl = seconds(query, "expiration_ttl");
        String meta = headers.get("x-opngw-kv-metadata");
        String metadata = null;
        if (meta != null && !meta.isEmpty()) {
          metadata = Util.pathUnescape(meta);
          if (metadata == null) {
            throw Fail.invalid("x-opngw-kv-metadata is percent-encoded JSON");
          }
        }
        if (body.length > State.KV_MAX_VALUE) {
          throw new Fail(413, "too_large", "a value has at most 2 MiB");
        }
        state.kvPut(b.name(), key, body, metadata, expiration, ttl);
        return new Reply(204, Map.of(), new byte[0]);
      }
      case "DELETE" -> {
        state.kvDelete(b.name(), key);
        return new Reply(204, Map.of(), new byte[0]);
      }
      default -> throw Fail.methodNotAllowed("GET, PUT, DELETE");
    }
  }

  private static long seconds(Map<String, String> query, String name) {
    String text = query.get(name);
    if (text == null || text.isEmpty()) {
      return 0;
    }
    try {
      return Long.parseLong(text);
    } catch (NumberFormatException e) {
      throw Fail.invalid("expiration and expiration_ttl are seconds");
    }
  }

  private Reply queue(String method, Bound b, String tail, byte[] body) throws SQLException {
    allow(method, "POST");
    JsonValue data = body(body);
    switch (tail == null ? "" : tail) {
      case "messages" -> {
        List<JsonValue> messages =
            data.get("messages") instanceof JsonArray a ? a.elements() : List.of();
        List<String> ids = state.queueSend(b.name(), messages, b.queue());
        wake();
        return json(
            200,
            JsonObject.builder()
                .put(
                    "ids",
                    new JsonArray(ids.stream().map(i -> (JsonValue) new JsonString(i)).toList()))
                .build());
      }
      case "pull" -> {
        Long size = State.optionalLong(data, "batch_size", "batch_size is 1 to 100");
        Long visibility =
            State.optionalLong(
                data, "visibility_timeout_ms", "visibility_timeout_ms is at most 12 hours");
        int batch = size == null ? 10 : size.intValue();
        if (size != null && (size < 1 || size > 100)) {
          throw Fail.invalid("batch_size is 1 to 100");
        }
        long visibleMs = visibility == null ? 30_000 : visibility;
        if (visibility != null && (visibility < 1 || visibility > 12 * 3600 * 1000L)) {
          throw Fail.invalid("visibility_timeout_ms is at most 12 hours");
        }
        List<JsonObject> messages = state.queuePull(b.name(), batch, visibleMs, b.queue());
        return json(
            200,
            JsonObject.builder()
                .put("messages", new JsonArray(new ArrayList<JsonValue>(messages)))
                .build());
      }
      case "ack" -> {
        List<String> acks = new ArrayList<>();
        if (data.get("acks") instanceof JsonArray a) {
          for (JsonValue v : a.elements()) {
            if (v instanceof JsonString s) {
              acks.add(s.value());
            }
          }
        }
        List<State.LeaseRetry> retries = new ArrayList<>();
        if (data.get("retries") instanceof JsonArray a) {
          for (JsonValue v : a.elements()) {
            if (v.get("lease_id") instanceof JsonString s) {
              Long delay = State.optionalLong(v, "delay_seconds", "delay_seconds is 0 to 43200");
              if (delay != null && (delay < 0 || delay > State.QUEUE_MAX_DELAY)) {
                throw Fail.invalid("delay_seconds is 0 to 43200");
              }
              retries.add(new State.LeaseRetry(s.value(), delay));
            }
          }
        }
        int[] settled = state.queueAck(b.name(), acks, retries, b.queue());
        return json(
            200, JsonObject.builder().put("acked", settled[0]).put("retried", settled[1]).build());
      }
      default -> throw Fail.unknownCall();
    }
  }

  /** Builds and starts a {@link DevRuntime}. */
  public static final class Builder {
    private String dir;
    private final Map<String, DevBinding> bindings = new LinkedHashMap<>();
    private final List<String> crons = new ArrayList<>();
    private InvocationTarget invocations;
    private Invocations sdkInvocations;
    private String target;
    private String token;
    private DevClock clock;
    private String host = "127.0.0.1";
    private int port;

    Builder() {}

    /**
     * Keeps the state ({@code state.sqlite} for buckets, KV and queues; {@code <name>.sqlite} per
     * SQLite binding) across runs in this directory; default everything in memory.
     */
    public Builder dir(String value) {
      this.dir = value;
      return this;
    }

    /** Adds (or replaces) a binding. */
    public Builder binding(String name, DevBinding binding) {
      bindings.put(
          Objects.requireNonNull(name, "name"), Objects.requireNonNull(binding, "binding"));
      return this;
    }

    /** Adds (or replaces) bindings. */
    public Builder bindings(Map<String, DevBinding> values) {
      values.forEach(this::binding);
      return this;
    }

    /** Adds a cron expression (five fields, UTC) fired at the invocations target. */
    public Builder cron(String expression) {
      crons.add(Objects.requireNonNull(expression, "expression"));
      return this;
    }

    /** The component in this process that cron fires, queue batches and workflow calls reach. */
    public Builder invocations(InvocationTarget value) {
      this.invocations = value;
      this.sdkInvocations = null;
      return this;
    }

    /**
     * The SDK's {@link Invocations} in this process as the target ({@link
     * InvocationTarget#of(Invocations)}); give it the runtime's {@link #token(String)}. Its
     * workflows ({@link Invocations#workflowFor(String)}) run in this process on the runtime's
     * clock.
     */
    public Builder invocations(Invocations value) {
      this.invocations = InvocationTarget.of(value);
      this.sdkInvocations = value;
      return this;
    }

    /**
     * A component's URL (a container's {@code http://localhost:8080}) that answers {@code POST
     * /.opngw/v1/{scheduled,queue,workflow}}, when there is no {@link
     * #invocations(InvocationTarget)}.
     */
    public Builder target(String url) {
      this.target = url;
      return this;
    }

    /**
     * The invocation token sent as a bearer; default {@code OPNGW_INVOCATION_TOKEN}, else a random
     * one.
     */
    public Builder token(String value) {
      this.token = value;
      return this;
    }

    /** The runtime's time; default the real clock ({@link DevClock#virtual(Instant)} for tests). */
    public Builder clock(DevClock value) {
      this.clock = value;
      return this;
    }

    /**
     * Where the bindings RPC listens; default {@code 127.0.0.1} ({@code 0.0.0.0} serves
     * containers).
     */
    public Builder host(String value) {
      this.host = Objects.requireNonNull(value, "host");
      return this;
    }

    /** The port of the bindings RPC; default 0 (a free port). */
    public Builder port(int value) {
      this.port = value;
      return this;
    }

    /**
     * Opens the state and serves the bindings RPC.
     *
     * @throws IllegalArgumentException for a binding the runtime cannot serve or a bad cron
     * @throws UncheckedIOException when it cannot listen
     */
    public DevRuntime start() {
      return new DevRuntime(this);
    }
  }
}
