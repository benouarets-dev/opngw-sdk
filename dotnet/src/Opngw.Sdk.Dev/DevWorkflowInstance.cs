using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Dev;

/// <summary>One instance of a workflow in a <see cref="WorkflowEngine"/>: its status, steps, events
/// and answers, with the calls of opngw's workflow binding (<see cref="SendEvent"/>,
/// <see cref="Pause"/>, <see cref="Resume"/>, <see cref="Terminate"/>, <see cref="Restart"/>) and
/// <see cref="RunAsync"/>, which sees it through on the engine's clock. Safe for concurrent use.
/// Statuses: <c>queued</c>, <c>running</c>, <c>sleeping</c>, <c>waiting</c>, <c>retrying</c>,
/// <c>paused</c>, <c>complete</c>, <c>errored</c> and <c>terminated</c>; the bindings RPC reports
/// sleeping as <c>waiting</c> and retrying as <c>running</c>.</summary>
public sealed class DevWorkflowInstance
{
    /// <summary>The most calls one instance gets (opngw's engine: then it errors).</summary>
    public const int MaxCalls = 10_000;

    private const long RetryDelayMs = 10_000;
    private const long MinRetryMs = 1_000;
    private const long MaxRetryMs = 3_600_000;
    private const int MaxStepRetries = 100;
    private const long WaitTimeoutMs = 86_400_000;
    private const long MaxSleepMs = 365L * 86_400_000;
    private const int MaxSteps = 1024;

    internal static readonly JsonElement Null = JsonDocument.Parse("null").RootElement.Clone();

    private sealed record Event(string Type, JsonElement Payload);

    private readonly object _lock = new();
    private string _status = "queued";
    private JsonElement? _output;
    private string? _error;
    private int _attempt;
    private int _calls;
    private DateTimeOffset? _nextAt;
    private string? _waitStep;
    private string? _waitEvent;
    private Dictionary<string, DevWorkflowStep> _steps = new(StringComparer.Ordinal);
    private List<string> _stepOrder = [];
    private List<Event> _events = [];
    private List<JsonElement> _answers = [];
    private string _pausedFrom = "queued";
    private bool _busy;

    internal DevWorkflowInstance(WorkflowEngine engine, string id, JsonElement parameters)
    {
        Engine = engine;
        Id = id;
        Params = parameters;
        CreatedAt = engine.Clock.Now;
        _nextAt = CreatedAt;
    }

    /// <summary>The engine.</summary>
    public WorkflowEngine Engine { get; }

    /// <summary>The instance's id.</summary>
    public string Id { get; }

    /// <summary>The params it was created with (JSON null for none).</summary>
    public JsonElement Params { get; }

    /// <summary>When it was created, on the engine's clock.</summary>
    public DateTimeOffset CreatedAt { get; }

    /// <summary>The status (see the class description).</summary>
    public string Status
    {
        get
        {
            lock (_lock)
            {
                return _status;
            }
        }
    }

    /// <summary>The output once <c>complete</c>; <see langword="null"/> before.</summary>
    public JsonElement? Output
    {
        get
        {
            lock (_lock)
            {
                return _output;
            }
        }
    }

    /// <summary>The output converted to <typeparamref name="T"/>; <see langword="default"/> before
    /// it completed.</summary>
    public T? OutputAs<T>(JsonSerializerOptions? options = null) =>
        Output is { } output ? output.Deserialize<T>(options ?? DevUtil.Relaxed) : default;

    /// <summary>Why it errored, or the failure of the last call while it is retried;
    /// <see langword="null"/> else.</summary>
    public string? Error
    {
        get
        {
            lock (_lock)
            {
                return _error;
            }
        }
    }

    /// <summary>How often it was called.</summary>
    public int Calls
    {
        get
        {
            lock (_lock)
            {
                return _calls;
            }
        }
    }

    /// <summary>When it is called next (a sleep's end, a retry, a wait's timeout);
    /// <see langword="null"/> when never.</summary>
    public DateTimeOffset? NextAt
    {
        get
        {
            lock (_lock)
            {
                return _nextAt;
            }
        }
    }

    /// <summary>The steps as recorded, in the order they first appeared.</summary>
    public IReadOnlyList<DevWorkflowStep> Steps
    {
        get
        {
            lock (_lock)
            {
                return [.. _stepOrder.Select(n => _steps[n])];
            }
        }
    }

