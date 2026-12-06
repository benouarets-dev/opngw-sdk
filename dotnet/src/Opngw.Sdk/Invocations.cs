using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

// The calls opngw makes to a component (opngw ADR-0087, ADR-0090, ADR-0111): cron fires
// (POST /.opngw/v1/scheduled), queue batches (POST /.opngw/v1/queue), received mail
// (POST /.opngw/v1/email) and workflow calls (POST /.opngw/v1/workflow). The runner sends them to
// the component's own port, never through a route, with
// authorization: Bearer $OPNGW_INVOCATION_TOKEN. Invocations answers them framework-neutrally;
// the package Opngw.Sdk.AspNetCore puts it in front of an ASP.NET Core application.

/// <summary>A cron fire, like <c>ScheduledController</c> on Workers.</summary>
/// <param name="Cron">The trigger's expression, e.g. <c>*/15 * * * *</c>.</param>
/// <param name="ScheduledTime">The minute the fire was due.</param>
public sealed record ScheduledController(string Cron, DateTimeOffset ScheduledTime);

/// <summary>A request as <see cref="Invocations.HandleAsync"/> reads it.</summary>
/// <param name="Method">The HTTP method.</param>
/// <param name="Path">The path (a query after <c>?</c> is allowed).</param>
/// <param name="Headers">The header fields.</param>
/// <param name="Body">The whole body.</param>
public sealed record InvocationRequest(string Method, string Path, IReadOnlyList<KeyValuePair<string, string>> Headers, ReadOnlyMemory<byte> Body)
{
    /// <summary>The first value of a header field (case-insensitive).</summary>
    public string? Header(string name)
    {
        foreach (var (key, value) in Headers)
        {
            if (string.Equals(key, name, StringComparison.OrdinalIgnoreCase))
            {
                return value;
            }
        }
        return null;
    }
}

/// <summary>An answer to an invocation.</summary>
/// <param name="Status">The HTTP status.</param>
/// <param name="Body">The body (JSON unless <see cref="Headers"/> say otherwise).</param>
public sealed record InvocationResponse(int Status, ReadOnlyMemory<byte> Body)
{
    /// <summary>The header fields; <c>content-type: application/json</c> by default.</summary>
    public IReadOnlyList<KeyValuePair<string, string>> Headers { get; init; } = [new("content-type", "application/json")];

    /// <summary>The body as JSON.</summary>
    public JsonDocument Json() => JsonDocument.Parse(Body);
}

/// <summary>What serves the object protocol of a class host (opngw ADR-0121 §4) behind
/// <see cref="Invocations.Objects"/>: the requests under <see cref="Invocations.ObjectsPath"/>
/// whose token <see cref="Invocations"/> checked. The package Opngw.Sdk.Objects implements
/// it.</summary>
public interface IObjectHost
{
    /// <summary>Answers one request of the object protocol.</summary>
    Task<InvocationResponse> HandleAsync(InvocationRequest request, CancellationToken cancellationToken = default);
}

/// <summary>Answers opngw's invocations (the handlers are optional):
/// <code>
/// var invocations = new Invocations
/// {
///     Scheduled = (controller, ct) =&gt; CleanUpAsync(ct),
///     Queue = async (batch, ct) =&gt; { foreach (var m in batch.Messages) await ShipAsync(m, ct); },
///     Workflow = new Checkout(env),
/// };
/// var answer = await invocations.HandleAsync(new InvocationRequest(method, path, headers, body));
/// // null: not an invocation, the application's request
/// </code>
/// The bearer token is compared in constant time with <see cref="Token"/> (default the variable
/// <c>OPNGW_INVOCATION_TOKEN</c>, read per request); a missing or wrong token, or none
/// configured, is 401. A fire answers <c>200 {"ok": true}</c> when <see cref="Scheduled"/>
/// returns and 500 with the error when it throws (a failed fire is not retried; the next fire is
/// the next attempt); a missing handler is 501. Thread-safe.</summary>
public sealed class Invocations
{
    /// <summary>The path of a cron fire.</summary>
    public const string ScheduledPath = "/.opngw/v1/scheduled";

    /// <summary>The path of a workflow call.</summary>
    public const string WorkflowPath = "/.opngw/v1/workflow";

    /// <summary>The path of a queue batch.</summary>
    public const string QueuePath = "/.opngw/v1/queue";

    /// <summary>The path of a received message.</summary>
    public const string EmailPath = "/.opngw/v1/email";

    /// <summary>The root of the object protocol a class host serves (opngw ADR-0121 §4).</summary>
    public const string ObjectsPath = "/.opngw/v1/objects";

