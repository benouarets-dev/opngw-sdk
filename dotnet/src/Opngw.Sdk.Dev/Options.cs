namespace Opngw.Sdk.Dev;

/// <summary>Settings of <see cref="DevRuntime.Start"/>.</summary>
public sealed record DevRuntimeOptions
{
    /// <summary>Keeps the state (<c>state.sqlite</c> for buckets, KV and queues;
    /// <c>&lt;name&gt;.sqlite</c> per SQLite binding) across runs in this directory; default
    /// everything in memory.</summary>
    public string? Dir { get; init; }

    /// <summary>The bindings by name.</summary>
    public IReadOnlyDictionary<string, DevBinding> Bindings { get; init; } = new Dictionary<string, DevBinding>();

    /// <summary>Cron expressions (five fields, UTC) fired at the invocations target by
    /// <see cref="DevRuntime.TickAsync"/>.</summary>
    public IReadOnlyList<string> Crons { get; init; } = [];

    /// <summary>The component in this process that cron fires, queue batches and workflow calls
    /// reach (<see cref="InvocationHandlers.From"/> runs the SDK's workflows in process).</summary>
    public InvocationHandler? Invocations { get; init; }

    /// <summary>A component's URL (a container's <c>http://localhost:8080</c>) that answers
    /// <c>POST /.opngw/v1/{scheduled,queue,workflow}</c>, when there is no <see cref="Invocations"/>.</summary>
    public string? Target { get; init; }

    /// <summary>The invocation token sent as a bearer; default <c>OPNGW_INVOCATION_TOKEN</c>, else
    /// a random one.</summary>
    public string? Token { get; init; }

    /// <summary>The runtime's time; default the real clock (<see cref="DevClock.Virtual"/> for tests).</summary>
    public DevClock? Clock { get; init; }

    /// <summary>Where the bindings RPC listens; default <c>127.0.0.1</c> (<c>0.0.0.0</c> serves containers).</summary>
    public string Host { get; init; } = "127.0.0.1";

    /// <summary>The port of the bindings RPC; default 0 (a free port).</summary>
    public int Port { get; init; }
}

/// <summary>One binding of the dev runtime: its kind (<see cref="BindingKind"/>) and the settings of
/// that kind.
/// <code>
/// new DevBinding(BindingKind.Queue) { Consumer = new DevConsumer { Retries = 1, DeadLetter = "jobs-dlq" } }
/// </code></summary>
public sealed record DevBinding
{
    /// <summary>A binding of <paramref name="kind"/> with the default settings.</summary>
    public DevBinding(string kind)
    {
        ArgumentNullException.ThrowIfNull(kind);
        Kind = kind;
    }

    /// <summary>The kind (<see cref="BindingKind"/>).</summary>
    public string Kind { get; }

    /// <summary>A SQLite binding's database file; <see langword="null"/> is
    /// <c>&lt;dir&gt;/&lt;name&gt;.sqlite</c>, or an in-memory database without a directory
    /// (<c>:memory:</c> is always in memory).</summary>
    public string? File { get; init; }

    /// <summary>Whether a bucket keeps every version of its objects (opngw ADR-0107, "Enabled").</summary>
    public bool Versioning { get; init; }

    /// <summary>A queue's consumer: its messages are delivered to the runtime's invocations
    /// target; <see langword="null"/> leaves the queue to be pulled.</summary>
    public DevConsumer? Consumer { get; init; }

    /// <summary>How long every message of a queue is delayed that names no delay of its own (0 to 12 hours).</summary>
    public TimeSpan DeliveryDelay { get; init; }

    /// <summary>A workflow binding's workflow name in each call; <see langword="null"/> is the binding's name.</summary>
    public string? Workflow { get; init; }

    /// <summary>The URL a service binding reaches (<c>http://localhost:8081</c>).</summary>
    public string? Target { get; init; }

    /// <summary>What a PostgreSQL binding answers (<c>postgres://user:password@host:port/db</c>).</summary>
    public string? ConnectionString { get; init; }

    /// <summary>What a PostgreSQL binding answers for <c>role=owner</c>; <see langword="null"/> is
    /// <see cref="ConnectionString"/>.</summary>
    public string? OwnerConnectionString { get; init; }

    /// <summary>A workflow's retries of a failed call (the component's <c>workflow.retries</c>; 3).</summary>
    public int Retries { get; init; } = 3;

    /// <summary>The From addresses (or bare domains for any address there) an email binding may
    /// send from; <see langword="null"/> allows any.</summary>
    public IReadOnlyList<string>? AllowedSenderAddresses { get; init; }

    /// <summary>The one recipient every message of an email binding must have;
    /// <see langword="null"/> for none.</summary>
    public string? DestinationAddress { get; init; }

    /// <summary>The recipients a message of an email binding may have; <see langword="null"/>
    /// allows any.</summary>
    public IReadOnlyList<string>? AllowedDestinationAddresses { get; init; }

    /// <summary>A vector index's dimensions (1–1536); <see langword="null"/> lets the first write fix
    /// them (opngw ADR-0126).</summary>
    public int? Dimensions { get; init; }

    /// <summary>A vector index's metric: <c>cosine</c> (the default, also for
    /// <see langword="null"/>), <c>euclidean</c> or <c>dot-product</c>.</summary>
    public string? Metric { get; init; }

    /// <summary>An Analytics Engine binding's dataset (opngw ADR-0140); <see langword="null"/> is
    /// the binding's name.</summary>
    public string? Dataset { get; init; }

    /// <summary>A vector index's metadata indexes, property (a dot path) to type (<c>string</c>,
    /// <c>number</c> or <c>boolean</c>): what <c>returnMetadata: "indexed"</c> returns;
    /// <see langword="null"/> for none.</summary>
    public IReadOnlyDictionary<string, string>? MetadataIndexes { get; init; }
}

