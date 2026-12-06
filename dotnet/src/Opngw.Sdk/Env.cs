using System.Collections.ObjectModel;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>The kinds of bindings (<c>kind</c> in <c>OPNGW_BINDINGS</c>). A newer runner may send
/// other strings; <see cref="BindingConfig.Kind"/> keeps them as they are.</summary>
public static class BindingKind
{
    /// <summary>A SQLite database like D1: <see cref="Env.Sqlite"/>.</summary>
    public const string Sqlite = "sqlite";

    /// <summary>A bucket like R2.</summary>
    public const string Bucket = "bucket";

    /// <summary>A PostgreSQL database like Hyperdrive.</summary>
    public const string Postgres = "postgres";

    /// <summary>A service binding like a Workers service binding.</summary>
    public const string Service = "service";

    /// <summary>A KV namespace like Workers KV.</summary>
    public const string Kv = "kv";

    /// <summary>A queue like Cloudflare Queues.</summary>
    public const string Queue = "queue";

    /// <summary>A workflow binding like a Cloudflare Workflows binding.</summary>
    public const string Workflow = "workflow";

    /// <summary>A Durable Object namespace (opngw ADR-0091, ADR-0121).</summary>
    public const string DurableObject = "durable_object";

    /// <summary>An email binding like Cloudflare's <c>send_email</c> (opngw ADR-0108).</summary>
    public const string Email = "email";

    /// <summary>A vector index like Cloudflare Vectorize (opngw ADR-0126).</summary>
    public const string Vectorize = "vectorize";

    /// <summary>Image transformations like Cloudflare's images binding (opngw ADR-0131).</summary>
    public const string Images = "images";

    /// <summary>A headless browser like Cloudflare Browser Rendering (opngw ADR-0130).</summary>
    public const string Browser = "browser";

    /// <summary>Video streaming like Cloudflare's stream binding (opngw ADR-0131 §7).</summary>
    public const string Stream = "stream";

    /// <summary>Media transformations like Cloudflare's media binding (opngw ADR-0131 §7).</summary>
    public const string Media = "media";

    /// <summary>TURN credentials, SFU calls and meetings (opngw ADR-0156 §4).</summary>
    public const string Realtime = "realtime";

    /// <summary>Data points like Workers Analytics Engine (opngw ADR-0140).</summary>
    public const string AnalyticsEngine = "analytics_engine";

    /// <summary>Every kind this SDK knows.</summary>
    public static IReadOnlyList<string> All { get; } = new ReadOnlyCollection<string>(
        [Sqlite, Bucket, Postgres, Service, Kv, Queue, Workflow, DurableObject, Email, Vectorize, Images, Browser, Stream, Media, Realtime, AnalyticsEngine]);
}

/// <summary>How one binding is reached: an entry of <c>OPNGW_BINDINGS</c> (or of
/// <c>GET /v1/bindings</c>). <see cref="Kind"/> alone uses the bindings RPC, which is what the
/// runner injects; the other properties are for local development and tests. Their JSON names are
/// those of the other SDKs, so one local configuration serves all of them.</summary>
public sealed record BindingConfig
{
    /// <summary>The binding's kind (<see cref="BindingKind"/>; other strings may come from a newer runner).</summary>
    public required string Kind { get; init; }

    /// <summary>Overrides the bindings RPC endpoint (<c>OPNGW_BINDINGS_URL</c>) for this binding.</summary>
    public string? Url { get; init; }

    /// <summary>PostgreSQL: the application role's host (<c>OPNGW_BINDINGS</c> carries it for
    /// PostgreSQL entries).</summary>
    public string? Host { get; init; }

    /// <summary>PostgreSQL: the application role's port.</summary>
    public int? Port { get; init; }

    /// <summary>PostgreSQL: the database.</summary>
    public string? Database { get; init; }

    /// <summary>PostgreSQL: the application role.</summary>
    public string? User { get; init; }

    /// <summary>PostgreSQL: the application role's password; from
    /// <c>OPNGW_BINDING_&lt;NAME&gt;_PASSWORD</c>, never from <c>OPNGW_BINDINGS</c>.</summary>
    public string? Password { get; init; }

