using System.Globalization;
using System.Reflection;
using System.Runtime.ExceptionServices;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk.Objects;

/// <summary>The classes a class host serves and their live objects (opngw ADR-0121 §2, §4): the
/// object protocol under <see cref="Invocations.ObjectsPath"/>, plugged into
/// <see cref="Invocations.Objects"/>, which checks the invocation token first.
/// <code>
/// using var env = Env.FromEnvironment();
/// using var objects = new ObjectHost(env).Register&lt;Counter&gt;().Register&lt;Room&gt;();
/// var invocations = new Invocations { Objects = objects, Queue = … };
/// app.UseOpngwInvocations(invocations);   // Opngw.Sdk.AspNetCore
/// </code>
/// <list type="bullet">
/// <item>the registry (<c>GET /.opngw/v1/objects</c>) and the alarms
/// (<c>GET /.opngw/v1/objects/alarms</c>);</item>
/// <item>the events <c>fetch</c>, <c>rpc/{method}</c>, <c>alarm</c> and
/// <c>websocket/{message|close|error}</c> of <c>/.opngw/v1/objects/{class}/{id}/…</c>, each
/// answered with <c>x-opngw-alarm</c>;</item>
/// <item>one instance per object, constructed on its first event and evicted 10 s after its last
/// one; one event at a time per object, as workerd's input gate, except calls that come back
/// through the object's own chain (A → B → A), which run at once;</item>
/// <item>storage in one SQLite file per object in workerd's layout under
/// <c>OPNGW_OBJECTS_DIR</c> or <see cref="DefaultDirectory"/>.</item>
/// </list>
/// Thread-safe.</summary>
public sealed partial class ObjectHost : IObjectHost, IDisposable
{
    /// <summary>Where the runner mounts the environment's objects directory.</summary>
    public const string DefaultDirectory = "/var/lib/opngw-objects";

    private const string NamespaceHeader = "x-opngw-object-namespace";
    private const string NameHeader = "x-opngw-object-name";
    private const string ChainHeader = "x-opngw-object-chain";
    private const string UrlHeader = "x-opngw-object-url";
    private const string AuthorizationHeader = "x-opngw-object-authorization";
    private const string WebSocketIdHeader = "x-opngw-websocket-id";
    private const string AcceptHeader = "x-opngw-websocket-accept";
    private const string AlarmHeader = "x-opngw-alarm";

    private readonly Env _env;
    private readonly string _directory;
    private readonly object _lock = new();
    private readonly Dictionary<string, Func<State, Env, DurableObject>> _classes = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Instance> _live = new(StringComparer.Ordinal);
    private readonly Dictionary<string, MetadataFile> _metas = new(StringComparer.Ordinal);
    private readonly HashSet<string> _seen = new(StringComparer.Ordinal);

    /// <summary>A host whose objects get <paramref name="env"/>; their files are under
    /// <paramref name="directory"/>, else the variable <c>OPNGW_OBJECTS_DIR</c>, else
    /// <see cref="DefaultDirectory"/>.</summary>
    public ObjectHost(Env env, string? directory = null)
    {
        ArgumentNullException.ThrowIfNull(env);
        _env = env;
        _directory = directory is { Length: > 0 } ? directory
            : env.Variable("OPNGW_OBJECTS_DIR") is { Length: > 0 } configured ? configured
            : DefaultDirectory;
    }

    /// <summary>How long an idle instance stays (workerd's 10 s; changeable for tests).</summary>
    internal static TimeSpan EvictAfter { get; set; } = TimeSpan.FromSeconds(10);

    /// <summary>How long <c>blockConcurrencyWhile</c> may run (30 s, as Cloudflare).</summary>
    internal static TimeSpan BlockTimeout { get; set; } = TimeSpan.FromSeconds(30);

    /// <summary>Whether this process is a class host (<c>OPNGW_OBJECT_HOST=1</c>): the runner runs
    /// the component's program once more as its class host, so an application can skip work a
    /// class host does not need.</summary>
    public static bool IsObjectHost => Environment.GetEnvironmentVariable("OPNGW_OBJECT_HOST") == "1";

