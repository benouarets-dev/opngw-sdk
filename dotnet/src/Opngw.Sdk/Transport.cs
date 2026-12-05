using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>One request of the bindings RPC (or a direct call of a local target).</summary>
internal sealed class RpcCall(HttpMethod method, string url, string? binding = null)
{
    public HttpMethod Method { get; } = method;

    public string Url { get; } = url;

    public string? Binding { get; } = binding;

    /// <summary>Request headers (content headers go on <see cref="Content"/>).</summary>
    public List<KeyValuePair<string, string>> Headers { get; } = [];

    public HttpContent? Content { get; init; }

    /// <summary>A SQLite call: unknown codes are SQLite errors, a bare 400 is <c>sql</c>.</summary>
    public bool Sqlite { get; init; }

    /// <summary>A call on a bucket object (GET/HEAD): a bare 404 is the object.</summary>
    public bool Object { get; init; }

    /// <summary>A call on a KV key: a bare 404 is the key.</summary>
    public bool Key { get; init; }

    /// <summary>Sends <c>Expect: 100-continue</c> and <c>Connection: close</c>: a conditional
    /// upload's body goes out only after <c>100 Continue</c>, and the proxy may close the
    /// connection after an early answer.</summary>
    public bool ExpectContinue { get; init; }
}

/// <summary>HTTP/1.1 for the bindings RPC (docs/contract.md): one <see cref="HttpClient"/> per
/// environment over <see cref="SocketsHttpHandler"/> with pooled connections of a bounded
/// lifetime, no HTTP proxy from the environment (the proxy sits in the environment's network),
/// no decompression (objects stored with <c>content-encoding</c> come back as stored) and no
/// overall timeout unless one is configured (bodies stream: bound calls with a
/// <see cref="CancellationToken"/>). Safe for concurrent use.</summary>
internal sealed partial class Transport : IDisposable
{
    internal const string ErrorHeader = "x-opngw-error";
    private const int MaxErrorBody = 64 << 10;

    private readonly HttpClient _client;

    internal Transport(HttpMessageHandler? handler, TimeSpan? timeout)
    {
        if (handler is null)
        {
            handler = new SocketsHttpHandler
            {
                UseProxy = false,
                AutomaticDecompression = DecompressionMethods.None,
                PooledConnectionLifetime = TimeSpan.FromMinutes(5),
                PooledConnectionIdleTimeout = TimeSpan.FromSeconds(90),
                ConnectTimeout = TimeSpan.FromSeconds(30),
                Expect100ContinueTimeout = TimeSpan.FromSeconds(1),
                AllowAutoRedirect = false,
                UseCookies = false,
            };
            _client = new HttpClient(handler, disposeHandler: true);
        }
        else
        {
            // The caller's handler stays the caller's: tests and proxies reuse it.
            _client = new HttpClient(handler, disposeHandler: false);
        }
        _client.Timeout = timeout ?? Timeout.InfiniteTimeSpan;
    }

    internal HttpClient Client => _client;

    /// <summary>URIs whose path and query are sent exactly as written (already percent-encoded).</summary>
    internal static readonly UriCreationOptions RawPath = new() { DangerousDisablePathAndQueryCanonicalization = true };

    public void Dispose() => _client.Dispose();

    /// <summary>Sends the call and returns the answer with its headers read, whatever its status
    /// (dispose it, or read its body to the end). Network failures throw
    /// <see cref="UnavailableException"/> or <see cref="OpngwTimeoutException"/>; a canceled
    /// <paramref name="cancellationToken"/> throws <see cref="OperationCanceledException"/>.</summary>
    internal async Task<HttpResponseMessage> SendAsync(RpcCall call, CancellationToken cancellationToken)
    {
        // The path goes out as built: bucket keys keep their "." and ".." segments and a
        // service call its own escapes (Go and Python send them as they are, too).
        if (!Uri.TryCreate(call.Url, RawPath, out var uri) || !uri.IsAbsoluteUri || (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps))
        {
            throw new UnavailableException($"not an http(s) URL: {call.Url}", "unavailable", 0, call.Binding);
        }
        using var request = new HttpRequestMessage(call.Method, uri) { Content = call.Content };
        foreach (var (name, value) in call.Headers)
        {
            request.Headers.TryAddWithoutValidation(name, value);
        }
        if (call.ExpectContinue)
        {
            request.Headers.ExpectContinue = true;
            request.Headers.ConnectionClose = true;
        }
        try
        {
            return await _client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error) when (error is HttpRequestException or OperationCanceledException or IOException or SocketException)
        {
            throw NetworkError(call.Binding, error);
        }
    }

