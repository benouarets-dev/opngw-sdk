using System.Buffers;
using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>An error of a stream binding, like Cloudflare's <c>StreamError</c> (opngw ADR-0131
/// §7): <see cref="StreamCode"/> is Cloudflare's number (the envelope's <c>status</c>),
/// <see cref="StatusCode"/> the HTTP status, <see cref="ErrorName"/> Cloudflare's class name
/// (<c>BadRequestError</c>, …) and <see cref="OpngwException.Code"/> the RPC's code
/// (<c>stream_bad_request</c>, …). The subclasses are Cloudflare's classes.</summary>
public class StreamException(string errorName, string code, int streamCode, string message, int status, string? binding = null)
    : OpngwException(message, code, status, binding)
{
    /// <summary>Cloudflare's number (10005 not found, 10006 bad request, …).</summary>
    public int StreamCode { get; } = streamCode;

    /// <summary>The HTTP status.</summary>
    public int StatusCode => Status;

    /// <summary>Cloudflare's class name: <c>BadRequestError</c>, <c>NotFoundError</c>, ….</summary>
    public string ErrorName { get; } = errorName;

    /// <summary>The error of a failed stream call: the RPC's code picks Cloudflare's class.</summary>
    public static StreamException Of(string code, string message, int number, int status, string? binding = null)
    {
        ArgumentNullException.ThrowIfNull(code);
        return code switch
        {
            "stream_bad_request" => new StreamBadRequestException(code, number, message, status, binding),
            "stream_not_found" or "binding_not_found" or "unknown_call" => new StreamNotFoundException(code, number, message, status, binding),
            "stream_forbidden" or "denied" => new StreamForbiddenException(code, number, message, status, binding),
            "stream_rate_limited" => new StreamRateLimitedException(code, number, message, status, binding),
            "stream_max_file_size" => new StreamMaxFileSizeException(code, number, message, status, binding),
            _ => new StreamInternalException(code, number, message, status, binding),
        };
    }
}