    [GeneratedRegex("^[0-9a-f]{64}$")]
    private static partial Regex ObjectIdPattern();

    /// <summary>Registers <typeparamref name="T"/> under <paramref name="className"/> (default
    /// its type name; the manifest's <c>class_name</c>), constructed with its
    /// <c>(State, Env)</c> constructor, and returns the host so registrations chain. Registering
    /// a name again replaces it.</summary>
    public ObjectHost Register<T>(string? className = null)
        where T : DurableObject
    {
        var constructor = typeof(T).GetConstructor([typeof(State), typeof(Env)])
            ?? throw new ArgumentException($"{typeof(T).Name} has no public constructor ({nameof(State)}, {nameof(Env)})", nameof(T));
        return Register(className ?? typeof(T).Name, (state, env) =>
        {
            try
            {
                return (DurableObject)constructor.Invoke([state, env]);
            }
            catch (TargetInvocationException error) when (error.InnerException is not null)
            {
                ExceptionDispatchInfo.Throw(error.InnerException);
                throw;
            }
        });
    }

    /// <summary>Registers a class under <paramref name="className"/> with the function that
    /// constructs its instances, and returns the host.</summary>
    public ObjectHost Register(string className, Func<State, Env, DurableObject> factory)
    {
        ArgumentException.ThrowIfNullOrEmpty(className);
        ArgumentNullException.ThrowIfNull(factory);
        lock (_lock)
        {
            _classes[className] = factory;
        }
        return this;
    }

    /// <summary>The registered class names, sorted.</summary>
    public IReadOnlyList<string> ClassNames
    {
        get
        {
            lock (_lock)
            {
                return [.. _classes.Keys.Order(StringComparer.Ordinal)];
            }
        }
    }

    /// <summary>Evicts every object and closes the namespaces' metadata databases.</summary>
    public void Dispose()
    {
        List<Instance> live;
        List<MetadataFile> metas;
        lock (_lock)
        {
            live = [.. _live.Values];
            metas = [.. _metas.Values];
            _live.Clear();
            _metas.Clear();
        }
        foreach (var instance in live)
        {
            instance.Dispose();
        }
        foreach (var meta in metas)
        {
            meta.Dispose();
        }
    }

    // --- answers -------------------------------------------------------------------------------

    private static InvocationResponse Json(int status, Action<Utf8JsonWriter> write, params KeyValuePair<string, string>[] headers) =>
        new(status, Transport.WriteJson(write)) { Headers = [new("content-type", "application/json"), .. headers] };

    private static InvocationResponse Problem(int status, string code, string message, params KeyValuePair<string, string>[] headers) =>
        Json(status, w =>
        {
            w.WriteStartObject();
            w.WriteStartObject("error");
            w.WriteString("code", code);
            w.WriteString("message", message);
            w.WriteEndObject();
            w.WriteEndObject();
        }, headers);

    /// <summary>The name and message of a thrown error, as JavaScript sees them.</summary>
    private static (string Name, string Message) Describe(Exception error) => error switch
    {
        ObjectException o => (string.IsNullOrEmpty(o.Name) ? "Error" : o.Name, o.Detail),
        _ => (error.GetType().Name, error.Message),
    };

    private static InvocationResponse Thrown(int status, Exception error, params KeyValuePair<string, string>[] headers)
    {
        var (name, message) = Describe(error);
        return Json(status, w =>
        {
            w.WriteStartObject();
            w.WriteStartObject("exception");
            w.WriteString("name", name);
            w.WriteString("message", message);
            w.WriteEndObject();
            w.WriteEndObject();
        }, headers);
    }

    // --- the protocol --------------------------------------------------------------------------

