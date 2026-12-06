using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Opngw.Sdk.Dev;

/// <summary>A local opngw for development and tests: SQLite bindings on files or in memory (D1's
/// semantics, sessions on the one file), buckets with conditions, ranges, metadata and versions, KV
/// with expiration, queues with consumers, retries and dead-letter queues, cron, workflows on a
/// <see cref="WorkflowEngine"/>, email kept as <c>.eml</c> files, vector indexes, low-fidelity
/// images, service and PostgreSQL bindings, all behind a bindings RPC server (version 1), so the SDK in this process
/// (<see cref="Env"/>), any other SDK, or a container (<see cref="Environ"/>) uses it unchanged.
/// Cron fires and queue batches reach an <see cref="InvocationHandler"/> in this process or a
/// component's URL, on a real or virtual <see cref="DevClock"/> (<see cref="TickAsync"/>,
/// <see cref="DrainAsync"/>, <see cref="RunAsync"/>).
/// <code>
/// await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
/// {
///     Dir = ".opngw/dev",
///     Bindings = new Dictionary&lt;string, DevBinding&gt;
///     {
///         ["db"] = new(BindingKind.Sqlite),
///         ["jobs"] = new(BindingKind.Queue) { Consumer = new DevConsumer() },
///     },
///     Invocations = handler,
/// });
/// using var env = dev.Env();
/// await env.Queue("jobs").SendAsync(new { id = 1 });
/// await dev.DrainAsync();
/// </code>
/// Workflows run in this process when the <see cref="DevRuntimeOptions.Invocations"/> handler comes
/// from <see cref="InvocationHandlers.From"/> with an <see cref="Invocations"/> that has them (on the
/// runtime's clock), else each call goes to the invocations target (<c>POST /.opngw/v1/workflow</c>).
/// Browser, stream and media bindings are listed (for discovery) and their calls answer 501
/// <c>unsupported_in_dev</c>: browsers run on opngw runners only, stream and media bindings on
/// opngw's control plane (ADR-0131). Safe for concurrent use.</summary>
public sealed partial class DevRuntime : IAsyncDisposable, IDisposable
{
    /// <summary>The largest object the dev runtime keeps (it holds bodies in SQLite).</summary>
    internal const int MaxObject = 512 << 20;

    /// <summary>The invocation token variable of a component.</summary>
    internal const string TokenVariable = "OPNGW_INVOCATION_TOKEN";

    private static readonly HashSet<string> Served = new(StringComparer.Ordinal)
    {
        BindingKind.Sqlite, BindingKind.Bucket, BindingKind.Kv, BindingKind.Queue, BindingKind.Service, BindingKind.Postgres,
        BindingKind.Workflow, BindingKind.Email, BindingKind.Vectorize, BindingKind.Images, BindingKind.Browser,
        BindingKind.Stream, BindingKind.Media, BindingKind.Realtime, BindingKind.AnalyticsEngine,
    };

    /// <summary>A binding with what the runtime keeps for it.</summary>
    private sealed record Bound(
        string Name,
        DevBinding Config,
        SqliteDb? Sqlite,
        QueueSettings Queue,
        WorkflowEngine? Engine,
        DevMail? Mail,
        DevVectorIndex? Vectors);

    private readonly string? _dir;
    private readonly IReadOnlyList<Cron> _crons;
    private readonly InvocationHandler? _invocations;
    private readonly string? _target;
    private readonly State _state;
    private readonly HttpClient _http;
    private readonly object _lock = new();
    private readonly SortedDictionary<string, Bound> _bindings = new(StringComparer.Ordinal);
    private readonly Dictionary<string, DateTimeOffset> _fired = new(StringComparer.Ordinal);
    private readonly SemaphoreSlim _kick = new(0, 1);
    private readonly CancellationTokenSource _closing = new();
    private HttpHost? _server;
    private int _closed;

    static DevRuntime() => LocalTargets.Install();