/// <summary>Cloudflare's <c>InternalError</c>: any failure without a class of its own.</summary>
public sealed class StreamInternalException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("InternalError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>BadRequestError</c>: <c>stream_bad_request</c>, or refused before a call.</summary>
public sealed class StreamBadRequestException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("BadRequestError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>NotFoundError</c>: a missing video, watermark, caption or binding.</summary>
public sealed class StreamNotFoundException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("NotFoundError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>ForbiddenError</c>.</summary>
public sealed class StreamForbiddenException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("ForbiddenError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>RateLimitedError</c>.</summary>
public sealed class StreamRateLimitedException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("RateLimitedError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>QuotaReachedError</c>.</summary>
public sealed class StreamQuotaReachedException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("QuotaReachedError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>MaxFileSizeError</c>.</summary>
public sealed class StreamMaxFileSizeException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("MaxFileSizeError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>InvalidURLError</c>.</summary>
public sealed class StreamInvalidUrlException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("InvalidURLError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>AlreadyUploadedError</c>.</summary>
public sealed class StreamAlreadyUploadedException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("AlreadyUploadedError", code, streamCode, message, status, binding);

/// <summary>Cloudflare's <c>TooManyWatermarksError</c>.</summary>
public sealed class StreamTooManyWatermarksException(string code, int streamCode, string message, int status, string? binding = null)
    : StreamException("TooManyWatermarksError", code, streamCode, message, status, binding);

/// <summary>A video's processing state.</summary>
public sealed record StreamVideoStatus
{
    /// <summary><c>pendingupload</c>, <c>queued</c>, <c>inprogress</c>, <c>ready</c> or <c>error</c>.</summary>
    public string? State { get; init; }

    /// <summary>The progress in percent, as text.</summary>
    public string? PctComplete { get; init; }

    /// <summary>The error's code, empty for none.</summary>
    public string? ErrorReasonCode { get; init; }

    /// <summary>The error's text, empty for none.</summary>
    public string? ErrorReasonText { get; init; }
}

/// <summary>A video input's dimensions.</summary>
public sealed record StreamVideoInput
{
    /// <summary>Pixels, or <see langword="null"/> while unknown.</summary>
    public long? Width { get; init; }

    /// <summary>Pixels, or <see langword="null"/> while unknown.</summary>
    public long? Height { get; init; }
}

/// <summary>A watermark profile (Cloudflare's <c>StreamWatermark</c>); a video's
/// <c>Watermark</c> carries the id only.</summary>
public sealed record StreamWatermark
{
    /// <summary>The profile's id.</summary>
    public string Id { get; init; } = "";

    /// <summary>Its name.</summary>
    public string? Name { get; init; }

    /// <summary>The image's bytes.</summary>
    public long? Size { get; init; }

    /// <summary>The image's width.</summary>
    public long? Width { get; init; }

    /// <summary>The image's height.</summary>
    public long? Height { get; init; }

    /// <summary>0–1.</summary>
    public double? Opacity { get; init; }

    /// <summary>0–1.</summary>
    public double? Padding { get; init; }

    /// <summary>0–1.</summary>
    public double? Scale { get; init; }

    /// <summary><c>upperRight</c>, <c>upperLeft</c>, <c>lowerLeft</c>, <c>lowerRight</c> or <c>center</c>.</summary>
    public string? Position { get; init; }

    /// <summary>The image's URL, or <see langword="null"/>.</summary>
    public string? DownloadedFrom { get; init; }

    /// <summary>When it was created (RFC 3339).</summary>
    public string? Created { get; init; }
}

/// <summary>A video as a stream binding returns it (Cloudflare's <c>StreamVideo</c>); times are
/// RFC 3339 text.</summary>
public sealed record StreamVideo
{
    /// <summary>The video's id.</summary>
    public string Id { get; init; } = "";

    /// <summary>The creator's id.</summary>
    public string? Creator { get; init; }

    /// <summary>The video's metadata.</summary>
    public IReadOnlyDictionary<string, JsonElement>? Meta { get; init; }

    /// <summary>Origins allowed to embed it.</summary>
    public IReadOnlyList<string>? AllowedOrigins { get; init; }

    /// <summary>Whether playback needs a signed token.</summary>
    public bool? RequireSignedURLs { get; init; }

    /// <summary>When it is deleted.</summary>
    public string? ScheduledDeletion { get; init; }

    /// <summary>When it was created.</summary>
    public string? Created { get; init; }

    /// <summary>When it was changed last.</summary>
    public string? Modified { get; init; }

    /// <summary>When it was uploaded.</summary>
    public string? Uploaded { get; init; }

    /// <summary>The thumbnail's URL.</summary>
    public string? Thumbnail { get; init; }

    /// <summary>The thumbnail's position (0–1).</summary>
    public double? ThumbnailTimestampPct { get; init; }

    /// <summary>The watch page's URL.</summary>
    public string? Preview { get; init; }

    /// <summary>The HLS manifest's URL.</summary>
    public string? HlsPlaybackUrl { get; init; }

    /// <summary>The DASH manifest's URL.</summary>
    public string? DashPlaybackUrl { get; init; }

    /// <summary>Whether it plays.</summary>
    public bool ReadyToStream { get; init; }

    /// <summary>Since when it plays.</summary>
    public string? ReadyToStreamAt { get; init; }

    /// <summary>The processing state.</summary>
    public StreamVideoStatus? Status { get; init; }

    /// <summary>Seconds (-1 while unknown).</summary>
    public double? Duration { get; init; }

    /// <summary>Bytes.</summary>
    public long? Size { get; init; }

    /// <summary>The input's dimensions.</summary>
    public StreamVideoInput? Input { get; init; }

    /// <summary>The upload's limit (-1 for none).</summary>
    public long? MaxDurationSeconds { get; init; }

    /// <summary>The upload's size limit.</summary>
    public long? MaxSizeBytes { get; init; }

    /// <summary>Until when a direct upload may happen.</summary>
    public string? UploadExpiry { get; init; }

    /// <summary>The video it was clipped from.</summary>
    public string? ClippedFromId { get; init; }

    /// <summary>The watermark (its id).</summary>
    public StreamWatermark? Watermark { get; init; }
}

/// <summary>A video's caption (Cloudflare's <c>StreamCaption</c>).</summary>
public sealed record StreamCaption
{
    /// <summary>The BCP 47 language tag.</summary>
    public string Language { get; init; } = "";

    /// <summary>Its label.</summary>
    public string? Label { get; init; }

    /// <summary>Whether it was generated (never on opngw).</summary>
    public bool? Generated { get; init; }

    /// <summary><c>ready</c>, <c>inprogress</c> or <c>error</c>.</summary>
    public string? Status { get; init; }
}

/// <summary>One download of a video.</summary>
public sealed record StreamDownload
{
    /// <summary><c>ready</c>, <c>inprogress</c> or <c>error</c>.</summary>
    public string? Status { get; init; }

    /// <summary>Its URL.</summary>
    public string? Url { get; init; }

    /// <summary>The progress in percent.</summary>
    public double? PercentComplete { get; init; }
}

/// <summary>A video's downloads (Cloudflare's <c>StreamDownloadGetResponse</c>); only the default
/// MP4 exists on opngw.</summary>
public sealed record StreamDownloads
{
    /// <summary>The MP4 (<c>default</c>).</summary>
    public StreamDownload? DefaultDownload { get; init; }

    /// <summary>The audio download.</summary>
    public StreamDownload? Audio { get; init; }
}

/// <summary>A one-time upload URL (<see cref="StreamBinding.CreateDirectUploadAsync"/>).</summary>
public sealed record StreamDirectUpload
{
    /// <summary>Where the client uploads the video.</summary>
    public string UploadURL { get; init; } = "";

    /// <summary>The new video's id.</summary>
    public string Id { get; init; } = "";

    /// <summary>The watermark.</summary>
    public StreamWatermark? Watermark { get; init; }

    /// <summary>When it is deleted.</summary>
    public string? ScheduledDeletion { get; init; }
}

/// <summary>Settings of a video for upload, direct upload, clip and update (Cloudflare's
/// parameters); <see langword="null"/> members are not sent.</summary>
public sealed record StreamVideoParams
{
    /// <summary>Origins allowed to embed the video.</summary>
    public IReadOnlyList<string>? AllowedOrigins { get; init; }

    /// <summary>The creator's id.</summary>
    public string? Creator { get; init; }

    /// <summary>Metadata.</summary>
    public IReadOnlyDictionary<string, string>? Meta { get; init; }

    /// <summary>Whether playback needs a signed token.</summary>
    public bool? RequireSignedURLs { get; init; }

    /// <summary>When the video is deleted.</summary>
    public DateTimeOffset? ScheduledDeletion { get; init; }

    /// <summary>The thumbnail's position (0–1).</summary>
    public double? ThumbnailTimestampPct { get; init; }

    /// <summary>The longest upload (required for a direct upload).</summary>
    public long? MaxDurationSeconds { get; init; }

    /// <summary>Until when a direct upload may happen.</summary>
    public DateTimeOffset? Expiry { get; init; }

    /// <summary>A watermark profile's id.</summary>
    public string? WatermarkId { get; init; }
}

/// <summary>Options of <see cref="StreamVideoHandle.GenerateTokenAsync"/>; <see langword="null"/>
/// members are not sent.</summary>
public sealed record StreamTokenOptions
{
    /// <summary>A signing key's id (with <see cref="SigningKeyPem"/>); opngw's key without.</summary>
    public string? SigningKeyId { get; init; }

    /// <summary>The signing key's PEM.</summary>
    public string? SigningKeyPem { get; init; }

    /// <summary>When the token expires.</summary>
    public DateTimeOffset? ExpiresAt { get; init; }

    /// <summary>When the token starts to work.</summary>
    public DateTimeOffset? NotBefore { get; init; }

    /// <summary>Whether the token allows downloads.</summary>
    public bool? Downloadable { get; init; }

    /// <summary>Cloudflare's access rules (a JSON array).</summary>
    public JsonElement? AccessRules { get; init; }

    /// <summary>Cloudflare's flags.</summary>
    public JsonElement? Flags { get; init; }
}

/// <summary>Parameters of <see cref="StreamVideos.ListAsync"/>: comparisons are <c>eq</c>,
/// <c>gt</c>, <c>gte</c>, <c>lt</c> or <c>lte</c>.</summary>
public sealed record StreamListParams
{
    /// <summary>At most this many videos (1–1000).</summary>
    public int? Limit { get; init; }

    /// <summary>Videos created before this time.</summary>
    public DateTimeOffset? Before { get; init; }

    /// <summary>The comparison with <see cref="Before"/> (<c>lt</c> by default).</summary>
    public string? BeforeComp { get; init; }

    /// <summary>Videos created after this time.</summary>
    public DateTimeOffset? After { get; init; }

    /// <summary>The comparison with <see cref="After"/> (<c>gte</c> by default).</summary>
    public string? AfterComp { get; init; }
}

/// <summary>Parameters of <see cref="StreamWatermarks.GenerateAsync(byte[], StreamWatermarkParams?, CancellationToken)"/>.</summary>
public sealed record StreamWatermarkParams
{
    /// <summary>The profile's name.</summary>
    public string? Name { get; init; }

    /// <summary>0–1.</summary>
    public double? Opacity { get; init; }

    /// <summary>0–1.</summary>
    public double? Padding { get; init; }

    /// <summary>0–1.</summary>
    public double? Scale { get; init; }

    /// <summary><c>upperRight</c>, <c>upperLeft</c>, <c>lowerLeft</c>, <c>lowerRight</c> or <c>center</c>.</summary>
    public string? Position { get; init; }
}

/// <summary>A stream binding (kind <c>stream</c>), Cloudflare's Workers <c>env.STREAM</c> (opngw
/// ADR-0131 §7): <see cref="UploadAsync"/>, <see cref="CreateDirectUploadAsync"/>,
/// <see cref="ClipAsync"/>, <see cref="Videos"/>, <see cref="Video"/> and <see cref="Watermarks"/>.
/// opngw's control plane hosts the videos; failures throw Cloudflare's stream errors
/// (<see cref="StreamException"/>). Thread-safe.
/// <code>
/// var stream = env.Stream("STREAM");
/// var video = await stream.UploadAsync("https://example.com/talk.mp4");
/// var token = await stream.Video(video.Id).GenerateTokenAsync();
/// </code></summary>
public sealed class StreamBinding
{
    /// <summary>Cloudflare's number of a request refused before a call.</summary>
    internal const int BadRequest = 10006;

    internal static readonly JsonSerializerOptions AnswerJson = new(JsonSerializerDefaults.Web);

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal StreamBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
        Videos = new StreamVideos(this);
        Watermarks = new StreamWatermarks(this);
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>The environment's videos.</summary>
    public StreamVideos Videos { get; }

    /// <summary>The watermark profiles.</summary>
    public StreamWatermarks Watermarks { get; }

    /// <summary>One video (no call yet).</summary>
    public StreamVideoHandle Video(string id)
    {
        ArgumentNullException.ThrowIfNull(id);
        return new StreamVideoHandle(this, id);
    }

    /// <summary>Copies a video from a URL.</summary>
    public async Task<StreamVideo> UploadAsync(string url, StreamVideoParams? parameters = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(url);
        var body = Body(parameters, false, w => w.WriteString("url", url));
        return await CallAsync<StreamVideo>(HttpMethod.Post, "upload", body, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>A one-time upload URL for a client; <see cref="StreamVideoParams.MaxDurationSeconds"/>
    /// is required (else <see cref="StreamBadRequestException"/> before a call).</summary>
    public async Task<StreamDirectUpload> CreateDirectUploadAsync(StreamVideoParams parameters, CancellationToken cancellationToken = default)
    {
        if (parameters?.MaxDurationSeconds is null)
        {
            throw Refused("maxDurationSeconds is required");
        }
        return await CallAsync<StreamDirectUpload>(HttpMethod.Post, "direct_upload", Body(parameters, true, null), cancellationToken).ConfigureAwait(false);
    }

    /// <summary>A new video from part of another (opngw's addition; Cloudflare's REST API has it).</summary>
    public async Task<StreamVideo> ClipAsync(string id, double startTimeSeconds, double endTimeSeconds, StreamVideoParams? parameters = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(id);
        var body = Body(parameters, false, w =>
        {
            w.WriteString("id", id);
            w.WriteNumber("startTimeSeconds", startTimeSeconds);
            w.WriteNumber("endTimeSeconds", endTimeSeconds);
        });
        return await CallAsync<StreamVideo>(HttpMethod.Post, "clip", body, cancellationToken).ConfigureAwait(false);
    }

    internal StreamBadRequestException Refused(string message) => new("stream_bad_request", BadRequest, message, 400, Name);

    internal static string Time(DateTimeOffset t) => t.ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss.FFFFFFF'Z'", CultureInfo.InvariantCulture);

    /// <summary>The JSON body of a video's settings (direct uploads send <c>watermark: {id}</c>).</summary>
    internal static byte[] Body(StreamVideoParams? p, bool direct, Action<Utf8JsonWriter>? extra) => Transport.WriteJson(w =>
    {
        w.WriteStartObject();
        if (p is not null)
        {
            if (p.AllowedOrigins is not null)
            {
                w.WriteStartArray("allowedOrigins");
                foreach (var origin in p.AllowedOrigins)
                {
                    w.WriteStringValue(origin);
                }
                w.WriteEndArray();
            }
            if (p.Creator is not null)
            {
                w.WriteString("creator", p.Creator);
            }
            if (p.Meta is not null)
            {
                w.WriteStartObject("meta");
                foreach (var (key, value) in p.Meta)
                {
                    w.WriteString(key, value);
                }
                w.WriteEndObject();
            }
            if (p.RequireSignedURLs is { } signed)
            {
                w.WriteBoolean("requireSignedURLs", signed);
            }
            if (p.ScheduledDeletion is { } deletion)
            {
                w.WriteString("scheduledDeletion", Time(deletion));
            }
            if (p.ThumbnailTimestampPct is { } pct)
            {
                w.WriteNumber("thumbnailTimestampPct", pct);
            }
            if (p.MaxDurationSeconds is { } max)
            {
                w.WriteNumber("maxDurationSeconds", max);
            }
            if (p.Expiry is { } expiry)
            {
                w.WriteString("expiry", Time(expiry));
            }
            if (p.WatermarkId is not null)
            {
                if (direct)
                {
                    w.WriteStartObject("watermark");
                    w.WriteString("id", p.WatermarkId);
                    w.WriteEndObject();
                }
                else
                {
                    w.WriteString("watermarkId", p.WatermarkId);
                }
            }
        }
        extra?.Invoke(w);
        w.WriteEndObject();
    });

    /// <summary>A JSON call converted to <typeparamref name="T"/>.</summary>
    internal async Task<T> CallAsync<T>(HttpMethod method, string path, byte[]? json, CancellationToken cancellationToken)
    {
        var data = await SendAsync(method, path, json is null ? null : Transport.JsonContent(json), cancellationToken).ConfigureAwait(false);
        return Convert<T>(data);
    }

    internal T Convert<T>(byte[] data)
    {
        try
        {
            return JsonSerializer.Deserialize<T>(data, AnswerJson)
                ?? throw new JsonException("null");
        }
        catch (JsonException error)
        {
            throw new UnavailableException("the answer is not the expected JSON: " + error.Message, "unavailable", 200, Name);
        }
    }

    /// <summary><c>method /v1/stream/{name}/{path}</c>: the successful answer's body, else its
    /// stream error.</summary>
    internal async Task<byte[]> SendAsync(HttpMethod method, string path, HttpContent? content, CancellationToken cancellationToken)
    {
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/stream/{Uri.EscapeDataString(Name)}/{path}";
        var call = new RpcCall(method, url, Name) { Content = content };
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        var status = (int)response.StatusCode;
        var header = Transport.Header(response, "x-opngw-error");
        var data = await Transport.ReadBytesAsync(response, Name, cancellationToken).ConfigureAwait(false);
        if (status is >= 200 and < 300)
        {
            return data;
        }
        string code = "", message = "";
        var number = status;
        try
        {
            using var doc = JsonDocument.Parse(data);
            if (Json.TryGet(doc.RootElement, "error", out var error) && error.ValueKind == JsonValueKind.Object)
            {
                code = Json.Text(error, "code") ?? "";
                message = Json.Text(error, "message") ?? "";
                if (Json.TryGet(error, "status", out var n) && n.ValueKind == JsonValueKind.Number && n.TryGetInt32(out var v))
                {
                    number = v;
                }
            }
        }
        catch (JsonException)
        {
            // not the JSON envelope: the header names the code
        }
        if (code.Length == 0)
        {
            code = header ?? "";
        }
        if (message.Length == 0)
        {
            message = $"HTTP {status.ToString(CultureInfo.InvariantCulture)}";
        }
        throw StreamException.Of(code, message, number, status, Name);
    }

    /// <summary>A query string of the non-null parameters.</summary>
    internal static string Query(params (string Key, string? Value)[] parameters)
    {
        var query = new StringBuilder();
        foreach (var (key, value) in parameters)
        {
            if (value is null)
            {
                continue;
            }
            query.Append(query.Length == 0 ? '?' : '&').Append(Uri.EscapeDataString(key)).Append('=').Append(Uri.EscapeDataString(value));
        }
        return query.ToString();
    }

    /// <inheritdoc/>
    public override string ToString() => $"StreamBinding({Name})";
}

/// <summary>A stream binding's videos (<c>videos</c> in Cloudflare's binding).</summary>
public sealed class StreamVideos
{
    private readonly StreamBinding _stream;

    internal StreamVideos(StreamBinding stream) => _stream = stream;

    /// <summary>The videos (up to 1000), optionally those created before or after a time.</summary>
    public async Task<IReadOnlyList<StreamVideo>> ListAsync(StreamListParams? parameters = null, CancellationToken cancellationToken = default)
    {
        var q = parameters is null ? "" : StreamBinding.Query(
            ("limit", parameters.Limit?.ToString(CultureInfo.InvariantCulture)),
            ("before", parameters.Before is { } b ? StreamBinding.Time(b) : null),
            ("beforeComp", parameters.BeforeComp),
            ("after", parameters.After is { } a ? StreamBinding.Time(a) : null),
            ("afterComp", parameters.AfterComp));
        return await _stream.CallAsync<List<StreamVideo>>(HttpMethod.Get, "videos" + q, null, cancellationToken).ConfigureAwait(false);
    }
}

/// <summary>One video of a stream binding (<c>video(id)</c> in Cloudflare's binding).</summary>
public sealed class StreamVideoHandle
{
    private readonly StreamBinding _stream;
    private readonly string _path;

    internal StreamVideoHandle(StreamBinding stream, string id)
    {
        _stream = stream;
        Id = id;
        _path = "videos/" + Uri.EscapeDataString(id);
        Downloads = new StreamScopedDownloads(stream, _path);
        Captions = new StreamScopedCaptions(stream, _path);
    }

    /// <summary>The video's id.</summary>
    public string Id { get; }

    /// <summary>The video's downloads.</summary>
    public StreamScopedDownloads Downloads { get; }

    /// <summary>The video's captions.</summary>
    public StreamScopedCaptions Captions { get; }

    /// <summary>The video; <see cref="StreamNotFoundException"/> when there is none.</summary>
    public Task<StreamVideo> DetailsAsync(CancellationToken cancellationToken = default) =>
        _stream.CallAsync<StreamVideo>(HttpMethod.Get, _path, null, cancellationToken);

    /// <summary>Changes the video's settings.</summary>
    public Task<StreamVideo> UpdateAsync(StreamVideoParams parameters, CancellationToken cancellationToken = default) =>
        _stream.CallAsync<StreamVideo>(HttpMethod.Post, _path, StreamBinding.Body(parameters, false, null), cancellationToken);

    /// <summary>Deletes the video.</summary>
    public async Task DeleteAsync(CancellationToken cancellationToken = default) =>
        await _stream.SendAsync(HttpMethod.Delete, _path, null, cancellationToken).ConfigureAwait(false);

    /// <summary>A signed playback token; times are sent as RFC 3339.</summary>
    public async Task<string> GenerateTokenAsync(StreamTokenOptions? options = null, CancellationToken cancellationToken = default)
    {
        var body = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            if (options is not null)
            {
                if (options.SigningKeyId is not null)
                {
                    w.WriteStartObject("signingKey");
                    w.WriteString("id", options.SigningKeyId);
                    if (options.SigningKeyPem is not null)
                    {
                        w.WriteString("pem", options.SigningKeyPem);
                    }
                    w.WriteEndObject();
                }
                if (options.ExpiresAt is { } exp)
                {
                    w.WriteString("expiresAt", StreamBinding.Time(exp));
                }
                if (options.NotBefore is { } nbf)
                {
                    w.WriteString("notBefore", StreamBinding.Time(nbf));
                }
                if (options.Downloadable is { } downloadable)
                {
                    w.WriteBoolean("downloadable", downloadable);
                }
                if (options.AccessRules is { } rules)
                {
                    w.WritePropertyName("accessRules");
                    rules.WriteTo(w);
                }
                if (options.Flags is { } flags)
                {
                    w.WritePropertyName("flags");
                    flags.WriteTo(w);
                }
            }
            w.WriteEndObject();
        });
        var data = await _stream.SendAsync(HttpMethod.Post, _path + "/token", Transport.JsonContent(body), cancellationToken).ConfigureAwait(false);
        using var doc = JsonDocument.Parse(data);
        return Json.Text(doc.RootElement, "token")
            ?? throw new UnavailableException("the answer has no token", "unavailable", 200, _stream.Name);
    }

    /// <inheritdoc/>
    public override string ToString() => $"StreamVideoHandle({Id})";
}

/// <summary>A video's downloads (<c>video(id).downloads</c>); only <c>default</c>, the MP4, exists.</summary>
public sealed class StreamScopedDownloads
{
    private readonly StreamBinding _stream;
    private readonly string _path;

    internal StreamScopedDownloads(StreamBinding stream, string video)
    {
        _stream = stream;
        _path = video + "/downloads";
    }

    /// <summary>Starts a download; a type other than <c>default</c> is
    /// <see cref="StreamBadRequestException"/> before a call.</summary>
    public async Task<StreamDownloads> GenerateAsync(string downloadType = "default", CancellationToken cancellationToken = default)
    {
        Check(downloadType);
        var body = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WriteString("type", "default");
            w.WriteEndObject();
        });
        return Parse(await _stream.SendAsync(HttpMethod.Post, _path, Transport.JsonContent(body), cancellationToken).ConfigureAwait(false));
    }

    /// <summary>The video's downloads.</summary>
    public async Task<StreamDownloads> GetAsync(CancellationToken cancellationToken = default) =>
        Parse(await _stream.SendAsync(HttpMethod.Get, _path, null, cancellationToken).ConfigureAwait(false));

    /// <summary>Removes a download; a type other than <c>default</c> is
    /// <see cref="StreamBadRequestException"/> before a call.</summary>
    public async Task DeleteAsync(string downloadType = "default", CancellationToken cancellationToken = default)
    {
        Check(downloadType);
        await _stream.SendAsync(HttpMethod.Delete, _path, null, cancellationToken).ConfigureAwait(false);
    }

    private void Check(string type)
    {
        if (type != "default")
        {
            throw _stream.Refused("only the default (MP4) download exists");
        }
    }

    private StreamDownloads Parse(byte[] data)
    {
        var all = _stream.Convert<Dictionary<string, StreamDownload>>(data);
        return new StreamDownloads
        {
            DefaultDownload = all.GetValueOrDefault("default"),
            Audio = all.GetValueOrDefault("audio"),
        };
    }
}

/// <summary>A video's captions (<c>video(id).captions</c>): WebVTT per language.</summary>
public sealed class StreamScopedCaptions
{
    private readonly StreamBinding _stream;
    private readonly string _path;

    internal StreamScopedCaptions(StreamBinding stream, string video)
    {
        _stream = stream;
        _path = video + "/captions";
    }

    private string Language(string language)
    {
        ArgumentNullException.ThrowIfNull(language);
        return _path + "/" + Uri.EscapeDataString(language);
    }

    /// <summary>Uploads a WebVTT caption for a language.</summary>
    public Task<StreamCaption> UploadAsync(string language, string vtt, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(vtt);
        return UploadAsync(language, Encoding.UTF8.GetBytes(vtt), cancellationToken);
    }

    /// <summary>Uploads a WebVTT caption (its bytes) for a language.</summary>
    public async Task<StreamCaption> UploadAsync(string language, byte[] vtt, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(vtt);
        var content = new ByteArrayContent(vtt);
        content.Headers.TryAddWithoutValidation("Content-Type", "text/vtt");
        return _stream.Convert<StreamCaption>(await _stream.SendAsync(HttpMethod.Put, Language(language), content, cancellationToken).ConfigureAwait(false));
    }

    /// <summary>Generated captions need AI models opngw does not run: the control plane answers
    /// <see cref="StreamBadRequestException"/>.</summary>
    public Task<StreamCaption> GenerateAsync(string language, CancellationToken cancellationToken = default) =>
        _stream.CallAsync<StreamCaption>(HttpMethod.Post, Language(language) + "/generate", "{}"u8.ToArray(), cancellationToken);

    /// <summary>The video's captions, or the one of a language (a list of none or one).</summary>
    public async Task<IReadOnlyList<StreamCaption>> ListAsync(string? language = null, CancellationToken cancellationToken = default) =>
        await _stream.CallAsync<List<StreamCaption>>(HttpMethod.Get, _path + StreamBinding.Query(("language", language)), null, cancellationToken).ConfigureAwait(false);

    /// <summary>The caption's WebVTT text.</summary>
    public async Task<string> GetAsync(string language, CancellationToken cancellationToken = default) =>
        Encoding.UTF8.GetString(await _stream.SendAsync(HttpMethod.Get, Language(language) + "/vtt", null, cancellationToken).ConfigureAwait(false));

    /// <summary>Deletes the caption of a language.</summary>
    public async Task DeleteAsync(string language, CancellationToken cancellationToken = default) =>
        await _stream.SendAsync(HttpMethod.Delete, Language(language), null, cancellationToken).ConfigureAwait(false);
}

/// <summary>A stream binding's watermark profiles (<c>watermarks</c> in Cloudflare's binding).</summary>
public sealed class StreamWatermarks
{
    private readonly StreamBinding _stream;

    internal StreamWatermarks(StreamBinding stream) => _stream = stream;

    /// <summary>A watermark profile from an image.</summary>
    public async Task<StreamWatermark> GenerateAsync(byte[] image, StreamWatermarkParams? parameters = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(image);
        var form = new Multipart();
        form.File("file", "application/octet-stream", image);
        if (parameters is not null)
        {
            form.Field("name", parameters.Name);
            form.Field("opacity", parameters.Opacity?.ToString(CultureInfo.InvariantCulture));
            form.Field("padding", parameters.Padding?.ToString(CultureInfo.InvariantCulture));
            form.Field("scale", parameters.Scale?.ToString(CultureInfo.InvariantCulture));
            form.Field("position", parameters.Position);
        }
        return _stream.Convert<StreamWatermark>(await _stream.SendAsync(HttpMethod.Post, "watermarks", form.Content(), cancellationToken).ConfigureAwait(false));
    }

    /// <summary>A watermark profile from an image read from a stream.</summary>
    public async Task<StreamWatermark> GenerateAsync(Stream image, StreamWatermarkParams? parameters = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(image);
        var data = await ImagesBinding.ReadAsync(_stream.Name, image, cancellationToken).ConfigureAwait(false);
        return await GenerateAsync(data, parameters, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Watermarks from a URL are not supported on opngw: throws
    /// <see cref="StreamBadRequestException"/> before a call (upload the image).</summary>
    public Task<StreamWatermark> GenerateAsync(string url, StreamWatermarkParams? parameters = null, CancellationToken cancellationToken = default)
    {
        _ = url;
        _ = parameters;
        _ = cancellationToken;
        throw _stream.Refused("watermarks from a URL are not supported on opngw; upload the image");
    }

    /// <summary>Every watermark profile.</summary>
    public async Task<IReadOnlyList<StreamWatermark>> ListAsync(CancellationToken cancellationToken = default) =>
        await _stream.CallAsync<List<StreamWatermark>>(HttpMethod.Get, "watermarks", null, cancellationToken).ConfigureAwait(false);

    /// <summary>One watermark profile; <see cref="StreamNotFoundException"/> when there is none.</summary>
    public Task<StreamWatermark> GetAsync(string watermarkId, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(watermarkId);
        return _stream.CallAsync<StreamWatermark>(HttpMethod.Get, "watermarks/" + Uri.EscapeDataString(watermarkId), null, cancellationToken);
    }

    /// <summary>Deletes a watermark profile.</summary>
    public async Task DeleteAsync(string watermarkId, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(watermarkId);
        await _stream.SendAsync(HttpMethod.Delete, "watermarks/" + Uri.EscapeDataString(watermarkId), null, cancellationToken).ConfigureAwait(false);
    }
}

/// <summary>A <c>multipart/form-data</c> body (stream watermarks and media inputs).</summary>
internal sealed class Multipart
{
    private readonly string _boundary = "opngw-" + Guid.NewGuid().ToString("N");
    private readonly ArrayBufferWriter<byte> _body = new();

    /// <summary>A text field; <see langword="null"/> adds none.</summary>
    public void Field(string name, string? value)
    {
        if (value is null)
        {
            return;
        }
        Head(name, null, null);
        _body.Write(Encoding.UTF8.GetBytes(value));
        _body.Write("\r\n"u8);
    }

    /// <summary>A file part.</summary>
    public void File(string name, string contentType, byte[] data)
    {
        Head(name, name, contentType);
        _body.Write(data);
        _body.Write("\r\n"u8);
    }

    private void Head(string name, string? filename, string? contentType)
    {
        var head = new StringBuilder($"--{_boundary}\r\nContent-Disposition: form-data; name=\"{name}\"");
        if (filename is not null)
        {
            head.Append("; filename=\"").Append(filename).Append('"');
        }
        if (contentType is not null)
        {
            head.Append("\r\nContent-Type: ").Append(contentType);
        }
        head.Append("\r\n\r\n");
        _body.Write(Encoding.UTF8.GetBytes(head.ToString()));
    }

    /// <summary>The closed body with its content type.</summary>
    public ByteArrayContent Content()
    {
        _body.Write(Encoding.UTF8.GetBytes($"--{_boundary}--\r\n"));
        var content = new ByteArrayContent(_body.WrittenSpan.ToArray());
        content.Headers.TryAddWithoutValidation("Content-Type", $"multipart/form-data; boundary={_boundary}");
        return content;
    }
}
