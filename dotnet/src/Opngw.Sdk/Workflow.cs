using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>Cloudflare's instance statuses; a newer engine may add others, passed on as they
/// are.</summary>
public static class InstanceStatusNames
{
    /// <summary>Waiting for its first run.</summary>
    public const string Queued = "queued";

    /// <summary>Running a step (also while retrying).</summary>
    public const string Running = "running";

    /// <summary>Sleeping or waiting for an event.</summary>
    public const string Waiting = "waiting";

    /// <summary>Paused.</summary>
    public const string Paused = "paused";

    /// <summary>Pausing once the call in flight finished.</summary>
    public const string WaitingForPause = "waitingForPause";

    /// <summary>Finished with an output.</summary>
    public const string Complete = "complete";

    /// <summary>Failed with an error.</summary>
    public const string Errored = "errored";

    /// <summary>Ended by <see cref="WorkflowInstance.TerminateAsync"/>.</summary>
    public const string Terminated = "terminated";
}

/// <summary>Why an instance errored.</summary>
public sealed record InstanceError(string Name, string Message);

/// <summary>What <see cref="WorkflowInstance.StatusAsync"/> returns.</summary>
public sealed record InstanceStatus
{
    /// <summary>One of <see cref="InstanceStatusNames"/> (or a newer engine's status).</summary>
    public required string Status { get; init; }

    /// <summary>The workflow's result once it is complete, else <see langword="null"/>.</summary>
    public JsonElement? Output { get; init; }

    /// <summary>Why it failed once it errored, else <see langword="null"/>.</summary>
    public InstanceError? Error { get; init; }
}

/// <summary>Options of <see cref="WorkflowBinding.CreateAsync"/>, one entry of
/// <see cref="WorkflowBinding.CreateBatchAsync"/>.</summary>
public sealed record WorkflowCreateOptions
{
    /// <summary>The instance's id (see <see cref="WorkflowBinding.ValidInstanceId"/>); without
    /// one the engine's UUID is the id.</summary>
    public string? Id { get; init; }

    /// <summary>The params, any value <see cref="JsonSerializer"/> writes (at most 1 MiB as JSON;
    /// a <see cref="JsonElement"/> is sent as it is); <see langword="null"/> sends none.</summary>
    public object? Params { get; init; }
}

/// <summary>An instance of a workflow.</summary>
public sealed class WorkflowInstance
{
    private readonly WorkflowBinding _binding;

    internal WorkflowInstance(WorkflowBinding binding, string id)
    {
        _binding = binding;
        Id = id;
    }

    /// <summary>The instance's id.</summary>
    public string Id { get; }

    private string Path(string action = "") => "/" + Uri.EscapeDataString(Id) + (action.Length > 0 ? "/" + action : "");

    /// <summary>The status, with the output once complete and the error once errored. Throws
    /// <see cref="InstanceNotFoundException"/> for an instance that does not exist.</summary>
    public async Task<InstanceStatus> StatusAsync(CancellationToken cancellationToken = default)
    {
        using var doc = await _binding.CallAsync(HttpMethod.Get, Path(), null, cancellationToken).ConfigureAwait(false);
        var root = doc!.RootElement;
        InstanceError? error = null;
        if (Json.TryGet(root, "error", out var e) && e.ValueKind == JsonValueKind.Object)
        {
            error = new InstanceError(Json.Text(e, "name") ?? "", Json.Text(e, "message") ?? "");
        }
        JsonElement? output = Json.TryGet(root, "output", out var o) && o.ValueKind != JsonValueKind.Null ? o.Clone() : null;
        return new InstanceStatus
        {
            Status = Json.TryGet(root, "status", out var s) && s.ValueKind == JsonValueKind.String ? s.GetString()! : "",
            Output = output,
            Error = error,
        };
    }