    /// <summary>The answers of the calls (each <c>{steps, next}</c>), oldest first.</summary>
    public IReadOnlyList<JsonElement> Answers
    {
        get
        {
            lock (_lock)
            {
                return [.. _answers];
            }
        }
    }

    /// <summary>Whether it is <c>complete</c>, <c>errored</c> or <c>terminated</c>.</summary>
    public bool Ended => IsEnded(Status);

    private static bool IsEnded(string s) => s is "complete" or "errored" or "terminated";

    /// <summary>Whether a call is due at the engine's time.</summary>
    public bool Due
    {
        get
        {
            lock (_lock)
            {
                if (_busy || IsEnded(_status) || _status == "paused" || _nextAt is null)
                {
                    return false;
                }
                return _nextAt <= Engine.Clock.Now;
            }
        }
    }

    private InstanceFinishedException Finished() => new($"instance {Id} has ended", "instance_finished", 409);

    /// <summary>Delivers an event, as <c>POST …/instances/{id}/events</c> does;
    /// <paramref name="payload"/> is any value with a JSON form. Throws
    /// <see cref="InstanceFinishedException"/> after the instance ended.</summary>
    public void SendEvent(string type, object? payload = null)
    {
        ArgumentNullException.ThrowIfNull(type);
        var value = payload switch
        {
            null => Null,
            JsonElement element => element.Clone(),
            _ => JsonSerializer.SerializeToElement(payload, payload.GetType(), DevUtil.Relaxed),
        };
        lock (_lock)
        {
            if (IsEnded(_status))
            {
                throw Finished();
            }
            _events.Add(new Event(type, value));
            if (_status == "waiting" && type == _waitEvent)
            {
                _nextAt = Engine.Clock.Now;
            }
        }
    }

    /// <summary>Pauses it: no calls until <see cref="Resume"/> (a call under way finishes). Throws
    /// <see cref="InstanceFinishedException"/> after the instance ended.</summary>
    public void Pause()
    {
        lock (_lock)
        {
            if (IsEnded(_status))
            {
                throw Finished();
            }
            if (_status != "paused")
            {
                _pausedFrom = _status;
                _status = "paused";
            }
        }
    }

    /// <summary>Resumes a paused instance. Throws <see cref="InstanceFinishedException"/> after
    /// the instance ended.</summary>
    public void Resume()
    {
        lock (_lock)
        {
            if (IsEnded(_status))
            {
                throw Finished();
            }
            if (_status == "paused")
            {
                _status = _pausedFrom;
            }
        }
    }

    /// <summary>Ends it as <c>terminated</c>. Throws <see cref="InstanceFinishedException"/> after
    /// the instance ended.</summary>
    public void Terminate()
    {
        lock (_lock)
        {
            if (IsEnded(_status))
            {
                throw Finished();
            }
            _status = "terminated";
            _nextAt = null;
        }
    }

    /// <summary>Starts it over with its params: no steps, events or answers, <c>queued</c> now.
    /// Throws <see cref="BusyException"/> while a call is under way.</summary>
    public void Restart()
    {
        lock (_lock)
        {
            if (_busy)
            {
                throw new BusyException($"instance {Id} is busy", "busy", 409);
            }
            _status = "queued";
            _output = null;
            _error = null;
            _attempt = 0;
            _calls = 0;
            _nextAt = Engine.Clock.Now;
            _waitStep = null;
            _waitEvent = null;
            _steps = new Dictionary<string, DevWorkflowStep>(StringComparer.Ordinal);
            _stepOrder = [];
            _events = [];
            _answers = [];
        }
    }

    private void Record(DevWorkflowStep step)
    {
        if (!_steps.ContainsKey(step.Name))
        {
            _stepOrder.Add(step.Name);
        }
        _steps[step.Name] = step;
        if (_steps.Count > MaxSteps)
        {
            throw new InvalidOperationException($"more than {MaxSteps.ToString(CultureInfo.InvariantCulture)} steps");
        }
    }

    private Event? Take(string? type)
    {
        for (var i = 0; i < _events.Count; i++)
        {
            if (_events[i].Type == type)
            {
                var found = _events[i];
                _events.RemoveAt(i);
                return found;
            }
        }
        return null;
    }

    private void Finish(string status)
    {
        _status = status;
        _nextAt = null;
    }

    private static long Clamp(long ms) => Math.Min(Math.Max(ms, MinRetryMs), MaxRetryMs);

