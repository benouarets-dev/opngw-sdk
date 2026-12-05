using System.Globalization;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace Opngw.Sdk;

// Durable workflows (opngw ADR-0087), shaped like Cloudflare Workflows: RunAsync(event, step) with
// DoAsync, SleepAsync, SleepUntilAsync and WaitForEventAsync marking the durable points. The
// control plane keeps all state; each call (POST /.opngw/v1/workflow) carries the recorded steps,
// WorkflowRunner.RunAsync runs the workflow from the start, returns recorded outputs without
// running a step again, runs new steps until the first one that sleeps, waits or fails, and
// answers with the steps it finished and what comes next.
//
// Code outside DoAsync runs on every call: keep side effects and anything non-deterministic
// (time, random values) inside steps. A suspended call never completes the task of the step that
// suspended it; once the answer is fixed those tasks are canceled, so the workflow's finally
// blocks run (as Go's deferred calls do).

/// <summary>A durable workflow: <see cref="RunAsync"/> is called for every piece of work and
/// replays the steps recorded so far. Its result (JSON) is the instance's output; an exception
/// fails the instance.</summary>
public interface IWorkflow
{
    /// <summary>Runs the workflow for one call of the engine.</summary>
    Task<object?> RunAsync(WorkflowEvent workflowEvent, WorkflowStep workflowStep);
}

/// <summary>An optional base class of a workflow, as on Cloudflare: override
/// <see cref="RunAsync"/>. <see cref="Env"/> is what the constructor was given.
/// <code>
/// sealed class Checkout(Env env) : WorkflowEntrypoint(env)
/// {
///     public override async Task&lt;object?&gt; RunAsync(WorkflowEvent workflowEvent, WorkflowStep workflowStep)
///     {
///         var order = workflowEvent.Decode&lt;Order&gt;()!;
///         var reservation = await workflowStep.DoAsync("reserve", () =&gt; Reserve(order));
///         await workflowStep.SleepAsync("cool-off", TimeSpan.FromMinutes(10));
///         var approval = await workflowStep.WaitForEventAsync("approval", "approved", TimeSpan.FromDays(1));
///         return await workflowStep.DoAsync("pay", () =&gt; Pay(reservation), new StepConfig { Retries = new RetryConfig { Limit = 5 } });
///     }
/// }
/// </code></summary>
public abstract class WorkflowEntrypoint : IWorkflow
{
    /// <summary>A workflow with the environment it may use.</summary>
    protected WorkflowEntrypoint(Env? env = null) => Env = env;

    /// <summary>The environment the workflow was given.</summary>
    public Env? Env { get; }

    /// <inheritdoc/>
    public abstract Task<object?> RunAsync(WorkflowEvent workflowEvent, WorkflowStep workflowStep);
}

/// <summary>A function as an <see cref="IWorkflow"/>.</summary>
public sealed class WorkflowFunc : IWorkflow
{
    private readonly Func<WorkflowEvent, WorkflowStep, Task<object?>> _run;

    /// <summary>The workflow <paramref name="run"/>.</summary>
    public WorkflowFunc(Func<WorkflowEvent, WorkflowStep, Task<object?>> run)
    {
        ArgumentNullException.ThrowIfNull(run);
        _run = run;
    }

    /// <inheritdoc/>
    public Task<object?> RunAsync(WorkflowEvent workflowEvent, WorkflowStep workflowStep) => _run(workflowEvent, workflowStep);
}

/// <summary>What <see cref="IWorkflow.RunAsync"/> gets: the instance and its params.</summary>
public sealed record WorkflowEvent
{
    /// <summary>The instance's id.</summary>
    public required string InstanceId { get; init; }

    /// <summary>The workflow's (the component's) name.</summary>
    public string Workflow { get; init; } = "";

    /// <summary>The instance's params as JSON (<c>null</c> without).</summary>
    public JsonElement Payload { get; init; }

    /// <summary>When the instance was created.</summary>
    public DateTimeOffset Timestamp { get; init; }

