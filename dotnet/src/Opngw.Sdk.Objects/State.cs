using System.Globalization;
using System.Runtime.ExceptionServices;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Objects;

/// <summary>An object's context (workerd's <c>DurableObjectState</c>): its <see cref="Id"/>, its
/// <see cref="Storage"/>, <see cref="BlockConcurrencyWhileAsync(Func{Task})"/>,
/// <see cref="WaitUntil"/> and the calls of hibernating WebSockets (opngw ADR-0121 §7).</summary>
public sealed class State
{
    private readonly Instance _instance;
    private readonly Env _env;
    private readonly object _lock = new();
    private Exception? _failed;

    internal State(Instance instance, DurableObjectId id, Storage storage, DurableObjectNamespace? binding, Env env)
    {
        _instance = instance;
        Id = id;
        Storage = storage;
        Binding = binding;
        _env = env;
    }

    /// <summary>The object's id; <see cref="DurableObjectId.Name"/> is set for ids made by
    /// name.</summary>
    public DurableObjectId Id { get; }

    /// <summary>The object's storage.</summary>
    public Storage Storage { get; }

    /// <summary>The binding that names the object's namespace (for the WebSocket calls).</summary>
    internal DurableObjectNamespace? Binding { get; }

    /// <summary>The failure of a <c>blockConcurrencyWhile</c> that reset the object.</summary>
    internal Exception? Failed
    {
        get
        {
            lock (_lock)
            {
                return _failed;
            }
        }
    }

    /// <summary>Runs <paramref name="callback"/> and delivers no other event to the object until
    /// it completes, re-entrant calls included (opngw ADR-0121 §9). When it fails, or runs longer
    /// than 30 s, the object is reset: its instance is dropped, the event it ran in fails (in the
    /// constructor: the object's first event), and the error is thrown. Calls inside it run in
    /// place. A constructor calls it without awaiting it.</summary>
    public Task BlockConcurrencyWhileAsync(Func<Task> callback)
    {
        ArgumentNullException.ThrowIfNull(callback);
        return BlockConcurrencyWhileAsync<object?>(async () =>
        {
            await callback().ConfigureAwait(false);
            return null;
        });
    }

    /// <summary>Runs <paramref name="callback"/> as <see cref="BlockConcurrencyWhileAsync(Func{Task})"/>
    /// and returns its result.</summary>
    public async Task<T> BlockConcurrencyWhileAsync<T>(Func<Task<T>> callback)
    {
        ArgumentNullException.ThrowIfNull(callback);
        TaskCompletionSource? gate = null;
        lock (_instance.Lock)
        {
            if (_instance.Gate is null)
            {
                gate = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
                _instance.Gate = gate;
            }
        }
        if (gate is null)
        {
            // Already blocked: run in place.
            return await callback().ConfigureAwait(false);
        }
        Exception? error = null;
        T result = default!;
        Task<T>? work = null;
        try
        {
            work = callback();
            result = await work.WaitAsync(ObjectHost.BlockTimeout).ConfigureAwait(false);
        }
        catch (TimeoutException) when (work is { IsCompleted: false })
        {
            error = new ObjectException("Error", "blockConcurrencyWhile() did not finish within 30 s; the object was reset");
        }
        catch (Exception failure)
        {
            error = failure;
        }
        if (error is not null)
        {
            lock (_lock)
            {
                _failed = error;
            }
            _instance.Reset();
        }
        lock (_instance.Lock)
        {
            _instance.Gate = null;
        }
        gate.SetResult();
        if (error is not null)
        {
            ExceptionDispatchInfo.Throw(error);
        }
        return result;
    }

    /// <summary>Keeps the object in memory until <paramref name="task"/> completes (its failure
    /// is ignored).</summary>
    public void WaitUntil(Task task)
    {
        ArgumentNullException.ThrowIfNull(task);
        _instance.Busy(+1);
        task.ContinueWith(
            done =>
            {
                _ = done.Exception;
                _instance.Busy(-1);
            },
            CancellationToken.None,
            TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);
    }