    /// <summary>Answers one request of the object protocol (its token already checked).</summary>
    public async Task<InvocationResponse> HandleAsync(InvocationRequest request, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        var path = request.Path;
        var query = path.IndexOf('?', StringComparison.Ordinal);
        if (query >= 0)
        {
            path = path[..query];
        }
        if (!Invocations.IsObjectsPath(path))
        {
            return Problem(404, "unknown_call", "not an object protocol path");
        }
        var rest = path[Invocations.ObjectsPath.Length..];
        var get = string.Equals(request.Method, "GET", StringComparison.OrdinalIgnoreCase);
        if (rest is "" or "/")
        {
            if (!get)
            {
                return Problem(405, "method_not_allowed", "GET only");
            }
            var names = ClassNames;
            return Json(200, w =>
            {
                w.WriteStartObject();
                w.WriteStartObject("sdk");
                w.WriteString("language", "dotnet");
                w.WriteString("version", global::Opngw.Sdk.Sdk.Version);
                w.WriteEndObject();
                w.WriteStartArray("classes");
                foreach (var name in names)
                {
                    w.WriteStringValue(name);
                }
                w.WriteEndArray();
                w.WriteEndObject();
            });
        }
        if (rest == "/alarms")
        {
            if (!get)
            {
                return Problem(405, "method_not_allowed", "GET only");
            }
            var alarms = Alarms();
            return Json(200, w =>
            {
                w.WriteStartObject();
                w.WriteStartArray("alarms");
                foreach (var (ns, id, name, ms) in alarms)
                {
                    w.WriteStartObject();
                    w.WriteString("namespace", ns);
                    w.WriteString("id", id);
                    if (name is null)
                    {
                        w.WriteNull("name");
                    }
                    else
                    {
                        w.WriteString("name", name);
                    }
                    w.WriteNumber("time", ms);
                    w.WriteEndObject();
                }
                w.WriteEndArray();
                w.WriteEndObject();
            });
        }
        var parts = rest[1..].Split('/');
        if (parts.Length is not (3 or 4))
        {
            return Problem(404, "unknown_call", "not an object protocol path");
        }
        var className = Uri.UnescapeDataString(parts[0]);
        var objectId = parts[1];
        var kind = parts[2];
        var method = parts.Length == 4 ? Uri.UnescapeDataString(parts[3]) : "";
        Func<State, Env, DurableObject>? factory;
        lock (_lock)
        {
            _classes.TryGetValue(className, out factory);
        }
        if (factory is null)
        {
            return Problem(404, "class_not_found", $"class {className} is not registered (registered: {string.Join(", ", ClassNames)})");
        }
        if (!ObjectIdPattern().IsMatch(objectId))
        {
            return Problem(400, "invalid", "an object id is 64 lowercase hex digits");
        }
        var post = string.Equals(request.Method, "POST", StringComparison.OrdinalIgnoreCase);
        var known = (kind == "fetch" && method.Length == 0)
            || (kind == "rpc" && method.Length > 0 && post)
            || (kind == "alarm" && method.Length == 0 && post)
            || (kind == "websocket" && method is "message" or "close" or "error" && post);
        if (!known)
        {
            return Problem(404, "unknown_call", "not an object protocol path");
        }
        string uniqueKey;
        DurableObjectNamespace? binding;
        try
        {
            (uniqueKey, binding) = NamespaceOf(className, request.Header(NamespaceHeader) ?? "");
        }
        catch (ArgumentException error)
        {
            return Problem(400, "invalid", error.Message);
        }
        var rawName = request.Header(NameHeader);
        var ev = new ObjectEvent(className, factory, uniqueKey, binding, objectId, rawName is null ? null : Uri.UnescapeDataString(rawName),
            request.Header(ChainHeader) is { Length: > 0 } chain ? chain : null);
        return await DeliverAsync(ev, request, kind, method, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>The namespace of an event: its unique key (the event's header, or the
    /// <c>OPNGW_BINDINGS</c> entry of the class) and the binding that names it for
    /// callbacks.</summary>
    private (string UniqueKey, DurableObjectNamespace? Binding) NamespaceOf(string className, string uniqueKey)
    {
        var component = _env.Variable("OPNGW_COMPONENT");
        DurableObjectNamespace? byClass = null;
        foreach (var ns in Namespaces())
        {
            if (uniqueKey.Length > 0 && ns.UniqueKey == uniqueKey)
            {
                return (uniqueKey, ns);
            }
            if (ns.ClassName == className && ns.Runtime == "container" && (string.IsNullOrEmpty(component) || ns.Component == component))
            {
                byClass = ns;
            }
        }
        var key = uniqueKey.Length > 0 ? uniqueKey : byClass?.UniqueKey ?? "";
        if (key.Length == 0 || key is "." or ".." || key.IndexOfAny(['/', '\\', '\0']) >= 0)
        {
            throw new ArgumentException("the event names no valid namespace (x-opngw-object-namespace)");
        }
        return (key, byClass);
    }

    private List<DurableObjectNamespace> Namespaces()
    {
        var found = new List<DurableObjectNamespace>();
        foreach (var name in _env.Names())
        {
            if (_env.Kind(name) != BindingKind.DurableObject)
            {
                continue;
            }
            try
            {
                found.Add(_env.DurableObject(name));
            }
            catch (OpngwException)
            {
                // An entry without a unique key names no namespace of a class host.
            }
        }
        return found;
    }

    // --- storage -------------------------------------------------------------------------------

    private MetadataFile Meta(string uniqueKey)
    {
        lock (_lock)
        {
            if (_metas.TryGetValue(uniqueKey, out var meta))
            {
                return meta;
            }
            var directory = Path.Combine(_directory, uniqueKey);
            Directory.CreateDirectory(directory);
            meta = new MetadataFile(Path.Combine(directory, "metadata.sqlite"));
            _metas[uniqueKey] = meta;
            return meta;
        }
    }

    /// <summary>An object's storage (for tests and tools); the caller closes it.</summary>
    internal Storage OpenStorage(string uniqueKey, string objectId, string? name)
    {
        var meta = Meta(uniqueKey);
        var db = new SqliteFile(Path.Combine(_directory, uniqueKey, objectId + ".sqlite"));
        try
        {
            return new Storage(db, meta, objectId, name);
        }
        catch
        {
            db.Dispose();
            throw;
        }
    }

    /// <summary>The alarms of the namespaces this host served or serves.</summary>
    private List<(string Namespace, string Id, string? Name, long Time)> Alarms()
    {
        var component = _env.Variable("OPNGW_COMPONENT");
        var keys = new SortedSet<string>(StringComparer.Ordinal);
        HashSet<string> registered;
        lock (_lock)
        {
            keys.UnionWith(_seen);
            registered = [.. _classes.Keys];
        }
        foreach (var ns in Namespaces())
        {
            if (ns.Runtime == "container" && ns.ClassName is { } c && registered.Contains(c)
                && (string.IsNullOrEmpty(component) || ns.Component == component))
            {
                keys.Add(ns.UniqueKey);
            }
        }
        var alarms = new List<(string, string, string?, long)>();
        foreach (var key in keys)
        {
            if (!File.Exists(Path.Combine(_directory, key, "metadata.sqlite")))
            {
                continue;
            }
            foreach (var row in Meta(key).Alarms())
            {
                alarms.Add((key, (string)row[0]!, row[2] as string, (row[1] is long ns ? ns : 0) / 1_000_000));
            }
        }
        return alarms;
    }

    // --- instances -----------------------------------------------------------------------------

    private sealed record ObjectEvent(
        string ClassName, Func<State, Env, DurableObject> Factory, string UniqueKey, DurableObjectNamespace? Binding,
        string Id, string? Name, string? Chain)
    {
        public string Key => UniqueKey + "/" + Id;

        /// <summary>Whether the event comes back through the object's own chain (A → B → A): the
        /// object appears before the chain's last entry, the one the proxy appended for this
        /// event.</summary>
        public bool Reentrant
        {
            get
            {
                if (Chain is null)
                {
                    return false;
                }
                var entries = Chain.Split(',', StringSplitOptions.TrimEntries);
                return entries.SkipLast(1).Contains(Key, StringComparer.Ordinal);
            }
        }
    }

    /// <summary>The live instance of an event, constructed on its first event, counted as active
    /// until <see cref="Instance.Release"/>.</summary>
    internal async Task<Instance> AcquireAsync(string className, string uniqueKey, string id, string? name, DurableObjectNamespace? binding)
    {
        Func<State, Env, DurableObject>? factory;
        lock (_lock)
        {
            _classes.TryGetValue(className, out factory);
        }
        return await AcquireAsync(new ObjectEvent(className, factory!, uniqueKey, binding, id, name, null)).ConfigureAwait(false);
    }

    private async Task<Instance> AcquireAsync(ObjectEvent ev)
    {
        while (true)
        {
            Instance? instance;
            bool created;
            lock (_lock)
            {
                _seen.Add(ev.UniqueKey);
                created = !_live.TryGetValue(ev.Key, out instance);
                if (created)
                {
                    instance = new Instance(ev.Key, this);
                    _live[ev.Key] = instance;
                }
            }
            if (created)
            {
                await ConstructAsync(instance!, ev).ConfigureAwait(false);
            }
            await instance!.Ready.Task.ConfigureAwait(false);
            if (instance.Error is { } error)
            {
                Drop(instance);
                ExceptionDispatchInfo.Throw(error);
            }
            if (instance.Enter())
            {
                return instance;
            }
        }
    }

    private async Task ConstructAsync(Instance instance, ObjectEvent ev)
    {
        Storage? storage = null;
        try
        {
            storage = OpenStorage(ev.UniqueKey, ev.Id, ev.Name);
            var state = new State(instance, new DurableObjectId(ev.Id, ev.Name), storage, ev.Binding, _env);
            instance.State = state;
            var previous = ObjectChain.Current;
            ObjectChain.Current = ev.Chain;
            try
            {
                instance.Object = ev.Factory(state, _env) ?? throw new InvalidOperationException($"the constructor of {ev.ClassName} returned null");
            }
            finally
            {
                ObjectChain.Current = previous;
            }
            if (instance.Gate is { } gate)
            {
                await gate.Task.ConfigureAwait(false);
            }
            if (state.Failed is { } failed)
            {
                ExceptionDispatchInfo.Throw(failed);
            }
        }
        catch (Exception error)
        {
            instance.Error = error;
            storage?.Close();
        }
        finally
        {
            instance.Ready.TrySetResult();
        }
    }

    /// <summary>Removes an instance from the live set.</summary>
    internal void Drop(Instance instance)
    {
        lock (_lock)
        {
            if (_live.TryGetValue(instance.Key, out var current) && current == instance)
            {
                _live.Remove(instance.Key);
            }
        }
    }

    /// <summary>How many instances are live (for tests).</summary>
    internal int LiveCount
    {
        get
        {
            lock (_lock)
            {
                return _live.Count;
            }
        }
    }

    // --- events --------------------------------------------------------------------------------

    private async Task<InvocationResponse> DeliverAsync(ObjectEvent ev, InvocationRequest request, string kind, string method, CancellationToken cancellationToken)
    {
        Instance instance;
        var entered = false;
        while (true)
        {
            try
            {
                instance = await AcquireAsync(ev).ConfigureAwait(false);
            }
            catch (Exception error)
            {
                return Thrown(500, error);
            }
            try
            {
                if (!ev.Reentrant)
                {
                    await instance.Input.WaitAsync(cancellationToken).ConfigureAwait(false);
                    entered = true;
                }
                await instance.WaitForGateAsync().ConfigureAwait(false);
            }
            catch
            {
                if (entered)
                {
                    instance.Input.Release();
                }
                instance.Release();
                throw;
            }
            if (!instance.Dead)
            {
                break;
            }
            // Reset while the event waited: deliver it to the next instance.
            if (entered)
            {
                instance.Input.Release();
                entered = false;
            }
            instance.Release();
        }
        var previous = ObjectChain.Current;
        ObjectChain.Current = ev.Chain;
        try
        {
            return kind switch
            {
                "fetch" => await FetchAsync(instance, request, cancellationToken).ConfigureAwait(false),
                "rpc" => await RpcAsync(instance, request, method, cancellationToken).ConfigureAwait(false),
                "alarm" => await AlarmAsync(instance, request, cancellationToken).ConfigureAwait(false),
                _ => await WebSocketAsync(instance, request, method, cancellationToken).ConfigureAwait(false),
            };
        }
        finally
        {
            ObjectChain.Current = previous;
            if (entered)
            {
                instance.Input.Release();
            }
            instance.Release();
        }
    }

    private static KeyValuePair<string, string> Alarm(State state) => new(AlarmHeader, state.Storage.AlarmHeader());

    /// <summary>An answer of an event: a failed <c>blockConcurrencyWhile</c> turns it into a
    /// 500.</summary>
    private static InvocationResponse Answer(State state, int status, Action<Utf8JsonWriter>? write)
    {
        if (state.Failed is { } failed)
        {
            return Thrown(500, failed, Alarm(state));
        }
        return write is null
            ? new InvocationResponse(status, ReadOnlyMemory<byte>.Empty) { Headers = [Alarm(state)] }
            : Json(status, write, Alarm(state));
    }

    private static JsonElement? Body(InvocationRequest request)
    {
        try
        {
            using var document = JsonDocument.Parse(request.Body.Length == 0 ? "{}"u8.ToArray() : request.Body);
            return document.RootElement.ValueKind == JsonValueKind.Object ? document.RootElement.Clone() : null;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private static async Task<InvocationResponse> RpcAsync(Instance instance, InvocationRequest request, string method, CancellationToken cancellationToken)
    {
        var state = instance.State!;
        if (Body(request) is not { } body || !body.TryGetProperty("args", out var args) || args.ValueKind != JsonValueKind.Array)
        {
            return Problem(400, "invalid", "the body is not {\"args\": [...]}", Alarm(state));
        }
        object? result;
        try
        {
            result = await RpcMethods.CallAsync(instance.Object!, method, [.. args.EnumerateArray()], cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return state.Failed is null ? Thrown(200, error, Alarm(state)) : Answer(state, 200, null);
        }
        byte[] encoded;
        try
        {
            encoded = RpcValue.Encode(result);
        }
        catch (OpngwException error)
        {
            return Thrown(200, new ObjectException("TypeError", error.Message), Alarm(state));
        }
        return Answer(state, 200, w =>
        {
            w.WriteStartObject();
            w.WritePropertyName("result");
            w.WriteRawValue(encoded, skipInputValidation: true);
            w.WriteEndObject();
        });
    }

    private static async Task<InvocationResponse> AlarmAsync(Instance instance, InvocationRequest request, CancellationToken cancellationToken)
    {
        var state = instance.State!;
        var body = Body(request);
        var retryCount = body is { } b && b.TryGetProperty("retry_count", out var r) && r.ValueKind == JsonValueKind.Number && r.TryGetInt32(out var n) ? n : 0;
        var isRetry = body is { } c && c.TryGetProperty("is_retry", out var i) && i.ValueKind == JsonValueKind.True;
        var before = state.Storage.AlarmNanos();
        try
        {
            await instance.Object!.AlarmAsync(new AlarmInfo(retryCount, isRetry), cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return Thrown(500, error, Alarm(state));
        }
        if (state.Storage.AlarmNanos() is { } after && after == before)
        {
            state.Storage.DeleteAlarm();
        }
        return Answer(state, 204, null);
    }

    private static async Task<InvocationResponse> WebSocketAsync(Instance instance, InvocationRequest request, string method, CancellationToken cancellationToken)
    {
        var state = instance.State!;
        var target = instance.Object!;
        if (Body(request) is not { } body
            || !body.TryGetProperty("websocket", out var described)
            || described.ValueKind != JsonValueKind.Object
            || !described.TryGetProperty("id", out var id)
            || id.ValueKind != JsonValueKind.String
            || id.GetString()!.Length == 0)
        {
            return Problem(400, "invalid", "the body names no websocket", Alarm(state));
        }
        var ws = state.Socket(described);
        try
        {
            switch (method)
            {
                case "message":
                    var message = body.TryGetProperty("message", out var m) ? RpcValue.Decode(m) : null;
                    if (message is not (string or byte[]))
                    {
                        throw new ObjectException("TypeError", "a WebSocket message is text or bytes");
                    }
                    await target.WebSocketMessageAsync(ws, message, cancellationToken).ConfigureAwait(false);
                    break;
                case "close":
                    var code = body.TryGetProperty("code", out var c) && c.ValueKind == JsonValueKind.Number && c.TryGetInt32(out var number) && number != 0 ? number : 1005;
                    var reason = body.TryGetProperty("reason", out var r) && r.ValueKind == JsonValueKind.String ? r.GetString()! : "";
                    var clean = body.TryGetProperty("was_clean", out var w) && w.ValueKind == JsonValueKind.True;
                    await target.WebSocketCloseAsync(ws, code, reason, clean, cancellationToken).ConfigureAwait(false);
                    break;
                default:
                    var text = body.TryGetProperty("error", out var e) && e.ValueKind == JsonValueKind.String ? e.GetString()! : "";
                    await target.WebSocketErrorAsync(ws, new ObjectException("Error", text), cancellationToken).ConfigureAwait(false);
                    break;
            }
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return Thrown(500, error, Alarm(state));
        }
        return Answer(state, 204, null);
    }

    /// <summary>A fetch event: the caller's request as the object sees it (its
    /// <c>authorization</c> back from <c>x-opngw-object-authorization</c>, no other
    /// <c>x-opngw-…</c> fields), its answer with the alarm header, or the accept of a
    /// WebSocket.</summary>
    private static async Task<InvocationResponse> FetchAsync(Instance instance, InvocationRequest request, CancellationToken cancellationToken)
    {
        var state = instance.State!;
        var headers = new List<KeyValuePair<string, string>>();
        foreach (var (name, value) in request.Headers)
        {
            if (name.Equals("authorization", StringComparison.OrdinalIgnoreCase) || name.StartsWith("x-opngw-", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }
            headers.Add(new(name, value));
        }
        if (request.Header(AuthorizationHeader) is { } authorization)
        {
            headers.Add(new("authorization", authorization));
        }
        var inner = new Request(request.Method, request.Header(UrlHeader) is { Length: > 0 } url ? url : "http://object/", headers, request.Body)
        {
            WebSocketId = request.Header(WebSocketIdHeader) is { Length: > 0 } wsId ? wsId : null,
        };
        Response? response;
        try
        {
            response = await instance.Object!.FetchAsync(inner, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return Thrown(500, error, Alarm(state));
        }
        if (state.Failed is { } failed)
        {
            return Thrown(500, failed, Alarm(state));
        }
        if (inner.Accepted is { } ws)
        {
            ws.Answered();
            var attachment = ws.Attachment;
            var accept = Encoding.UTF8.GetString(Transport.WriteJson(w =>
            {
                w.WriteStartObject();
                w.WriteStartArray("tags");
                foreach (var tag in ws.Tags)
                {
                    w.WriteStringValue(tag);
                }
                w.WriteEndArray();
                w.WritePropertyName("attachment");
                if (attachment is null)
                {
                    w.WriteNullValue();
                }
                else
                {
                    w.WriteRawValue(attachment, skipInputValidation: true);
                }
                w.WriteEndObject();
            }));
            return new InvocationResponse(200, ReadOnlyMemory<byte>.Empty) { Headers = [Alarm(state), new(AcceptHeader, accept)] };
        }
        if (response is null)
        {
            return Thrown(500, new ObjectException("TypeError", "fetch() did not return a Response"), Alarm(state));
        }
        return new InvocationResponse(response.Status, response.Body) { Headers = [.. response.Headers, Alarm(state)] };
    }

    /// <inheritdoc/>
    public override string ToString() => string.Create(CultureInfo.InvariantCulture, $"ObjectHost({string.Join(", ", ClassNames)})");
}

/// <summary>One live object.</summary>
internal sealed class Instance(string key, ObjectHost host) : IDisposable
{
    private int _active;
    private int _busy;
    private Timer? _timer;
    private int _closed;

    public string Key { get; } = key;

    public object Lock { get; } = new();

    /// <summary>Completed when the constructor returned (and its blockConcurrencyWhile
    /// ended).</summary>
    public TaskCompletionSource Ready { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

    /// <summary>The constructor's failure.</summary>
    public Exception? Error { get; set; }

    public DurableObject? Object { get; set; }

    public State? State { get; set; }

    /// <summary>The input gate: one event at a time.</summary>
    public SemaphoreSlim Input { get; } = new(1, 1);

    /// <summary>Held by a running blockConcurrencyWhile.</summary>
    public TaskCompletionSource? Gate { get; set; }

    public bool Dead { get; private set; }

    /// <summary>Counts an event as active unless the instance is dead; stops its eviction.</summary>
    public bool Enter()
    {
        lock (Lock)
        {
            if (Dead)
            {
                return false;
            }
            _active++;
            _timer?.Dispose();
            _timer = null;
            return true;
        }
    }

    /// <summary>Waits while a blockConcurrencyWhile holds the object.</summary>
    public async Task WaitForGateAsync()
    {
        while (true)
        {
            Task? gate;
            lock (Lock)
            {
                gate = Dead ? null : Gate?.Task;
            }
            if (gate is null)
            {
                return;
            }
            await gate.ConfigureAwait(false);
        }
    }

    /// <summary>Ends an event.</summary>
    public void Release()
    {
        lock (Lock)
        {
            _active--;
        }
        Idle();
    }

    /// <summary>Counts work of waitUntil.</summary>
    public void Busy(int delta)
    {
        lock (Lock)
        {
            _busy += delta;
        }
        if (delta < 0)
        {
            Idle();
        }
    }

    /// <summary>An idle instance is evicted after <see cref="ObjectHost.EvictAfter"/>; a dead one
    /// closes at once.</summary>
    private void Idle()
    {
        bool close;
        lock (Lock)
        {
            if (_active > 0 || _busy > 0)
            {
                return;
            }
            close = Dead;
            if (!close)
            {
                _timer?.Dispose();
                _timer = new Timer(_ => Evict(), null, ObjectHost.EvictAfter, Timeout.InfiniteTimeSpan);
            }
        }
        if (close)
        {
            CloseResources();
        }
    }

    private void Evict()
    {
        lock (Lock)
        {
            if (_active > 0 || _busy > 0 || Dead)
            {
                return;
            }
            Dead = true;
            _timer?.Dispose();
            _timer = null;
        }
        host.Drop(this);
        CloseResources();
    }

    /// <summary>Drops the instance after a failed blockConcurrencyWhile; its storage closes when
    /// its last event ends.</summary>
    public void Reset()
    {
        lock (Lock)
        {
            Dead = true;
        }
        host.Drop(this);
    }

    /// <summary>Closes the instance at once (the host is disposed).</summary>
    public void Dispose()
    {
        lock (Lock)
        {
            Dead = true;
            _timer?.Dispose();
            _timer = null;
        }
        CloseResources();
    }

    private void CloseResources()
    {
        if (Interlocked.Exchange(ref _closed, 1) != 0)
        {
            return;
        }
        try
        {
            switch (Object)
            {
                case IAsyncDisposable asyncDisposable:
                    _ = asyncDisposable.DisposeAsync().AsTask().ContinueWith(
                        t => _ = t.Exception, CancellationToken.None, TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
                    break;
                case IDisposable disposable:
                    disposable.Dispose();
                    break;
            }
        }
        catch (Exception)
        {
            // The object's own failure does not keep its storage open.
        }
        State?.Storage.Close();
    }
}
