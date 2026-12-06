using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk.Dev;

/// <summary>Sends one engine call: the body of <c>POST /.opngw/v1/workflow</c>
/// (<c>{version, workflow, instance, steps}</c>), answered with its status and body
/// (<c>{steps, next}</c> with 200). An exception is a failure the engine retries like a bad
/// answer.</summary>
public delegate Task<InvocationAnswer> WorkflowCaller(ReadOnlyMemory<byte> body, CancellationToken cancellationToken);

/// <summary>Settings of a <see cref="WorkflowEngine"/>: the workflow in this process, or a
/// <see cref="Caller"/> that sends each call itself.</summary>
public sealed record WorkflowEngineOptions
{
    /// <summary>Runs this workflow in this process (the engine's clock is its steps' time).</summary>
    public IWorkflow? Workflow { get; init; }

    /// <summary>Sends each call through this instead; wins over <see cref="Workflow"/>.</summary>
    public WorkflowCaller? Caller { get; init; }

    /// <summary>The workflow's name in each call; default <c>workflow</c>.</summary>
    public string Name { get; init; } = "workflow";

    /// <summary>The retries of a failed call (the component's <c>workflow.retries</c>); default 3.</summary>
    public int Retries { get; init; } = 3;

    /// <summary>The engine's time; default a virtual clock at the current time.</summary>
    public DevClock? Clock { get; init; }

    /// <summary>How the workflow in this process writes and reads JSON (its
    /// <see cref="WorkflowRunOptions.JsonOptions"/>); the clock is always the engine's.</summary>
    public WorkflowRunOptions? RunOptions { get; init; }
}

/// <summary>A local stand-in for opngw's workflow engine: it keeps each instance's steps, calls the
/// workflow the way the engine does (replay plus new work) and applies the answer's <c>next</c>
/// (sleeps, waits for events, retries with backoff, pause, resume, terminate, restart) on a
/// <see cref="DevClock"/> (virtual by default, so a test sees a workflow through to its end in
/// milliseconds).
/// <code>
/// var engine = new WorkflowEngine(new WorkflowFunc(async (e, step) =&gt; await step.DoAsync("charge", () =&gt; 42)));
/// var i = await engine.Create().RunAsync();
/// Assert.Equal("complete", i.Status);
/// </code>
/// The workflow runs in this process (<see cref="WorkflowRunner"/> on the engine's clock), or a
/// <see cref="WorkflowCaller"/> sends each call itself (a component's
/// <c>POST /.opngw/v1/workflow</c>). A <see cref="DevRuntime"/> keeps one engine per workflow
/// binding (<see cref="DevRuntime.Workflow"/>). Safe for concurrent use.</summary>
public sealed partial class WorkflowEngine
{
    private readonly object _lock = new();
    private readonly Dictionary<string, DevWorkflowInstance> _instances = new(StringComparer.Ordinal);
    private readonly List<DevWorkflowInstance> _order = [];

    /// <summary>An engine that runs <paramref name="workflow"/> in this process on a virtual clock
    /// at the current time.</summary>
    public WorkflowEngine(IWorkflow workflow)
        : this(new WorkflowEngineOptions { Workflow = workflow ?? throw new ArgumentNullException(nameof(workflow)) })
    {
    }