    /// <summary>The variable that holds the token the runner sends.</summary>
    public const string TokenVariable = "OPNGW_INVOCATION_TOKEN";

    /// <summary>The largest body of an invocation, in each direction.</summary>
    public const int MaxInvocationBody = 1 << 20;

    /// <summary>Called for cron fires.</summary>
    public Func<ScheduledController, CancellationToken, Task>? Scheduled { get; init; }

    /// <summary>Called for batches of the queues the component consumes (<c>triggers.queues</c>,
    /// opngw ADR-0090). Messages it neither acknowledged nor retried are acknowledged when it
    /// returns and retried when it throws.</summary>
    public Func<MessageBatch, CancellationToken, Task>? Queue { get; init; }

    /// <summary>Called for received mail (<c>triggers.email: true</c>, opngw ADR-0111 §6). The
    /// message's <see cref="EmailMessage.SetReject"/>, <see cref="EmailMessage.Forward"/> and
    /// <see cref="EmailMessage.Reply"/> calls become the answer when it returns; an exception is a
    /// temporary failure (the sender delivers again, so a message may be handled more than
    /// once).</summary>
    public Func<EmailMessage, CancellationToken, Task>? Email { get; init; }

    /// <summary>The component's workflow (a <c>kind: workflow</c> component has one).</summary>
    public IWorkflow? Workflow { get; init; }

    /// <summary>Workflows by name, when one component serves several;
    /// <see cref="Workflow"/> wins.</summary>
    public IReadOnlyDictionary<string, IWorkflow>? Workflows { get; init; }

    /// <summary>Settings of the workflow runs.</summary>
    public WorkflowRunOptions? WorkflowOptions { get; init; }

    /// <summary>The host of the Durable Object classes this component serves (opngw ADR-0121):
    /// requests under <see cref="ObjectsPath"/> with the token go to it; without the token, or
    /// without a host, they are the application's.</summary>
    public IObjectHost? Objects { get; init; }

    /// <summary>The expected token; default the variable <c>OPNGW_INVOCATION_TOKEN</c>.</summary>
    public string? Token { get; init; }

    /// <summary>The workflow that answers calls of the workflow <paramref name="name"/>:
    /// <see cref="Workflow"/>, else the one in <see cref="Workflows"/> under that name;
    /// <see langword="null"/> for none (the dev runtime runs it in process on its clock).</summary>
    public IWorkflow? WorkflowFor(string? name)
    {
        if (Workflow is { } workflow)
        {
            return workflow;
        }
        return name is not null && Workflows is { } named && named.TryGetValue(name, out var found) ? found : null;
    }

    /// <summary>Whether a request is one of opngw's invocations (by method and path only).</summary>
    public static bool IsInvocation(string method, string path)
    {
        ArgumentNullException.ThrowIfNull(method);
        return string.Equals(method, "POST", StringComparison.OrdinalIgnoreCase)
            && path is ScheduledPath or WorkflowPath or QueuePath or EmailPath;
    }

    /// <summary>Whether a path is under <see cref="ObjectsPath"/> (a query is ignored).</summary>
    public static bool IsObjectsPath(string path)
    {
        ArgumentNullException.ThrowIfNull(path);
        var query = path.IndexOf('?', StringComparison.Ordinal);
        var bare = query >= 0 ? path[..query] : path;
        return bare == ObjectsPath || bare.StartsWith(ObjectsPath + "/", StringComparison.Ordinal);
    }

    /// <summary>Whether a request belongs to the object protocol: a host configured, the path under
    /// <see cref="ObjectsPath"/> and the token (<paramref name="authorization"/>, the header's
    /// value) valid.</summary>
    public bool IsObjectCall(string path, string? authorization) =>
        Objects is not null && IsObjectsPath(path) && ValidToken(authorization);

    /// <summary>Whether <paramref name="authorization"/> carries the expected bearer token
    /// (compared in constant time).</summary>
    public bool ValidToken(string? authorization)
    {
        var token = string.IsNullOrEmpty(Token) ? Environment.GetEnvironmentVariable(TokenVariable) : Token;
        if (string.IsNullOrEmpty(token))
        {
            return false;
        }
        return CryptographicOperations.FixedTimeEquals(
            Encoding.UTF8.GetBytes(authorization ?? ""),
            Encoding.UTF8.GetBytes("Bearer " + token));
    }