    /// <summary>The params mapped to <typeparamref name="T"/> by <see cref="JsonSerializer"/>.</summary>
    public T? Decode<T>(JsonSerializerOptions? options = null) =>
        Payload.ValueKind == JsonValueKind.Undefined ? default : Payload.Deserialize<T>(options);
}

/// <summary>What <see cref="WorkflowStep.WaitForEventAsync"/> returns.</summary>
/// <param name="Type">The event's type.</param>
/// <param name="Payload">The event's payload as JSON (<c>null</c> without).</param>
public sealed record StepEvent(string Type, JsonElement Payload)
{
    /// <summary>The payload mapped to <typeparamref name="T"/> by <see cref="JsonSerializer"/>.</summary>
    public T? Decode<T>(JsonSerializerOptions? options = null) =>
        Payload.ValueKind == JsonValueKind.Undefined ? default : Payload.Deserialize<T>(options);
}

/// <summary>How a step's retry delay grows.</summary>
public enum WorkflowBackoff
{
    /// <summary>The same delay every time.</summary>
    Constant,

    /// <summary>The delay times the attempt.</summary>
    Linear,

    /// <summary>The delay doubling every attempt (the engine's default).</summary>
    Exponential,
}

/// <summary>A step's retries, as on Cloudflare.</summary>
public sealed record RetryConfig
{
    /// <summary>At most this many retries (the engine allows 100; 0: none).</summary>
    public required int Limit { get; init; }

    /// <summary>The first delay (the engine waits at least 1 s); default the engine's 10 s.</summary>
    public TimeSpan? Delay { get; init; }

    /// <summary>How the delay grows; default exponential.</summary>
    public WorkflowBackoff? Backoff { get; init; }
}

/// <summary>A step's own settings, as on Cloudflare.</summary>
public sealed record StepConfig
{
    /// <summary>The step's retries; default the component's <c>workflow.retries</c> (10 s,
    /// exponential).</summary>
    public RetryConfig? Retries { get; init; }

    /// <summary>The longest one attempt may take; a slower attempt fails (and is retried). Its
    /// function's token is canceled then.</summary>
    public TimeSpan? Timeout { get; init; }
}

/// <summary>Thrown in a step (or in <see cref="IWorkflow.RunAsync"/>): the step is not retried;
/// the instance fails unless the workflow handles the <see cref="WorkflowStepException"/> it
/// gets.</summary>
public class NonRetryableException : Exception
{
    /// <summary>An error without a message.</summary>
    public NonRetryableException()
    {
    }

    /// <summary>An error with a message.</summary>
    public NonRetryableException(string message)
        : base(message)
    {
    }

    /// <summary>An error with a message and its cause.</summary>
    public NonRetryableException(string message, Exception innerException)
        : base(message, innerException)
    {
    }
}

/// <summary>A step that failed for good (its retries are used up, or its wait timed out), thrown
/// again in every later call at the step's place; the workflow may handle it. Its message is
/// <c>step &lt;name&gt;: &lt;error&gt;</c>.</summary>
public sealed class WorkflowStepException(string step, string message, int attempts)
    : Exception($"step {step}: {message}")
{
    /// <summary>The step's name.</summary>
    public string Step { get; } = step;

    /// <summary>The step's last error as the engine recorded it.</summary>
    public string Detail { get; } = message;

    /// <summary>How many attempts the step made.</summary>
    public int Attempts { get; } = attempts;

    /// <summary>Whether a <see cref="WorkflowStep.WaitForEventAsync"/> ran out of time.</summary>
    public bool IsTimeout => Detail == "timeout";
}

/// <summary>What comes after a call: <c>continue</c>, <c>sleep</c> (<see cref="Name"/>,
/// <see cref="Until"/>), <c>wait</c> (<see cref="Name"/>, <see cref="Event"/>,
/// <see cref="TimeoutMs"/>), <c>retry</c> (<see cref="Name"/>, <see cref="Error"/>,
/// <see cref="Retries"/>), <c>complete</c> (<see cref="Output"/>) or <c>fail</c>
/// (<see cref="Error"/>).</summary>
public sealed record WorkflowNext
{
    /// <summary>The kind.</summary>
    public required string Kind { get; init; }

