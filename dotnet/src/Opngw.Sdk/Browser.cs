using System.Globalization;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>An open session; times in milliseconds since the epoch.</summary>
public sealed record BrowserSession
{
    /// <summary>The session's id.</summary>
    public required string SessionId { get; init; }

    /// <summary>When it started.</summary>
    public long StartTime { get; init; }

    /// <summary>Set while a client is connected.</summary>
    public string? ConnectionId { get; init; }

    /// <summary>When the client connected.</summary>
    public long? ConnectionStartTime { get; init; }
}

/// <summary>A recent session that has ended; times in milliseconds since the epoch.</summary>
public sealed record BrowserHistoryEntry
{
    /// <summary>The session's id.</summary>
    public required string SessionId { get; init; }

    /// <summary>When it started.</summary>
    public long StartTime { get; init; }

    /// <summary>When it ended.</summary>
    public long EndTime { get; init; }

    /// <summary>Why it ended (Cloudflare's number).</summary>
    public int CloseReason { get; init; }

    /// <summary>Why it ended, as text.</summary>
    public string CloseReasonText { get; init; } = "";
}

/// <summary>The binding's limits now.</summary>
public sealed record BrowserLimits
{
    /// <summary>The ids of the open sessions.</summary>
    public required IReadOnlyList<string> ActiveSessions { get; init; }

    /// <summary>The most sessions open at once.</summary>
    public int MaxConcurrentSessions { get; init; }

    /// <summary>The sessions that can be acquired now.</summary>
    public int AllowedBrowserAcquisitions { get; init; }

    /// <summary>Milliseconds until a session can be acquired; 0 when one can now.</summary>
    public long TimeUntilNextAllowedBrowserAcquisition { get; init; }
}

/// <summary>A quick action's raw answer: Cloudflare's JSON envelope, or a screenshot's or PDF's
/// bytes.</summary>
public sealed record QuickActionResponse
{
    /// <summary>The HTTP status.</summary>
    public int Status { get; init; }

    /// <summary>The answer's headers by lower-case name (several values joined with <c>, </c>).</summary>
    public required IReadOnlyDictionary<string, string> Headers { get; init; }

    /// <summary>The body.</summary>
    public ReadOnlyMemory<byte> Body { get; init; }
}

/// <summary>An attribute of a scraped element (the other SDKs' and Cloudflare's name; no .NET
/// attribute).</summary>
[System.Diagnostics.CodeAnalysis.SuppressMessage("Naming", "CA1711:Identifiers should not have incorrect suffix", Justification = "The name of Cloudflare's and every other opngw SDK's type; it is no .NET attribute.")]
public sealed record ScrapedAttribute(string Name, string Value);

/// <summary>One element a selector of <see cref="Browser.ScrapeAsync"/> matched.</summary>
public sealed record ScrapedElement
{
    /// <summary>The element's text.</summary>
    public string Text { get; init; } = "";

    /// <summary>The element's HTML.</summary>
    public string Html { get; init; } = "";

    /// <summary>The element's attributes.</summary>
    public IReadOnlyList<ScrapedAttribute> Attributes { get; init; } = [];

    /// <summary>The element's height in pixels.</summary>
    public double Height { get; init; }

    /// <summary>The element's width in pixels.</summary>
    public double Width { get; init; }

    /// <summary>The element's distance from the top in pixels.</summary>
    public double Top { get; init; }

    /// <summary>The element's distance from the left in pixels.</summary>
    public double Left { get; init; }
}

/// <summary>What one of <see cref="Browser.ScrapeAsync"/>'s selectors matched.</summary>
public sealed record ScrapeResult(string Selector, IReadOnlyList<ScrapedElement> Results);

/// <summary>A signed Live View URL of a session (opngw ADR-0130 L2, Cloudflare's
/// <c>getLiveView</c> shape): the console's page that shows it; treat it as a credential.</summary>
public sealed record LiveView
{
    /// <summary>The page that shows the session.</summary>
    public required string LiveViewUrl { get; init; }

    /// <summary>The DevTools frontend of the session (the same page on opngw).</summary>
    public required string DevtoolsFrontendUrl { get; init; }

    /// <summary>Until when the URL may be used to connect, in milliseconds since the epoch.</summary>
    public long ExpiresAt { get; init; }
}

/// <summary>Options of <see cref="Browser.LiveViewUrlAsync"/>.</summary>
public sealed record LiveViewOptions
{
    /// <summary>Watch only.</summary>
    public const string View = "view";

    /// <summary>The holder drives the page (audited).</summary>
    public const string Interactive = "interactive";