    /// <summary>A PostgreSQL server reached directly
    /// (<c>postgres://user:password@host:port/database</c>, JSON <c>connectionString</c>).</summary>
    public string? ConnectionString { get; init; }

    /// <summary>A database node's SQLite query API reached directly (opngw ADR-0064, JSON
    /// <c>queryUrl</c>), with its bearer <see cref="Token"/>.</summary>
    public string? QueryUrl { get; init; }

    /// <summary>The bearer token of <see cref="QueryUrl"/>.</summary>
    public string? Token { get; init; }

    /// <summary>A service binding to a server reached directly (<c>http://localhost:8081</c>); the
    /// request's path and query are appended to it.</summary>
    public string? Target { get; init; }

    /// <summary>A Durable Object namespace: its class (JSON <c>class_name</c>).</summary>
    public string? ClassName { get; init; }

    /// <summary>A Durable Object namespace: the component whose class it is.</summary>
    public string? Component { get; init; }

    /// <summary>A Durable Object namespace: where it runs (<c>isolate</c> or <c>container</c>).</summary>
    public string? Runtime { get; init; }

    /// <summary>A Durable Object namespace: its storage key, from which object ids are computed
    /// (opngw ADR-0121 §6; JSON <c>unique_key</c>).</summary>
    public string? UniqueKey { get; init; }

    /// <summary>A workflow binding: the workflow component it starts instances of.</summary>
    public string? Workflow { get; init; }

    /// <summary>A vector index: its dimensions (<see langword="null"/> when the runner names none).</summary>
    public int? Dimensions { get; init; }

    /// <summary>A vector index: its metric (<c>cosine</c>, <c>euclidean</c> or <c>dot-product</c>).</summary>
    public string? Metric { get; init; }

    /// <summary>An Analytics Engine dataset: the dataset its points go to.</summary>
    public string? Dataset { get; init; }

    /// <summary>A local target served by the dev runtime: a SQLite file (<c>:memory:</c> for an
    /// in-memory database).</summary>
    public string? File { get; init; }

    /// <summary>A local target served by the dev runtime: an in-memory bucket, KV namespace or queue.</summary>
    public bool Memory { get; init; }

    /// <summary>Reads one entry of <c>OPNGW_BINDINGS</c> (or of <c>GET /v1/bindings</c>). Empty
    /// strings count as missing. Throws <see cref="ConfigurationException"/> (code
    /// <c>invalid</c>) for an entry without a kind.</summary>
    public static BindingConfig FromJson(string name, JsonElement entry)
    {
        if (entry.ValueKind != JsonValueKind.Object
            || !entry.TryGetProperty("kind", out var kind)
            || kind.ValueKind != JsonValueKind.String
            || string.IsNullOrEmpty(kind.GetString()))
        {
            throw new ConfigurationException("OPNGW_BINDINGS: the entry has no kind or is not valid", "invalid", 0, name);
        }
        return new BindingConfig
        {
            Kind = kind.GetString()!,
            Url = Json.Text(entry, "url"),
            Host = Json.Text(entry, "host"),
            Port = SmallInt(entry, "port"),
            Database = Json.Text(entry, "database"),
            User = Json.Text(entry, "user"),
            ConnectionString = Json.Text(entry, "connectionString"),
            QueryUrl = Json.Text(entry, "queryUrl"),
            Token = Json.Text(entry, "token"),
            Target = Json.Text(entry, "target"),
            ClassName = Json.Text(entry, "class_name"),
            Component = Json.Text(entry, "component"),
            Runtime = Json.Text(entry, "runtime"),
            UniqueKey = Json.Text(entry, "unique_key"),
            Workflow = Json.Text(entry, "workflow"),
            Dimensions = SmallInt(entry, "dimensions"),
            Metric = Json.Text(entry, "metric"),
            Dataset = Json.Text(entry, "dataset"),
            File = Json.Text(entry, "file"),
            Memory = Json.TryGet(entry, "memory", out var memory) && memory.ValueKind == JsonValueKind.True,
        };
    }