    /// <summary>Answers an invocation (or an object call); <see langword="null"/> for any other
    /// request (pass it to the application).</summary>
    public async Task<InvocationResponse?> HandleAsync(InvocationRequest request, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        if (Objects is { } host && IsObjectCall(request.Path, request.Header("authorization")))
        {
            return await host.HandleAsync(request, cancellationToken).ConfigureAwait(false);
        }
        if (!IsInvocation(request.Method, request.Path))
        {
            return null;
        }
        if (!ValidToken(request.Header("authorization")))
        {
            return Problem(401, "unauthorized", "the invocation token is missing or wrong");
        }
        if (request.Body.Length > MaxInvocationBody)
        {
            return Problem(413, "too_large", "the body is larger than 1 MiB");
        }
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(request.Body);
        }
        catch (JsonException)
        {
            return Problem(400, "bad_request", "the body is not a JSON object");
        }
        using (doc)
        {
            var fields = doc.RootElement;
            if (fields.ValueKind != JsonValueKind.Object)
            {
                return Problem(400, "bad_request", "the body is not a JSON object");
            }
            return request.Path switch
            {
                ScheduledPath => await ScheduledAsync(fields, cancellationToken).ConfigureAwait(false),
                QueuePath => await QueueAsync(fields, cancellationToken).ConfigureAwait(false),
                EmailPath => await EmailAsync(fields, cancellationToken).ConfigureAwait(false),
                _ => await WorkflowAsync(fields, cancellationToken).ConfigureAwait(false),
            };
        }
    }

    private async Task<InvocationResponse> ScheduledAsync(JsonElement fields, CancellationToken cancellationToken)
    {
        if (Scheduled is not { } handler)
        {
            return Problem(501, "no_handler", "this component has no scheduled handler");
        }
        var cron = Json.TryGet(fields, "cron", out var c) && c.ValueKind == JsonValueKind.String ? c.GetString()! : "";
        var at = Json.TryGet(fields, "scheduled_time", out var t) && t.ValueKind == JsonValueKind.Number && t.TryGetDouble(out var ms) && ms > 0
            ? DateTimeOffset.FromUnixTimeMilliseconds((long)ms)
            : DateTimeOffset.UtcNow;
        try
        {
            await handler(new ScheduledController(cron, at), cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return Problem(500, "failed", WorkflowCall.Text(error));
        }
        return new InvocationResponse(200, "{\"ok\":true}"u8.ToArray());
    }

    private async Task<InvocationResponse> QueueAsync(JsonElement fields, CancellationToken cancellationToken)
    {
        if (Queue is not { } handler)
        {
            return Problem(501, "no_handler", "this component has no queue handler");
        }
        MessageBatch batch;
        try
        {
            batch = MessageBatch.FromJson(fields);
        }
        catch (FormatException)
        {
            return Problem(400, "bad_request", "the body is not a queue batch");
        }
        Exception? failure = null;
        try
        {
            await handler(batch, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            failure = error;
        }
        return new InvocationResponse(200, batch.Answer(failure).ToJson());
    }

    private async Task<InvocationResponse> EmailAsync(JsonElement fields, CancellationToken cancellationToken)
    {
        if (Email is not { } handler)
        {
            return Problem(501, "no_handler", "this component has no email handler");
        }
        EmailMessage message;
        try
        {
            message = EmailMessage.FromJson(fields);
        }
        catch (FormatException)
        {
            return Problem(400, "bad_request", "the body is not a received message");
        }
        try
        {
            await handler(message, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return Problem(500, "failed", WorkflowCall.Text(error));
        }
        return new InvocationResponse(200, message.Answer().ToJson());
    }

    private async Task<InvocationResponse> WorkflowAsync(JsonElement fields, CancellationToken cancellationToken)
    {
        var workflow = Workflow;
        if (workflow is null)
        {
            var name = Json.TryGet(fields, "workflow", out var n) && n.ValueKind == JsonValueKind.String ? n.GetString()! : "";
            if (Workflows is { Count: > 0 } named && !named.TryGetValue(name, out workflow))
            {
                return Problem(500, "failed", $"no workflow named {name} in this component");
            }
        }
        if (workflow is null)
        {
            return Problem(501, "no_handler", "this component has no workflow handler");
        }
        try
        {
            var answer = await WorkflowRunner.RunAsync(workflow, fields, WorkflowOptions, cancellationToken).ConfigureAwait(false);
            return new InvocationResponse(200, answer.ToJson());
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error)
        {
            return Problem(500, "failed", WorkflowCall.Text(error));
        }
    }

    /// <summary>An error answer: <c>{"error": {"code", "message"}}</c>.</summary>
    internal static InvocationResponse Problem(int status, string code, string message) =>
        new(status, Transport.WriteJson(writer =>
        {
            writer.WriteStartObject();
            writer.WriteStartObject("error");
            writer.WriteString("code", code);
            writer.WriteString("message", message);
            writer.WriteEndObject();
            writer.WriteEndObject();
        }));
}