    /// <summary>The page (target) to show; the session's first page by default.</summary>
    public string? TargetId { get; init; }

    /// <summary><see cref="View"/> (the default) or <see cref="Interactive"/>.</summary>
    public string Mode { get; init; } = View;

    /// <summary>How long the URL may be used to connect: 1 ms to 1 hour (5 minutes by default).</summary>
    public TimeSpan? ExpiresIn { get; init; }
}

/// <summary>A browser binding (kind <c>browser</c>), like Cloudflare Browser Rendering (opngw
/// ADR-0130): sessions of a Chromium on the environment's runners, reached over the Chrome
/// DevTools Protocol (PuppeteerSharp's <c>ConnectAsync</c> with <c>BrowserWSEndpoint</c>,
/// Playwright's <c>ConnectOverCDPAsync</c>), and the quick actions with Cloudflare's bodies and
/// answers. Thread-safe.
/// <code>
/// var browser = env.Browser("browser");
/// var session = await browser.AcquireAsync();
/// var ws = browser.WebSocketUrl(session);
/// var html = await browser.ContentAsync(new { url = "https://example.com" });
/// </code></summary>
public sealed class Browser
{
    /// <summary>The shortest keep-alive of <see cref="AcquireAsync"/>.</summary>
    public static readonly TimeSpan MinKeepAlive = TimeSpan.FromSeconds(10);

    /// <summary>The longest keep-alive of <see cref="AcquireAsync"/>.</summary>
    public static readonly TimeSpan MaxKeepAlive = TimeSpan.FromMinutes(20);