    private static long Saturate(double ms) => ms >= long.MaxValue ? long.MaxValue : (long)ms;

    internal static long Backoff(long baseMs, string backoff, int attempt)
    {
        var n = Math.Max(attempt, 1);
        var start = Clamp(baseMs);
        return backoff switch
        {
            "constant" => start,
            "linear" => Clamp(Saturate((double)start * n)),
            _ => Clamp(Saturate(start * Math.Pow(2, Math.Min(n - 1, 30)))),
        };
    }

    private static DateTimeOffset Plus(DateTimeOffset at, long ms)
    {
        var max = (DateTimeOffset.MaxValue - at).TotalMilliseconds;
        return ms >= max ? DateTimeOffset.MaxValue : at.AddMilliseconds(ms);
    }

    /// <summary>One call of the engine, and what follows from its answer.</summary>
    public async Task CallAsync(CancellationToken cancellationToken = default)
    {
        DateTimeOffset now;
        byte[] body;
        lock (_lock)
        {
            if (_busy || IsEnded(_status) || _status == "paused")
            {
                return;
            }
            now = Engine.Clock.Now;
            if (_calls >= MaxCalls)
            {
                _error = $"invocation_limit: the instance was called {_calls.ToString(CultureInfo.InvariantCulture)} times, the most one instance may be called; retry or restart it to go on";
                Finish("errored");
                return;
            }
            if (_waitStep is { } name)
            {
                if (_status == "sleeping")
                {
                    Record(new DevWorkflowStep(name, "complete", Null, null, 1));
                }
                else if (_status == "waiting")
                {
                    if (Take(_waitEvent) is { } found)
                    {
                        Record(new DevWorkflowStep(name, "complete", found.Payload, null, 1));
                    }
                    else if (_nextAt is { } at && at <= now)
                    {
                        Record(new DevWorkflowStep(name, "failed", null, "timeout", 1));
                    }
                    else
                    {
                        return;
                    }
                }
                _waitStep = null;
                _waitEvent = null;
            }
            _calls++;
            _busy = true;
            _status = "running";
            body = CallBody();
        }
        JsonElement? answer = null;
        var problem = "";
        try
        {
            var a = await Engine.Caller(body, cancellationToken).ConfigureAwait(false);
            if (a is null)
            {
                problem = "no answer";
            }
            else if (a.Status != 200)
            {
                problem = $"status {a.Status.ToString(CultureInfo.InvariantCulture)}: {Encoding.UTF8.GetString(a.Body.Span)}";
            }
            else
            {
                try
                {
                    using var doc = JsonDocument.Parse(a.Body);
                    if (doc.RootElement.ValueKind == JsonValueKind.Object)
                    {
                        answer = doc.RootElement.Clone();
                    }
                }
                catch (JsonException error)
                {
                    problem = "the answer is not JSON: " + error.Message;
                }
            }
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            lock (_lock)
            {
                _busy = false;
            }
            throw;
        }
        catch (Exception error) when (error is not OutOfMemoryException)
        {
            problem = string.IsNullOrEmpty(error.Message) ? error.GetType().Name : error.Message;
        }
        lock (_lock)
        {
            _busy = false;
            if (_status == "terminated")
            {
                return;
            }
            var paused = _status == "paused";
            if (answer is not { } got || !got.TryGetProperty("next", out var next) || next.ValueKind != JsonValueKind.Object)
            {
                _attempt++;
                _error = problem.Length == 0 ? "invalid answer" : problem;
                if (_attempt > Engine.Retries)
                {
                    Finish("errored");
                }
                else
                {
                    _status = "retrying";
                    _nextAt = Plus(now, Backoff(RetryDelayMs, "exponential", _attempt));
                }
            }
            else
            {
                _answers.Add(got);
                _attempt = 0;
                _error = null;
                try
                {
                    Apply(got, next, now);
                }
                catch (Exception error) when (error is InvalidOperationException or FormatException or OverflowException)
                {
                    _error = error.Message;
                    Finish("errored");
                }
            }
            if (paused && !IsEnded(_status))
            {
                _pausedFrom = _status;
                _status = "paused";
            }
        }
    }