    /// <summary>Parses the value of <c>OPNGW_BINDINGS</c>: <c>{"&lt;name&gt;": {"kind": …}, …}</c>.
    /// Throws <see cref="ConfigurationException"/> (code <c>invalid</c>).</summary>
    public static IReadOnlyDictionary<string, BindingConfig> ParseBindings(string text)
    {
        ArgumentNullException.ThrowIfNull(text);
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(text);
        }
        catch (JsonException)
        {
            throw new ConfigurationException("OPNGW_BINDINGS is not a JSON object", "invalid");
        }
        using (doc)
        {
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                throw new ConfigurationException("OPNGW_BINDINGS is not a JSON object", "invalid");
            }
            var parsed = new Dictionary<string, BindingConfig>(StringComparer.Ordinal);
            foreach (var entry in doc.RootElement.EnumerateObject())
            {
                parsed[entry.Name] = FromJson(entry.Name, entry.Value);
            }
            return parsed;
        }
    }

    private static int? SmallInt(JsonElement entry, string name) =>
        Json.TryGet(entry, name, out var value) && value.ValueKind == JsonValueKind.Number && value.TryGetInt32(out var n) ? n : null;

    // Secrets stay out of ToString().
    private bool PrintMembers(StringBuilder builder)
    {
        builder.Append("Kind = ").Append(Kind);
        void Add(string name, object? value)
        {
            if (value is not null)
            {
                builder.Append(", ").Append(name).Append(" = ").Append(value);
            }
        }
        Add(nameof(Url), Url);
        Add(nameof(Host), Host);
        Add(nameof(Port), Port);
        Add(nameof(Database), Database);
        Add(nameof(User), User);
        Add(nameof(QueryUrl), QueryUrl);
        Add(nameof(Target), Target);
        Add(nameof(ClassName), ClassName);
        Add(nameof(Component), Component);
        Add(nameof(Runtime), Runtime);
        Add(nameof(UniqueKey), UniqueKey);
        Add(nameof(Workflow), Workflow);
        Add(nameof(Dimensions), Dimensions);
        Add(nameof(Metric), Metric);
        Add(nameof(File), File);
        if (Memory)
        {
            builder.Append(", Memory = True");
        }
        return true;
    }
}

/// <summary>Settings of <see cref="Env.FromEnvironment"/> and <see cref="Env.Create"/>.</summary>
public sealed record EnvOptions
{
    /// <summary>The bindings RPC endpoint; default <c>OPNGW_BINDINGS_URL</c>.</summary>
    public string? Url { get; init; }

    /// <summary>Bindings added to (and overriding) the entries of <c>OPNGW_BINDINGS</c>.</summary>
    public IReadOnlyDictionary<string, BindingConfig>? Bindings { get; init; }

    /// <summary>The environment variables to read instead of the process's
    /// (<c>OPNGW_BINDINGS_URL</c>, <c>OPNGW_BINDINGS</c>, PostgreSQL passwords, …).</summary>
    public IReadOnlyDictionary<string, string>? Variables { get; init; }

    /// <summary>Sends the RPC calls; default a <see cref="SocketsHttpHandler"/> without an HTTP
    /// proxy and without decompression. The environment never disposes a handler it was given.</summary>
    public HttpMessageHandler? Handler { get; init; }

    /// <summary>Bounds every call up to its answer's headers; default none (bodies stream: bound
    /// calls with a <see cref="CancellationToken"/>).</summary>
    public TimeSpan? Timeout { get; init; }
}

/// <summary>The bindings of an environment, from <c>OPNGW_BINDINGS_URL</c> and
/// <c>OPNGW_BINDINGS</c> (opngw ADR-0083). Safe for concurrent use; bindings are built on first
/// use and kept, so keep one <see cref="Env"/> for the process's lifetime. It owns its HTTP
/// connections: dispose it at the end.
/// <code>
/// using var env = Env.FromEnvironment();
/// var cache = env.Sqlite("cache");   // like D1
/// </code></summary>
public sealed class Env : IDisposable
{
    private readonly object _lock = new();
    private readonly Dictionary<string, BindingConfig> _configs = new(StringComparer.Ordinal);
    private readonly Dictionary<string, object> _bindings = new(StringComparer.Ordinal);
    private readonly Func<string, string?> _variable;