    private static readonly JsonSerializerOptions BodyJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal Browser(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    private string Url(string rest) => $"{_env.BaseUrl(Name, _config.Url)}/v1/browser/{Uri.EscapeDataString(Name)}{rest}";

    private static string SessionPath(string sessionId)
    {
        ArgumentNullException.ThrowIfNull(sessionId);
        return "/v1/devtools/browser/" + Uri.EscapeDataString(sessionId);
    }

    private Task<JsonDocument> CallAsync(HttpMethod method, string rest, CancellationToken cancellationToken) =>
        _env.Transport.CallObjectAsync(new RpcCall(method, Url(rest), Name), cancellationToken);

    private static string Text(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) ? v.ValueKind switch
        {
            JsonValueKind.String => v.GetString()!,
            JsonValueKind.Null => "",
            _ => v.GetRawText(),
        } : "";

    private static long Long(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) && Json.TryGetInt64(v, out var n) ? n : 0;

    private static double Double(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetDouble() : 0;

    private static List<JsonElement> Items(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var list) && list.ValueKind == JsonValueKind.Array
            ? list.EnumerateArray().Where(e => e.ValueKind == JsonValueKind.Object).ToList()
            : [];

    private static BrowserSession SessionOf(JsonElement value) => new()
    {
        SessionId = Text(value, "sessionId"),
        StartTime = Long(value, "startTime"),
        ConnectionId = Json.Text(value, "connectionId"),
        ConnectionStartTime = Json.TryGet(value, "connectionStartTime", out var t) && Json.TryGetInt64(t, out var ms) ? ms : null,
    };

    /// <summary>Opens a session and returns its id; <paramref name="keepAlive"/> (10 s–20 min) is
    /// how long it stays open without a client. Throws <see cref="RateLimitedException"/> when
    /// the binding's sessions or acquisitions are used up.</summary>
    public async Task<string> AcquireAsync(TimeSpan? keepAlive = null, CancellationToken cancellationToken = default)
    {
        var rest = "/v1/devtools/browser";
        if (keepAlive is { } k)
        {
            if (k < MinKeepAlive || k > MaxKeepAlive)
            {
                throw ErrorMap.Invalid(Name, "keep_alive must be 10000-1200000 ms");
            }
            rest += "?keep_alive=" + ((long)k.TotalMilliseconds).ToString(CultureInfo.InvariantCulture);
        }
        using var doc = await CallAsync(HttpMethod.Post, rest, cancellationToken).ConfigureAwait(false);
        return Json.Text(doc.RootElement, "sessionId")
            ?? throw new UnavailableException("the answer has no sessionId", "unavailable", 200, Name);
    }

    /// <summary>The open sessions.</summary>
    public async Task<IReadOnlyList<BrowserSession>> SessionsAsync(CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync(HttpMethod.Get, "/v1/sessions", cancellationToken).ConfigureAwait(false);
        return Items(doc.RootElement, "sessions").Select(SessionOf).ToList();
    }

    /// <summary>The recent sessions that have ended.</summary>
    public async Task<IReadOnlyList<BrowserHistoryEntry>> HistoryAsync(CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync(HttpMethod.Get, "/v1/history", cancellationToken).ConfigureAwait(false);
        return Items(doc.RootElement, "history").Select(h => new BrowserHistoryEntry
        {
            SessionId = Text(h, "sessionId"),
            StartTime = Long(h, "startTime"),
            EndTime = Long(h, "endTime"),
            CloseReason = (int)Long(h, "closeReason"),
            CloseReasonText = Text(h, "closeReasonText"),
        }).ToList();
    }

    /// <summary>The binding's limits now.</summary>
    public async Task<BrowserLimits> LimitsAsync(CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync(HttpMethod.Get, "/v1/limits", cancellationToken).ConfigureAwait(false);
        var root = doc.RootElement;
        return new BrowserLimits
        {
            ActiveSessions = Items(root, "activeSessions").Select(s => Text(s, "id")).ToList(),
            MaxConcurrentSessions = (int)Long(root, "maxConcurrentSessions"),
            AllowedBrowserAcquisitions = (int)Long(root, "allowedBrowserAcquisitions"),
            TimeUntilNextAllowedBrowserAcquisition = Long(root, "timeUntilNextAllowedBrowserAcquisition"),
        };
    }

    /// <summary>The session of that id, or <see langword="null"/> when there is none.</summary>
    public async Task<BrowserSession?> GetSessionAsync(string sessionId, CancellationToken cancellationToken = default)
    {
        var call = new RpcCall(HttpMethod.Get, Url(SessionPath(sessionId)), Name);
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if ((int)response.StatusCode >= 300)
        {
            var status = (int)response.StatusCode;
            var error = await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
            if (status == 404 && error.Code != "binding_not_found")
            {
                return null;
            }
            throw error;
        }
        using var doc = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
        return SessionOf(doc.RootElement);
    }

    /// <summary>Closes the session of that id: <c>"closing"</c> or <c>"closed"</c>.</summary>
    public async Task<string> CloseSessionAsync(string sessionId, CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync(HttpMethod.Delete, SessionPath(sessionId), cancellationToken).ConfigureAwait(false);
        return Text(doc.RootElement, "status");
    }

    /// <summary>The session's Chrome DevTools Protocol WebSocket (<c>ws://</c>, or <c>wss://</c>
    /// for an https bindings URL), for PuppeteerSharp's <c>BrowserWSEndpoint</c> and Playwright's
    /// <c>ConnectOverCDPAsync</c>.</summary>
    public string WebSocketUrl(string sessionId)
    {
        var url = Url(SessionPath(sessionId));
        if (url.StartsWith("https://", StringComparison.Ordinal))
        {
            return "wss://" + url["https://".Length..];
        }
        if (url.StartsWith("http://", StringComparison.Ordinal))
        {
            return "ws://" + url["http://".Length..];
        }
        return url;
    }

    /// <summary>A signed Live View URL of the session; <see cref="LiveViewOptions.Interactive"/>
    /// lets its holder drive the page (audited). The mode and lifetime are checked before the
    /// call.</summary>
    public async Task<LiveView> LiveViewUrlAsync(string sessionId, LiveViewOptions? options = null, CancellationToken cancellationToken = default)
    {
        options ??= new LiveViewOptions();
        if (options.Mode is not (LiveViewOptions.View or LiveViewOptions.Interactive))
        {
            throw ErrorMap.Invalid(Name, "mode is view or interactive");
        }
        long? expires = null;
        if (options.ExpiresIn is { } e)
        {
            var ms = (long)e.TotalMilliseconds;
            if (ms < 1 || ms > 3_600_000)
            {
                throw ErrorMap.Invalid(Name, "expires_in_ms must be 1-3600000");
            }
            expires = ms;
        }
        var query = "mode=" + options.Mode;
        if (!string.IsNullOrEmpty(options.TargetId))
        {
            query += "&target_id=" + Uri.EscapeDataString(options.TargetId);
        }
        if (expires is { } ms2)
        {
            query += "&expires_in_ms=" + ms2.ToString(CultureInfo.InvariantCulture);
        }
        using var doc = await CallAsync(HttpMethod.Get, SessionPath(sessionId) + "/live_view?" + query, cancellationToken).ConfigureAwait(false);
        var root = doc.RootElement;
        return new LiveView
        {
            LiveViewUrl = Text(root, "liveViewUrl"),
            DevtoolsFrontendUrl = Text(root, "devtoolsFrontendUrl"),
            ExpiresAt = Long(root, "expiresAt"),
        };
    }

    /// <summary>The error of a failure envelope, or <see langword="null"/> when the answer is none.</summary>
    private OpngwException? QuickError(int status, IReadOnlyDictionary<string, string> headers, ReadOnlyMemory<byte> body)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            return null;
        }
        using (doc)
        {
            var root = doc.RootElement;
            if (!Json.TryGet(root, "success", out var success) || success.ValueKind != JsonValueKind.False)
            {
                return null;
            }
            var first = Items(root, "errors").FirstOrDefault();
            var code = Json.TryGet(first, "code", out var c) && c.ValueKind is not JsonValueKind.Null
                ? (c.ValueKind == JsonValueKind.String ? c.GetString()! : c.GetRawText())
                : "http_" + status.ToString(CultureInfo.InvariantCulture);
            var message = Json.Text(first, "message") ?? "HTTP " + status.ToString(CultureInfo.InvariantCulture);
            OpngwException error = status switch
            {
                400 => new InvalidRequestException(message, code, status, Name),
                413 => new TooLargeException(message, code, status, Name),
                429 => new RateLimitedException(message, code, status, Name) { RetryAfter = RetryAfter(headers) },
                502 or 503 => new UnavailableException(message, code, status, Name),
                408 or 504 => new OpngwTimeoutException(message, code, status, Name),
                _ => new OpngwException(message, code, status, Name),
            };
            return error;
        }
    }

