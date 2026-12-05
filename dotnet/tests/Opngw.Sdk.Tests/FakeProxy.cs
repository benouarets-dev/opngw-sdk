using System.Net;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

/// <summary>A request the fake proxy received.</summary>
internal sealed class FakeRequest
{
    public required string Method { get; init; }

    public required string Path { get; init; }

    public required string Query { get; init; }

    public required Dictionary<string, string> Headers { get; init; }

    public required byte[] Body { get; init; }

    /// <summary>The body was sent without a length (chunked on the wire).</summary>
    public bool Chunked { get; init; }

    /// <summary>The path with the query, as sent.</summary>
    public string Target => Query.Length > 0 ? Path + "?" + Query : Path;

    public string? Header(string name) => Headers.TryGetValue(name, out var value) ? value : null;

    public string Text() => Encoding.UTF8.GetString(Body);

    /// <summary>The body as compact JSON text (re-serialized, so key order and spacing are the sender's).</summary>
    public string JsonText()
    {
        using var doc = JsonDocument.Parse(Body);
        return JsonSerializer.Serialize(doc.RootElement);
    }

    public JsonDocument Json() => JsonDocument.Parse(Body);
}

/// <summary>What the fake proxy answers: a status, a body (bytes, JSON text, or an object
/// serialized as JSON) and headers.</summary>
internal sealed record FakeAnswer(int Status = 200, object? Body = null, IReadOnlyDictionary<string, string>? Headers = null)
{
    /// <summary>An RPC error answer: the JSON body and the <c>x-opngw-error</c> header.</summary>
    public static FakeAnswer Error(int status, string code, string message = "") =>
        new(status, new { error = new { code, message = message.Length > 0 ? message : code } }, new Dictionary<string, string> { ["x-opngw-error"] = code });

    /// <summary>A JSON answer from JSON text.</summary>
    public static FakeAnswer JsonText(string json, int status = 200) => new(status, Encoding.UTF8.GetBytes(json), new Dictionary<string, string> { ["content-type"] = "application/json" });
}

/// <summary>An in-process bindings proxy: an <see cref="HttpMessageHandler"/> with routes by method
/// and path. Thread-safe.</summary>
internal sealed class FakeProxy : HttpMessageHandler
{
    public const string Url = "http://opngw-bindings";

    private readonly object _lock = new();
    private readonly List<(string Method, string Path, Func<FakeRequest, FakeAnswer> Answer)> _routes = [];
    private readonly List<FakeRequest> _requests = [];

    public IReadOnlyList<FakeRequest> Requests
    {
        get
        {
            lock (_lock)
            {
                return [.. _requests];
            }
        }
    }

    public FakeRequest Last => Requests[^1];

    /// <summary>Adds a route; <c>*</c> matches any method and a path ending in <c>/</c> every
    /// path below it. The latest matching route answers.</summary>
    public void On(string method, string path, Func<FakeRequest, FakeAnswer> answer)
    {
        lock (_lock)
        {
            _routes.Add((method, path, answer));
        }
    }

    public void On(string method, string path, FakeAnswer answer) => On(method, path, _ => answer);

    /// <summary>An environment whose bindings RPC is this proxy.</summary>
    public Env Env(IReadOnlyDictionary<string, BindingConfig>? bindings = null) =>
        Opngw.Sdk.Env.Create(new EnvOptions { Url = Url, Bindings = bindings, Handler = this });

    public static Dictionary<string, BindingConfig> Bindings(params (string Name, string Kind)[] entries) =>
        entries.ToDictionary(e => e.Name, e => new BindingConfig { Kind = e.Kind });

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var h in request.Headers)
        {
            headers[h.Key] = string.Join(", ", h.Value);
        }
        var body = Array.Empty<byte>();
        var chunked = false;
        if (request.Content is not null)
        {
            chunked = request.Content.Headers.ContentLength is null;
            foreach (var h in request.Content.Headers)
            {
                headers[h.Key] = string.Join(", ", h.Value);
            }
            body = await request.Content.ReadAsByteArrayAsync(cancellationToken);
        }
        var uri = request.RequestUri!;
        var received = new FakeRequest
        {
            Method = request.Method.Method,
            Path = uri.AbsolutePath,
            Query = uri.Query.TrimStart('?'),
            Headers = headers,
            Body = body,
            Chunked = chunked,
        };
        Func<FakeRequest, FakeAnswer>? route;
        lock (_lock)
        {
            _requests.Add(received);
            route = _routes.LastOrDefault(r => (r.Method == "*" || r.Method == received.Method)
                && (r.Path == received.Path || (r.Path.EndsWith('/') && received.Path.StartsWith(r.Path, StringComparison.Ordinal)))).Answer;
        }
        var answer = route?.Invoke(received) ?? FakeAnswer.Error(404, "unknown_call", $"no route {received.Method} {received.Path}");
        var bytes = answer.Body switch
        {
            null => [],
            byte[] b => b,
            string s => Encoding.UTF8.GetBytes(s),
            var o => JsonSerializer.SerializeToUtf8Bytes(o),
        };
        var response = new HttpResponseMessage((HttpStatusCode)answer.Status)
        {
            RequestMessage = request,
            Content = new ByteArrayContent(bytes),
        };
        if (answer.Body is not null and not byte[] and not string)
        {
            response.Content.Headers.TryAddWithoutValidation("content-type", "application/json");
        }
        foreach (var (name, value) in answer.Headers ?? new Dictionary<string, string>())
        {
            if (!response.Headers.TryAddWithoutValidation(name, value))
            {
                response.Content.Headers.Remove(name);
                response.Content.Headers.TryAddWithoutValidation(name, value);
            }
        }
        return response;
    }
}