    /// <summary>An engine with these settings. Throws <see cref="ArgumentException"/> without a
    /// workflow or a caller, or for negative retries.</summary>
    public WorkflowEngine(WorkflowEngineOptions options)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (options.Retries < 0)
        {
            throw new ArgumentException("dev: retries are 0 or more", nameof(options));
        }
        Name = options.Name ?? "workflow";
        Retries = options.Retries;
        Clock = options.Clock ?? DevClock.Virtual(DateTimeOffset.UtcNow);
        Caller = options.Caller
            ?? (options.Workflow is { } workflow
                ? InProcess(workflow, Clock, options.RunOptions)
                : throw new ArgumentException("dev: a workflow engine needs a workflow or a caller", nameof(options)));
    }

    /// <summary>A caller that runs <paramref name="workflow"/> with <see cref="WorkflowRunner"/> on
    /// <paramref name="clock"/>.</summary>
    internal static WorkflowCaller InProcess(IWorkflow workflow, DevClock clock, WorkflowRunOptions? options)
    {
        var run = (options ?? new WorkflowRunOptions()) with { Clock = new ClockTime(clock) };
        return async (body, cancellationToken) =>
        {
            var answer = await WorkflowRunner.RunAsync(workflow, body, run, cancellationToken).ConfigureAwait(false);
            return new InvocationAnswer(200, answer.ToJson());
        };
    }

    /// <summary>The workflow's name in each call.</summary>
    public string Name { get; }

    /// <summary>The retries of a failed call.</summary>
    public int Retries { get; }

    /// <summary>The engine's time.</summary>
    public DevClock Clock { get; }

    internal WorkflowCaller Caller { get; }

    [GeneratedRegex("^[A-Za-z0-9_][A-Za-z0-9_-]{0,99}\\z")]
    private static partial Regex IdPattern();

    /// <summary>Starts an instance, <c>queued</c> now. <paramref name="id"/>
    /// (<c>[A-Za-z0-9_][A-Za-z0-9_-]{0,99}</c>) defaults to a random UUID; <paramref name="parameters"/>
    /// is any value with a JSON form (a <see cref="JsonElement"/> as it is), <see langword="null"/>
    /// is JSON null. Throws <see cref="InvalidRequestException"/> for an id that is not valid and
    /// <see cref="InstanceExistsException"/> for one that is taken.</summary>
    public DevWorkflowInstance Create(string? id = null, object? parameters = null)
    {
        var instanceId = string.IsNullOrEmpty(id) ? DevUtil.Uuid4() : id;
        if (!IdPattern().IsMatch(instanceId))
        {
            throw new InvalidRequestException($"'{instanceId}' is not an instance id", "invalid", 400);
        }
        var value = parameters switch
        {
            null => DevWorkflowInstance.Null,
            JsonElement element => element.Clone(),
            _ => JsonSerializer.SerializeToElement(parameters, parameters.GetType(), DevUtil.Relaxed),
        };
        lock (_lock)
        {
            if (_instances.ContainsKey(instanceId))
            {
                throw new InstanceExistsException($"instance {instanceId} exists", "instance_exists", 409);
            }
            var instance = new DevWorkflowInstance(this, instanceId, value);
            _instances[instanceId] = instance;
            _order.Add(instance);
            return instance;
        }
    }

    /// <summary>The instance <paramref name="id"/>; <see langword="null"/> for none.</summary>
    public DevWorkflowInstance? Instance(string id)
    {
        lock (_lock)
        {
            return _instances.GetValueOrDefault(id);
        }
    }

    /// <summary>The instances, oldest first.</summary>
    public IReadOnlyList<DevWorkflowInstance> Instances
    {
        get
        {
            lock (_lock)
            {
                return [.. _order];
            }
        }
    }

    /// <summary>Calls every instance due at the engine's time once; returns how many.</summary>
    public async Task<int> RunDueAsync(CancellationToken cancellationToken = default)
    {
        var due = Instances.Where(i => i.Due).ToList();
        foreach (var i in due)
        {
            await i.CallAsync(cancellationToken).ConfigureAwait(false);
        }
        return due.Count;
    }

    /// <inheritdoc/>
    public override string ToString() => $"WorkflowEngine({Name})";

    /// <summary>A <see cref="DevClock"/> as the <see cref="TimeProvider"/> of the SDK's workflow steps.</summary>
    private sealed class ClockTime(DevClock clock) : TimeProvider
    {
        public override DateTimeOffset GetUtcNow() => clock.Now;
    }
}

/// <summary>A step as the <see cref="WorkflowEngine"/> recorded it.</summary>
/// <param name="Name">The step's name.</param>
/// <param name="Status"><c>complete</c>, <c>failed</c>, <c>sleeping</c> or <c>waiting</c>.</param>
/// <param name="Output">A complete step's output (an event's payload for a wait);
/// <see langword="null"/> otherwise.</param>
/// <param name="Error">Why a failed step failed for good; <see langword="null"/> while it is retried.</param>
/// <param name="Attempts">The attempts so far.</param>
public sealed record DevWorkflowStep(string Name, string Status, JsonElement? Output, string? Error, int Attempts);