    private static TimeSpan? RetryAfter(IReadOnlyDictionary<string, string> headers) =>
        headers.TryGetValue("retry-after", out var text)
        && double.TryParse(text.Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var seconds)
        && seconds >= 0 && double.IsFinite(seconds)
            ? TimeSpan.FromSeconds(seconds)
            : null;

    private byte[] BodyOf(object body)
    {
        ArgumentNullException.ThrowIfNull(body);
        try
        {
            return body is JsonElement element
                ? JsonSerializer.SerializeToUtf8Bytes(element, BodyJson)
                : JsonSerializer.SerializeToUtf8Bytes(body, body.GetType(), BodyJson);
        }
        catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
        {
            throw ErrorMap.Invalid(Name, "the body is not JSON: " + error.Message);
        }
    }

    /// <summary>Runs a quick action (<c>content</c>, <c>screenshot</c>, <c>pdf</c>,
    /// <c>markdown</c>, <c>snapshot</c>, <c>scrape</c>, <c>json</c>, <c>links</c>,
    /// <c>accessibilityTree</c>) with Cloudflare's body (any object <see cref="JsonSerializer"/>
    /// writes) and returns the raw answer; a failure envelope throws with the first error's code
    /// (<c>"2001"</c>, …) and the HTTP status.</summary>
    public async Task<QuickActionResponse> QuickActionAsync(string action, object body, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(action);
        var call = new RpcCall(HttpMethod.Post, Url("/quick/" + Uri.EscapeDataString(action)), Name) { Content = Transport.JsonContent(BodyOf(body)) };
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        var status = (int)response.StatusCode;
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var (name, values) in response.Headers.NonValidated.Concat(response.Content.Headers.NonValidated))
        {
            headers[name.ToLowerInvariant()] = string.Join(", ", values);
        }
        var data = await Transport.ReadBytesAsync(response, Name, cancellationToken).ConfigureAwait(false);
        if (status >= 300)
        {
            if (QuickError(status, headers, data) is { } envelope)
            {
                throw envelope;
            }
            string code = "", message = "";
            try
            {
                using var doc = JsonDocument.Parse(data);
                if (Json.TryGet(doc.RootElement, "error", out var e) && e.ValueKind == JsonValueKind.Object)
                {
                    code = Json.Text(e, "code") ?? "";
                    message = Json.Text(e, "message") ?? "";
                }
            }
            catch (JsonException)
            {
                // The header or the status names the error.
            }
            if (code.Length == 0)
            {
                code = headers.TryGetValue(Transport.ErrorHeader, out var header) && header.Length > 0 ? header : Transport.CodeOfStatus(status, call);
            }
            var error = ErrorMap.Create(code, message.Length > 0 ? message : "HTTP " + status.ToString(CultureInfo.InvariantCulture), status, Name);
            if (error is RateLimitedException limited)
            {
                limited.RetryAfter = RetryAfter(headers);
            }
            throw error;
        }
        return new QuickActionResponse { Status = status, Headers = headers, Body = data };
    }

    private async Task<JsonDocument> ResultAsync(string action, object body, CancellationToken cancellationToken)
    {
        var answer = await QuickActionAsync(action, body, cancellationToken).ConfigureAwait(false);
        if (QuickError(answer.Status, answer.Headers, answer.Body) is { } error)
        {
            throw error;
        }
        try
        {
            var doc = JsonDocument.Parse(answer.Body);
            if (!Json.TryGet(doc.RootElement, "result", out _))
            {
                doc.Dispose();
                throw new UnavailableException("the answer is not the expected JSON: no result", "unavailable", answer.Status, Name);
            }
            return doc;
        }
        catch (JsonException cause)
        {
            throw new UnavailableException($"the answer is not the expected JSON: {cause.Message}", "unavailable", answer.Status, Name, cause);
        }
    }

    private async Task<JsonElement> ResultElementAsync(string action, object body, CancellationToken cancellationToken)
    {
        using var doc = await ResultAsync(action, body, cancellationToken).ConfigureAwait(false);
        return doc.RootElement.GetProperty("result").Clone();
    }

    private static string AsText(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.String => value.GetString()!,
        JsonValueKind.Null => "",
        _ => value.GetRawText(),
    };

    /// <summary>The page's HTML after it loaded.</summary>
    public async Task<string> ContentAsync(object body, CancellationToken cancellationToken = default) =>
        AsText(await ResultElementAsync("content", body, cancellationToken).ConfigureAwait(false));

    /// <summary>The page as Markdown.</summary>
    public async Task<string> MarkdownAsync(object body, CancellationToken cancellationToken = default) =>
        AsText(await ResultElementAsync("markdown", body, cancellationToken).ConfigureAwait(false));

    /// <summary>The page's links.</summary>
    public async Task<IReadOnlyList<string>> LinksAsync(object body, CancellationToken cancellationToken = default)
    {
        var result = await ResultElementAsync("links", body, cancellationToken).ConfigureAwait(false);
        return result.ValueKind == JsonValueKind.Array ? result.EnumerateArray().Select(AsText).ToList() : [];
    }

    /// <summary>The elements each of the body's <c>elements[].selector</c> matched.</summary>
    public async Task<IReadOnlyList<ScrapeResult>> ScrapeAsync(object body, CancellationToken cancellationToken = default)
    {
        var result = await ResultElementAsync("scrape", body, cancellationToken).ConfigureAwait(false);
        if (result.ValueKind != JsonValueKind.Array)
        {
            return [];
        }
        return result.EnumerateArray().Where(r => r.ValueKind == JsonValueKind.Object).Select(r => new ScrapeResult(
            Text(r, "selector"),
            Items(r, "results").Select(e => new ScrapedElement
            {
                Text = Text(e, "text"),
                Html = Text(e, "html"),
                Attributes = Items(e, "attributes").Select(a => new ScrapedAttribute(Text(a, "name"), Text(a, "value"))).ToList(),
                Height = Double(e, "height"),
                Width = Double(e, "width"),
                Top = Double(e, "top"),
                Left = Double(e, "left"),
            }).ToList())).ToList();
    }

    /// <summary>The page's snapshot (its content and a base64 screenshot, or the body's formats).</summary>
    public Task<JsonElement> SnapshotAsync(object body, CancellationToken cancellationToken = default) =>
        ResultElementAsync("snapshot", body, cancellationToken);

    /// <summary>The structured data a model extracted from the page (Cloudflare's <c>json</c>).</summary>
    public Task<JsonElement> JsonAsync(object body, CancellationToken cancellationToken = default) =>
        ResultElementAsync("json", body, cancellationToken);

    /// <summary>The page's accessibility tree.</summary>
    public Task<JsonElement> AccessibilityTreeAsync(object body, CancellationToken cancellationToken = default) =>
        ResultElementAsync("accessibilityTree", body, cancellationToken);

    /// <summary>The screenshot's bytes (<c>image/png</c> or <c>image/jpeg</c>).</summary>
    public async Task<byte[]> ScreenshotAsync(object body, CancellationToken cancellationToken = default) =>
        (await QuickActionAsync("screenshot", body, cancellationToken).ConfigureAwait(false)).Body.ToArray();

    /// <summary>The page as a PDF.</summary>
    public async Task<byte[]> PdfAsync(object body, CancellationToken cancellationToken = default) =>
        (await QuickActionAsync("pdf", body, cancellationToken).ConfigureAwait(false)).Body.ToArray();

    /// <inheritdoc/>
    public override string ToString() => $"Browser({Name})";
}