/// <summary>A queue's consumer (the manifest's <c>triggers.queues</c> entry): the runtime delivers
/// the queue's messages in batches to its invocations target, as opngw's dispatcher does.
/// <see cref="Retries"/>, <see cref="RetryDelay"/> and <see cref="DeadLetter"/> apply to pulled
/// messages too.</summary>
public sealed record DevConsumer
{
    /// <summary>Messages per batch, 1–100 (default 10).</summary>
    public int BatchSize { get; init; } = 10;

    /// <summary>How often a message is retried before it is dead (default 3).</summary>
    public int Retries { get; init; } = 3;

    /// <summary>How long a retried message waits that names no delay of its own (default 0).</summary>
    public TimeSpan RetryDelay { get; init; }

    /// <summary>The queue that dead messages move to; <see langword="null"/> deletes them.</summary>
    public string? DeadLetter { get; init; }

    internal void Check(string binding)
    {
        if (BatchSize is < 1 or > 100)
        {
            throw new ArgumentException($"dev: binding {binding}: BatchSize is 1 to 100");
        }
        if (Retries < 0)
        {
            throw new ArgumentException($"dev: binding {binding}: Retries is at least 0");
        }
        if (RetryDelay < TimeSpan.Zero)
        {
            throw new ArgumentException($"dev: binding {binding}: RetryDelay is not negative");
        }
    }
}

/// <summary>What one queue batch came to (<see cref="DevRuntime.DeliverQueueAsync"/>).</summary>
/// <param name="Messages">The messages delivered (0 when none was visible).</param>
/// <param name="Acked">The messages acknowledged.</param>
/// <param name="Retried">The messages retried (or dead after their last attempt).</param>
/// <param name="Error">The handler's error, or why the call failed; <see langword="null"/> for none.</param>
public sealed record Delivery(int Messages, int Acked, int Retried, string? Error)
{
    internal static readonly Delivery None = new(0, 0, 0, null);
}

/// <summary>One invocation the runtime sends (opngw's invocation protocol): <c>POST</c> of
/// <see cref="Path"/> with a JSON body and the headers <c>content-type</c> and
/// <c>authorization: Bearer &lt;token&gt;</c>.</summary>
/// <param name="Path">The invocation's path (<see cref="ScheduledPath"/>, <see cref="QueuePath"/>).</param>
/// <param name="Headers">Its headers (lower-case names).</param>
/// <param name="Body">Its JSON body.</param>
public sealed record InvocationCall(string Path, IReadOnlyDictionary<string, string> Headers, ReadOnlyMemory<byte> Body)
{
    /// <summary>The path of cron fires: <c>{"cron": …, "scheduled_time": &lt;ms&gt;}</c>.</summary>
    public const string ScheduledPath = "/.opngw/v1/scheduled";

    /// <summary>The path of queue batches: <c>{"version": 1, "queue": …, "messages": […]}</c>,
    /// answered by a queue answer (<see cref="QueueAnswer.ToJson"/>).</summary>
    public const string QueuePath = "/.opngw/v1/queue";

    /// <summary>The path of workflow calls.</summary>
    public const string WorkflowPath = "/.opngw/v1/workflow";
}

/// <summary>An invocation's answer: the HTTP status and body (a queue batch: the queue answer as JSON).</summary>
public sealed record InvocationAnswer(int Status, ReadOnlyMemory<byte> Body)
{
    /// <summary>200 without a body (a cron fire's answer).</summary>
    public static InvocationAnswer Ok { get; } = new(200, ReadOnlyMemory<byte>.Empty);
}

/// <summary>The component in this process that cron fires and queue batches reach: it answers an
/// invocation like the component's HTTP server would. An exception counts like an answer of 500.
/// <see cref="DevRuntimeOptions.Target"/> reaches a component at a URL instead.</summary>
public delegate Task<InvocationAnswer> InvocationHandler(InvocationCall call, CancellationToken cancellationToken);

/// <summary>Invocation handlers for <see cref="DevRuntimeOptions.Invocations"/>.</summary>
public static class InvocationHandlers
{
    /// <summary>The SDK's <see cref="Invocations"/> in this process as the target: cron fires reach
    /// its scheduled handler and queue batches its queue handler; its workflows
    /// (<see cref="Invocations.WorkflowFor"/>) run in this process on the runtime's clock. Its token must be the runtime's
    /// (<see cref="DevRuntimeOptions.Token"/> and <see cref="Invocations.Token"/>, or
    /// <c>OPNGW_INVOCATION_TOKEN</c> for both).</summary>
    public static InvocationHandler From(Invocations invocations)
    {
        ArgumentNullException.ThrowIfNull(invocations);
        InvocationHandler handler = async (call, cancellationToken) =>
        {
            var request = new InvocationRequest("POST", call.Path, [.. call.Headers], call.Body);
            var response = await invocations.HandleAsync(request, cancellationToken).ConfigureAwait(false);
            return response is null
                ? new InvocationAnswer(404, System.Text.Encoding.UTF8.GetBytes("not an invocation"))
                : new InvocationAnswer(response.Status, response.Body);
        };
        Components.AddOrUpdate(handler, invocations);
        return handler;
    }

    /// <summary>The <see cref="Invocations"/> behind a handler of <see cref="From"/>, else
    /// <see langword="null"/>: its workflows run in the dev runtime's process on its clock.</summary>
    internal static Invocations? Of(InvocationHandler? handler) =>
        handler is not null && Components.TryGetValue(handler, out var invocations) ? invocations : null;

    private static readonly System.Runtime.CompilerServices.ConditionalWeakTable<InvocationHandler, Invocations> Components = new();
}