    private DevRuntime(DevRuntimeOptions options)
    {
        _dir = options.Dir;
        Clock = options.Clock ?? DevClock.Real();
        _crons = options.Crons.Select(Cron.Parse).ToList();
        _invocations = options.Invocations;
        _target = options.Target;
        var token = options.Token;
        if (string.IsNullOrEmpty(token))
        {
            token = Environment.GetEnvironmentVariable(TokenVariable);
        }
        Token = string.IsNullOrEmpty(token) ? DevUtil.Hex(24) : token;
        foreach (var (name, binding) in options.Bindings)
        {
            Check(name, binding);
        }
        _http = new HttpClient(new SocketsHttpHandler
        {
            UseProxy = false,
            AllowAutoRedirect = false,
            AutomaticDecompression = System.Net.DecompressionMethods.None,
            ConnectTimeout = TimeSpan.FromSeconds(30),
            UseCookies = false,
        })
        {
            Timeout = Timeout.InfiniteTimeSpan,
        };
        _state = new State(_dir, Clock);
        try
        {
            foreach (var (name, binding) in options.Bindings.OrderBy(e => e.Key, StringComparer.Ordinal))
            {
                Add(name, binding);
            }
        }
        catch
        {
            CloseStores();
            _http.Dispose();
            throw;
        }
    }

    /// <summary>Opens the state and serves the bindings RPC. Throws
    /// <see cref="ArgumentException"/> for a binding the runtime cannot serve,
    /// <see cref="FormatException"/> for a bad cron expression and <see cref="IOException"/> when
    /// it cannot listen.</summary>
    public static async Task<DevRuntime> StartAsync(DevRuntimeOptions options, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        var runtime = new DevRuntime(options);
        try
        {
            runtime._server = await HttpHost.StartAsync(options.Host, options.Port, runtime.ServeAsync, cancellationToken).ConfigureAwait(false);
        }
        catch
        {
            runtime.CloseStores();
            runtime._http.Dispose();
            throw;
        }
        return runtime;
    }

    /// <summary><see cref="StartAsync"/> for callers that cannot await (it blocks until the server listens).</summary>
    public static DevRuntime Start(DevRuntimeOptions options) =>
        Task.Run(() => StartAsync(options)).GetAwaiter().GetResult();

    private static void Check(string name, DevBinding binding)
    {
        if (string.IsNullOrEmpty(name))
        {
            throw new ArgumentException("dev: a binding needs a name");
        }
        ArgumentNullException.ThrowIfNull(binding);
        if (!Served.Contains(binding.Kind))
        {
            throw new ArgumentException($"dev: binding {name}: kind \"{binding.Kind}\" is not served by the dev runtime");
        }
        if (binding.Consumer is not null && binding.Kind != BindingKind.Queue)
        {
            throw new ArgumentException($"dev: binding {name}: only a queue has a consumer");
        }
        binding.Consumer?.Check(name);
        if (binding.DeliveryDelay < TimeSpan.Zero || binding.DeliveryDelay > TimeSpan.FromHours(12))
        {
            throw new ArgumentException($"dev: binding {name}: DeliveryDelay is 0 to 12 hours");
        }
        if (binding.Retries < 0)
        {
            throw new ArgumentException($"dev: binding {name}: Retries are 0 or more");
        }
        if (binding.Kind == BindingKind.Email)
        {
            DevMail.CheckBinding(name, binding);
        }
        if (binding.Kind == BindingKind.Vectorize)
        {
            DevVectorIndex.CheckBinding(name, binding);
        }
    }

    private void Add(string name, DevBinding binding)
    {
        SqliteDb? sqlite = null;
        if (binding.Kind == BindingKind.Sqlite)
        {
            var file = binding.File;
            if (file is null && _dir is not null)
            {
                file = Path.Combine(_dir, name + ".sqlite");
            }
            sqlite = new SqliteDb(file);
        }
        var consumer = binding.Consumer;
        var settings = new QueueSettings(
            consumer?.Retries ?? 3,
            (long)(consumer?.RetryDelay ?? TimeSpan.Zero).TotalMilliseconds,
            consumer?.DeadLetter,
            (long)binding.DeliveryDelay.TotalMilliseconds);
        var engine = binding.Kind == BindingKind.Workflow ? NewEngine(name, binding) : null;
        var mail = binding.Kind == BindingKind.Email ? new DevMail(name, binding, _dir, Clock) : null;
        var vectors = binding.Kind == BindingKind.Vectorize ? new DevVectorIndex(_state, name, binding) : null;
        lock (_lock)
        {
            _bindings[name] = new Bound(name, binding, sqlite, settings, engine, mail, vectors);
        }
    }

