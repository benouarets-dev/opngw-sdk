package com.opngw.sdk;

import com.opngw.sdk.internal.Call;
import com.opngw.sdk.internal.Transport;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * The bindings of an environment, from {@code OPNGW_BINDINGS_URL} and {@code OPNGW_BINDINGS} (opngw
 * ADR-0083), the variables the runner injects into every component.
 *
 * <pre>{@code
 * try (Env env = Env.fromEnv()) {
 *   SQLite cache = env.sqlite("cache"); // like D1
 *   cache.prepare("select * from carts where id = ?").bind(7).all();
 * }
 * }</pre>
 *
 * <p>Safe for concurrent use; bindings are built on first use and kept. Calls block and are built
 * for virtual threads. An accessor fails with {@link BindingNotFoundException} for a name the
 * environment does not have and with {@link WrongKindException} for another kind. Closing the
 * environment closes the HTTP client it made.
 */
public final class Env implements AutoCloseable {
  private final String url;
  private final Function<String, String> lookup;
  private final Transport transport;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<String, BindingConfig> configs = new HashMap<>();
  private final Map<String, Object> bindings = new HashMap<>();

  private Env(Builder b) {
    this.lookup = b.environment != null ? b.environment::get : System::getenv;
    String u = b.url;
    if (u == null || u.isEmpty()) {
      u = lookup.apply("OPNGW_BINDINGS_URL");
    }
    this.url = u == null || u.isEmpty() ? null : u;
    String text = lookup.apply("OPNGW_BINDINGS");
    if (text != null && !text.isBlank()) {
      configs.putAll(BindingConfig.parseBindings(text));
    }
    configs.putAll(b.bindings);
    this.transport = new Transport(b.httpClient, b.timeout);
  }

  /**
   * The environment's bindings from {@code OPNGW_BINDINGS_URL} and {@code OPNGW_BINDINGS}. It makes
   * no call; a binding that is not there fails when it is asked for.
   *
   * @throws ConfigurationException when {@code OPNGW_BINDINGS} is not valid
   */
  public static Env fromEnv() {
    return builder().build();
  }

  /** A builder for an environment with settings of one's own. */
  public static Builder builder() {
    return new Builder();
  }

  // --- configuration ---------------------------------------------------------------------------

  /** The bindings RPC endpoint, when there is one. */
  public Optional<String> url() {
    return Optional.ofNullable(url);
  }

  /** The names of the configured bindings, sorted. */
  public List<String> names() {
    lock.lock();
    try {
      return List.copyOf(new TreeMap<>(configs).keySet());
    } finally {
      lock.unlock();
    }
  }

  /** The kind of a binding; empty when there is none of that name. */
  public Optional<String> kind(String name) {
    return config(name).map(BindingConfig::kind);
  }

  /** The configuration of a binding; empty when there is none of that name. */
  public Optional<BindingConfig> config(String name) {
    lock.lock();
    try {
      return Optional.ofNullable(configs.get(name));
    } finally {
      lock.unlock();
    }
  }

  /** A variable of the environment this {@code Env} reads ({@code null} when unset). */
  public String getenv(String name) {
    return lookup.apply(name);
  }

