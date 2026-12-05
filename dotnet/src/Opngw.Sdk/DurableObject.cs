using System.Collections.Frozen;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

// The Durable Object client (opngw ADR-0091, ADR-0121 §6), the same for classes in isolates and
// in class hosts: ids computed from the namespace's unique key as workerd computes them, stubs
// whose fetch and RPC calls go through the bindings proxy (/v1/objects/{binding}/{id}/…), which
// routes them to the object's host.

/// <summary>An object's id: 64 lowercase hex digits (<see cref="ToString"/>), and the name it was
/// made from.</summary>
public sealed class DurableObjectId : IEquatable<DurableObjectId>
{
    private readonly string _hex;

    /// <summary>An id from its hex form and name, unchecked: class hosts use it for the ids the
    /// proxy delivers. Clients use <see cref="DurableObjectNamespace.IdFromName"/>,
    /// <see cref="DurableObjectNamespace.NewUniqueId"/> and
    /// <see cref="DurableObjectNamespace.IdFromString"/>.</summary>
    public DurableObjectId(string hex, string? name = null)
    {
        ArgumentNullException.ThrowIfNull(hex);
        _hex = hex.ToLowerInvariant();
        Name = name;
    }

    /// <summary>The name the id was made from; <see langword="null"/> for ids not made by
    /// name.</summary>
    public string? Name { get; }

    /// <summary>The id's 64 hex digits.</summary>
    public override string ToString() => _hex;

    /// <summary>Whether both are the same object's id.</summary>
    public bool Equals(DurableObjectId? other) => other is not null && other._hex == _hex;

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as DurableObjectId);

    /// <inheritdoc/>
    public override int GetHashCode() => StringComparer.Ordinal.GetHashCode(_hex);
}

/// <summary>The object chain of the event the current code runs in (<c>x-opngw-object-chain</c>,
/// opngw ADR-0121 §3): class hosts set it for every event, and stubs send it on every call made
/// in that flow, so a call back into an object of the chain is delivered at once instead of
/// waiting. It flows with the async context.</summary>
public static class ObjectChain
{
    private static readonly AsyncLocal<string?> Chain = new();

    /// <summary>The chain of the current flow, or <see langword="null"/>.</summary>
    public static string? Current
    {
        get => Chain.Value;
        set => Chain.Value = value;
    }
}

/// <summary>The client of a Durable Object namespace (kind <c>durable_object</c>, opngw ADR-0121
/// §6). Location hints and jurisdictions do not exist here. Thread-safe.
/// <code>
/// var counters = env.DurableObject("counters");
/// var stub = counters.GetByName("lobby");
/// var n = await stub.CallAsync&lt;long&gt;("increment", [1]);
/// using var answer = await stub.FetchAsync("http://counters/state");
/// </code></summary>
public sealed class DurableObjectNamespace
{
    internal const string NameHeader = "x-opngw-object-name";
    internal const string ChainHeader = "x-opngw-object-chain";
    internal const string UrlHeader = "x-opngw-object-url";

    /// <summary>Codes only the proxy answers on an object's fetch; every other answer is the
    /// object's.</summary>
    private static readonly FrozenSet<string> Failures = new[]
    {
        "binding_not_found", "wrong_kind", "unknown_call", "invalid", "unavailable", "timeout", "overloaded",
    }.ToFrozenSet(StringComparer.Ordinal);

    private readonly Env _env;
    private readonly string? _override;
    private readonly byte[] _key;