    private Env(EnvOptions options, Func<string, string?> variable)
    {
        _variable = variable;
        Url = string.IsNullOrEmpty(options.Url) ? NonEmpty(variable("OPNGW_BINDINGS_URL")) : options.Url;
        var text = variable("OPNGW_BINDINGS");
        if (!string.IsNullOrWhiteSpace(text))
        {
            foreach (var (name, config) in BindingConfig.ParseBindings(text))
            {
                _configs[name] = config;
            }
        }
        foreach (var (name, config) in options.Bindings ?? new Dictionary<string, BindingConfig>())
        {
            _configs[name] = config;
        }
        Transport = new Transport(options.Handler, options.Timeout);
    }

    /// <summary>The environment's bindings from <c>OPNGW_BINDINGS_URL</c> and
    /// <c>OPNGW_BINDINGS</c>, the variables the runner injects into every component (or
    /// <see cref="EnvOptions.Variables"/>), with the options' bindings on top. It makes no call;
    /// a binding that is not there fails when it is asked for. Throws
    /// <see cref="ConfigurationException"/> for an <c>OPNGW_BINDINGS</c> that is not valid.</summary>
    public static Env FromEnvironment(EnvOptions? options = null)
    {
        options ??= new EnvOptions();
        var variables = options.Variables;
        return new Env(options, variables is null
            ? Environment.GetEnvironmentVariable
            : name => variables.TryGetValue(name, out var value) ? value : null);
    }

    /// <summary>An environment configured by <paramref name="options"/> alone: nothing is read
    /// from the process's environment variables (only <see cref="EnvOptions.Variables"/>), for
    /// tests and local configurations.</summary>
    public static Env Create(EnvOptions options)
    {
        ArgumentNullException.ThrowIfNull(options);
        var variables = options.Variables ?? new Dictionary<string, string>();
        return new Env(options, name => variables.TryGetValue(name, out var value) ? value : null);
    }

    /// <summary>The bindings RPC endpoint, when there is one.</summary>
    public string? Url { get; }

    internal Transport Transport { get; }

    /// <summary>What serves bindings configured with <see cref="BindingConfig.File"/> or
    /// <see cref="BindingConfig.Memory"/>: it returns the URL of a bindings RPC endpoint that holds
    /// the binding under the same name. The dev runtime (Opngw.Sdk.Dev) installs it.</summary>
    internal static Func<string, BindingConfig, string>? LocalTargets { get; set; }

    /// <summary><see cref="LocalTargets"/>, after loading the dev runtime when the application
    /// references it (its type initializer installs it) but has not used it yet.</summary>
    private static Func<string, BindingConfig, string>? FindLocalTargets()
    {
        if (LocalTargets is { } serve)
        {
            return serve;
        }
        try
        {
            var type = Type.GetType("Opngw.Sdk.Dev.LocalTargets, Opngw.Sdk.Dev", throwOnError: false);
            if (type is not null)
            {
                System.Runtime.CompilerServices.RuntimeHelpers.RunClassConstructor(type.TypeHandle);
            }
        }
        catch (Exception error) when (error is IOException or BadImageFormatException or TypeLoadException)
        {
            // Opngw.Sdk.Dev is not there.
        }
        return LocalTargets;
    }

    /// <summary>The names of the configured bindings, sorted (ordinal).</summary>
    public IReadOnlyList<string> Names()
    {
        lock (_lock)
        {
            var names = _configs.Keys.ToList();
            names.Sort(StringComparer.Ordinal);
            return names;
        }
    }

    /// <summary>The kind of a binding; <see langword="null"/> when there is none of that name.</summary>
    public string? Kind(string name)
    {
        lock (_lock)
        {
            return _configs.TryGetValue(name, out var config) ? config.Kind : null;
        }
    }

    /// <summary>The configuration of a binding; <see langword="null"/> when there is none of that name.</summary>
    public BindingConfig? Config(string name)
    {
        lock (_lock)
        {
            return _configs.GetValueOrDefault(name);
        }
    }