    /// <summary>The step a sleep, wait or retry is for.</summary>
    public string? Name { get; init; }

    /// <summary>The end of a sleep (RFC 3339, UTC, milliseconds).</summary>
    public string? Until { get; init; }

    /// <summary>The event type a wait is for.</summary>
    public string? Event { get; init; }

    /// <summary>A wait's timeout in milliseconds; <see langword="null"/>: the engine's 24 hours.</summary>
    public long? TimeoutMs { get; init; }

    /// <summary>The error of a retry or a failure (at most 4096 characters).</summary>
    public string? Error { get; init; }

    /// <summary>A retry's own settings; <see langword="null"/>: the component's.</summary>
    public RetryConfig? Retries { get; init; }

    /// <summary>The output of a completion.</summary>
    public JsonElement? Output { get; init; }

    internal void Write(Utf8JsonWriter writer)
    {
        writer.WriteStartObject();
        writer.WriteString("kind", Kind);
        if (Name is not null)
        {
            writer.WriteString("name", Name);
        }
        if (Until is not null)
        {
            writer.WriteString("until", Until);
        }
        if (Event is not null)
        {
            writer.WriteString("event", Event);
        }
        if (TimeoutMs is { } timeout)
        {
            writer.WriteNumber("timeout_ms", timeout);
        }
        if (Error is not null)
        {
            writer.WriteString("error", Error);
        }
        if (Retries is { } retries)
        {
            writer.WriteStartObject("retries");
            writer.WriteNumber("limit", retries.Limit);
            if (retries.Delay is { } delay)
            {
                writer.WriteNumber("delay_ms", (long)Math.Round(delay.TotalMilliseconds));
            }
            if (retries.Backoff is { } backoff)
            {
                writer.WriteString("backoff", backoff switch
                {
                    WorkflowBackoff.Constant => "constant",
                    WorkflowBackoff.Linear => "linear",
                    _ => "exponential",
                });
            }
            writer.WriteEndObject();
        }
        if (Kind == "complete")
        {
            writer.WritePropertyName("output");
            if (Output is { ValueKind: not JsonValueKind.Undefined } output)
            {
                output.WriteTo(writer);
            }
            else
            {
                writer.WriteNullValue();
            }
        }
        writer.WriteEndObject();
    }
}

/// <summary>A step finished in a call.</summary>
/// <param name="Name">The step's name.</param>
/// <param name="Output">Its output as JSON.</param>
public sealed record WorkflowStepResult(string Name, JsonElement Output);

/// <summary>The answer to a workflow call: <c>{"steps": [{"name", "output"}], "next": {…}}</c>.</summary>
public sealed record WorkflowAnswer
{
    /// <summary>The steps finished in this call, in the order they finished.</summary>
    public required IReadOnlyList<WorkflowStepResult> Steps { get; init; }

    /// <summary>What comes next.</summary>
    public required WorkflowNext Next { get; init; }

    /// <summary>The answer's JSON body.</summary>
    public byte[] ToJson() => Transport.WriteJson(writer =>
    {
        writer.WriteStartObject();
        writer.WriteStartArray("steps");
        foreach (var step in Steps)
        {
            writer.WriteStartObject();
            writer.WriteString("name", step.Name);
            writer.WritePropertyName("output");
            step.Output.WriteTo(writer);
            writer.WriteEndObject();
        }
        writer.WriteEndArray();
        writer.WritePropertyName("next");
        Next.Write(writer);
        writer.WriteEndObject();
    });
}

/// <summary>Settings of <see cref="WorkflowRunner.RunAsync(IWorkflow, JsonElement, WorkflowRunOptions?, CancellationToken)"/>.</summary>
public sealed record WorkflowRunOptions
{
    /// <summary>The time sleeps and waits start from: a test engine's virtual clock; default the
    /// system's.</summary>
    public TimeProvider? Clock { get; init; }