    // --- WebSockets (hibernation) --------------------------------------------------------------

    /// <summary>Accepts the WebSocket of a fetch event's upgrade request with
    /// <paramref name="tags"/> (at most 10 of 256 characters). The fetch event then answers 101 to
    /// the caller; the response the handler returns afterwards is ignored. The socket lives in the
    /// bindings proxy: the object may be evicted while it is open.</summary>
    public ObjectWebSocket AcceptWebSocket(Request request, params string[] tags)
    {
        ArgumentNullException.ThrowIfNull(request);
        ArgumentNullException.ThrowIfNull(tags);
        if (!request.IsWebSocketUpgrade)
        {
            throw new ObjectException("TypeError", "AcceptWebSocket needs the fetch event's WebSocket upgrade request");
        }
        if (tags.Length > ObjectWebSocket.MaxTags)
        {
            throw new ObjectException("Error", "a WebSocket has at most 10 tags");
        }
        if (tags.Any(t => t is null || t.Length > ObjectWebSocket.MaxTagLength))
        {
            throw new ObjectException("Error", "a WebSocket tag has at most 256 characters");
        }
        if (request.Accepted is not null)
        {
            throw new ObjectException("Error", "the WebSocket was accepted already");
        }
        var ws = new ObjectWebSocket(this, request.WebSocketId!, [.. tags], null, pending: true);
        request.Accepted = ws;
        return ws;
    }

    /// <summary>The tags a socket of this object was accepted with.</summary>
    public IReadOnlyList<string> GetTags(ObjectWebSocket ws)
    {
        ArgumentNullException.ThrowIfNull(ws);
        if (ws.State != this)
        {
            throw new ArgumentException("the WebSocket is not this object's", nameof(ws));
        }
        return ws.Tags;
    }

    /// <summary>The object's open sockets, those with <paramref name="tag"/> when it is
    /// given.</summary>
    public async Task<IReadOnlyList<ObjectWebSocket>> GetWebSocketsAsync(string? tag = null, CancellationToken cancellationToken = default)
    {
        var path = string.IsNullOrEmpty(tag) ? "/websockets" : "/websockets?tag=" + Uri.EscapeDataString(tag);
        using var response = await CallbackAsync(HttpMethod.Get, path, null, cancellationToken).ConfigureAwait(false);
        using var body = await Transport.ReadJsonAsync(response, Binding!.Name, cancellationToken).ConfigureAwait(false);
        var sockets = new List<ObjectWebSocket>();
        if (body.RootElement.ValueKind == JsonValueKind.Object
            && body.RootElement.TryGetProperty("websockets", out var listed)
            && listed.ValueKind == JsonValueKind.Array)
        {
            foreach (var w in listed.EnumerateArray())
            {
                sockets.Add(Socket(w));
            }
        }
        return sockets;
    }

    /// <summary>A handle from <c>{"id", "tags", "attachment"}</c>.</summary>
    internal ObjectWebSocket Socket(JsonElement described)
    {
        var id = described.TryGetProperty("id", out var i) && i.ValueKind == JsonValueKind.String ? i.GetString()! : "";
        var tags = new List<string>();
        if (described.TryGetProperty("tags", out var t) && t.ValueKind == JsonValueKind.Array)
        {
            tags.AddRange(t.EnumerateArray().Where(x => x.ValueKind == JsonValueKind.String).Select(x => x.GetString()!));
        }
        byte[]? attachment = null;
        if (described.TryGetProperty("attachment", out var a) && a.ValueKind is not (JsonValueKind.Null or JsonValueKind.Undefined))
        {
            attachment = Encoding.UTF8.GetBytes(a.GetRawText());
        }
        return new ObjectWebSocket(this, id, tags, attachment, pending: false);
    }

