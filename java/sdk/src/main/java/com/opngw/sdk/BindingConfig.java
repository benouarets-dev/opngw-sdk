package com.opngw.sdk;

import com.opngw.sdk.json.Json;
import com.opngw.sdk.json.JsonException;
import com.opngw.sdk.json.JsonNumber;
import com.opngw.sdk.json.JsonObject;
import com.opngw.sdk.json.JsonValue;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;

/**
 * How one binding is reached: an entry of {@code OPNGW_BINDINGS} (or of {@code GET /v1/bindings}).
 * {@code kind} alone uses the bindings RPC, which is what the runner injects; the other fields
 * carry what the runner adds for some kinds and local targets for development and tests. The JSON
 * names are those of the other SDKs, so one local configuration serves all of them. Build one with
 * {@link #of(String)} or {@link #builder(String)}.
 *
 * @param kind the kind ({@link Kind}); other strings may come from a newer runner
 * @param url overrides the bindings RPC endpoint ({@code OPNGW_BINDINGS_URL}) for this binding
 * @param host PostgreSQL: the application role's host ({@code OPNGW_BINDINGS} carries it)
 * @param port PostgreSQL: the port
 * @param database PostgreSQL: the database
 * @param user PostgreSQL: the application role
 * @param password PostgreSQL: the password, from {@code OPNGW_BINDING_<NAME>_PASSWORD} ({@link
 *     #passwordVariable(String)}); never in JSON
 * @param connectionString a PostgreSQL server reached directly ({@code
 *     postgres://user:password@host:port/database}), JSON {@code connectionString}
 * @param queryUrl a database node's SQLite query API reached directly (ADR-0064), JSON {@code
 *     queryUrl}
 * @param token the bearer token of {@code queryUrl}
 * @param target a service binding to a server reached directly ({@code http://localhost:8081})
 * @param className a Durable Object namespace's class, JSON {@code class_name}
 * @param component the component whose Durable Object class it is
 * @param runtime where the Durable Object class runs: {@code isolate} or {@code container}
 * @param uniqueKey the namespace's storage key, from which object ids are computed (ADR-0121 §6),
 *     JSON {@code unique_key}
 * @param workflow the workflow component a workflow binding starts instances of
 * @param dimensions a vector index's dimensions, {@code null} when the runner did not say
 * @param metric a vector index's metric: {@code cosine}, {@code euclidean} or {@code dot-product}
 * @param dataset the dataset an Analytics Engine binding writes into (opngw ADR-0140)
 * @param file a local SQLite file ({@code :memory:} for an in-memory database), served by the dev
 *     runtime
 * @param memory an in-memory bucket, KV namespace or queue, served by the dev runtime
 */