  /**
   * Asks the proxy for its bindings ({@code GET /v1/bindings}) and adds those not configured yet.
   * Useful where {@code OPNGW_BINDINGS} is missing; an application's own PostgreSQL instance is
   * only in {@code OPNGW_BINDINGS}, never in the answer.
   *
   * @throws ConfigurationException when there is no bindings RPC endpoint
   * @throws OpngwException when the call fails
   */
  public void discover() {
    Call call = new Call("GET", baseUrl(null, null) + "/v1/bindings");
    JsonValue listing = transport.sendJson(call);
    JsonObject found = listing instanceof JsonObject o ? o.getObject("bindings") : null;
    if (found == null) {
      return;
    }
    Map<String, BindingConfig> parsed = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> e : found.members().entrySet()) {
      parsed.put(e.getKey(), BindingConfig.fromJson(e.getKey(), e.getValue()));
    }
    lock.lock();
    try {
      parsed.forEach(configs::putIfAbsent);
    } finally {
      lock.unlock();
    }
  }

  /** Closes the HTTP client the environment made (not one passed to the builder). */
  @Override
  public void close() {
    transport.close();
  }

  // --- for the bindings ------------------------------------------------------------------------

  /** The transport every binding of this environment sends with. */
  Transport transport() {
    return transport;
  }

  /**
   * The RPC endpoint of a binding, without a trailing slash.
   *
   * @param name the binding, for the error ({@code null} for none)
   * @param override the binding's own endpoint ({@link BindingConfig#url()}), or {@code null}
   */
  String baseUrl(String name, String override) {
    String u = override != null && !override.isEmpty() ? override : url;
    if (u == null) {
      throw new ConfigurationException(
          "not_configured",
          "OPNGW_BINDINGS_URL is not set; outside opngw, configure the binding locally "
              + "(Env.builder().binding(…) or an OPNGW_BINDINGS entry with connectionString, "
              + "queryUrl or target)",
          0,
          name);
    }
    while (u.endsWith("/")) {
      u = u.substring(0, u.length() - 1);
    }
    return u;
  }

  /**
   * The cached binding of that name, or a new one from {@code build}. Every accessor is one line on
   * this: {@code binding(name, Kind.X, c -> new X(this, name, c))}.
   */
  <B> B binding(String name, String kind, Class<B> type, Function<BindingConfig, B> build) {
    BindingConfig config;
    Object cached;
    List<String> known;
    lock.lock();
    try {
      config = configs.get(name);
      cached = bindings.get(name);
      known = new ArrayList<>(new TreeMap<>(configs).keySet());
    } finally {
      lock.unlock();
    }
    if (config == null) {
      String message =
          known.isEmpty()
              ? "no binding of that name; this environment has no bindings (OPNGW_BINDINGS is not"
                  + " set)"
              : "no binding of that name; this environment has " + String.join(", ", known);
      throw new BindingNotFoundException("binding_not_found", message, 0, name);
    }
    if (!config.kind().equals(kind)) {
      throw new WrongKindException(
          "wrong_kind", "it is a " + config.kind() + " binding, not " + kind, 0, name);
    }
    if (type.isInstance(cached)) {
      return type.cast(cached);
    }
    if (config.file() != null || config.memory()) {
      // Local files and in-memory bindings: the dev runtime (com.opngw:sdk-dev) serves them.
      LocalTargets local = Local.TARGETS;
      if (local == null) {
        throw new ConfigurationException(
            "unsupported",
            "local files and in-memory bindings need the dev runtime (com.opngw:sdk-dev)",
            0,
            name);
      }
      String served;
      try {
        served = local.serve(name, config);
      } catch (RuntimeException e) {
        throw new ConfigurationException("unsupported", e.getMessage(), 0, name);
      }
      config = config.toBuilder().url(served).file(null).memory(false).build();
    }
    B built = build.apply(config);
    lock.lock();
    try {
      Object existing = bindings.putIfAbsent(name, built);
      return existing == null ? built : type.cast(existing);
    } finally {
      lock.unlock();
    }
  }

  // --- bindings --------------------------------------------------------------------------------

  /**
   * The SQLite binding of that name (like D1).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a SQLite binding
   */
  public SQLite sqlite(String name) {
    return binding(name, Kind.SQLITE, SQLite.class, c -> new SQLite(this, name, c));
  }

  /**
   * The bucket binding of that name (like R2).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a bucket binding
   */
  public Bucket bucket(String name) {
    return binding(name, Kind.BUCKET, Bucket.class, c -> new Bucket(this, name, c));
  }

  /**
   * The PostgreSQL binding of that name (like Hyperdrive).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a PostgreSQL binding
   * @throws ConfigurationException when its {@code connectionString} is not one
   */
  public Postgres postgres(String name) {
    return binding(name, Kind.POSTGRES, Postgres.class, c -> new Postgres(this, name, c));
  }

  /**
   * The KV namespace of that name (like Workers KV).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a KV namespace
   */
  public Kv kv(String name) {
    return binding(name, Kind.KV, Kv.class, c -> new Kv(this, name, c));
  }

  /**
   * The queue of that name (like Cloudflare Queues).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a queue
   */
  public Queue queue(String name) {
    return binding(name, Kind.QUEUE, Queue.class, c -> new Queue(this, name, c));
  }

  /**
   * The service binding of that name (like a Workers service binding).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a service binding
   * @throws ConfigurationException when its {@code target} is not an absolute URL
   */
  public Service service(String name) {
    return binding(name, Kind.SERVICE, Service.class, c -> new Service(this, name, c));
  }

  /**
   * The workflow binding of that name (like a Cloudflare Workflows binding).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a workflow binding
   */
  public WorkflowBinding workflow(String name) {
    return binding(
        name, Kind.WORKFLOW, WorkflowBinding.class, c -> new WorkflowBinding(this, name, c));
  }

  /**
   * The email binding of that name (Cloudflare's {@code send_email}).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not an email binding
   */
  public EmailBinding email(String name) {
    return binding(name, Kind.EMAIL, EmailBinding.class, c -> new EmailBinding(this, name, c));
  }

  /**
   * The vector index of that name (like Cloudflare Vectorize).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a vector index
   */
  public VectorizeIndex vectorize(String name) {
    return binding(
        name, Kind.VECTORIZE, VectorizeIndex.class, c -> new VectorizeIndex(this, name, c));
  }

  /**
   * The images binding of that name (like Cloudflare's images binding).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not an images binding
   */
  public ImagesBinding images(String name) {
    return binding(name, Kind.IMAGES, ImagesBinding.class, c -> new ImagesBinding(this, name, c));
  }

  /**
   * The headless browser binding of that name (like Cloudflare Browser Rendering).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a browser binding
   */
  public Browser browser(String name) {
    return binding(name, Kind.BROWSER, Browser.class, c -> new Browser(this, name, c));
  }

  /**
   * The stream binding of that name (like Cloudflare's stream binding, opngw ADR-0131 §7).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a stream binding
   */
  public StreamBinding stream(String name) {
    return binding(name, Kind.STREAM, StreamBinding.class, c -> new StreamBinding(this, name, c));
  }

  /**
   * The media binding of that name (like Cloudflare's media binding, opngw ADR-0131 §7).
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a media binding
   */
  public MediaBinding media(String name) {
    return binding(name, Kind.MEDIA, MediaBinding.class, c -> new MediaBinding(this, name, c));
  }

  /**
   * The realtime binding of that name (opngw ADR-0156 §4): TURN credentials, SFU calls and
   * meetings.
   *
   * @throws BindingNotFoundException when there is none
   * @throws WrongKindException when it is not a realtime binding
   */
  public RealtimeBinding realtime(String name) {
    return binding(
        name, Kind.REALTIME, RealtimeBinding.class, c -> new RealtimeBinding(this, name, c));
  }

  /**
   * The Analytics Engine dataset of that name (opngw ADR-0140): {@code writeDataPoint} and {@code
   * flush}.
   *
   * @throws BindingNotFoundException when there is none
   * @throws WrongKindException when it is not an Analytics Engine binding
   */
  public AnalyticsEngineDataset analyticsEngine(String name) {
    return binding(
        name,
        Kind.ANALYTICS_ENGINE,
        AnalyticsEngineDataset.class,
        c -> new AnalyticsEngineDataset(this, name, c));
  }

  /**
   * The Durable Object namespace of that name (opngw ADR-0121 §6): ids and stubs whose calls go
   * through the bindings proxy.
   *
   * @throws BindingNotFoundException when the environment has no binding of that name
   * @throws WrongKindException when it is not a Durable Object namespace
   * @throws ConfigurationException with code {@code not_configured} when {@code OPNGW_BINDINGS} has
   *     no {@code unique_key} for it (a runner whose agent is older than 0.1.6)
   */
  public DurableObjectNamespace durableObject(String name) {
    return binding(
        name,
        Kind.DURABLE_OBJECT,
        DurableObjectNamespace.class,
        c -> new DurableObjectNamespace(this, name, c));
  }

  /** The dev runtime's {@link LocalTargets}, when it is on the class or module path. */
  private static final class Local {
    static final LocalTargets TARGETS = find();

    private static LocalTargets find() {
      LocalTargets found = null;
      try {
        found = ServiceLoader.load(LocalTargets.class).findFirst().orElse(null);
        if (found == null) {
          found =
              ServiceLoader.load(LocalTargets.class, Env.class.getClassLoader())
                  .findFirst()
                  .orElse(null);
        }
      } catch (ServiceConfigurationError e) {
        // A broken provider is as good as none: the binding fails with "unsupported".
      }
      return found;
    }
  }

  /** Builds an {@link Env}. */
  public static final class Builder {
    private String url;
    private final Map<String, BindingConfig> bindings = new LinkedHashMap<>();
    private Map<String, String> environment;
    private Duration timeout;
    private HttpClient httpClient;

    Builder() {}

    /** The bindings RPC endpoint; default {@code OPNGW_BINDINGS_URL}. */
    public Builder url(String value) {
      this.url = value;
      return this;
    }

    /** Adds (or overrides) a binding of {@code OPNGW_BINDINGS}. */
    public Builder binding(String name, BindingConfig config) {
      bindings.put(Objects.requireNonNull(name, "name"), Objects.requireNonNull(config, "config"));
      return this;
    }

    /** Adds (or overrides) bindings of {@code OPNGW_BINDINGS}. */
    public Builder bindings(Map<String, BindingConfig> configs) {
      configs.forEach(this::binding);
      return this;
    }

    /**
     * The variables to read instead of the process's ({@code OPNGW_BINDINGS_URL}, {@code
     * OPNGW_BINDINGS}, PostgreSQL passwords); an empty map reads none.
     */
    public Builder environment(Map<String, String> variables) {
      this.environment = Map.copyOf(variables);
      return this;
    }

    /**
     * Bounds connecting and waiting for an answer's headers of every call; default none (bodies
     * stream).
     */
    public Builder timeout(Duration value) {
      this.timeout = value;
      return this;
    }

    /**
     * The HTTP client to send with (not closed with the environment); default one of its own:
     * HTTP/1.1, no proxy, no redirects.
     */
    public Builder httpClient(HttpClient client) {
      this.httpClient = client;
      return this;
    }

    /**
     * The environment.
     *
     * @throws ConfigurationException when {@code OPNGW_BINDINGS} is not valid
     */
    public Env build() {
      return new Env(this);
    }
  }
}