    internal DurableObjectNamespace(Env env, string name, BindingConfig config)
    {
        if (string.IsNullOrEmpty(config.UniqueKey))
        {
            throw new ConfigurationException(
                "OPNGW_BINDINGS has no unique_key for this namespace (the runner's agent is older than 0.1.6)",
                "not_configured", 0, name);
        }
        _env = env;
        _override = config.Url;
        Name = name;
        ClassName = config.ClassName;
        Component = config.Component;
        Runtime = config.Runtime;
        UniqueKey = config.UniqueKey;
        _key = SHA256.HashData(Encoding.UTF8.GetBytes(config.UniqueKey));
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>The class the namespace runs.</summary>
    public string? ClassName { get; }

    /// <summary>The component whose class it is.</summary>
    public string? Component { get; }

    /// <summary>Where the class runs: <c>isolate</c> (workerd) or <c>container</c> (a class
    /// host).</summary>
    public string? Runtime { get; }

    /// <summary>The namespace's storage key (<c>&lt;application id&gt;-&lt;environment&gt;-&lt;class&gt;</c>).</summary>
    public string UniqueKey { get; }

    private byte[] Mac(ReadOnlySpan<byte> data) => HMACSHA256.HashData(_key, data)[..16];

    private DurableObjectId IdOf(byte[] first, string? name) =>
        new(Convert.ToHexString(first).ToLowerInvariant() + Convert.ToHexString(Mac(first)).ToLowerInvariant(), name);

    /// <summary>The id of the object with that name, the same workerd computes.</summary>
    public DurableObjectId IdFromName(string name)
    {
        ArgumentNullException.ThrowIfNull(name);
        return IdOf(Mac(Encoding.UTF8.GetBytes(name)), name);
    }

    /// <summary>The id of a new object: 16 random bytes and their check.</summary>
    public DurableObjectId NewUniqueId() => IdOf(RandomNumberGenerator.GetBytes(16), null);

    /// <summary>Parses an id's hex form and checks that it belongs to this namespace; throws
    /// <see cref="InvalidRequestException"/> otherwise.</summary>
    public DurableObjectId IdFromString(string hex)
    {
        ArgumentNullException.ThrowIfNull(hex);
        byte[] raw;
        try
        {
            raw = hex.Length == 64 ? Convert.FromHexString(hex) : [];
        }
        catch (FormatException)
        {
            raw = [];
        }
        if (raw.Length != 32)
        {
            throw ErrorMap.Invalid(Name, "an object id is 64 hex digits");
        }
        if (!CryptographicOperations.FixedTimeEquals(raw.AsSpan(16), Mac(raw.AsSpan(0, 16))))
        {
            throw ErrorMap.Invalid(Name, "the id does not belong to this namespace");
        }
        return new DurableObjectId(hex);
    }

    /// <summary>The stub of the object with that id. It makes no call.</summary>
    public DurableObjectStub Get(DurableObjectId id)
    {
        ArgumentNullException.ThrowIfNull(id);
        return new DurableObjectStub(this, id);
    }

    /// <summary><c>Get(IdFromName(name))</c>.</summary>
    public DurableObjectStub GetByName(string name) => Get(IdFromName(name));

    /// <summary>The proxy's URL of an object, <c>/v1/objects/{binding}/{id}</c>: the root of its
    /// fetch and RPC routes and of a class host's WebSocket callbacks.</summary>
    public string Endpoint(DurableObjectId id)
    {
        ArgumentNullException.ThrowIfNull(id);
        return $"{_env.BaseUrl(Name, _override)}/v1/objects/{Uri.EscapeDataString(Name)}/{id}";
    }

    /// <summary>The headers of a call to an object: its name (percent-encoded UTF-8) and the
    /// current flow's <see cref="ObjectChain"/>.</summary>
    public static IReadOnlyDictionary<string, string> Headers(DurableObjectId id)
    {
        ArgumentNullException.ThrowIfNull(id);
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (id.Name is not null)
        {
            headers[NameHeader] = Uri.EscapeDataString(id.Name);
        }
        if (ObjectChain.Current is { Length: > 0 } chain)
        {
            headers[ChainHeader] = chain;
        }
        return headers;
    }

    /// <summary>Calls an object's method with <paramref name="args"/> (each encoded by
    /// <see cref="RpcValue.Encode"/>) and returns its result. A method that threw throws
    /// <see cref="ObjectException"/> with the remote name and message; failures of the call
    /// itself are <see cref="OpngwException"/>s: <see cref="UnsupportedException"/> for a value
    /// that cannot travel, <see cref="BindingNotFoundException"/>,
    /// <see cref="InvalidRequestException"/>, <see cref="UnavailableException"/> (the host is not
    /// running, or overloaded), <see cref="OpngwTimeoutException"/>.</summary>
    public async Task<RpcResult> CallAsync(DurableObjectId id, string method, IReadOnlyList<object?>? args = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(id);
        ArgumentNullException.ThrowIfNull(method);
        byte[] body;
        try
        {
            body = Transport.WriteJson(writer =>
            {
                writer.WriteStartObject();
                writer.WriteStartArray("args");
                foreach (var arg in args ?? Array.Empty<object?>())
                {
                    RpcValue.Write(writer, arg);
                }
                writer.WriteEndArray();
                writer.WriteEndObject();
            });
        }
        catch (UnsupportedException error)
        {
            throw new UnsupportedException(error.Detail, error.Code, 0, Name);
        }
        var call = new RpcCall(HttpMethod.Post, $"{Endpoint(id)}/rpc/{Uri.EscapeDataString(method)}", Name)
        {
            Content = Transport.JsonContent(body),
        };
        foreach (var header in Headers(id))
        {
            call.Headers.Add(header);
        }
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if (response.StatusCode != System.Net.HttpStatusCode.OK)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        using var answer = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
        var root = answer.RootElement;
        if (Json.TryGet(root, "exception", out var exception) && exception.ValueKind == JsonValueKind.Object)
        {
            throw new ObjectException(
                Json.Text(exception, "name") ?? "Error",
                Json.TryGet(exception, "message", out var m) && m.ValueKind == JsonValueKind.String ? m.GetString()! : "");
        }
        return Json.TryGet(root, "result", out var result) ? new RpcResult(result.Clone()) : RpcResult.UndefinedResult;
    }

    /// <summary>Sends a request to the object's fetch handler and returns its answer with a
    /// streamed body (dispose it). Only the path and query of the request's URI count for the
    /// route; the whole URL reaches the object (a relative one as
    /// <c>http://&lt;binding&gt;/&lt;path&gt;</c>). Method, headers and content pass on; redirects
    /// are not followed. The object's answers, error statuses included, come back as they are;
    /// failures of the call itself throw. The request is not disposed.</summary>
    public async Task<HttpResponseMessage> SendAsync(DurableObjectId id, HttpRequestMessage request, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(id);
        ArgumentNullException.ThrowIfNull(request);
        var pathAndQuery = Service.PathAndQuery(request.RequestUri);
        var url = $"{Endpoint(id)}/fetch{pathAndQuery}";
        if (!Uri.TryCreate(url, Transport.RawPath, out var uri))
        {
            throw ErrorMap.Invalid(Name, "the request's path is not valid in a URL");
        }
        var full = request.RequestUri is { IsAbsoluteUri: true } absolute && !(absolute.IsFile && absolute.OriginalString.StartsWith('/'))
            ? absolute.OriginalString
            : $"http://{Name}{pathAndQuery}";
        using var forward = new HttpRequestMessage(request.Method, uri)
        {
            Version = request.Version,
            VersionPolicy = request.VersionPolicy,
            Content = request.Content,
        };
        foreach (var (name, values) in request.Headers.NonValidated)
        {
            if (!name.Equals("Host", StringComparison.OrdinalIgnoreCase))
            {
                forward.Headers.TryAddWithoutValidation(name, values);
            }
        }
        forward.Headers.Remove(UrlHeader);
        forward.Headers.TryAddWithoutValidation(UrlHeader, full);
        foreach (var (name, value) in Headers(id))
        {
            forward.Headers.Remove(name);
            forward.Headers.TryAddWithoutValidation(name, value);
        }
        HttpResponseMessage response;
        try
        {
            response = await _env.Transport.Client.SendAsync(forward, HttpCompletionOption.ResponseHeadersRead, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error) when (error is HttpRequestException or OperationCanceledException or IOException)
        {
            throw Transport.NetworkError(Name, error);
        }
        finally
        {
            // The caller's content stays the caller's.
            forward.Content = null;
        }
        if (Transport.Header(response, Transport.ErrorHeader) is { } code && Failures.Contains(code))
        {
            throw await Transport.ErrorAsync(response, new RpcCall(request.Method, url, Name), cancellationToken).ConfigureAwait(false);
        }
        response.RequestMessage = request;
        return response;
    }

    /// <inheritdoc/>
    public override string ToString() => $"DurableObjectNamespace({Name})";
}

/// <summary>One object: its <see cref="Id"/>, <see cref="FetchAsync"/>/<see cref="SendAsync"/>
/// and <see cref="CallAsync"/>. Thread-safe; the proxy delivers its calls to the object one at a
/// time (opngw ADR-0121 §3).</summary>
public sealed class DurableObjectStub
{
    internal DurableObjectStub(DurableObjectNamespace ns, DurableObjectId id)
    {
        Namespace = ns;
        Id = id;
    }

    /// <summary>The namespace.</summary>
    public DurableObjectNamespace Namespace { get; }

    /// <summary>The object's id.</summary>
    public DurableObjectId Id { get; }

    /// <summary>The name of an object reached by name, else <see langword="null"/>.</summary>
    public string? Name => Id.Name;

    /// <summary>Calls the object's method; see <see cref="DurableObjectNamespace.CallAsync"/>.
    /// <code>var n = await stub.CallAsync("increment", [1]);</code></summary>
    public Task<RpcResult> CallAsync(string method, IReadOnlyList<object?>? args = null, CancellationToken cancellationToken = default) =>
        Namespace.CallAsync(Id, method, args, cancellationToken);

    /// <summary>Calls the object's method and reads its result into <typeparamref name="T"/>
    /// (<see cref="RpcValue.Decode{T}"/>).</summary>
    public async Task<T?> CallAsync<T>(string method, IReadOnlyList<object?>? args = null, CancellationToken cancellationToken = default) =>
        (await CallAsync(method, args, cancellationToken).ConfigureAwait(false)).Decode<T>();

    /// <summary>Sends a request to the object's fetch handler; see
    /// <see cref="DurableObjectNamespace.SendAsync"/>.</summary>
    public Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken = default) =>
        Namespace.SendAsync(Id, request, cancellationToken);

    /// <summary>A request to the object's fetch handler: <see cref="SendAsync"/> with
    /// <paramref name="method"/> (default GET) and <paramref name="content"/>.</summary>
    public async Task<HttpResponseMessage> FetchAsync(string url, HttpMethod? method = null, HttpContent? content = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(url);
        using var request = new HttpRequestMessage(method ?? HttpMethod.Get, new Uri(url, UriKind.RelativeOrAbsolute)) { Content = content };
        try
        {
            return await SendAsync(request, cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            request.Content = null;
        }
    }

    /// <summary>Opens a WebSocket to the object's fetch handler through the bindings proxy (opngw
    /// ADR-0121 §7): an upgrade request with the path and query of <paramref name="url"/> (the
    /// whole URL reaches the object, a relative one as <c>http://&lt;binding&gt;/&lt;path&gt;</c>),
    /// the object's name and the current flow's chain. Throws <see cref="RejectedException"/>
    /// (with the HTTP status) when the object does not accept the socket and
    /// <see cref="UnavailableException"/> when the proxy is not reached. The proxy's plain
    /// <c>http://</c> or <c>https://</c> URL is used; a custom
    /// <see cref="EnvOptions.Handler"/> is not.</summary>
    public async Task<WebSocket> ConnectWebSocketAsync(string url, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(url);
        var requested = new Uri(url, UriKind.RelativeOrAbsolute);
        var pathAndQuery = Service.PathAndQuery(requested);
        var full = requested.IsAbsoluteUri && !(requested.IsFile && requested.OriginalString.StartsWith('/'))
            ? requested.OriginalString
            : $"http://{Namespace.Name}{pathAndQuery}";
        var endpoint = $"{Namespace.Endpoint(Id)}/fetch{pathAndQuery}";
        var target = endpoint.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ? "wss://" + endpoint["https://".Length..]
            : endpoint.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ? "ws://" + endpoint["http://".Length..]
            : null;
        if (target is null || !Uri.TryCreate(target, Transport.RawPath, out var uri))
        {
            throw new UnavailableException($"not an http(s) URL: {endpoint}", "unavailable", 0, Namespace.Name);
        }
        var socket = new ClientWebSocket();
        try
        {
            socket.Options.CollectHttpResponseDetails = true;
            socket.Options.SetRequestHeader(DurableObjectNamespace.UrlHeader, full);
            foreach (var (name, value) in DurableObjectNamespace.Headers(Id))
            {
                socket.Options.SetRequestHeader(name, value);
            }
            await socket.ConnectAsync(uri, cancellationToken).ConfigureAwait(false);
            var connected = socket;
            socket = null;
            return connected;
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error) when (error is WebSocketException or HttpRequestException or IOException)
        {
            var status = (int)socket!.HttpStatusCode;
            if (status != 0)
            {
                throw new RejectedException($"the object did not accept the WebSocket (HTTP {status})", "rejected", status, Namespace.Name);
            }
            throw Transport.NetworkError(Namespace.Name, error);
        }
        finally
        {
            socket?.Dispose();
        }
    }

    /// <summary>Hands a client's WebSocket (one the application accepted, e.g. ASP.NET Core's
    /// <c>HttpContext.WebSockets.AcceptWebSocketAsync()</c>) to the object: it opens the
    /// object's socket with <see cref="ConnectWebSocketAsync"/> and passes messages both ways until
    /// either side closes (<see cref="PipeWebSocketsAsync"/>). When the object does not accept,
    /// the client's socket is closed with 1011 and the error is thrown.
    /// <code>
    /// app.Map("/rooms/{name}", async (HttpContext http, string name) =&gt;
    /// {
    ///     using var ws = await http.WebSockets.AcceptWebSocketAsync();
    ///     await rooms.GetByName(name).ForwardWebSocketAsync(ws, http.Request.GetDisplayUrl());
    /// });
    /// </code></summary>
    public async Task ForwardWebSocketAsync(WebSocket client, string url, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(client);
        WebSocket upstream;
        try
        {
            upstream = await ConnectWebSocketAsync(url, cancellationToken).ConfigureAwait(false);
        }
        catch (OpngwException)
        {
            if (client.State == WebSocketState.Open)
            {
                await client.CloseOutputAsync(WebSocketCloseStatus.InternalServerError, null, cancellationToken).ConfigureAwait(false);
            }
            throw;
        }
        using (upstream)
        {
            await PipeWebSocketsAsync(client, upstream, cancellationToken).ConfigureAwait(false);
        }
    }

    /// <summary>Passes the messages of two WebSockets both ways (text and binary, fragments as they
    /// come) until either side closes; the close code and reason go on to the other side.</summary>
    public static async Task PipeWebSocketsAsync(WebSocket client, WebSocket upstream, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(client);
        ArgumentNullException.ThrowIfNull(upstream);
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var down = CopyAsync(upstream, client, stop.Token);
        var up = CopyAsync(client, upstream, stop.Token);
        await Task.WhenAny(down, up).ConfigureAwait(false);
        await stop.CancelAsync().ConfigureAwait(false);
        try
        {
            await Task.WhenAll(down, up).ConfigureAwait(false);
        }
        catch (Exception error) when (error is OperationCanceledException or WebSocketException or IOException)
        {
            // A side went away or was stopped after the other closed.
        }
        cancellationToken.ThrowIfCancellationRequested();
    }

    private static async Task CopyAsync(WebSocket from, WebSocket to, CancellationToken cancellationToken)
    {
        var buffer = new byte[16 * 1024];
        while (true)
        {
            var received = await from.ReceiveAsync(buffer.AsMemory(), cancellationToken).ConfigureAwait(false);
            if (received.MessageType == WebSocketMessageType.Close)
            {
                if (to.State is WebSocketState.Open or WebSocketState.CloseReceived)
                {
                    await to.CloseOutputAsync(from.CloseStatus ?? WebSocketCloseStatus.NormalClosure, from.CloseStatusDescription, cancellationToken).ConfigureAwait(false);
                }
                return;
            }
            await to.SendAsync(buffer.AsMemory(0, received.Count), received.MessageType, received.EndOfMessage, cancellationToken).ConfigureAwait(false);
        }
    }

    /// <summary>An <see cref="HttpMessageHandler"/> that sends every request to the object.</summary>
    public HttpMessageHandler CreateHandler() => new StubHandler(this);

    /// <inheritdoc/>
    public override string ToString() => $"DurableObjectStub({Namespace.Name}, {Id})";

    private sealed class StubHandler(DurableObjectStub stub) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            stub.SendAsync(request, cancellationToken);
    }
}

/// <summary>The result of an RPC call: tagged JSON (opngw ADR-0121 §4).</summary>
public sealed class RpcResult
{
    internal static readonly RpcResult UndefinedResult = new(UndefinedElement());

    internal RpcResult(JsonElement raw) => Raw = raw;

    /// <summary>The result's tagged JSON as the proxy sent it.</summary>
    public JsonElement Raw { get; }

    /// <summary>Whether the method returned nothing (<c>undefined</c>).</summary>
    public bool IsUndefined => Value() is Undefined;

    /// <summary>The generic value (<see cref="RpcValue.Decode(JsonElement)"/>).</summary>
    public object? Value() => RpcValue.Decode(Raw);

    /// <summary>The result read into <typeparamref name="T"/> (<see cref="RpcValue.Decode{T}"/>).</summary>
    public T? Decode<T>(JsonSerializerOptions? options = null) => RpcValue.Decode<T>(Raw, options);

    private static JsonElement UndefinedElement()
    {
        using var doc = JsonDocument.Parse("{\"$opngw\":\"undefined\"}");
        return doc.RootElement.Clone();
    }
}