public record BindingConfig(
    String kind,
    String url,
    String host,
    Integer port,
    String database,
    String user,
    String password,
    String connectionString,
    String queryUrl,
    String token,
    String target,
    String className,
    String component,
    String runtime,
    String uniqueKey,
    String workflow,
    Integer dimensions,
    String metric,
    String dataset,
    String file,
    boolean memory) {

  /** Checks the kind. */
  public BindingConfig {
    Objects.requireNonNull(kind, "kind");
  }

  /** A binding of {@code kind} reached through the bindings RPC. */
  public static BindingConfig of(String kind) {
    return builder(kind).build();
  }

  /** A builder for a binding of {@code kind}. */
  public static Builder builder(String kind) {
    return new Builder(kind);
  }

  /** A builder with this configuration's values. */
  public Builder toBuilder() {
    Builder b = new Builder(kind);
    b.url = url;
    b.host = host;
    b.port = port;
    b.database = database;
    b.user = user;
    b.password = password;
    b.connectionString = connectionString;
    b.queryUrl = queryUrl;
    b.token = token;
    b.target = target;
    b.className = className;
    b.component = component;
    b.runtime = runtime;
    b.uniqueKey = uniqueKey;
    b.workflow = workflow;
    b.dimensions = dimensions;
    b.metric = metric;
    b.dataset = dataset;
    b.file = file;
    b.memory = memory;
    return b;
  }

  /**
   * Parses the value of {@code OPNGW_BINDINGS}: {@code {"<name>": {"kind": …}, …}}.
   *
   * @throws ConfigurationException (code {@code invalid}) when it is not a JSON object or an entry
   *     has no kind
   */
  public static Map<String, BindingConfig> parseBindings(String text) {
    JsonValue raw;
    try {
      raw = Json.parse(text);
    } catch (JsonException e) {
      raw = null;
    }
    if (!(raw instanceof JsonObject o)) {
      throw new ConfigurationException("invalid", "OPNGW_BINDINGS is not a JSON object", 0, null);
    }
    Map<String, BindingConfig> out = new LinkedHashMap<>();
    for (Map.Entry<String, JsonValue> e : o.members().entrySet()) {
      out.put(e.getKey(), fromJson(e.getKey(), e.getValue()));
    }
    return out;
  }

  /**
   * Reads one entry of {@code OPNGW_BINDINGS} (or of {@code GET /v1/bindings}); unknown members are
   * ignored, empty strings count as absent.
   *
   * @param name the binding's name, for the error
   * @param value the entry
   * @throws ConfigurationException (code {@code invalid}) when it has no kind
   */
  public static BindingConfig fromJson(String name, JsonValue value) {
    if (!(value instanceof JsonObject v) || v.getString("kind") == null) {
      throw new ConfigurationException(
          "invalid", "OPNGW_BINDINGS: the entry has no kind or is not valid", 0, name);
    }
    Builder b = new Builder(v.getString("kind"));
    b.url = text(v, "url");
    b.host = text(v, "host");
    b.port = integer(v.getNumber("port"));
    b.database = text(v, "database");
    b.user = text(v, "user");
    b.connectionString = text(v, "connectionString");
    b.queryUrl = text(v, "queryUrl");
    b.token = text(v, "token");
    b.target = text(v, "target");
    b.className = text(v, "class_name");
    b.component = text(v, "component");
    b.runtime = text(v, "runtime");
    b.uniqueKey = text(v, "unique_key");
    b.workflow = text(v, "workflow");
    b.dimensions = integer(v.getNumber("dimensions"));
    b.metric = text(v, "metric");
    b.dataset = text(v, "dataset");
    b.file = text(v, "file");
    b.memory = Boolean.TRUE.equals(v.getBoolean("memory"));
    return b.build();
  }

  /** The entry's JSON form (without the password), as {@code OPNGW_BINDINGS} carries it. */
  public JsonObject toJson() {
    JsonObject.Builder o = JsonObject.builder().put("kind", kind);
    o.putIfNotNull("url", url);
    o.putIfNotNull("host", host);
    if (port != null) {
      o.put("port", port.longValue());
    }
    o.putIfNotNull("database", database);
    o.putIfNotNull("user", user);
    o.putIfNotNull("connectionString", connectionString);
    o.putIfNotNull("queryUrl", queryUrl);
    o.putIfNotNull("token", token);
    o.putIfNotNull("target", target);
    o.putIfNotNull("class_name", className);
    o.putIfNotNull("component", component);
    o.putIfNotNull("runtime", runtime);
    o.putIfNotNull("unique_key", uniqueKey);
    o.putIfNotNull("workflow", workflow);
    if (dimensions != null) {
      o.put("dimensions", dimensions.longValue());
    }
    o.putIfNotNull("metric", metric);
    o.putIfNotNull("dataset", dataset);
    o.putIfNotNull("file", file);
    if (memory) {
      o.put("memory", true);
    }
    return o.build();
  }

  /**
   * The variable that carries a PostgreSQL entry's password: {@code OPNGW_BINDING_<NAME>_PASSWORD},
   * the name in upper case with {@code -} and {@code .} as {@code _}.
   */
  public static String passwordVariable(String name) {
    return "OPNGW_BINDING_"
        + name.replace('-', '_').replace('.', '_').toUpperCase(Locale.ROOT)
        + "_PASSWORD";
  }

  private static String text(JsonObject v, String key) {
    String s = v.getString(key);
    return s == null || s.isEmpty() ? null : s;
  }

  private static Integer integer(JsonNumber n) {
    if (n == null) {
      return null;
    }
    try {
      return n.intValue();
    } catch (JsonException e) {
      return null;
    }
  }

  /** The configuration; the password, connection string and token are redacted. */
  @Override
  public String toString() {
    StringJoiner j = new StringJoiner(", ", "BindingConfig[", "]");
    j.add("kind=" + kind);
    String[][] fields = {
      {"url", url},
      {"host", host},
      {"database", database},
      {"user", user},
      {"queryUrl", queryUrl},
      {"target", target},
      {"className", className},
      {"component", component},
      {"runtime", runtime},
      {"uniqueKey", uniqueKey},
      {"workflow", workflow},
      {"metric", metric},
      {"dataset", dataset},
      {"file", file},
    };
    for (String[] f : fields) {
      if (f[1] != null) {
        j.add(f[0] + "=" + f[1]);
      }
    }
    if (port != null) {
      j.add("port=" + port);
    }
    if (dimensions != null) {
      j.add("dimensions=" + dimensions);
    }
    if (memory) {
      j.add("memory=true");
    }
    for (String[] f :
        new String[][] {
          {"password", password}, {"connectionString", connectionString}, {"token", token}
        }) {
      if (f[1] != null) {
        j.add(f[0] + "=<redacted>");
      }
    }
    return j.toString();
  }

  /** Builds a {@link BindingConfig}. */
  public static final class Builder {
    private final String kind;
    private String url;
    private String host;
    private Integer port;
    private String database;
    private String user;
    private String password;
    private String connectionString;
    private String queryUrl;
    private String token;
    private String target;
    private String className;
    private String component;
    private String runtime;
    private String uniqueKey;
    private String workflow;
    private Integer dimensions;
    private String metric;
    private String dataset;
    private String file;
    private boolean memory;

    Builder(String kind) {
      this.kind = Objects.requireNonNull(kind, "kind");
    }

    /** See {@link BindingConfig#url()}. */
    public Builder url(String value) {
      this.url = value;
      return this;
    }

    /** See {@link BindingConfig#host()}. */
    public Builder host(String value) {
      this.host = value;
      return this;
    }

    /** See {@link BindingConfig#port()}. */
    public Builder port(Integer value) {
      this.port = value;
      return this;
    }

    /** See {@link BindingConfig#database()}. */
    public Builder database(String value) {
      this.database = value;
      return this;
    }

    /** See {@link BindingConfig#user()}. */
    public Builder user(String value) {
      this.user = value;
      return this;
    }

    /** See {@link BindingConfig#password()}. */
    public Builder password(String value) {
      this.password = value;
      return this;
    }

    /** See {@link BindingConfig#connectionString()}. */
    public Builder connectionString(String value) {
      this.connectionString = value;
      return this;
    }

    /** See {@link BindingConfig#queryUrl()}. */
    public Builder queryUrl(String value) {
      this.queryUrl = value;
      return this;
    }

    /** See {@link BindingConfig#token()}. */
    public Builder token(String value) {
      this.token = value;
      return this;
    }

    /** See {@link BindingConfig#target()}. */
    public Builder target(String value) {
      this.target = value;
      return this;
    }

    /** See {@link BindingConfig#className()}. */
    public Builder className(String value) {
      this.className = value;
      return this;
    }

    /** See {@link BindingConfig#component()}. */
    public Builder component(String value) {
      this.component = value;
      return this;
    }

    /** See {@link BindingConfig#runtime()}. */
    public Builder runtime(String value) {
      this.runtime = value;
      return this;
    }

    /** See {@link BindingConfig#uniqueKey()}. */
    public Builder uniqueKey(String value) {
      this.uniqueKey = value;
      return this;
    }

    /** See {@link BindingConfig#workflow()}. */
    public Builder workflow(String value) {
      this.workflow = value;
      return this;
    }

    /** See {@link BindingConfig#dimensions()}. */
    public Builder dimensions(Integer value) {
      this.dimensions = value;
      return this;
    }

    /** See {@link BindingConfig#metric()}. */
    public Builder metric(String value) {
      this.metric = value;
      return this;
    }

    /** See {@link BindingConfig#dataset()}. */
    public Builder dataset(String value) {
      this.dataset = value;
      return this;
    }

    /** See {@link BindingConfig#file()}. */
    public Builder file(String value) {
      this.file = value;
      return this;
    }

    /** See {@link BindingConfig#memory()}. */
    public Builder memory(boolean value) {
      this.memory = value;
      return this;
    }

    /** The configuration. */
    public BindingConfig build() {
      return new BindingConfig(
          kind,
          url,
          host,
          port,
          database,
          user,
          password,
          connectionString,
          queryUrl,
          token,
          target,
          className,
          component,
          runtime,
          uniqueKey,
          workflow,
          dimensions,
          metric,
          dataset,
          file,
          memory);
    }
  }
}