    /// <summary>An environment variable as this environment reads it.</summary>
    internal string? Variable(string name) => _variable(name);

    /// <summary>Asks the proxy for its bindings (<c>GET /v1/bindings</c>) and adds those not
    /// configured yet. Useful where <c>OPNGW_BINDINGS</c> is missing; an application's own
    /// PostgreSQL instance is only in <c>OPNGW_BINDINGS</c>, never in the answer.</summary>
    public async Task DiscoverAsync(CancellationToken cancellationToken = default)
    {
        var call = new RpcCall(HttpMethod.Get, BaseUrl(null, null) + "/v1/bindings");
        var response = await Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if (response.StatusCode != System.Net.HttpStatusCode.OK)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        using var listing = await Transport.ReadJsonAsync(response, null, cancellationToken).ConfigureAwait(false);
        if (!Json.TryGet(listing.RootElement, "bindings", out var found) || found.ValueKind != JsonValueKind.Object)
        {
            return;
        }
        var parsed = found.EnumerateObject().Select(e => (e.Name, Config: BindingConfig.FromJson(e.Name, e.Value))).ToList();
        lock (_lock)
        {
            foreach (var (name, config) in parsed)
            {
                _configs.TryAdd(name, config);
            }
        }
    }

    /// <summary>The RPC endpoint of a binding, without a trailing slash.</summary>
    internal string BaseUrl(string? binding, string? overrideUrl)
    {
        var url = string.IsNullOrEmpty(overrideUrl) ? Url : overrideUrl;
        if (string.IsNullOrEmpty(url))
        {
            throw new ConfigurationException(
                "OPNGW_BINDINGS_URL is not set; outside opngw, configure the binding locally (EnvOptions.Bindings or an OPNGW_BINDINGS entry with connectionString, queryUrl or target)",
                "not_configured", 0, binding);
        }
        return url.TrimEnd('/');
    }

    /// <summary>The binding of that name and kind, built by <paramref name="build"/> on first use
    /// and kept. Every accessor goes through here: a missing name is
    /// <see cref="BindingNotFoundException"/>, another kind <see cref="WrongKindException"/>, a
    /// local file or in-memory target is served by the dev runtime.</summary>
    internal T Binding<T>(string name, string kind, Func<BindingConfig, T> build)
        where T : class
    {
        ArgumentNullException.ThrowIfNull(name);
        BindingConfig? config;
        object? cached;
        List<string> known;
        lock (_lock)
        {
            _configs.TryGetValue(name, out config);
            _bindings.TryGetValue(name, out cached);
            known = [.. _configs.Keys];
        }
        if (config is null)
        {
            known.Sort(StringComparer.Ordinal);
            var message = known.Count > 0
                ? "no binding of that name; this environment has " + string.Join(", ", known)
                : "no binding of that name; this environment has no bindings (OPNGW_BINDINGS is not set)";
            throw new BindingNotFoundException(message, "binding_not_found", 0, name);
        }
        if (config.Kind != kind)
        {
            throw new WrongKindException($"it is a {config.Kind} binding, not {kind}", "wrong_kind", 0, name);
        }
        if (cached is T hit)
        {
            return hit;
        }
        if (config.File is not null || config.Memory)
        {
            var serve = FindLocalTargets()
                ?? throw new ConfigurationException("local files and in-memory bindings need the dev runtime (the package Opngw.Sdk.Dev)", "unsupported", 0, name);
            string url;
            try
            {
                url = serve(name, config);
            }
            catch (Exception error) when (error is ArgumentException or InvalidOperationException or NotSupportedException or IOException)
            {
                throw new ConfigurationException(error.Message, "unsupported", 0, name);
            }
            config = config with { Url = url, File = null, Memory = false };
        }
        var built = build(config);
        lock (_lock)
        {
            if (_bindings.TryGetValue(name, out cached) && cached is T other)
            {
                return other;
            }
            _bindings[name] = built;
            return built;
        }
    }

    /// <summary>The SQLite binding of that name (like D1). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public Sqlite Sqlite(string name) => Binding(name, BindingKind.Sqlite, config => new Sqlite(this, name, config));