    /// <summary>How step outputs and the workflow's output are written and read; default
    /// <see cref="JsonSerializer"/>'s defaults with non-ASCII kept as it is.</summary>
    public JsonSerializerOptions? JsonOptions { get; init; }
}

/// <summary>Answers calls of the engine (the body of <c>POST /.opngw/v1/workflow</c>).
/// <see cref="Invocations"/> calls it; use it directly to serve the path yourself.</summary>
public static class WorkflowRunner
{
    /// <summary>The longest step name.</summary>
    public const int MaxStepName = 256;

    /// <summary>The largest output of one step (JSON): the answer must fit in 1 MiB with its
    /// envelope.</summary>
    public const int MaxStepOutput = Invocations.MaxInvocationBody - 4096;

    /// <summary>Once new steps of a call produced this much output, the next new step waits for a
    /// new call.</summary>
    internal const int CallOutputBudget = 256 << 10;

    internal static readonly JsonSerializerOptions DefaultJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    /// <summary>Answers one call given as UTF-8 JSON; see
    /// <see cref="RunAsync(IWorkflow, JsonElement, WorkflowRunOptions?, CancellationToken)"/>.</summary>
    public static async Task<WorkflowAnswer> RunAsync(IWorkflow workflow, ReadOnlyMemory<byte> body, WorkflowRunOptions? options = null, CancellationToken cancellationToken = default)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException error)
        {
            throw new FormatException("the workflow call is not valid JSON: " + error.Message, error);
        }
        using (doc)
        {
            return await RunAsync(workflow, doc.RootElement, options, cancellationToken).ConfigureAwait(false);
        }
    }

    /// <summary>Answers one call of the engine: it replays <paramref name="workflow"/> against the
    /// recorded steps and runs new work until the first step that sleeps, waits or fails. Throws
    /// <see cref="FormatException"/> for a body that is not a workflow call of version 1.</summary>
    public static async Task<WorkflowAnswer> RunAsync(IWorkflow workflow, JsonElement body, WorkflowRunOptions? options = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(workflow);
        var call = new WorkflowCall(body, options ?? new WorkflowRunOptions(), cancellationToken);
        var step = new WorkflowStep(call);
        Task<object?> run;
        try
        {
            run = workflow.RunAsync(call.Event, step) ?? Task.FromResult<object?>(null);
        }
        catch (Exception error)
        {
            run = Task.FromException<object?>(error);
        }
        var first = await Task.WhenAny(run, call.Suspended).WaitAsync(cancellationToken).ConfigureAwait(false);
        (object? Value, Exception? Error)? outcome = null;
        if (first == run)
        {
            try
            {
                outcome = (await run.ConfigureAwait(false), null);
            }
            catch (Exception error)
            {
                outcome = (null, error);
            }
        }
        // Steps still running finish first, so their outputs are kept.
        await call.SettleAsync().WaitAsync(cancellationToken).ConfigureAwait(false);
        return call.Answer(outcome);
    }
}

/// <summary>The durable points of a workflow, for one call of the engine. Thread-safe: steps may
/// run concurrently (<c>Task.WhenAll(step.DoAsync("a", …), step.DoAsync("b", …))</c>).</summary>
public sealed class WorkflowStep
{
    private readonly WorkflowCall _call;

    internal WorkflowStep(WorkflowCall call) => _call = call;

    /// <summary>Runs <paramref name="fn"/> once as the step <paramref name="name"/> (with retries)
    /// and returns its output; later calls return the recorded output without calling it. A step
    /// out of retries throws <see cref="WorkflowStepException"/> here, in this and every later
    /// call. The output goes through JSON, so the first run returns what a replay will. The token
    /// is canceled when the step's <see cref="StepConfig.Timeout"/> passes.</summary>
    public async Task<T> DoAsync<T>(string name, Func<CancellationToken, Task<T>> fn, StepConfig? config = null)
    {
        ArgumentNullException.ThrowIfNull(fn);
        var json = _call.JsonOptions;
        var output = await _call.DoAsync(name, async token => Output(name, await fn(token).ConfigureAwait(false), json), config).ConfigureAwait(false);
        return Read<T>(name, output, json);
    }