    /// <summary>Sets the object's automatic answer (a message equal to
    /// <see cref="WebSocketRequestResponsePair.Request"/> is answered with
    /// <see cref="WebSocketRequestResponsePair.Response"/> by the proxy, without waking the
    /// object), or removes it with <see langword="null"/>.</summary>
    public async Task SetWebSocketAutoResponseAsync(WebSocketRequestResponsePair? pair, CancellationToken cancellationToken = default)
    {
        if (pair is null)
        {
            (await CallbackAsync(HttpMethod.Delete, "/auto-response", null, cancellationToken).ConfigureAwait(false)).Dispose();
            return;
        }
        var body = Transport.WriteJson(writer =>
        {
            writer.WriteStartObject();
            writer.WriteString("request", pair.Request);
            writer.WriteString("response", pair.Response);
            writer.WriteEndObject();
        });
        (await CallbackAsync(HttpMethod.Put, "/auto-response", Content(body, "application/json"), cancellationToken).ConfigureAwait(false)).Dispose();
    }

    /// <summary>When the proxy last answered <paramref name="ws"/> automatically, or
    /// <see langword="null"/>.</summary>
    public async Task<DateTimeOffset?> GetWebSocketAutoResponseTimestampAsync(ObjectWebSocket ws, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(ws);
        using var response = await CallbackAsync(HttpMethod.Get, $"/websockets/{Uri.EscapeDataString(ws.Id)}/auto-response-timestamp", null, cancellationToken).ConfigureAwait(false);
        using var body = await Transport.ReadJsonAsync(response, Binding!.Name, cancellationToken).ConfigureAwait(false);
        return body.RootElement.ValueKind == JsonValueKind.Object
            && body.RootElement.TryGetProperty("time", out var time)
            && time.ValueKind == JsonValueKind.Number
            && time.TryGetDouble(out var ms)
            ? DateTimeOffset.FromUnixTimeMilliseconds((long)ms)
            : null;
    }

    internal static ByteArrayContent Content(byte[] body, string contentType)
    {
        var content = new ByteArrayContent(body);
        content.Headers.TryAddWithoutValidation("content-type", contentType);
        return content;
    }

    /// <summary>Calls the proxy for the object's sockets (ADR-0121 §7); the answer is a 2xx.</summary>
    internal async Task<HttpResponseMessage> CallbackAsync(HttpMethod method, string rest, HttpContent? content, CancellationToken cancellationToken)
    {
        if (Binding is null)
        {
            content?.Dispose();
            throw new ObjectException("Error", "no binding of OPNGW_BINDINGS names this object's namespace; its WebSockets cannot be reached");
        }
        var call = new RpcCall(method, Binding.Endpoint(Id) + rest, Binding.Name) { Content = content };
        HttpResponseMessage response;
        try
        {
            response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            content?.Dispose();
        }
        if ((int)response.StatusCode >= 300)
        {
            using (response)
            {
                throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
            }
        }
        return response;
    }

    /// <summary>The path segment of a socket's id.</summary>
    internal static string Segment(string id) => Uri.EscapeDataString(id);

    /// <inheritdoc/>
    public override string ToString() => string.Create(CultureInfo.InvariantCulture, $"State({Id})");
}

/// <summary>An automatic answer of the proxy to a WebSocket message
/// (<see cref="State.SetWebSocketAutoResponseAsync"/>).</summary>
/// <param name="Request">The message that is answered.</param>
/// <param name="Response">The answer.</param>
public sealed record WebSocketRequestResponsePair(string Request, string Response);

/// <summary>A handle of a WebSocket the object accepted (opngw ADR-0121 §7). The socket lives in
/// the bindings proxy (the object may be evicted while it is open); the handle's calls go to the
/// proxy.</summary>
public sealed class ObjectWebSocket
{
    internal const int MaxTags = 10;
    internal const int MaxTagLength = 256;
    private const int MaxAttachment = 2048;

    private readonly object _lock = new();
    private byte[]? _attachment;
    private bool _pending;