    private async Task ActAsync(string action, CancellationToken cancellationToken)
    {
        using var doc = await _binding.CallAsync(HttpMethod.Post, Path(action), "{}"u8.ToArray(), cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Pauses the instance (a call in flight finishes first: <c>waitingForPause</c>).
    /// Throws <see cref="InstanceFinishedException"/> once the instance ended.</summary>
    public Task PauseAsync(CancellationToken cancellationToken = default) => ActAsync("pause", cancellationToken);

    /// <summary>Resumes a paused instance; <see cref="InstanceFinishedException"/> once it ended.</summary>
    public Task ResumeAsync(CancellationToken cancellationToken = default) => ActAsync("resume", cancellationToken);

    /// <summary>Ends the instance as <c>terminated</c>.</summary>
    public Task TerminateAsync(CancellationToken cancellationToken = default) => ActAsync("terminate", cancellationToken);

    /// <summary>Starts the instance again with its params, dropping its steps and events (also
    /// once it ended); <see cref="BusyException"/> while a call of the engine holds it.</summary>
    public Task RestartAsync(CancellationToken cancellationToken = default) => ActAsync("restart", cancellationToken);

    /// <summary>Delivers an event to a <c>waitForEvent</c> of that type (1–256 characters). The
    /// payload (any value <see cref="JsonSerializer"/> writes, at most 1 MiB; <see langword="null"/>:
    /// none) is kept until a step waits for it. Throws <see cref="InstanceFinishedException"/>
    /// once the instance ended.</summary>
    public async Task SendEventAsync(string type, object? payload = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(type);
        if (string.IsNullOrWhiteSpace(type) || type.Length > WorkflowBinding.MaxEventType)
        {
            throw ErrorMap.Invalid(_binding.Name, "an event's type has 1–256 characters");
        }
        var payloadJson = payload is null ? null : _binding.ToJson(payload, "an event's payload");
        var body = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WriteString("type", type);
            if (payloadJson is not null)
            {
                w.WritePropertyName("payload");
                w.WriteRawValue(payloadJson, skipInputValidation: true);
            }
            w.WriteEndObject();
        });
        using var doc = await _binding.CallAsync(HttpMethod.Post, Path("events"), body, cancellationToken, expectJson: false).ConfigureAwait(false);
    }

    /// <inheritdoc/>
    public override string ToString() => $"WorkflowInstance({Id})";
}

/// <summary>A workflow binding (kind <c>workflow</c>), like a Cloudflare Workflows binding (opngw
/// ADR-0091): start and steer instances of a workflow of the same application and environment.
/// Thread-safe.
/// <code>
/// var checkout = env.Workflow("checkout");
/// var instance = await checkout.CreateAsync(new WorkflowCreateOptions { Id = "order-7", Params = new { order = 7 } });
/// (await instance.StatusAsync()).Status; // "queued", "running", …, "complete"
/// </code></summary>
public sealed partial class WorkflowBinding
{
    /// <summary>The most instances of one <see cref="CreateBatchAsync"/>.</summary>
    public const int MaxBatch = 100;

    /// <summary>The largest params, payload or output as JSON (1 MiB).</summary>
    public const int MaxJsonBytes = 1 << 20;

    /// <summary>The longest event type.</summary>
    public const int MaxEventType = 256;

    private static readonly JsonSerializerOptions ValueJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal WorkflowBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    [GeneratedRegex(@"^[A-Za-z0-9_][A-Za-z0-9_-]{0,99}\z")]
    private static partial Regex InstanceIdPattern();

    /// <summary>Whether <paramref name="id"/> can be an instance's id: 1–100 characters of
    /// <c>[A-Za-z0-9_-]</c>, not starting with <c>-</c>.</summary>
    public static bool ValidInstanceId(string? id) => id is not null && InstanceIdPattern().IsMatch(id);