    /// <summary><see cref="DoAsync{T}(string, Func{CancellationToken, Task{T}}, StepConfig?)"/>
    /// without a token.</summary>
    public Task<T> DoAsync<T>(string name, Func<Task<T>> fn, StepConfig? config = null)
    {
        ArgumentNullException.ThrowIfNull(fn);
        return DoAsync(name, _ => fn(), config);
    }

    /// <summary><see cref="DoAsync{T}(string, Func{CancellationToken, Task{T}}, StepConfig?)"/>
    /// of a synchronous function (run on the thread pool when the step has a timeout).</summary>
    public Task<T> DoAsync<T>(string name, Func<T> fn, StepConfig? config = null)
    {
        ArgumentNullException.ThrowIfNull(fn);
        return config?.Timeout is null
            ? DoAsync(name, _ => Task.FromResult(fn()), config)
            : DoAsync(name, token => Task.Run(fn, token), config);
    }

    /// <summary>A step without an output (<c>null</c>).</summary>
    public Task DoAsync(string name, Func<Task> fn, StepConfig? config = null)
    {
        ArgumentNullException.ThrowIfNull(fn);
        return DoAsync<object?>(name, async () =>
        {
            await fn().ConfigureAwait(false);
            return null;
        }, config);
    }

    /// <summary>Sleeps for <paramref name="duration"/> (at most 365 days); nothing runs
    /// meanwhile.</summary>
    public Task SleepAsync(string name, TimeSpan duration)
    {
        if (duration < TimeSpan.Zero)
        {
            throw new ArgumentOutOfRangeException(nameof(duration), "a sleep is not negative");
        }
        WorkflowCall.CheckName(name);
        return _call.Replayed(name, out _) ? Task.CompletedTask : _call.Sleep(name, _call.Now() + duration);
    }

    /// <summary>Sleeps until <paramref name="timestamp"/>.</summary>
    public Task SleepUntilAsync(string name, DateTimeOffset timestamp)
    {
        WorkflowCall.CheckName(name);
        return _call.Replayed(name, out _) ? Task.CompletedTask : _call.Sleep(name, timestamp);
    }

    /// <summary>Waits for an event of <paramref name="type"/> sent to the instance
    /// (<see cref="WorkflowInstance.SendEventAsync"/>); after <paramref name="timeout"/> (default
    /// 24 hours) it throws <see cref="WorkflowStepException"/> with
    /// <see cref="WorkflowStepException.IsTimeout"/>.</summary>
    public Task<StepEvent> WaitForEventAsync(string name, string type, TimeSpan? timeout = null)
    {
        WorkflowCall.CheckName(name);
        if (string.IsNullOrEmpty(type) || type.Length > WorkflowRunner.MaxStepName)
        {
            throw new ArgumentException($"wait {name}: an event type of 1–{WorkflowRunner.MaxStepName} characters", nameof(type));
        }
        if (_call.Replayed(name, out var payload))
        {
            return Task.FromResult(new StepEvent(type, payload));
        }
        var next = new WorkflowNext
        {
            Kind = "wait",
            Name = name,
            Event = type,
            TimeoutMs = timeout is { } t ? (long)Math.Round(t.TotalMilliseconds) : null,
        };
        return _call.Suspend(next, _call.NeverEvent);
    }

    private static byte[] Output<T>(string name, T value, JsonSerializerOptions json)
    {
        byte[] data;
        try
        {
            data = JsonSerializer.SerializeToUtf8Bytes(value, json);
        }
        catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
        {
            throw new NonRetryableException($"the output of step {name} is not JSON: {error.Message}", error);
        }
        if (data.Length > WorkflowRunner.MaxStepOutput)
        {
            throw new NonRetryableException($"the output of step {name} is larger than 1 MiB");
        }
        return data;
    }

