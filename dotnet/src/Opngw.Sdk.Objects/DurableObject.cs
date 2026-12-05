using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Objects;

// Durable Object classes in .NET, run in a class host (opngw ADR-0121): the component's program,
// run once more by the runner with OPNGW_OBJECT_HOST=1, hosting the classes of the environment's
// namespaces whose component it is.

/// <summary>The base class of a Durable Object in a class host: <see cref="Ctx"/> (the object's
/// <see cref="State"/>) and <see cref="Env"/>; the handlers of the platform's events are virtual
/// (<see cref="FetchAsync"/>, <see cref="AlarmAsync"/>, <see cref="WebSocketMessageAsync"/>,
/// <see cref="WebSocketCloseAsync"/>, <see cref="WebSocketErrorAsync"/>). Every other public
/// instance method is an RPC method, named with its first letter lowercased and without an
/// <c>Async</c> suffix (<c>IncrementAsync</c> → <c>increment</c>, so a JavaScript caller writes
/// <c>stub.increment()</c>; the exact C# name answers too). Its parameters are read from the
/// call's arguments (<see cref="RpcValue.Decode(JsonElement, Type, JsonSerializerOptions?)"/>;
/// <see cref="object"/> gets the generic value, a <c>params</c> array the rest, a
/// <see cref="CancellationToken"/> the event's); missing arguments are the parameters' defaults.
/// It may return a value, <see cref="Task"/>, <see cref="Task{TResult}"/>,
/// <see cref="ValueTask"/> or <see cref="ValueTask{TResult}"/>; nothing is
/// <c>undefined</c>.
/// <code>
/// public sealed class Counter(State ctx, Env env) : DurableObject(ctx, env)
/// {
///     public long Increment(long by)
///     {
///         var n = Ctx.Storage.Get&lt;long&gt;("count") + by;
///         Ctx.Storage.Put("count", n);
///         return n;
///     }
/// }
/// </code>
/// An object that implements <see cref="IDisposable"/> or <see cref="IAsyncDisposable"/> is
/// disposed when it is evicted.</summary>
public abstract class DurableObject
{
    /// <summary>The object's constructor; it may call
    /// <see cref="State.BlockConcurrencyWhileAsync(Func{Task})"/> (without awaiting it) to hold
    /// the object's first event until its setup is done.</summary>
    protected DurableObject(State ctx, Env env)
    {
        ArgumentNullException.ThrowIfNull(ctx);
        ArgumentNullException.ThrowIfNull(env);
        Ctx = ctx;
        Env = env;
    }

    /// <summary>The object's state (workerd's <c>ctx</c>): id, storage and the rest.</summary>
    public State Ctx { get; }

    /// <summary>The environment's bindings.</summary>
    public Env Env { get; }

    /// <summary>Answers a fetch event: the caller's request as the object sees it. After
    /// <see cref="State.AcceptWebSocket"/> the returned response is ignored. Without an override
    /// the event fails with a <c>TypeError</c>.</summary>
    public virtual Task<Response> FetchAsync(Request request, CancellationToken cancellationToken) =>
        throw new ObjectException("TypeError", "the object has no fetch() handler");

    /// <summary>Runs the object's alarm. When it returns the alarm is deleted unless it set a new
    /// one; when it throws the alarm stays and the proxy retries it (2 s, 4 s, 8 s, … at most 6
    /// times).</summary>
    public virtual Task AlarmAsync(AlarmInfo info, CancellationToken cancellationToken) => Task.CompletedTask;

    /// <summary>A message of one of the object's accepted WebSockets: a <see cref="string"/>
    /// (text) or <c>byte[]</c> (binary).</summary>
    public virtual Task WebSocketMessageAsync(ObjectWebSocket ws, object message, CancellationToken cancellationToken) => Task.CompletedTask;

    /// <summary>A client closed one of the object's WebSockets.</summary>
    public virtual Task WebSocketCloseAsync(ObjectWebSocket ws, int code, string reason, bool wasClean, CancellationToken cancellationToken) => Task.CompletedTask;