    /// <summary>The error of a call that got no answer.</summary>
    internal static OpngwException NetworkError(string? binding, Exception error)
    {
        if (error is OperationCanceledException || IsTimeout(error))
        {
            return new OpngwTimeoutException($"the call timed out: {error.Message}", "timeout", 0, binding, error);
        }
        return new UnavailableException($"the bindings proxy was not reached: {error.Message}", "unavailable", 0, binding, error);
    }

    private static bool IsTimeout(Exception? error)
    {
        for (; error is not null; error = error.InnerException)
        {
            if (error is TimeoutException or OperationCanceledException || error is SocketException { SocketErrorCode: SocketError.TimedOut })
            {
                return true;
            }
        }
        return false;
    }

    [GeneratedRegex(@"^bytes \*/(\d+)$")]
    private static partial Regex UnsatisfiedRange();

    /// <summary>The code of an answer that names none (a HEAD answer).</summary>
    internal static string CodeOfStatus(int status, RpcCall call) => status switch
    {
        304 => "not_modified",
        400 => call.Sqlite ? "sql" : "invalid",
        404 => call.Object ? "object_not_found" : call.Key ? "key_not_found" : "binding_not_found",
        405 => "method_not_allowed",
        409 => "wrong_kind",
        412 => "precondition_failed",
        413 => "too_large",
        416 => "range_not_satisfiable",
        429 => "rate_limited",
        507 => "full",
        502 or 503 => "unavailable",
        504 or 408 => "timeout",
        _ => "http_" + status.ToString(CultureInfo.InvariantCulture),
    };

    private static string StatusText(int status) => status switch
    {
        304 => "Not Modified",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        408 => "Request Timeout",
        409 => "Conflict",
        412 => "Precondition Failed",
        413 => "Content Too Large",
        416 => "Range Not Satisfiable",
        422 => "Unprocessable Content",
        429 => "Too Many Requests",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        507 => "Insufficient Storage",
        _ => "HTTP " + status.ToString(CultureInfo.InvariantCulture),
    };

    /// <summary>Turns an answer that is not a success into its error and disposes it. The code
    /// comes from the JSON body, else from <c>x-opngw-error</c>, else from the status.</summary>
    internal static async Task<OpngwException> ErrorAsync(HttpResponseMessage response, RpcCall call, CancellationToken cancellationToken)
    {
        using var owned = response;
        string code = "", message = "";
        if (call.Method != HttpMethod.Head)
        {
            try
            {
                var data = await ReadAtMostAsync(response.Content, MaxErrorBody, cancellationToken).ConfigureAwait(false);
                (code, message) = ParseErrorBody(data);
            }
            catch (Exception error) when (error is IOException or HttpRequestException)
            {
                // The status and headers still say what happened.
            }
        }
        var status = (int)response.StatusCode;
        if (code.Length == 0)
        {
            code = Header(response, ErrorHeader) ?? CodeOfStatus(status, call);
        }
        if (message.Length == 0)
        {
            message = StatusText(status);
        }
        OpngwException result;
        if (code == "not_found")
        {
            // Proxies before the codes of ADR-0083 answered not_found for a missing binding and a
            // missing object alike; only object calls have objects.
            result = call.Object && !message.Contains("binding", StringComparison.OrdinalIgnoreCase)
                ? new ObjectNotFoundException(message, code, status, call.Binding)
                : new BindingNotFoundException(message, code, status, call.Binding);
        }
        else
        {
            result = ErrorMap.Create(code, message, status, call.Binding, call.Sqlite);
        }
        switch (result)
        {
            case RangeNotSatisfiableException range:
                var match = UnsatisfiedRange().Match(Header(response, "content-range") ?? "");
                if (match.Success && long.TryParse(match.Groups[1].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var size))
                {
                    range.Size = size;
                }
                break;
            case MethodNotAllowedException method:
                method.Allow = Header(response, "allow");
                break;
            case RateLimitedException limited:
                limited.RetryAfter = RetryAfter(response);
                break;
            case EmailSendException email:
                email.RetryAfter = RetryAfter(response);
                break;
        }
        return result;
    }

    private static (string Code, string Message) ParseErrorBody(byte[] data)
    {
        try
        {
            using var doc = JsonDocument.Parse(data);
            if (doc.RootElement.ValueKind == JsonValueKind.Object
                && doc.RootElement.TryGetProperty("error", out var error)
                && error.ValueKind == JsonValueKind.Object)
            {
                return (Json.Text(error, "code") ?? "", Json.Text(error, "message") ?? "");
            }
        }
        catch (JsonException)
        {
            // Not JSON: the header or the status names the error.
        }
        return ("", "");
    }