    private static T Read<T>(string name, JsonElement output, JsonSerializerOptions json)
    {
        try
        {
            return output.Deserialize<T>(json)!;
        }
        catch (JsonException error)
        {
            throw new JsonException($"step {name}: the recorded output does not fit {typeof(T).Name}: {error.Message}", error);
        }
    }
}

/// <summary>The state of one call of the engine.</summary>
internal sealed class WorkflowCall
{
    private readonly object _lock = new();
    private readonly Dictionary<string, JsonElement> _recorded = new(StringComparer.Ordinal);
    private readonly Dictionary<string, TaskCompletionSource<JsonElement>> _started = new(StringComparer.Ordinal);
    private readonly List<(string Name, JsonElement Output, int Size)> _done = [];
    private readonly List<Task> _running = [];
    private readonly TaskCompletionSource _suspended = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly TaskCompletionSource<JsonElement> _never = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private readonly TimeProvider _clock;
    private readonly CancellationToken _cancellation;
    private int _spent;
    private WorkflowNext? _next;
    private bool _closed;

    internal WorkflowCall(JsonElement body, WorkflowRunOptions options, CancellationToken cancellationToken)
    {
        if (body.ValueKind != JsonValueKind.Object)
        {
            throw new FormatException("the workflow call is not a JSON object");
        }
        var version = Json.TryGet(body, "version", out var v) ? v : default;
        if (version.ValueKind != JsonValueKind.Number || !version.TryGetInt32(out var number) || number != 1)
        {
            var text = version.ValueKind == JsonValueKind.Undefined ? "None" : version.GetRawText();
            throw new FormatException($"workflow call version {text} is not supported");
        }
        if (!Json.TryGet(body, "instance", out var instance) || instance.ValueKind != JsonValueKind.Object)
        {
            throw new FormatException("the workflow call has no instance");
        }
        if (Json.TryGet(body, "steps", out var steps) && steps.ValueKind == JsonValueKind.Object)
        {
            foreach (var step in steps.EnumerateObject())
            {
                _recorded[step.Name] = step.Value.Clone();
            }
        }
        _clock = options.Clock ?? TimeProvider.System;
        JsonOptions = options.JsonOptions ?? WorkflowRunner.DefaultJson;
        _cancellation = cancellationToken;
        var payload = Json.TryGet(instance, "params", out var p) ? p.Clone() : NullElement();
        var created = Json.Text(instance, "created_at") is { } at
            && DateTimeOffset.TryParse(at, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var parsed)
            ? parsed.ToUniversalTime()
            : _clock.GetUtcNow();
        var id = Json.TryGet(instance, "id", out var idValue)
            ? idValue.ValueKind == JsonValueKind.String ? idValue.GetString()! : idValue.GetRawText()
            : "";
        Event = new WorkflowEvent
        {
            InstanceId = id,
            Workflow = Json.Text(body, "workflow") ?? "",
            Payload = payload,
            Timestamp = created,
        };
    }

    internal WorkflowEvent Event { get; }

    internal JsonSerializerOptions JsonOptions { get; }

    /// <summary>Completes when the call knows what comes next.</summary>
    internal Task Suspended => _suspended.Task;