    internal ObjectWebSocket(State state, string id, IReadOnlyList<string> tags, byte[]? attachment, bool pending)
    {
        State = state;
        Id = id;
        Tags = tags;
        _attachment = attachment;
        _pending = pending;
    }

    internal State State { get; }

    /// <summary>The socket's id, assigned by the proxy.</summary>
    public string Id { get; }

    /// <summary>The tags the socket was accepted with.</summary>
    public IReadOnlyList<string> Tags { get; }

    /// <summary>The attachment's tagged JSON, or <see langword="null"/>.</summary>
    internal byte[]? Attachment
    {
        get
        {
            lock (_lock)
            {
                return _attachment;
            }
        }
    }

    /// <summary>Marks the accept as answered: later attachments go to the proxy.</summary>
    internal void Answered()
    {
        lock (_lock)
        {
            _pending = false;
        }
    }

    private string Path(string rest) => $"/websockets/{State.Segment(Id)}/{rest}";

    /// <summary>Sends a text message.</summary>
    public async Task SendAsync(string message, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(message);
        (await State.CallbackAsync(HttpMethod.Post, Path("send"), State.Content(Encoding.UTF8.GetBytes(message), "text/plain; charset=utf-8"), cancellationToken).ConfigureAwait(false)).Dispose();
    }

    /// <summary>Sends a binary message.</summary>
    public async Task SendAsync(ReadOnlyMemory<byte> message, CancellationToken cancellationToken = default) =>
        (await State.CallbackAsync(HttpMethod.Post, Path("send"), State.Content(message.ToArray(), "application/octet-stream"), cancellationToken).ConfigureAwait(false)).Dispose();

    /// <summary>Closes the socket with a code and reason.</summary>
    public async Task CloseAsync(int code = 1000, string reason = "", CancellationToken cancellationToken = default)
    {
        var body = Transport.WriteJson(writer =>
        {
            writer.WriteStartObject();
            writer.WriteNumber("code", code);
            writer.WriteString("reason", reason ?? "");
            writer.WriteEndObject();
        });
        (await State.CallbackAsync(HttpMethod.Post, Path("close"), State.Content(body, "application/json"), cancellationToken).ConfigureAwait(false)).Dispose();
    }

    /// <summary>Keeps a value (at most 2 KiB of <see cref="RpcValue"/>'s tagged JSON) with the
    /// socket; it survives the object's eviction. In the event that accepted the socket it goes
    /// with the accept.</summary>
    public async Task SerializeAttachmentAsync(object? value, CancellationToken cancellationToken = default)
    {
        var data = RpcValue.Encode(value);
        if (data.Length > MaxAttachment)
        {
            throw new ObjectException("Error", "a WebSocket attachment has at most 2 KiB");
        }
        bool pending;
        lock (_lock)
        {
            _attachment = data;
            pending = _pending;
        }
        if (pending)
        {
            return;
        }
        (await State.CallbackAsync(HttpMethod.Put, Path("attachment"), State.Content(data, "application/json"), cancellationToken).ConfigureAwait(false)).Dispose();
    }

    /// <summary>The attachment's generic value (<see cref="RpcValue.Decode(JsonElement)"/>), or
    /// <see langword="null"/>.</summary>
    public object? DeserializeAttachment()
    {
        if (Attachment is not { } data)
        {
            return null;
        }
        using var document = JsonDocument.Parse(data);
        return RpcValue.Decode(document.RootElement);
    }

    /// <summary>The attachment read into <typeparamref name="T"/>, or <c>default</c>.</summary>
    public T? DeserializeAttachment<T>(JsonSerializerOptions? options = null)
    {
        if (Attachment is not { } data)
        {
            return default;
        }
        using var document = JsonDocument.Parse(data);
        return RpcValue.Decode<T>(document.RootElement, options);
    }

    /// <inheritdoc/>
    public override string ToString() => $"ObjectWebSocket({Id})";
}