    private static TimeSpan? RetryAfter(HttpResponseMessage response)
    {
        var text = Header(response, "retry-after");
        if (text is not null
            && double.TryParse(text.Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var seconds)
            && seconds >= 0 && double.IsFinite(seconds))
        {
            return TimeSpan.FromSeconds(seconds);
        }
        return null;
    }

    /// <summary>A header of the answer or of its content, several values joined with <c>, </c>.</summary>
    internal static string? Header(HttpResponseMessage response, string name)
    {
        if (response.Headers.TryGetValues(name, out var values)
            || response.Content.Headers.TryGetValues(name, out values))
        {
            return string.Join(", ", values);
        }
        return null;
    }

    private static async Task<byte[]> ReadAtMostAsync(HttpContent content, int limit, CancellationToken cancellationToken)
    {
        var stream = await content.ReadAsStreamAsync(cancellationToken).ConfigureAwait(false);
        await using (stream.ConfigureAwait(false))
        {
            var buffer = new byte[limit];
            var total = 0;
            while (total < limit)
            {
                var n = await stream.ReadAsync(buffer.AsMemory(total, limit - total), cancellationToken).ConfigureAwait(false);
                if (n == 0)
                {
                    break;
                }
                total += n;
            }
            return buffer[..total];
        }
    }

    /// <summary>Reads a JSON answer and disposes it; a body that is not JSON is
    /// <c>unavailable</c>.</summary>
    internal static async Task<JsonDocument> ReadJsonAsync(HttpResponseMessage response, string? binding, CancellationToken cancellationToken)
    {
        using (response)
        {
            try
            {
                var stream = await response.Content.ReadAsStreamAsync(cancellationToken).ConfigureAwait(false);
                await using (stream.ConfigureAwait(false))
                {
                    return await JsonDocument.ParseAsync(stream, default, cancellationToken).ConfigureAwait(false);
                }
            }
            catch (JsonException error)
            {
                throw new UnavailableException($"the answer is not the expected JSON: {error.Message}", "unavailable", (int)response.StatusCode, binding, error);
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception error) when (error is HttpRequestException or IOException or OperationCanceledException)
            {
                throw NetworkError(binding, error);
            }
        }
    }

    /// <summary>Reads an answer's body to the end and disposes the answer; a broken body is
    /// <c>unavailable</c> or <c>timeout</c>.</summary>
    internal static async Task<byte[]> ReadBytesAsync(HttpResponseMessage response, string? binding, CancellationToken cancellationToken)
    {
        using (response)
        {
            try
            {
                return await response.Content.ReadAsByteArrayAsync(cancellationToken).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception error) when (error is HttpRequestException or IOException or OperationCanceledException)
            {
                throw NetworkError(binding, error);
            }
        }
    }

    /// <summary>A JSON request body.</summary>
    internal static ByteArrayContent JsonContent(byte[] utf8)
    {
        var content = new ByteArrayContent(utf8);
        content.Headers.TryAddWithoutValidation("Content-Type", "application/json");
        return content;
    }

    /// <summary>Compact JSON written by <paramref name="write"/> (non-ASCII kept as UTF-8).</summary>
    internal static byte[] WriteJson(Action<Utf8JsonWriter> write)
    {
        var buffer = new System.Buffers.ArrayBufferWriter<byte>();
        using (var writer = new Utf8JsonWriter(buffer, new JsonWriterOptions { Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping }))
        {
            write(writer);
        }
        return buffer.WrittenSpan.ToArray();
    }

    /// <summary>Sends the call; a status of 300 or more throws its error, a success answers its
    /// JSON (an empty body is <see langword="null"/> when <paramref name="expectJson"/> is
    /// false).</summary>
    internal async Task<JsonDocument?> CallJsonAsync(RpcCall call, CancellationToken cancellationToken, bool expectJson = true)
    {
        var response = await SendAsync(call, cancellationToken).ConfigureAwait(false);
        if ((int)response.StatusCode >= 300)
        {
            throw await ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        if (!expectJson)
        {
            await ReadBytesAsync(response, call.Binding, cancellationToken).ConfigureAwait(false);
            return null;
        }
        return await ReadJsonAsync(response, call.Binding, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Like <see cref="CallJsonAsync"/>, the answer a JSON object (anything else is
    /// <c>unavailable</c>).</summary>
    internal async Task<JsonDocument> CallObjectAsync(RpcCall call, CancellationToken cancellationToken)
    {
        var doc = (await CallJsonAsync(call, cancellationToken).ConfigureAwait(false))!;
        if (doc.RootElement.ValueKind != JsonValueKind.Object)
        {
            doc.Dispose();
            throw new UnavailableException("the answer is not the expected JSON object", "unavailable", 200, call.Binding);
        }
        return doc;
    }
}