    /// <summary>The call's body: <c>{version, workflow, instance: {id, params, created_at}, steps}</c>.</summary>
    private byte[] CallBody()
    {
        using var stream = new MemoryStream();
        using (var w = new Utf8JsonWriter(stream, new JsonWriterOptions { Encoder = DevUtil.Relaxed.Encoder }))
        {
            w.WriteStartObject();
            w.WriteNumber("version", 1);
            w.WriteString("workflow", Engine.Name);
            w.WriteStartObject("instance");
            w.WriteString("id", Id);
            w.WritePropertyName("params");
            Params.WriteTo(w);
            w.WriteString("created_at", DevUtil.Iso(CreatedAt.ToUnixTimeMilliseconds()));
            w.WriteEndObject();
            w.WriteStartObject("steps");
            foreach (var n in _stepOrder)
            {
                var s = _steps[n];
                if (s.Status == "complete")
                {
                    w.WriteStartObject(s.Name);
                    w.WritePropertyName("output");
                    (s.Output ?? Null).WriteTo(w);
                    w.WriteEndObject();
                }
                else if (s.Status == "failed")
                {
                    w.WriteStartObject(s.Name);
                    if (s.Error is not null)
                    {
                        w.WriteString("error", s.Error);
                    }
                    w.WriteNumber("attempts", s.Attempts);
                    w.WriteEndObject();
                }
            }
            w.WriteEndObject();
            w.WriteEndObject();
        }
        return stream.ToArray();
    }

    private int AttemptsOf(string name) => _steps.TryGetValue(name, out var s) ? s.Attempts + 1 : 1;

    private static string Text(JsonElement v, string name, string what) =>
        v.TryGetProperty(name, out var x) && x.ValueKind == JsonValueKind.String
            ? x.GetString()!
            : throw new InvalidOperationException($"the answer's {what} is not a string");

    private static string? Message(JsonElement v, string name)
    {
        if (!v.TryGetProperty(name, out var x) || x.ValueKind == JsonValueKind.Null)
        {
            return null;
        }
        return x.ValueKind == JsonValueKind.String ? x.GetString() : Encoding.UTF8.GetString(DevUtil.Compact(x));
    }

    private static double Number(JsonElement x, string what) =>
        x.ValueKind == JsonValueKind.Number && x.TryGetDouble(out var d)
            ? d
            : throw new InvalidOperationException($"the answer's {what} is not a number");

    private static JsonElement? Optional(JsonElement v, string name) =>
        v.ValueKind == JsonValueKind.Object && v.TryGetProperty(name, out var x) ? x : null;