    internal byte[] ToJson(object value, string what)
    {
        byte[] json;
        try
        {
            json = value is JsonElement element
                ? JsonSerializer.SerializeToUtf8Bytes(element, ValueJson)
                : JsonSerializer.SerializeToUtf8Bytes(value, value.GetType(), ValueJson);
        }
        catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
        {
            throw ErrorMap.Invalid(Name, $"{what} is not JSON: {error.Message}");
        }
        if (json.Length > MaxJsonBytes)
        {
            throw ErrorMap.TooLarge(Name, $"{what} has at most 1 MiB as JSON");
        }
        return json;
    }

    internal Task<JsonDocument?> CallAsync(HttpMethod method, string rest, byte[]? body, CancellationToken cancellationToken, bool expectJson = true)
    {
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/workflow/{Uri.EscapeDataString(Name)}/instances{rest}";
        var call = new RpcCall(method, url, Name) { Content = body is null ? null : Transport.JsonContent(body) };
        return _env.Transport.CallJsonAsync(call, cancellationToken, expectJson);
    }

    private void CheckId(string id)
    {
        if (!ValidInstanceId(id))
        {
            throw ErrorMap.Invalid(Name, "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -");
        }
    }

    private byte[] Body(WorkflowCreateOptions? options)
    {
        if (options?.Id is { } id)
        {
            CheckId(id);
        }
        var paramsJson = options?.Params is { } p ? ToJson(p, "params") : null;
        return Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            if (options?.Id is { } instanceId)
            {
                w.WriteString("id", instanceId);
            }
            if (paramsJson is not null)
            {
                w.WritePropertyName("params");
                w.WriteRawValue(paramsJson, skipInputValidation: true);
            }
            w.WriteEndObject();
        });
    }

    private async Task<WorkflowInstance> CreateOneAsync(byte[] body, CancellationToken cancellationToken)
    {
        using var doc = await CallAsync(HttpMethod.Post, "", body, cancellationToken).ConfigureAwait(false);
        var id = Json.Text(doc!.RootElement, "id")
            ?? throw new UnavailableException("the proxy returned no instance id", "unavailable", 0, Name);
        return new WorkflowInstance(this, id);
    }

    /// <summary>Starts an instance; without an id the engine's UUID is the id. Throws
    /// <see cref="InstanceExistsException"/> when the id is taken,
    /// <see cref="WorkflowNotFoundException"/> when no live deployment has the workflow,
    /// <see cref="InvalidRequestException"/> for a bad id (before a call).</summary>
    public Task<WorkflowInstance> CreateAsync(WorkflowCreateOptions? options = null, CancellationToken cancellationToken = default) =>
        CreateOneAsync(Body(options), cancellationToken);

    /// <summary>Starts up to 100 instances, one after another. Like Cloudflare's
    /// <c>createBatch</c> it is idempotent: an id that exists already gives that instance instead
    /// of an error. Every entry is checked before the first call.</summary>
    public async Task<IReadOnlyList<WorkflowInstance>> CreateBatchAsync(IEnumerable<WorkflowCreateOptions> batch, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(batch);
        var entries = batch.ToList();
        if (entries.Count > MaxBatch)
        {
            throw ErrorMap.Invalid(Name, "CreateBatchAsync takes at most 100 instances");
        }
        var bodies = entries.Select(Body).ToList();
        var instances = new List<WorkflowInstance>(entries.Count);
        for (var i = 0; i < entries.Count; i++)
        {
            try
            {
                instances.Add(await CreateOneAsync(bodies[i], cancellationToken).ConfigureAwait(false));
            }
            catch (InstanceExistsException) when (entries[i]?.Id is { } taken)
            {
                instances.Add(new WorkflowInstance(this, taken));
            }
        }
        return instances;
    }

    /// <summary>The instance of that id, after asking for its status: a missing one throws
    /// <see cref="InstanceNotFoundException"/>.</summary>
    public async Task<WorkflowInstance> GetAsync(string id, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(id);
        CheckId(id);
        var instance = new WorkflowInstance(this, id);
        await instance.StatusAsync(cancellationToken).ConfigureAwait(false);
        return instance;
    }

    /// <inheritdoc/>
    public override string ToString() => $"WorkflowBinding({Name})";
}