    /// <summary>The bucket binding of that name (like R2). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public Bucket Bucket(string name) => Binding(name, BindingKind.Bucket, config => new Bucket(this, name, config));

    /// <summary>The PostgreSQL binding of that name (like Hyperdrive). Throws
    /// <see cref="BindingNotFoundException"/>, <see cref="WrongKindException"/> or
    /// <see cref="ConfigurationException"/> for a local connection string that does not parse.</summary>
    public Postgres Postgres(string name) => Binding(name, BindingKind.Postgres, config => new Postgres(this, name, config));

    /// <summary>The KV namespace of that name (like Workers KV). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public Kv Kv(string name) => Binding(name, BindingKind.Kv, config => new Kv(this, name, config));

    /// <summary>The queue of that name (like Cloudflare Queues). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public QueueBinding Queue(string name) => Binding(name, BindingKind.Queue, config => new QueueBinding(this, name, config));

    /// <summary>The service binding of that name (like a Workers service binding). Throws
    /// <see cref="BindingNotFoundException"/>, <see cref="WrongKindException"/> or
    /// <see cref="ConfigurationException"/> for a local target that is not an absolute URL.</summary>
    public Service Service(string name) => Binding(name, BindingKind.Service, config => new Service(this, name, config));

    /// <summary>The workflow binding of that name (like a Cloudflare Workflows binding). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public WorkflowBinding Workflow(string name) => Binding(name, BindingKind.Workflow, config => new WorkflowBinding(this, name, config));

    /// <summary>The email binding of that name (Cloudflare's <c>send_email</c>). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public EmailBinding Email(string name) => Binding(name, BindingKind.Email, config => new EmailBinding(this, name, config));

    /// <summary>The vector index of that name (like Cloudflare Vectorize). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public VectorizeIndex Vectorize(string name) => Binding(name, BindingKind.Vectorize, config => new VectorizeIndex(this, name, config));

    /// <summary>The images binding of that name (like Cloudflare's images binding). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public ImagesBinding Images(string name) => Binding(name, BindingKind.Images, config => new ImagesBinding(this, name, config));

    /// <summary>The browser binding of that name (like Cloudflare Browser Rendering). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public Browser Browser(string name) => Binding(name, BindingKind.Browser, config => new Browser(this, name, config));

    /// <summary>The Durable Object namespace of that name (opngw ADR-0121 §6). Throws
    /// <see cref="BindingNotFoundException"/>, <see cref="WrongKindException"/>, or
    /// <see cref="ConfigurationException"/> when <c>OPNGW_BINDINGS</c> has no <c>unique_key</c>
    /// for it (a runner before agent 0.1.6).</summary>
    public DurableObjectNamespace DurableObject(string name) => Binding(name, BindingKind.DurableObject, config => new DurableObjectNamespace(this, name, config));

    /// <summary>The stream binding of that name (like Cloudflare's stream binding). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public StreamBinding Stream(string name) => Binding(name, BindingKind.Stream, config => new StreamBinding(this, name, config));

    /// <summary>The media binding of that name (like Cloudflare's media binding). Throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public MediaBinding Media(string name) => Binding(name, BindingKind.Media, config => new MediaBinding(this, name, config));

    /// <summary>The realtime binding of that name (opngw ADR-0156 §4): TURN credentials, SFU
    /// calls and meetings.</summary>
    public RealtimeBinding Realtime(string name) => Binding(name, BindingKind.Realtime, config => new RealtimeBinding(this, name, config));

    /// <summary>The Analytics Engine dataset of that name (opngw ADR-0140); throws
    /// <see cref="BindingNotFoundException"/> or <see cref="WrongKindException"/>.</summary>
    public AnalyticsEngineDataset AnalyticsEngine(string name) =>
        Binding(name, BindingKind.AnalyticsEngine, config => new AnalyticsEngineDataset(this, name, config));

    /// <summary>Closes the environment's connections. Bindings taken from it stop working.</summary>
    public void Dispose() => Transport.Dispose();

    private static string? NonEmpty(string? value) => string.IsNullOrEmpty(value) ? null : value;
}