    /// <summary>One of the object's WebSockets failed.</summary>
    public virtual Task WebSocketErrorAsync(ObjectWebSocket ws, Exception exception, CancellationToken cancellationToken) => Task.CompletedTask;
}

/// <summary>The argument of <see cref="DurableObject.AlarmAsync"/>.</summary>
/// <param name="RetryCount">How often this alarm was retried before (0 on its first run).</param>
/// <param name="IsRetry">Whether this is a retry after the handler failed.</param>
public sealed record AlarmInfo(int RetryCount, bool IsRetry);

/// <summary>The request of a fetch event: the caller's method, URL, headers and body.</summary>
public sealed class Request
{
    /// <summary>A request (the class host builds them; tests of a class may too).</summary>
    public Request(string method, string url, IReadOnlyList<KeyValuePair<string, string>>? headers = null, ReadOnlyMemory<byte> body = default)
    {
        ArgumentNullException.ThrowIfNull(method);
        ArgumentNullException.ThrowIfNull(url);
        Method = method;
        Url = url;
        Headers = headers ?? [];
        Body = body;
    }

    /// <summary>The HTTP method.</summary>
    public string Method { get; }

    /// <summary>The URL the caller sent.</summary>
    public string Url { get; }

    /// <summary>The header fields (the caller's; no <c>x-opngw-…</c> fields).</summary>
    public IReadOnlyList<KeyValuePair<string, string>> Headers { get; }

    /// <summary>The whole body.</summary>
    public ReadOnlyMemory<byte> Body { get; }

    /// <summary>The proxy's id of the WebSocket of an upgrade request.</summary>
    internal string? WebSocketId { get; init; }

    /// <summary>The WebSocket accepted in this event.</summary>
    internal ObjectWebSocket? Accepted { get; set; }

    /// <summary>The first value of a header field (case-insensitive), or
    /// <see langword="null"/>.</summary>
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

    /// <summary>Whether this is a WebSocket upgrade the object can accept
    /// (<see cref="State.AcceptWebSocket"/>).</summary>
    public bool IsWebSocketUpgrade =>
        WebSocketId is not null && string.Equals(Header("upgrade"), "websocket", StringComparison.OrdinalIgnoreCase);

    /// <summary>The body as UTF-8 text.</summary>
    public string Text() => Encoding.UTF8.GetString(Body.Span);

    /// <summary>The body as JSON.</summary>
    public JsonDocument Json() => JsonDocument.Parse(Body);

    /// <summary>The body read into <typeparamref name="T"/>.</summary>
    public T? Json<T>(JsonSerializerOptions? options = null) => JsonSerializer.Deserialize<T>(Body.Span, options ?? Response.JsonOptions);
}

/// <summary>The answer of a fetch event.</summary>
public sealed class Response
{
    internal static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web)
    {
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    /// <summary>A response with a status, a body and header fields.</summary>
    public Response(int status = 200, ReadOnlyMemory<byte> body = default, IReadOnlyList<KeyValuePair<string, string>>? headers = null)
    {
        Status = status;
        Body = body;
        Headers = headers ?? [];
    }

    /// <summary>The HTTP status.</summary>
    public int Status { get; }

    /// <summary>The body.</summary>
    public ReadOnlyMemory<byte> Body { get; }

    /// <summary>The header fields.</summary>
    public IReadOnlyList<KeyValuePair<string, string>> Headers { get; }

    /// <summary>A text answer (<c>text/plain; charset=utf-8</c>).</summary>
    public static Response Text(string text, int status = 200)
    {
        ArgumentNullException.ThrowIfNull(text);
        return new(status, Encoding.UTF8.GetBytes(text), [new("content-type", "text/plain; charset=utf-8")]);
    }

    /// <summary>A JSON answer (<see cref="JsonSerializer"/>, web defaults unless
    /// <paramref name="options"/> say otherwise).</summary>
    public static Response Json<T>(T value, int status = 200, JsonSerializerOptions? options = null) =>
        new(status, JsonSerializer.SerializeToUtf8Bytes(value, options ?? JsonOptions), [new("content-type", "application/json")]);

    /// <summary>An answer without a body (default 204).</summary>
    public static Response Empty(int status = 204) => new(status);
}