    private void Apply(JsonElement answer, JsonElement next, DateTimeOffset now)
    {
        var finished = 0;
        if (Optional(answer, "steps") is { ValueKind: JsonValueKind.Array } list)
        {
            foreach (var d in list.EnumerateArray())
            {
                if (d.ValueKind != JsonValueKind.Object)
                {
                    throw new InvalidOperationException("the answer's step is not an object");
                }
                var name = Text(d, "name", "step name");
                if (_steps.TryGetValue(name, out var previous) && previous.Status == "complete")
                {
                    continue;
                }
                var output = Optional(d, "output") is { } o ? o.Clone() : Null;
                Record(new DevWorkflowStep(name, "complete", output, null, AttemptsOf(name)));
                finished++;
            }
        }
        var kind = Optional(next, "kind") is { ValueKind: JsonValueKind.String } k
            ? k.GetString()!
            : throw new InvalidOperationException("unknown next kind null");
        switch (kind)
        {
            case "continue":
                _status = "queued";
                _nextAt = finished > 0 ? now : Plus(now, MinRetryMs);
                break;
            case "sleep":
                {
                    var name = Text(next, "name", "sleep name");
                    var text = Text(next, "until", "until");
                    if (!DateTimeOffset.TryParse(text, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var until))
                    {
                        throw new InvalidOperationException("the answer's until is no time: " + text);
                    }
                    if (until < now)
                    {
                        until = now;
                    }
                    var latest = Plus(now, MaxSleepMs);
                    if (until > latest)
                    {
                        until = latest;
                    }
                    Record(new DevWorkflowStep(name, "sleeping", null, null, AttemptsOf(name)));
                    _status = "sleeping";
                    _nextAt = until;
                    _waitStep = name;
                    break;
                }
            case "wait":
                {
                    var name = Text(next, "name", "wait name");
                    var type = Text(next, "event", "event");
                    if (Take(type) is { } found)
                    {
                        Record(new DevWorkflowStep(name, "complete", found.Payload, null, AttemptsOf(name)));
                        _status = "queued";
                        _nextAt = now;
                        return;
                    }
                    Record(new DevWorkflowStep(name, "waiting", null, null, AttemptsOf(name)));
                    var timeout = Optional(next, "timeout_ms") is { ValueKind: not JsonValueKind.Null } t ? Number(t, "timeout_ms") : WaitTimeoutMs;
                    _status = "waiting";
                    _nextAt = Plus(now, Saturate(Math.Min(timeout, MaxSleepMs)));
                    _waitStep = name;
                    _waitEvent = type;
                    break;
                }
            case "retry":
                {
                    var name = Text(next, "name", "retry name");
                    _steps.TryGetValue(name, out var previous);
                    var why = Message(next, "error");
                    if (previous is { Status: "failed", Error: not null })
                    {
                        throw new InvalidOperationException(
                            $"retries_exhausted: step '{name}' failed for good after {previous.Attempts.ToString(CultureInfo.InvariantCulture)} attempts and was answered with retry again: {why}");
                    }
                    if (previous is { Status: "complete" })
                    {
                        throw new InvalidOperationException($"step '{name}' finished already and cannot be retried");
                    }
                    var failed = AttemptsOf(name);
                    var retries = Optional(next, "retries") is { ValueKind: JsonValueKind.Object } r ? r : (JsonElement?)null;
                    var limitValue = retries is { } rv ? Optional(rv, "limit") : null;
                    var limit = limitValue is { } lv ? (long)Number(lv, "retries.limit") : Engine.Retries;
                    limit = Math.Min(limit, MaxStepRetries);
                    var exhausted = failed > limit;
                    Record(new DevWorkflowStep(name, "failed", null, exhausted ? why : null, failed));
                    if (exhausted)
                    {
                        _status = "queued";
                        _nextAt = now;
                    }
                    else
                    {
                        _status = "retrying";
                        _error = why;
                        var delay = retries is { } dv ? Optional(dv, "delay_ms") : null;
                        var baseMs = delay is { } d ? Saturate(Number(d, "retries.delay_ms")) : RetryDelayMs;
                        var backoff = retries is { } bv && Optional(bv, "backoff") is { ValueKind: JsonValueKind.String } b ? b.GetString()! : "exponential";
                        _nextAt = Plus(now, Backoff(baseMs, backoff, failed));
                    }
                    break;
                }
            case "complete":
                _output = Optional(next, "output") is { } output ? output.Clone() : Null;
                Finish("complete");
                break;
            case "fail":
                _error = Message(next, "error");
                Finish("errored");
                break;
            default:
                throw new InvalidOperationException($"unknown next kind '{kind}'");
        }
    }

    /// <summary>Calls the instance until it ends or waits for an event that has not come. On a
    /// virtual clock it moves the clock to each sleep's or retry's end; on the real clock it waits
    /// for them. <paramref name="timeouts"/> lets a wait for an event that has not come run into
    /// its timeout as well. Throws <see cref="InvalidOperationException"/> when it made more than
    /// <paramref name="maxCalls"/> calls. Returns this instance.</summary>
    public async Task<DevWorkflowInstance> RunAsync(bool timeouts = false, int maxCalls = MaxCalls + 1, CancellationToken cancellationToken = default)
    {
        var clock = Engine.Clock;
        for (var i = 0; i < maxCalls; i++)
        {
            string s;
            DateTimeOffset? next;
            bool pending;
            lock (_lock)
            {
                s = _status;
                next = _nextAt;
                pending = _events.Any(e => e.Type == _waitEvent);
            }
            if (IsEnded(s) || s == "paused")
            {
                return this;
            }
            var later = next is { } n && n > clock.Now;
            if (s == "waiting" && !pending && !timeouts && later)
            {
                return this;
            }
            if (later && !(s == "waiting" && pending))
            {
                if (clock.IsVirtual)
                {
                    clock.Set(next!.Value);
                }
                else
                {
                    var wait = next!.Value - clock.Now;
                    if (wait > TimeSpan.Zero)
                    {
                        await Task.Delay(wait, cancellationToken).ConfigureAwait(false);
                    }
                }
            }
            await CallAsync(cancellationToken).ConfigureAwait(false);
        }
        if (Ended)
        {
            return this;
        }
        throw new InvalidOperationException($"dev: the workflow made more than {maxCalls.ToString(CultureInfo.InvariantCulture)} calls");
    }

    /// <inheritdoc/>
    public override string ToString() => $"DevWorkflowInstance({Id}, {Status})";
}
