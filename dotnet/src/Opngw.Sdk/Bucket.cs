using System.Globalization;
using System.Net;
using System.Runtime.CompilerServices;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>The HTTP headers stored with an object (R2's <c>httpMetadata</c>).</summary>
public sealed record HttpMetadata
{
    /// <summary><c>content-type</c>.</summary>
    public string? ContentType { get; init; }

    /// <summary><c>content-language</c>.</summary>
    public string? ContentLanguage { get; init; }

    /// <summary><c>content-disposition</c>.</summary>
    public string? ContentDisposition { get; init; }

    /// <summary><c>content-encoding</c>.</summary>
    public string? ContentEncoding { get; init; }

    /// <summary><c>cache-control</c>.</summary>
    public string? CacheControl { get; init; }

    /// <summary>The metadata as response headers (those that are set), e.g. to serve the object.</summary>
    public IReadOnlyDictionary<string, string> Headers()
    {
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        void Add(string name, string? value)
        {
            if (!string.IsNullOrEmpty(value))
            {
                headers[name] = value;
            }
        }
        Add("Content-Type", ContentType);
        Add("Content-Language", ContentLanguage);
        Add("Content-Disposition", ContentDisposition);
        Add("Content-Encoding", ContentEncoding);
        Add("Cache-Control", CacheControl);
        return headers;
    }
}

/// <summary>The part of an object a ranged get returned.</summary>
/// <param name="Offset">The first byte.</param>
/// <param name="Length">How many bytes.</param>
public sealed record ObjectRange(long Offset, long Length);

/// <summary>Part of an object (R2's range): <see cref="Length"/> bytes from
/// <see cref="Offset"/> (<see langword="null"/>: to the end), or the last <see cref="Suffix"/>
/// bytes.</summary>
public sealed record BucketRange
{
    /// <summary>The first byte.</summary>
    public long Offset { get; init; }

    /// <summary>How many bytes; <see langword="null"/>: to the end.</summary>
    public long? Length { get; init; }

    /// <summary>The last bytes of the object (without <see cref="Offset"/> and <see cref="Length"/>).</summary>
    public long? Suffix { get; init; }

    internal string Header()
    {
        if (Offset < 0 || Length < 0 || Suffix < 0)
        {
            throw new ArgumentException("a range has no negative numbers");
        }
        if (Suffix is { } suffix)
        {
            if (Offset != 0 || Length is not null)
            {
                throw new ArgumentException("a suffix range has no offset or length");
            }
            return "bytes=-" + suffix.ToString(CultureInfo.InvariantCulture);
        }
        if (Length is not { } length)
        {
            return "bytes=" + Offset.ToString(CultureInfo.InvariantCulture) + "-";
        }
        if (length == 0)
        {
            throw new ArgumentException("a range has at least one byte");
        }
        return $"bytes={Offset.ToString(CultureInfo.InvariantCulture)}-{(Offset + length - 1).ToString(CultureInfo.InvariantCulture)}";
    }
}

/// <summary>Options of <see cref="Bucket.GetAsync"/>: a range, R2's <c>onlyIf</c> conditions and a version.</summary>
public sealed record BucketGetOptions
{
    /// <summary>Only this part of the object.</summary>
    public BucketRange? Range { get; init; }

    /// <summary>The object's entity tag must be this one (<c>if-match</c>; quotes optional, <c>*</c>: any).</summary>
    public string? IfMatch { get; init; }

    /// <summary>The object's entity tag must not be this one (<c>if-none-match</c>).</summary>
    public string? IfNoneMatch { get; init; }

    /// <summary>The object was uploaded at or before this time, to the second (<c>if-unmodified-since</c>).</summary>
    public DateTimeOffset? UploadedBefore { get; init; }

    /// <summary>The object was uploaded after this time, to the second (<c>if-modified-since</c>).</summary>
    public DateTimeOffset? UploadedAfter { get; init; }

    /// <summary>Reads this version instead of the current one (opngw ADR-0107).</summary>
    public string? VersionId { get; init; }
}

/// <summary>Options of <see cref="Bucket.HeadAsync"/>.</summary>
public sealed record BucketHeadOptions
{
    /// <summary>Reads this version's metadata instead of the current one's (opngw ADR-0107).</summary>
    public string? VersionId { get; init; }
}

/// <summary>Options of <see cref="Bucket.PutAsync(string, Stream?, BucketPutOptions?, CancellationToken)"/>.</summary>
public sealed record BucketPutOptions
{
    /// <summary>The HTTP headers stored with the object.</summary>
    public HttpMetadata? HttpMetadata { get; init; }

    /// <summary>Custom metadata (at most 2 KiB of names and values): names are HTTP tokens and are
    /// stored in lower case, values printable ASCII without surrounding spaces.</summary>
    public IReadOnlyDictionary<string, string>? CustomMetadata { get; init; }

    /// <summary>The stream's length when known (sent in one request with
    /// <c>content-length</c>). Without it a seekable stream sends what is left of it; any other
    /// stream goes chunked and the proxy stores a long body in parts of 8 MiB (a multipart
    /// upload). At most 5 GiB.</summary>
    public long? Size { get; init; }

    /// <summary>The current entity tag is this one (<c>*</c>: an object exists).</summary>
    public string? IfMatch { get; init; }

    /// <summary>The current entity tag is not this one (<c>*</c>: no object exists).</summary>
    public string? IfNoneMatch { get; init; }

    /// <summary>The current object was uploaded at or before this time, to the second.</summary>
    public DateTimeOffset? UploadedBefore { get; init; }

    /// <summary>The current object was uploaded after this time, to the second.</summary>
    public DateTimeOffset? UploadedAfter { get; init; }
}

/// <summary>Options of <see cref="Bucket.ListAsync"/> and <see cref="Bucket.ListAllAsync"/>.</summary>
public sealed record BucketListOptions
{
    /// <summary>Only keys starting with this.</summary>
    public string? Prefix { get; init; }

    /// <summary>Groups keys up to this (<c>/</c> for folders) into <see cref="BucketListing.DelimitedPrefixes"/>.</summary>
    public string? Delimiter { get; init; }

    /// <summary>Continues an earlier page.</summary>
    public string? Cursor { get; init; }

    /// <summary>The page size, 1 to 1000 (default 1000).</summary>
    public int? Limit { get; init; }
}

/// <summary>Options of <see cref="Bucket.ListVersionsAsync"/>.</summary>
public sealed record BucketListVersionsOptions
{
    /// <summary>Only keys starting with this.</summary>
    public string? Prefix { get; init; }

    /// <summary>Continues an earlier page.</summary>
    public string? Cursor { get; init; }

    /// <summary>How many keys, 1 to 1000 (default 1000): a page ends after a key's last version.</summary>
    public int? Limit { get; init; }
}

/// <summary>An object's metadata (R2's <c>R2Object</c>).</summary>
public class BucketObject
{
    /// <summary>The key.</summary>
    public required string Key { get; init; }

    /// <summary>The object's size (the whole object's, also for a ranged get).</summary>
    public long Size { get; init; }

    /// <summary>The entity tag without quotes.</summary>
    public required string Etag { get; init; }

    /// <summary>The entity tag in quotes, as in the <c>etag</c> header.</summary>
    public string HttpEtag => "\"" + Etag + "\"";

    /// <summary>When it was uploaded.</summary>
    public DateTimeOffset? Uploaded { get; init; }

    /// <summary>The HTTP headers stored with it.</summary>
    public HttpMetadata HttpMetadata { get; init; } = new();

    /// <summary>Its custom metadata, names in lower case (not filled in by a listing).</summary>
    public IReadOnlyDictionary<string, string> CustomMetadata { get; init; } = new Dictionary<string, string>();

    /// <summary>The part a ranged get returned; <see langword="null"/> for the whole object.</summary>
    public ObjectRange? Range { get; init; }

    /// <summary>The object's version (opngw ADR-0107) from get, head and put once the bucket has
    /// had versioning; <see langword="null"/> otherwise.</summary>
    public string? VersionId { get; init; }

    /// <inheritdoc/>
    public override string ToString() => $"BucketObject({Key}, {Size.ToString(CultureInfo.InvariantCulture)} bytes, {HttpEtag})";
}

/// <summary>An object with its streamed body (R2's <c>R2ObjectBody</c>); dispose it.</summary>
public sealed class BucketObjectBody : BucketObject, IDisposable, IAsyncDisposable
{
    private HttpResponseMessage? _response;

    internal BucketObjectBody(HttpResponseMessage response, Stream body)
    {
        _response = response;
        Body = body;
    }

    /// <summary>The body, read as it arrives.</summary>
    public Stream Body { get; }

    /// <summary>The whole (rest of the) body.</summary>
    public async Task<byte[]> ReadAllBytesAsync(CancellationToken cancellationToken = default)
    {
        using var buffer = Size > 0 && Size < int.MaxValue ? new MemoryStream((int)Math.Min(Size, 1 << 24)) : new MemoryStream();
        await Body.CopyToAsync(buffer, cancellationToken).ConfigureAwait(false);
        return buffer.ToArray();
    }

    /// <summary>The body as UTF-8 text.</summary>
    public async Task<string> ReadTextAsync(CancellationToken cancellationToken = default) =>
        Encoding.UTF8.GetString(await ReadAllBytesAsync(cancellationToken).ConfigureAwait(false));

    /// <summary>The body as JSON mapped to <typeparamref name="T"/> by <see cref="JsonSerializer"/>.</summary>
    public async Task<T?> ReadJsonAsync<T>(JsonSerializerOptions? options = null, CancellationToken cancellationToken = default) =>
        await JsonSerializer.DeserializeAsync<T>(Body, options, cancellationToken).ConfigureAwait(false);

    /// <summary>Closes the body and its connection.</summary>
    public void Dispose()
    {
        Body.Dispose();
        Interlocked.Exchange(ref _response, null)?.Dispose();
    }

    /// <summary>Closes the body and its connection.</summary>
    public async ValueTask DisposeAsync()
    {
        await Body.DisposeAsync().ConfigureAwait(false);
        Interlocked.Exchange(ref _response, null)?.Dispose();
    }
}

/// <summary>One version of an object in <see cref="Bucket.ListVersionsAsync"/>, or a delete marker.</summary>
public sealed record BucketObjectVersion
{
    /// <summary>The key.</summary>
    public required string Key { get; init; }

    /// <summary>The version's id (<c>null</c> as text in a bucket without versioning).</summary>
    public required string VersionId { get; init; }

    /// <summary>The current version of its key.</summary>
    public bool Latest { get; init; }

    /// <summary>A delete of a versioned bucket: no size, no entity tag.</summary>
    public bool DeleteMarker { get; init; }

    /// <summary>The version's size.</summary>
    public long Size { get; init; }

    /// <summary>The entity tag without quotes; <see langword="null"/> for a delete marker.</summary>
    public string? Etag { get; init; }

    /// <summary>When it was uploaded.</summary>
    public DateTimeOffset? Uploaded { get; init; }
}

/// <summary>One page of <see cref="Bucket.ListVersionsAsync"/>: by key, newest first within a key.</summary>
public sealed record BucketVersionListing
{
    /// <summary>The versions and delete markers.</summary>
    public required IReadOnlyList<BucketObjectVersion> Versions { get; init; }

    /// <summary>Whether more pages follow.</summary>
    public bool Truncated { get; init; }

    /// <summary>Continues the listing while <see cref="Truncated"/>.</summary>
    public string? Cursor { get; init; }
}

/// <summary>One page of a bucket's objects.</summary>
public sealed record BucketListing
{
    /// <summary>The objects (metadata from the listing: no HTTP or custom metadata).</summary>
    public required IReadOnlyList<BucketObject> Objects { get; init; }

    /// <summary>The common prefixes up to the delimiter ("folders").</summary>
    public required IReadOnlyList<string> DelimitedPrefixes { get; init; }

    /// <summary>Whether more pages follow.</summary>
    public bool Truncated { get; init; }

    /// <summary>Continues the listing while <see cref="Truncated"/>.</summary>
    public string? Cursor { get; init; }
}

/// <summary>A bucket binding (kind <c>bucket</c>), shaped like Cloudflare R2 (opngw ADR-0083 and
/// its addendum). Thread-safe.
/// <code>
/// var files = env.Bucket("files");
/// await files.PutAsync("receipts/1.pdf", stream, new BucketPutOptions { HttpMetadata = new() { ContentType = "application/pdf" } });
/// await using var obj = await files.GetAsync("receipts/1.pdf", new BucketGetOptions { Range = new() { Length = 1024 } });
/// await obj.Body.CopyToAsync(output);
/// </code></summary>
public sealed partial class Bucket
{
    /// <summary>A key's maximum length in UTF-8 bytes.</summary>
    public const int MaxKeyBytes = 1024;

    /// <summary>The custom metadata's maximum size (names and values).</summary>
    public const int MaxCustomMetadataBytes = 2048;

    /// <summary>An object's maximum size (5 GiB).</summary>
    public const long MaxObjectBytes = 5L << 30;

    private const string MetaPrefix = "x-opngw-meta-";
    private const string VersionHeader = "x-opngw-version-id";

    private static readonly UTF8Encoding StrictUtf8 = new(false, throwOnInvalidBytes: true);

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal Bucket(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    [GeneratedRegex(@"^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$")]
    private static partial Regex Token();

    [GeneratedRegex(@"^bytes (\d+)-(\d+)/(\d+|\*)$")]
    private static partial Regex ContentRange();

    /// <summary>Percent-encodes a key per segment: every byte but RFC 3986's unreserved ones;
    /// <c>/</c> stays.</summary>
    internal static string EncodeKey(string key) => string.Join('/', key.Split('/').Select(Uri.EscapeDataString));

    private void CheckKey(string key)
    {
        ArgumentNullException.ThrowIfNull(key);
        int size;
        try
        {
            size = StrictUtf8.GetByteCount(key);
        }
        catch (EncoderFallbackException)
        {
            throw ErrorMap.Invalid(Name, "an object key is valid UTF-8");
        }
        if (size is 0 or > MaxKeyBytes)
        {
            throw ErrorMap.Invalid(Name, $"an object key has 1 to {MaxKeyBytes} bytes");
        }
    }

    private string BaseUrl() => $"{_env.BaseUrl(Name, _config.Url)}/v1/buckets/{Uri.EscapeDataString(Name)}";

    private async Task<HttpResponseMessage> ObjectAsync(HttpMethod method, string key, string? versionId, Action<RpcCall>? setup, HttpContent? content, bool expectContinue, CancellationToken cancellationToken)
    {
        CheckKey(key);
        var url = $"{BaseUrl()}/objects/{EncodeKey(key)}";
        if (versionId is not null)
        {
            if (versionId.Length == 0)
            {
                throw ErrorMap.Invalid(Name, "a version id is not empty");
            }
            url += "?version_id=" + Uri.EscapeDataString(versionId);
        }
        // Only GET and HEAD look for an existing object: a 404 on PUT or DELETE is the binding.
        var call = new RpcCall(method, url, Name)
        {
            Content = content,
            Object = method == HttpMethod.Get || method == HttpMethod.Head,
            ExpectContinue = expectContinue,
        };
        setup?.Invoke(call);
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if (response.StatusCode is not (HttpStatusCode.OK or HttpStatusCode.NoContent or HttpStatusCode.PartialContent))
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        return response;
    }

    private static string QuoteEtag(string etag) =>
        etag == "*" || etag.StartsWith('"') || etag.StartsWith("W/\"", StringComparison.Ordinal) ? etag : "\"" + etag + "\"";

    private static string HttpDate(DateTimeOffset value) => value.ToUniversalTime().ToString("r", CultureInfo.InvariantCulture);

    private static void Conditions(RpcCall call, string? ifMatch, string? ifNoneMatch, DateTimeOffset? before, DateTimeOffset? after)
    {
        if (!string.IsNullOrEmpty(ifMatch))
        {
            call.Headers.Add(new("If-Match", QuoteEtag(ifMatch)));
        }
        if (!string.IsNullOrEmpty(ifNoneMatch))
        {
            call.Headers.Add(new("If-None-Match", QuoteEtag(ifNoneMatch)));
        }
        if (before is { } b)
        {
            call.Headers.Add(new("If-Unmodified-Since", HttpDate(b)));
        }
        if (after is { } a)
        {
            call.Headers.Add(new("If-Modified-Since", HttpDate(a)));
        }
    }

    /// <summary>A header as it came (not re-formatted), several values joined with <c>, </c>.</summary>
    private static string? RawHeader(HttpResponseMessage response, string name)
    {
        if (response.Headers.NonValidated.TryGetValues(name, out var values)
            || response.Content.Headers.NonValidated.TryGetValues(name, out values))
        {
            return values.ToString();
        }
        return null;
    }

    private static DateTimeOffset? ParseTime(string? text) =>
        !string.IsNullOrEmpty(text) && DateTimeOffset.TryParse(text, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal, out var at) ? at : null;

    private static DateTimeOffset? ParseIso(JsonElement value) =>
        value.ValueKind == JsonValueKind.String && value.GetString() is { Length: > 0 } text
            && DateTimeOffset.TryParse(text, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal, out var at) ? at : null;

    private static string TrimEtag(string? etag)
    {
        etag ??= "";
        if (etag.StartsWith("W/", StringComparison.Ordinal))
        {
            etag = etag[2..];
        }
        return etag.Trim('"');
    }

    private static (string Key, long Size, string Etag, DateTimeOffset? Uploaded, HttpMetadata Meta, Dictionary<string, string> Custom, ObjectRange? Range, string? Version) FromHeaders(string key, HttpResponseMessage response)
    {
        var size = 0L;
        if (RawHeader(response, "content-length") is { } length)
        {
            _ = long.TryParse(length, NumberStyles.None, CultureInfo.InvariantCulture, out size);
        }
        var custom = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var (name, values) in response.Headers.NonValidated)
        {
            if (name.StartsWith(MetaPrefix, StringComparison.OrdinalIgnoreCase))
            {
                custom[name[MetaPrefix.Length..].ToLowerInvariant()] = values.ToString();
            }
        }
        ObjectRange? range = null;
        var match = ContentRange().Match(RawHeader(response, "content-range") ?? "");
        if (match.Success
            && long.TryParse(match.Groups[1].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var first)
            && long.TryParse(match.Groups[2].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var last))
        {
            range = new ObjectRange(first, last - first + 1);
            if (match.Groups[3].Value != "*" && long.TryParse(match.Groups[3].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var total))
            {
                size = total;
            }
        }
        var meta = new HttpMetadata
        {
            ContentType = RawHeader(response, "content-type"),
            ContentLanguage = RawHeader(response, "content-language"),
            ContentDisposition = RawHeader(response, "content-disposition"),
            ContentEncoding = RawHeader(response, "content-encoding"),
            CacheControl = RawHeader(response, "cache-control"),
        };
        return (key, size, TrimEtag(RawHeader(response, "etag")), ParseTime(RawHeader(response, "last-modified")), meta, custom, range,
            RawHeader(response, VersionHeader) is { Length: > 0 } version ? version : null);
    }

    /// <summary>The object with a streamed body; dispose it when done.
    /// <see cref="BucketGetOptions.VersionId"/> reads that version instead of the current one.
    /// Throws <see cref="ObjectNotFoundException"/> for a missing object,
    /// <see cref="RangeNotSatisfiableException"/> (with the object's size) for a range outside it,
    /// <see cref="PreconditionFailedException"/> when <see cref="BucketGetOptions.IfMatch"/> or
    /// <see cref="BucketGetOptions.UploadedBefore"/> does not hold and
    /// <see cref="NotModifiedException"/> when <see cref="BucketGetOptions.IfNoneMatch"/> or
    /// <see cref="BucketGetOptions.UploadedAfter"/> does not (to the second; an entity tag
    /// condition wins over the date of its side, RFC 9110).</summary>
    public async Task<BucketObjectBody> GetAsync(string key, BucketGetOptions? options = null, CancellationToken cancellationToken = default)
    {
        string? range = null;
        if (options?.Range is { } r)
        {
            try
            {
                range = r.Header();
            }
            catch (ArgumentException error)
            {
                throw ErrorMap.Invalid(Name, error.Message);
            }
        }
        var response = await ObjectAsync(HttpMethod.Get, key, options?.VersionId, call =>
        {
            call.Headers.Add(new("Accept-Encoding", "identity"));
            if (range is not null)
            {
                call.Headers.Add(new("Range", range));
            }
            Conditions(call, options?.IfMatch, options?.IfNoneMatch, options?.UploadedBefore, options?.UploadedAfter);
        }, null, false, cancellationToken).ConfigureAwait(false);
        try
        {
            var body = await response.Content.ReadAsStreamAsync(cancellationToken).ConfigureAwait(false);
            var o = FromHeaders(key, response);
            return new BucketObjectBody(response, body)
            {
                Key = o.Key,
                Size = o.Size,
                Etag = o.Etag,
                Uploaded = o.Uploaded,
                HttpMetadata = o.Meta,
                CustomMetadata = o.Custom,
                Range = o.Range,
                VersionId = o.Version,
            };
        }
        catch
        {
            response.Dispose();
            throw;
        }
    }

    /// <summary>The object's metadata; <see cref="ObjectNotFoundException"/> for a missing object,
    /// a missing version or a delete marker.</summary>
    public async Task<BucketObject> HeadAsync(string key, BucketHeadOptions? options = null, CancellationToken cancellationToken = default)
    {
        using var response = await ObjectAsync(HttpMethod.Head, key, options?.VersionId, null, null, false, cancellationToken).ConfigureAwait(false);
        var o = FromHeaders(key, response);
        return new BucketObject
        {
            Key = o.Key,
            Size = o.Size,
            Etag = o.Etag,
            Uploaded = o.Uploaded,
            HttpMetadata = o.Meta,
            CustomMetadata = o.Custom,
            Range = o.Range,
            VersionId = o.Version,
        };
    }

    /// <summary>Stores text (UTF-8) as an object; see
    /// <see cref="PutAsync(string, Stream?, BucketPutOptions?, CancellationToken)"/>.</summary>
    public Task<BucketObject> PutAsync(string key, string body, BucketPutOptions? options = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(body);
        return PutAsync(key, Encoding.UTF8.GetBytes(body), options, cancellationToken);
    }

    /// <summary>Stores bytes as an object; see
    /// <see cref="PutAsync(string, Stream?, BucketPutOptions?, CancellationToken)"/>.</summary>
    public Task<BucketObject> PutAsync(string key, ReadOnlyMemory<byte> body, BucketPutOptions? options = null, CancellationToken cancellationToken = default) =>
        PutContentAsync(key, new ReadOnlyMemoryContent(body), body.Length, options, cancellationToken);

    /// <summary>Stores an object (at most 5 GiB), streaming <paramref name="body"/> as it is read
    /// (<see langword="null"/> stores an empty object; the stream stays open). With
    /// <see cref="BucketPutOptions.Size"/>, or a seekable stream, it goes in one request;
    /// otherwise chunked, and the proxy stores a long body in parts of 8 MiB.
    /// <para>Conditions on the object the upload replaces (R2's <c>onlyIf</c>):
    /// <see cref="BucketPutOptions.IfMatch"/> (<c>*</c>: an object exists),
    /// <see cref="BucketPutOptions.IfNoneMatch"/> (<c>*</c>: none exists),
    /// <see cref="BucketPutOptions.UploadedBefore"/>, <see cref="BucketPutOptions.UploadedAfter"/>
    /// (an object must exist). When one does not hold, nothing is stored and
    /// <see cref="PreconditionFailedException"/> is thrown, also when the object changes
    /// meanwhile; the body is sent only after the proxy's <c>100 Continue</c>.</para></summary>
    public Task<BucketObject> PutAsync(string key, Stream? body, BucketPutOptions? options = null, CancellationToken cancellationToken = default)
    {
        if (options?.Size is < 0)
        {
            throw ErrorMap.Invalid(Name, "Size must not be negative");
        }
        if (body is null)
        {
            return PutContentAsync(key, new ByteArrayContent([]), 0, options, cancellationToken);
        }
        long? size = options?.Size;
        if (size is null && body.CanSeek)
        {
            size = Math.Max(0, body.Length - body.Position);
        }
        return PutContentAsync(key, new StreamBody(body, size), size, options, cancellationToken);
    }

    private async Task<BucketObject> PutContentAsync(string key, HttpContent content, long? size, BucketPutOptions? options, CancellationToken cancellationToken)
    {
        using (content)
        {
            CheckKey(key);
            if (size > MaxObjectBytes)
            {
                throw ErrorMap.TooLarge(Name, "an object has at most 5 GiB");
            }
            var meta = options?.HttpMetadata ?? new HttpMetadata();
            var custom = new Dictionary<string, string>(StringComparer.Ordinal);
            var customHeaders = new List<KeyValuePair<string, string>>();
            var total = 0;
            foreach (var (name, value) in options?.CustomMetadata ?? new Dictionary<string, string>())
            {
                if (name is null || !Token().IsMatch(name))
                {
                    throw ErrorMap.Invalid(Name, $"metadata name '{name}' is not an HTTP token");
                }
                if (value is null || value.Any(c => c is < ' ' or > '~') || value != value.Trim(' ', '\t'))
                {
                    throw ErrorMap.Invalid(Name, $"metadata value of '{name}' is printable ASCII without surrounding spaces");
                }
                var lower = name.ToLowerInvariant();
                customHeaders.Add(new(MetaPrefix + lower, value));
                custom[lower] = value;
                total += name.Length + value.Length;
            }
            if (total > MaxCustomMetadataBytes)
            {
                throw ErrorMap.TooLarge(Name, "custom metadata has at most 2 KiB of names and values");
            }
            void ContentHeader(string name, string? value)
            {
                if (!string.IsNullOrEmpty(value))
                {
                    content.Headers.Remove(name);
                    content.Headers.TryAddWithoutValidation(name, value);
                }
            }
            ContentHeader("Content-Type", meta.ContentType);
            ContentHeader("Content-Language", meta.ContentLanguage);
            ContentHeader("Content-Disposition", meta.ContentDisposition);
            ContentHeader("Content-Encoding", meta.ContentEncoding);
            var conditional = !string.IsNullOrEmpty(options?.IfMatch) || !string.IsNullOrEmpty(options?.IfNoneMatch)
                || options?.UploadedBefore is not null || options?.UploadedAfter is not null;
            using var response = await ObjectAsync(HttpMethod.Put, key, null, call =>
            {
                if (!string.IsNullOrEmpty(meta.CacheControl))
                {
                    call.Headers.Add(new("Cache-Control", meta.CacheControl));
                }
                call.Headers.AddRange(customHeaders);
                Conditions(call, options?.IfMatch, options?.IfNoneMatch, options?.UploadedBefore, options?.UploadedAfter);
            }, content, conditional && size != 0, cancellationToken).ConfigureAwait(false);
            var versionHeader = RawHeader(response, VersionHeader);
            using var doc = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
            var stored = doc.RootElement;
            var version = Json.TryGet(stored, "version_id", out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : versionHeader;
            return new BucketObject
            {
                Key = Json.Text(stored, "key") ?? key,
                Size = Json.TryGet(stored, "size", out var s) && Json.TryGetInt64(s, out var n) ? n : 0,
                Etag = TrimEtag(Json.Text(stored, "etag")),
                Uploaded = DateTimeOffset.UtcNow,
                HttpMetadata = meta,
                CustomMetadata = custom,
                VersionId = string.IsNullOrEmpty(version) ? null : version,
            };
        }
    }

    /// <summary>Deletes an object; a missing object is not an error.</summary>
    public Task DeleteAsync(string key, CancellationToken cancellationToken = default) => DeleteAsync([key], cancellationToken);

    /// <summary>Deletes objects one after the other; missing objects are not an error. Every key
    /// is checked before the first call.</summary>
    public async Task DeleteAsync(IEnumerable<string> keys, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(keys);
        var list = keys.ToList();
        foreach (var key in list)
        {
            CheckKey(key);
        }
        foreach (var key in list)
        {
            using var response = await ObjectAsync(HttpMethod.Delete, key, null, null, null, false, cancellationToken).ConfigureAwait(false);
        }
    }

    /// <summary>Removes one version of an object for good (opngw ADR-0107); the newest remaining
    /// version becomes current. A missing version is not an error.</summary>
    public async Task DeleteVersionAsync(string key, string versionId, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrEmpty(versionId))
        {
            throw ErrorMap.Invalid(Name, "a version id is needed; DeleteAsync removes the current object");
        }
        using var response = await ObjectAsync(HttpMethod.Delete, key, versionId, null, null, false, cancellationToken).ConfigureAwait(false);
    }

    private static string Query(params (string Name, string? Value)[] parts)
    {
        var query = string.Join('&', parts.Where(p => !string.IsNullOrEmpty(p.Value)).Select(p => p.Name + "=" + Uri.EscapeDataString(p.Value!)));
        return query.Length > 0 ? "?" + query : "";
    }

    private async Task<JsonDocument> GetJsonAsync(string url, CancellationToken cancellationToken)
    {
        var call = new RpcCall(HttpMethod.Get, url, Name);
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if (response.StatusCode != HttpStatusCode.OK)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        return await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
    }

    private string? Limit(int? limit)
    {
        if (limit is { } n)
        {
            if (n is < 1 or > 1000)
            {
                throw ErrorMap.Invalid(Name, "Limit must be between 1 and 1000");
            }
            return n.ToString(CultureInfo.InvariantCulture);
        }
        return null;
    }

    /// <summary>One page of objects (<see cref="BucketListOptions.Limit"/> 1–1000, default 1000);
    /// continue with <see cref="BucketListing.Cursor"/>.</summary>
    public async Task<BucketListing> ListAsync(BucketListOptions? options = null, CancellationToken cancellationToken = default)
    {
        var url = BaseUrl() + "/objects" + Query(("prefix", options?.Prefix), ("delimiter", options?.Delimiter), ("cursor", options?.Cursor), ("limit", Limit(options?.Limit)));
        using var doc = await GetJsonAsync(url, cancellationToken).ConfigureAwait(false);
        var page = doc.RootElement;
        var objects = new List<BucketObject>();
        if (Json.TryGet(page, "objects", out var found) && found.ValueKind == JsonValueKind.Array)
        {
            foreach (var o in found.EnumerateArray())
            {
                objects.Add(new BucketObject
                {
                    Key = Json.TryGet(o, "key", out var k) && k.ValueKind == JsonValueKind.String ? k.GetString()! : "",
                    Size = Json.TryGet(o, "size", out var s) && Json.TryGetInt64(s, out var n) ? n : 0,
                    Etag = TrimEtag(Json.Text(o, "etag")),
                    Uploaded = Json.TryGet(o, "uploaded", out var u) ? ParseIso(u) : null,
                });
            }
        }
        var prefixes = new List<string>();
        if (Json.TryGet(page, "prefixes", out var p) && p.ValueKind == JsonValueKind.Array)
        {
            prefixes.AddRange(p.EnumerateArray().Where(e => e.ValueKind == JsonValueKind.String).Select(e => e.GetString()!));
        }
        return new BucketListing
        {
            Objects = objects,
            DelimitedPrefixes = prefixes,
            Truncated = Json.TryGet(page, "truncated", out var t) && t.ValueKind == JsonValueKind.True,
            Cursor = Json.Text(page, "cursor"),
        };
    }

    /// <summary>Every object, page by page (<see cref="BucketListOptions.Limit"/> per page),
    /// starting at <see cref="BucketListOptions.Cursor"/>.</summary>
    public async IAsyncEnumerable<BucketObject> ListAllAsync(BucketListOptions? options = null, [EnumeratorCancellation] CancellationToken cancellationToken = default)
    {
        options ??= new BucketListOptions();
        while (true)
        {
            var page = await ListAsync(options, cancellationToken).ConfigureAwait(false);
            foreach (var o in page.Objects)
            {
                yield return o;
            }
            if (!page.Truncated || string.IsNullOrEmpty(page.Cursor))
            {
                yield break;
            }
            options = options with { Cursor = page.Cursor };
        }
    }

    /// <summary>One page of every version and delete marker (opngw ADR-0107).
    /// <see cref="BucketListVersionsOptions.Limit"/> (1–1000, default 1000) counts keys: a page
    /// ends after a key's last version. A bucket without versioning lists its objects with the
    /// version <c>"null"</c>.</summary>
    public async Task<BucketVersionListing> ListVersionsAsync(BucketListVersionsOptions? options = null, CancellationToken cancellationToken = default)
    {
        var url = BaseUrl() + "/versions" + Query(("prefix", options?.Prefix), ("cursor", options?.Cursor), ("limit", Limit(options?.Limit)));
        using var doc = await GetJsonAsync(url, cancellationToken).ConfigureAwait(false);
        var page = doc.RootElement;
        var versions = new List<BucketObjectVersion>();
        if (Json.TryGet(page, "versions", out var found) && found.ValueKind == JsonValueKind.Array)
        {
            foreach (var v in found.EnumerateArray())
            {
                versions.Add(new BucketObjectVersion
                {
                    Key = Json.TryGet(v, "key", out var k) && k.ValueKind == JsonValueKind.String ? k.GetString()! : "",
                    VersionId = Json.TryGet(v, "version_id", out var id) && id.ValueKind == JsonValueKind.String ? id.GetString()! : "",
                    Latest = Json.TryGet(v, "latest", out var l) && l.ValueKind == JsonValueKind.True,
                    DeleteMarker = Json.TryGet(v, "delete_marker", out var d) && d.ValueKind == JsonValueKind.True,
                    Size = Json.TryGet(v, "size", out var s) && Json.TryGetInt64(s, out var n) ? n : 0,
                    Etag = Json.TryGet(v, "etag", out var e) && e.ValueKind == JsonValueKind.String ? TrimEtag(e.GetString()) : null,
                    Uploaded = Json.TryGet(v, "uploaded", out var u) ? ParseIso(u) : null,
                });
            }
        }
        return new BucketVersionListing
        {
            Versions = versions,
            Truncated = Json.TryGet(page, "truncated", out var t) && t.ValueKind == JsonValueKind.True,
            Cursor = Json.Text(page, "cursor"),
        };
    }

    /// <inheritdoc/>
    public override string ToString() => $"Bucket({Name})";

    /// <summary>A caller's stream as a request body: copied as it is read, never disposed (the
    /// stream stays the caller's), with a length when it is known (otherwise chunked).</summary>
    private sealed class StreamBody(Stream stream, long? length) : HttpContent
    {
        protected override Task SerializeToStreamAsync(Stream target, TransportContext? context) =>
            SerializeToStreamAsync(target, context, CancellationToken.None);

        protected override async Task SerializeToStreamAsync(Stream target, TransportContext? context, CancellationToken cancellationToken)
        {
            if (length is not { } left)
            {
                await stream.CopyToAsync(target, cancellationToken).ConfigureAwait(false);
                return;
            }
            var buffer = new byte[(int)Math.Clamp(left, 1, 81920)];
            while (left > 0)
            {
                var n = await stream.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, left)), cancellationToken).ConfigureAwait(false);
                if (n == 0)
                {
                    throw new IOException("the body ended before its size");
                }
                await target.WriteAsync(buffer.AsMemory(0, n), cancellationToken).ConfigureAwait(false);
                left -= n;
            }
        }

        protected override bool TryComputeLength(out long result)
        {
            result = length ?? 0;
            return length is not null;
        }
    }
}