    internal TaskCompletionSource<StepEvent> NeverEvent { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

    internal DateTimeOffset Now() => _clock.GetUtcNow();

    private static JsonElement NullElement()
    {
        using var doc = JsonDocument.Parse("null");
        return doc.RootElement.Clone();
    }

    internal static void CheckName(string name)
    {
        if (string.IsNullOrEmpty(name) || name.Length > WorkflowRunner.MaxStepName)
        {
            throw new ArgumentException($"step names are strings of 1–{WorkflowRunner.MaxStepName} characters", nameof(name));
        }
    }

    /// <summary>The recorded output of a step; throws its recorded error.</summary>
    internal bool Replayed(string name, out JsonElement output)
    {
        output = default;
        if (!_recorded.TryGetValue(name, out var step) || step.ValueKind != JsonValueKind.Object)
        {
            return false;
        }
        if (step.TryGetProperty("output", out output))
        {
            return true;
        }
        if (step.TryGetProperty("error", out var error) && error.ValueKind != JsonValueKind.Null)
        {
            var attempts = step.TryGetProperty("attempts", out var a) && a.ValueKind == JsonValueKind.Number && a.TryGetInt32(out var n) && n > 0 ? n : 1;
            throw new WorkflowStepException(name, error.ValueKind == JsonValueKind.String ? error.GetString()! : error.GetRawText(), attempts);
        }
        return false;
    }

    /// <summary>Records what comes next (the first one wins) and returns a task that completes
    /// only when the call is over (canceled).</summary>
    internal Task<T> Suspend<T>(WorkflowNext next, TaskCompletionSource<T> never)
    {
        lock (_lock)
        {
            _next ??= next;
        }
        _suspended.TrySetResult();
        return never.Task;
    }

    internal Task Sleep(string name, DateTimeOffset until) =>
        Suspend(new WorkflowNext { Kind = "sleep", Name = name, Until = Format(until) }, _never);

    private static string Format(DateTimeOffset at) =>
        at.UtcDateTime.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'", CultureInfo.InvariantCulture);

    internal Task<JsonElement> DoAsync(string name, Func<CancellationToken, Task<byte[]>> attempt, StepConfig? config)
    {
        CheckName(name);
        if (Replayed(name, out var recorded))
        {
            return Task.FromResult(recorded);
        }
        TaskCompletionSource<JsonElement> result;
        TaskCompletionSource finished;
        lock (_lock)
        {
            if (_started.TryGetValue(name, out var running))
            {
                // The same name runs already: its outcome is this one's.
                return running.Task;
            }
            if (_next is not null || _closed)
            {
                return _never.Task;
            }
            if (_spent >= WorkflowRunner.CallOutputBudget)
            {
                // Enough output for one answer: the rest runs in the next call.
                _next = new WorkflowNext { Kind = "continue" };
                _suspended.TrySetResult();
                return _never.Task;
            }
            result = new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously);
            finished = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            _started[name] = result;
            _running.Add(finished.Task);
        }
        _ = AttemptAsync(name, attempt, config ?? new StepConfig(), result, finished);
        return result.Task;
    }

    private async Task AttemptAsync(string name, Func<CancellationToken, Task<byte[]>> attempt, StepConfig config, TaskCompletionSource<JsonElement> result, TaskCompletionSource finished)
    {
        byte[]? data = null;
        Exception? failure = null;
        var cancel = CancellationTokenSource.CreateLinkedTokenSource(_cancellation);
        Task<byte[]>? work = null;
        try
        {
            try
            {
                work = attempt(cancel.Token);
            }
            catch (Exception error)
            {
                work = Task.FromException<byte[]>(error);
            }
            if (config.Timeout is { } limit)
            {
                try
                {
                    data = await work.WaitAsync(limit).ConfigureAwait(false);
                }
                catch (TimeoutException) when (!work.IsCompleted)
                {
                    await cancel.CancelAsync().ConfigureAwait(false);
                    failure = new TimeoutException($"step {name} took longer than {limit.TotalMilliseconds.ToString(CultureInfo.InvariantCulture)} ms");
                }
            }
            else
            {
                data = await work.ConfigureAwait(false);
            }
        }
        catch (Exception error)
        {
            failure = error;
        }
        finally
        {
            // A function that outlived its timeout keeps its (canceled) token until it ends.
            if (work is null || work.IsCompleted)
            {
                cancel.Dispose();
            }
            else
            {
                _ = work.ContinueWith(_ => cancel.Dispose(), CancellationToken.None, TaskContinuationOptions.None, TaskScheduler.Default);
            }
        }
        JsonElement output = default;
        if (failure is null)
        {
            using var doc = JsonDocument.Parse(data!);
            output = doc.RootElement.Clone();
            lock (_lock)
            {
                // Kept even when another step suspended the call meanwhile: it ran.
                _done.Add((name, output, data!.Length + Encoding.UTF8.GetByteCount(name) + 32));
                _spent += data.Length;
            }
        }
        finished.TrySetResult();
        if (failure is null)
        {
            result.TrySetResult(output);
            return;
        }
        _ = Suspend(Failure(name, failure, config), _never);
    }