    /// <summary>A workflow binding's engine: the workflow in this process when the SDK's
    /// <see cref="Invocations"/> behind the handler has it, else calls of the invocations target.</summary>
    private WorkflowEngine NewEngine(string name, DevBinding binding)
    {
        var workflow = binding.Workflow ?? name;
        var component = InvocationHandlers.Of(_invocations);
        var found = component?.WorkflowFor(workflow);
        return new WorkflowEngine(new WorkflowEngineOptions
        {
            Name = workflow,
            Retries = binding.Retries,
            Clock = Clock,
            Workflow = found,
            RunOptions = component?.WorkflowOptions,
            Caller = found is null ? (body, cancellationToken) => InvokeAsync(InvocationCall.WorkflowPath, body.ToArray(), cancellationToken) : null,
        });
    }

    /// <summary>The engine of a workflow binding. Throws <see cref="ArgumentException"/> when
    /// there is no workflow binding <paramref name="name"/>.</summary>
    public WorkflowEngine Workflow(string name)
    {
        ArgumentNullException.ThrowIfNull(name);
        Bound? b;
        lock (_lock)
        {
            _bindings.TryGetValue(name, out b);
        }
        return b?.Engine ?? throw new ArgumentException($"dev: {name} is not a workflow binding", nameof(name));
    }

    // --- what other processes need -----------------------------------------------------------------

    /// <summary>The bindings RPC endpoint (<c>OPNGW_BINDINGS_URL</c>).</summary>
    public string Url => _server?.Url ?? throw new InvalidOperationException("dev: the runtime is not started");

    /// <summary>The invocation token the runtime sends (<c>OPNGW_INVOCATION_TOKEN</c> of the target).</summary>
    public string Token { get; }

    /// <summary>The runtime's clock.</summary>
    public DevClock Clock { get; }

    private List<Bound> AllBound()
    {
        lock (_lock)
        {
            return [.. _bindings.Values];
        }
    }

    private JsonObject Discovery()
    {
        var output = new JsonObject();
        foreach (var b in AllBound())
        {
            // Sorted keys, like the other SDKs' discovery.
            var entry = new JsonObject();
            if (b.Config.Kind == BindingKind.AnalyticsEngine)
            {
                entry["dataset"] = b.Config.Dataset ?? b.Name;
            }
            if (b.Config.Kind == BindingKind.Vectorize)
            {
                entry["dimensions"] = b.Config.Dimensions;
            }
            entry["kind"] = b.Config.Kind;
            if (b.Config.Kind == BindingKind.Vectorize)
            {
                entry["metric"] = b.Config.Metric ?? "cosine";
            }
            if (b.Engine is not null)
            {
                entry["workflow"] = b.Engine.Name;
            }
            output[b.Name] = entry;
        }
        return output;
    }

    /// <summary>The value for <c>OPNGW_BINDINGS</c>: the bindings' kinds, compact JSON with sorted keys.</summary>
    public string BindingsJson() => DevUtil.Write(Discovery());

    /// <summary>The variables a component (a container, another process) needs to use the runtime:
    /// <c>OPNGW_BINDINGS_URL</c>, <c>OPNGW_BINDINGS</c> and <c>OPNGW_INVOCATION_TOKEN</c>. A
    /// container reaches a runtime on the host through host.docker.internal: start it on
    /// <c>0.0.0.0</c> and replace the host of the URL.</summary>
    public IReadOnlyDictionary<string, string> Environ() => new Dictionary<string, string>(StringComparer.Ordinal)
    {
        ["OPNGW_BINDINGS_URL"] = Url,
        ["OPNGW_BINDINGS"] = BindingsJson(),
        [TokenVariable] = Token,
    };

    /// <summary>An SDK environment whose bindings are the runtime's (dispose it when done).</summary>
    public Env Env()
    {
        var bindings = new Dictionary<string, BindingConfig>(StringComparer.Ordinal);
        foreach (var b in AllBound())
        {
            bindings[b.Name] = new BindingConfig
            {
                Kind = b.Config.Kind,
                ConnectionString = b.Config.Kind == BindingKind.Postgres ? b.Config.ConnectionString : null,
                Workflow = b.Config.Kind == BindingKind.Workflow ? b.Config.Workflow ?? b.Name : null,
                Dataset = b.Config.Kind == BindingKind.AnalyticsEngine ? b.Config.Dataset ?? b.Name : null,
            };
        }
        return global::Opngw.Sdk.Env.Create(new EnvOptions { Url = Url, Bindings = bindings });
    }

    // --- invocations -------------------------------------------------------------------------------