    private static WorkflowNext Failure(string name, Exception error, StepConfig config)
    {
        var next = new WorkflowNext { Kind = "retry", Name = name, Error = Text(error), Retries = config.Retries };
        for (var e = error; e is not null; e = e.InnerException)
        {
            if (e is NonRetryableException)
            {
                // Limit 0: the engine records the error at once and the next call throws it here.
                return next with { Retries = new RetryConfig { Limit = 0 } };
            }
        }
        return next;
    }

    /// <summary>An error's text as the engine keeps it: at most 4096 characters.</summary>
    internal static string Text(Exception error)
    {
        var text = string.IsNullOrEmpty(error.Message) ? error.GetType().Name : error.Message;
        return text.Length > 4096 ? text[..4096] : text;
    }

    /// <summary>Waits for the steps still running.</summary>
    internal async Task SettleAsync()
    {
        while (true)
        {
            Task[] pending;
            lock (_lock)
            {
                pending = _running.Where(t => !t.IsCompleted).ToArray();
            }
            if (pending.Length == 0)
            {
                return;
            }
            await Task.WhenAll(pending).ConfigureAwait(false);
        }
    }

    /// <summary>The answer once the workflow returned (value), threw (error) or was suspended
    /// (<see langword="null"/>); the call's pending tasks are canceled.</summary>
    internal WorkflowAnswer Answer((object? Value, Exception? Error)? outcome)
    {
        WorkflowNext? next;
        List<(string Name, JsonElement Output, int Size)> done;
        List<TaskCompletionSource<JsonElement>> started;
        lock (_lock)
        {
            _closed = true;
            next = _next;
            done = [.. _done];
            started = [.. _started.Values];
        }
        WorkflowNext result;
        if (next is not null)
        {
            result = next;
        }
        else if (outcome is not { } o)
        {
            result = new WorkflowNext { Kind = "continue" };
        }
        else if (o.Error is { } error)
        {
            result = new WorkflowNext { Kind = "fail", Error = Text(error) };
        }
        else
        {
            result = Completion(o.Value);
        }
        // Keep the answer within 1 MiB: steps that do not fit run again in the next call.
        var size = done.Sum(s => s.Size) + Transport.WriteJson(result.Write).Length + 64;
        while (size > Invocations.MaxInvocationBody && done.Count > 1)
        {
            size -= done[^1].Size;
            done.RemoveAt(done.Count - 1);
            result = new WorkflowNext { Kind = "continue" };
        }
        // The workflow's tasks that wait for the next call end now, so its finally blocks run.
        _never.TrySetCanceled();
        NeverEvent.TrySetCanceled();
        foreach (var step in started)
        {
            step.TrySetCanceled();
        }
        return new WorkflowAnswer
        {
            Steps = done.Select(s => new WorkflowStepResult(s.Name, s.Output)).ToList(),
            Next = result,
        };
    }

    private WorkflowNext Completion(object? value)
    {
        byte[] data;
        try
        {
            data = JsonSerializer.SerializeToUtf8Bytes(value, value?.GetType() ?? typeof(object), JsonOptions);
        }
        catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
        {
            var text = "the output is not JSON: " + error.Message;
            return new WorkflowNext { Kind = "fail", Error = text.Length > 4096 ? text[..4096] : text };
        }
        if (data.Length > WorkflowRunner.MaxStepOutput)
        {
            return new WorkflowNext { Kind = "fail", Error = "the output is larger than 1 MiB" };
        }
        using var doc = JsonDocument.Parse(data);
        return new WorkflowNext { Kind = "complete", Output = doc.RootElement.Clone() };
    }
}