    /// <summary>Sends an invocation to the target: the <see cref="InvocationHandler"/> or the target URL.</summary>
    private async Task<InvocationAnswer> InvokeAsync(string path, byte[] body, CancellationToken cancellationToken)
    {
        var headers = new Dictionary<string, string>(StringComparer.Ordinal)
        {
            ["content-type"] = "application/json",
            ["authorization"] = "Bearer " + Token,
        };
        if (_invocations is not null)
        {
            var answer = await _invocations(new InvocationCall(path, headers, body), cancellationToken).ConfigureAwait(false);
            return answer ?? throw new InvalidOperationException("the invocations handler answered null");
        }
        if (string.IsNullOrEmpty(_target))
        {
            throw new InvalidOperationException("dev: no invocations target (DevRuntimeOptions.Invocations or Target)");
        }
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, _closing.Token);
        timeout.CancelAfter(TimeSpan.FromMinutes(15));
        using var request = new HttpRequestMessage(HttpMethod.Post, _target.TrimEnd('/') + path)
        {
            Content = new ByteArrayContent(body),
        };
        request.Content.Headers.TryAddWithoutValidation("content-type", "application/json");
        request.Headers.TryAddWithoutValidation("authorization", "Bearer " + Token);
        using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, timeout.Token).ConfigureAwait(false);
        var stream = await response.Content.ReadAsStreamAsync(timeout.Token).ConfigureAwait(false);
        await using (stream.ConfigureAwait(false))
        {
            var buffer = new MemoryStream();
            var chunk = new byte[81920];
            int read;
            while (buffer.Length < 4 << 20 && (read = await stream.ReadAsync(chunk, timeout.Token).ConfigureAwait(false)) > 0)
            {
                buffer.Write(chunk, 0, read);
            }
            return new InvocationAnswer((int)response.StatusCode, buffer.ToArray());
        }
    }

    /// <summary>Fires a cron trigger now, as opngw's scheduler does (<c>POST /.opngw/v1/scheduled</c>
    /// with the start of the current minute). Throws <see cref="InvalidOperationException"/> when
    /// the target fails or answers anything but 200.</summary>
    public Task ScheduledAsync(string cron, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(cron);
        var now = Clock.Now;
        return FireAsync(cron, now.AddTicks(-(now.UtcTicks % TimeSpan.TicksPerMinute)), cancellationToken);
    }

    private async Task FireAsync(string cron, DateTimeOffset at, CancellationToken cancellationToken)
    {
        var body = DevUtil.WriteBytes(new JsonObject
        {
            ["cron"] = cron,
            ["scheduled_time"] = at.ToUnixTimeMilliseconds(),
        });
        InvocationAnswer answer;
        try
        {
            answer = await InvokeAsync(InvocationCall.ScheduledPath, body, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error) when (error is not OutOfMemoryException)
        {
            throw new InvalidOperationException($"dev: cron \"{cron}\": {error.Message}", error);
        }
        if (answer.Status != 200)
        {
            throw new InvalidOperationException($"dev: cron \"{cron}\": status {answer.Status}: {Encoding.UTF8.GetString(answer.Body.Span)}");
        }
    }

    private Bound LookupQueue(string name)
    {
        Bound? b;
        lock (_lock)
        {
            _bindings.TryGetValue(name, out b);
        }
        return b is { Config.Kind: BindingKind.Queue } ? b : throw new ArgumentException("dev: no queue " + name, nameof(name));
    }

    /// <summary>Hands one batch of a queue with a consumer to the invocations target, with opngw's
    /// semantics: ids neither acknowledged nor retried are acknowledged, any answer but 200 retries
    /// the whole batch, a message retried after its last allowed attempt moves to the dead-letter
    /// queue (or is deleted). Without visible messages it returns a delivery of 0 messages. Throws
    /// <see cref="ArgumentException"/> when there is no such queue or it has no consumer.</summary>
    public async Task<Delivery> DeliverQueueAsync(string name, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(name);
        var b = LookupQueue(name);
        var consumer = b.Config.Consumer ?? throw new ArgumentException($"dev: queue {name} has no consumer", nameof(name));
        var messages = _state.QueuePull(name, consumer.BatchSize, 15 * 60_000L, b.Queue);
        if (messages.Count == 0)
        {
            return Delivery.None;
        }
        var leases = new Dictionary<string, string>(StringComparer.Ordinal);
        var order = new List<string>();
        var wire = new JsonArray();
        foreach (var m in messages)
        {
            var id = (string)m["id"]!;
            leases[id] = (string)m["lease_id"]!;
            order.Add(id);
            var copy = (JsonObject)m.DeepClone();
            copy.Remove("lease_id");
            wire.Add(copy);
        }
        var body = DevUtil.WriteBytes(new JsonObject
        {
            ["version"] = 1,
            ["queue"] = name,
            ["messages"] = wire,
        });
        string? error = null;
        JsonElement? answer = null;
        JsonDocument? document = null;
        try
        {
            try
            {
                var a = await InvokeAsync(InvocationCall.QueuePath, body, cancellationToken).ConfigureAwait(false);
                if (a.Status != 200)
                {
                    error = $"status {a.Status}: {Encoding.UTF8.GetString(a.Body.Span)}";
                }
                else
                {
                    try
                    {
                        document = JsonDocument.Parse(a.Body);
                        if (document.RootElement.ValueKind == JsonValueKind.Object)
                        {
                            answer = document.RootElement;
                        }
                    }
                    catch (JsonException)
                    {
                        // not an answer
                    }
                    if (answer is null)
                    {
                        error = "the answer is not a queue answer";
                    }
                }
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception failure) when (failure is not OutOfMemoryException)
            {
                error = failure.Message;
            }
            var acks = new List<string>();
            var retries = new List<LeaseRetry>();
            if (answer is not { } reply)
            {
                retries.AddRange(order.Select(id => new LeaseRetry(leases[id], null)));
            }
            else
            {
                error = DevUtil.Text(reply, "error");
                var retried = new HashSet<string>(StringComparer.Ordinal);
                if (DevUtil.Get(reply, "retry") is { ValueKind: JsonValueKind.Array } list)
                {
                    foreach (var r in list.EnumerateArray())
                    {
                        if (DevUtil.Text(r, "id") is { } id && leases.TryGetValue(id, out var lease) && retried.Add(id))
                        {
                            long? delay;
                            try
                            {
                                delay = DevUtil.OptionalLong(r, "delay_seconds", "delay_seconds");
                            }
                            catch (DevFailure)
                            {
                                delay = null;
                            }
                            retries.Add(new LeaseRetry(lease, delay));
                        }
                    }
                }
                acks.AddRange(order.Where(id => !retried.Contains(id)).Select(id => leases[id]));
            }
            var (acked, retriedCount) = _state.QueueAck(name, acks, retries, b.Queue);
            return new Delivery(messages.Count, acked, retriedCount, error);
        }
        finally
        {
            document?.Dispose();
        }
    }

    /// <summary>Does the work that is due at the runtime's time, once: cron fires of the current
    /// minute (the first tick only notes the minute; fires of the last five minutes are caught up),
    /// one batch per queue with a consumer and visible messages, and a call of every due workflow
    /// instance. A failed fire or batch does not stop the others. Returns whether it did anything; throws
    /// <see cref="InvalidOperationException"/> after all the work when something failed (the first
    /// failure, or an <see cref="AggregateException"/> of all, as the inner exception).</summary>
    public async Task<bool> TickAsync(CancellationToken cancellationToken = default)
    {
        var errors = new List<Exception>();
        var did = await TickOnceAsync(errors, cancellationToken).ConfigureAwait(false);
        ThrowAll("tick", errors);
        return did;
    }

    private async Task<bool> TickOnceAsync(List<Exception> errors, CancellationToken cancellationToken)
    {
        var did = false;
        var now = Clock.Now;
        var minute = now.AddTicks(-(now.UtcTicks % TimeSpan.TicksPerMinute));
        foreach (var c in _crons)
        {
            DateTimeOffset? last;
            lock (_lock)
            {
                last = _fired.TryGetValue(c.Expression, out var seen) ? seen : null;
                _fired[c.Expression] = minute;
            }
            if (last is null)
            {
                continue;
            }
            for (var t = last.Value.AddMinutes(1); t <= minute; t = t.AddMinutes(1))
            {
                if (minute - t > TimeSpan.FromMinutes(5) || !c.Matches(t))
                {
                    continue;
                }
                did = true;
                try
                {
                    await FireAsync(c.Expression, t, cancellationToken).ConfigureAwait(false);
                }
                catch (InvalidOperationException error)
                {
                    errors.Add(error);
                }
            }
        }
        foreach (var b in AllBound())
        {
            if (b.Engine is not null && await b.Engine.RunDueAsync(cancellationToken).ConfigureAwait(false) > 0)
            {
                did = true;
            }
            if (b.Config.Consumer is null)
            {
                continue;
            }
            try
            {
                if ((await DeliverQueueAsync(b.Name, cancellationToken).ConfigureAwait(false)).Messages > 0)
                {
                    did = true;
                }
            }
            catch (Exception error) when (error is InvalidOperationException or Microsoft.Data.Sqlite.SqliteException or ObjectDisposedException)
            {
                errors.Add(error);
            }
        }
        return did;
    }

    private static void ThrowAll(string what, List<Exception> errors)
    {
        if (errors.Count == 0)
        {
            return;
        }
        throw new InvalidOperationException(
            $"dev: {what}: {errors[0].Message}",
            errors.Count == 1 ? errors[0] : new AggregateException(errors));
    }

    /// <summary>The earliest time something becomes due (a delayed or retried message, a workflow's
    /// sleep or retry), if any.</summary>
    private DateTimeOffset? NextDue()
    {
        DateTimeOffset? next = null;
        foreach (var b in AllBound())
        {
            foreach (var i in b.Engine?.Instances ?? [])
            {
                var s = i.Status;
                if (i.NextAt is not { } due || i.Ended || s is "paused" or "waiting")
                {
                    continue;
                }
                if (next is null || due < next)
                {
                    next = due;
                }
            }
            if (b.Config.Consumer is null || _state.QueueNext(b.Name) is not { } at)
            {
                continue;
            }
            var t = DateTimeOffset.FromUnixTimeMilliseconds(at);
            if (next is null || t < next)
            {
                next = t;
            }
        }
        return next;
    }

    /// <summary>Does all work until nothing is left but waits for events and future cron fires: it
    /// ticks, and on a virtual clock moves the clock to the next delayed or retried message,
    /// workflow sleep or retry. On the real clock it stops when nothing is due now. Throws <see cref="InvalidOperationException"/> when something
    /// failed (after the loop) or the work did not settle within <paramref name="maxTicks"/>.</summary>
    public async Task DrainAsync(int maxTicks = 10_000, CancellationToken cancellationToken = default)
    {
        var errors = new List<Exception>();
        for (var n = 0; n < maxTicks; n++)
        {
            if (await TickOnceAsync(errors, cancellationToken).ConfigureAwait(false))
            {
                continue;
            }
            var next = NextDue();
            if (next is null || !Clock.IsVirtual || next <= Clock.Now)
            {
                ThrowAll("drain", errors);
                return;
            }
            Clock.Set(next.Value);
        }
        errors.Add(new InvalidOperationException($"dev: drain did not settle within {maxTicks.ToString(CultureInfo.InvariantCulture)} ticks"));
        ThrowAll("drain", errors);
    }

    private void Wake()
    {
        try
        {
            if (_kick.CurrentCount == 0)
            {
                _kick.Release();
            }
        }
        catch (Exception error) when (error is SemaphoreFullException or ObjectDisposedException)
        {
            // already woken, or closed
        }
    }

    /// <summary>Ticks every 250 ms (and at once after a send) until the runtime is disposed or
    /// <paramref name="cancellationToken"/> is canceled: what opngw's control plane and runners do,
    /// in this process. Failures are written to standard error. The task completes when it stops.</summary>
    public async Task RunAsync(CancellationToken cancellationToken = default)
    {
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, _closing.Token);
        while (!stop.IsCancellationRequested)
        {
            try
            {
                await TickAsync(stop.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (stop.IsCancellationRequested)
            {
                return;
            }
            catch (InvalidOperationException error)
            {
                if (Volatile.Read(ref _closed) == 0)
                {
                    await Console.Error.WriteLineAsync("opngw dev: " + error.Message).ConfigureAwait(false);
                }
            }
            try
            {
                await _kick.WaitAsync(250, stop.Token).ConfigureAwait(false);
            }
            catch (Exception error) when (error is OperationCanceledException or ObjectDisposedException)
            {
                return;
            }
        }
    }

    /// <summary>Stops the server and closes the databases.</summary>
    public async ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref _closed, 1) == 1)
        {
            return;
        }
        await _closing.CancelAsync().ConfigureAwait(false);
        Wake();
        if (_server is not null)
        {
            await _server.DisposeAsync().ConfigureAwait(false);
        }
        _http.Dispose();
        CloseStores();
        _closing.Dispose();
        _kick.Dispose();
    }

    /// <summary>Stops the server and closes the databases.</summary>
    public void Dispose() => Task.Run(() => DisposeAsync().AsTask()).GetAwaiter().GetResult();

    private void CloseStores()
    {
        foreach (var b in AllBound())
        {
            b.Sqlite?.Dispose();
        }
        _state.Dispose();
    }

    /// <inheritdoc/>
    public override string ToString() => $"DevRuntime({_server?.Url})";
}
