using System.Globalization;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>A stored value with its metadata (Workers KV's <c>getWithMetadata</c>). The value
/// reads as bytes (<see cref="Value"/>), text, JSON or a stream, Workers KV's four types.</summary>
public sealed record KvValue
{
    /// <summary>The value's bytes.</summary>
    public required byte[] Value { get; init; }

    /// <summary>The JSON stored with the value; <see langword="null"/> without.</summary>
    public JsonElement? Metadata { get; init; }

    /// <summary>When the key expires; <see langword="null"/> without.</summary>
    public DateTimeOffset? Expiration { get; init; }

    /// <summary>The value as UTF-8 text (Workers KV's <c>"text"</c>).</summary>
    public string Text() => Encoding.UTF8.GetString(Value);

    /// <summary>The value as JSON mapped to <typeparamref name="T"/> by
    /// <see cref="JsonSerializer"/> (Workers KV's <c>"json"</c>).</summary>
    public T? Json<T>(JsonSerializerOptions? options = null) => JsonSerializer.Deserialize<T>(Value, options);

    /// <summary>The value as a read-only stream (Workers KV's <c>"stream"</c>).</summary>
    public Stream OpenRead() => new MemoryStream(Value, writable: false);
}

/// <summary>Options of <see cref="Kv.GetAsync"/>.</summary>
public sealed record KvGetOptions
{
    /// <summary>At least 30 s: the runner's proxy may serve the value (or its absence) from its
    /// cache that long (Workers KV's <c>cacheTtl</c>). Without it reads are strongly consistent.</summary>
    public TimeSpan? CacheTtl { get; init; }
}

/// <summary>Options of <see cref="Kv.PutAsync(string, ReadOnlyMemory{byte}, KvPutOptions?, CancellationToken)"/>.</summary>
public sealed record KvPutOptions
{
    /// <summary>When the key expires, at least 60 s ahead (whole seconds).</summary>
    public DateTimeOffset? Expiration { get; init; }

    /// <summary>How long the key lives from now, at least 60 s (whole seconds).</summary>
    public TimeSpan? ExpirationTtl { get; init; }

    /// <summary>Any value <see cref="JsonSerializer"/> writes, stored with the key (at most 1024
    /// bytes as JSON); <see langword="null"/> stores none. A <see cref="JsonElement"/> is stored
    /// as it is (JSON <c>null</c> included).</summary>
    public object? Metadata { get; init; }
}

/// <summary>Options of <see cref="Kv.ListAsync"/>.</summary>
public sealed record KvListOptions
{
    /// <summary>Only keys starting with this.</summary>
    public string? Prefix { get; init; }

    /// <summary>Continues an earlier page (<see cref="KvList.Cursor"/>).</summary>
    public string? Cursor { get; init; }

    /// <summary>The page size, 1 to 1000 (default 1000).</summary>
    public int? Limit { get; init; }
}

/// <summary>One key of a list.</summary>
public sealed record KvKey
{
    /// <summary>The key.</summary>
    public required string Name { get; init; }

    /// <summary>When the key expires; <see langword="null"/> without.</summary>
    public DateTimeOffset? Expiration { get; init; }

    /// <summary>The key's metadata; <see langword="null"/> without.</summary>
    public JsonElement? Metadata { get; init; }
}

/// <summary>A page of keys in the order of their UTF-8 bytes; <see cref="Cursor"/> continues it
/// while not <see cref="ListComplete"/>.</summary>
public sealed record KvList
{
    /// <summary>The keys of this page.</summary>
    public required IReadOnlyList<KvKey> Keys { get; init; }

    /// <summary>Whether this is the last page.</summary>
    public bool ListComplete { get; init; }

    /// <summary>Continues the list; <see langword="null"/> when it is complete.</summary>
    public string? Cursor { get; init; }
}

/// <summary>A KV namespace binding (kind <c>kv</c>), like Workers KV (opngw ADR-0090): values by
/// key with metadata and an expiration, listed in the order of their bytes. Reads are strongly
/// consistent on opngw; <see cref="KvGetOptions.CacheTtl"/> lets the runner's proxy keep a value.
/// Thread-safe.
/// <code>
/// var config = env.Kv("config");
/// await config.PutAsync("flags", """{"beta": true}""", new KvPutOptions { ExpirationTtl = TimeSpan.FromHours(1) });
/// var flags = (await config.GetAsync("flags")).Json&lt;Flags&gt;(); // OpngwKeyNotFoundException when missing
/// </code></summary>
public sealed class Kv
{
    /// <summary>A key's maximum length in UTF-8 bytes.</summary>
    public const int MaxKeyBytes = 512;

    /// <summary>A value's maximum size (2 MiB).</summary>
    public const int MaxValueBytes = 2 << 20;

    /// <summary>The metadata's maximum size as JSON.</summary>
    public const int MaxMetadataBytes = 1024;

    private const string MetadataHeader = "x-opngw-kv-metadata";
    private const string ExpirationHeader = "x-opngw-kv-expiration";

    private static readonly JsonSerializerOptions MetadataJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal Kv(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    private void CheckKey(string key)
    {
        ArgumentNullException.ThrowIfNull(key);
        if (key.Length == 0)
        {
            throw ErrorMap.Invalid(Name, "a key is not empty");
        }
        if (key.Contains('\0', StringComparison.Ordinal))
        {
            throw ErrorMap.Invalid(Name, "a key has no NUL");
        }
        if (Encoding.UTF8.GetByteCount(key) > MaxKeyBytes)
        {
            throw ErrorMap.TooLarge(Name, "a key has at most 512 bytes");
        }
    }

    private string Url(string rest) =>
        $"{_env.BaseUrl(Name, _config.Url)}/v1/kv/{Uri.EscapeDataString(Name)}/{rest}";

    private static string ValuePath(string key) => "values/" + Uri.EscapeDataString(key);

    private async Task<HttpResponseMessage> SendAsync(RpcCall call, CancellationToken cancellationToken)
    {
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if ((int)response.StatusCode >= 300)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        return response;
    }

    private async Task DiscardAsync(RpcCall call, CancellationToken cancellationToken)
    {
        using var response = await SendAsync(call, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Reads a value; a missing or expired key throws
    /// <see cref="OpngwKeyNotFoundException"/>.</summary>
    public async Task<KvValue> GetAsync(string key, KvGetOptions? options = null, CancellationToken cancellationToken = default)
    {
        CheckKey(key);
        var rest = ValuePath(key);
        if (options?.CacheTtl is { } ttl)
        {
            var seconds = (long)ttl.TotalSeconds;
            if (seconds < 30)
            {
                throw ErrorMap.Invalid(Name, "CacheTtl is at least 30 seconds");
            }
            rest += "?cache_ttl=" + seconds.ToString(CultureInfo.InvariantCulture);
        }
        var call = new RpcCall(HttpMethod.Get, Url(rest), Name) { Key = true };
        using var response = await SendAsync(call, cancellationToken).ConfigureAwait(false);
        byte[] value;
        try
        {
            value = await response.Content.ReadAsByteArrayAsync(cancellationToken).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception error) when (error is HttpRequestException or IOException or OperationCanceledException)
        {
            throw Transport.NetworkError(Name, error);
        }
        return new KvValue
        {
            Value = value,
            Metadata = ParseMetadata(Transport.Header(response, MetadataHeader)),
            Expiration = Transport.Header(response, ExpirationHeader) is { } x
                && long.TryParse(x, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var at)
                ? FromEpoch(at)
                : null,
        };
    }

    private static JsonElement? ParseMetadata(string? header)
    {
        if (string.IsNullOrEmpty(header))
        {
            return null;
        }
        try
        {
            using var doc = JsonDocument.Parse(Uri.UnescapeDataString(header));
            return doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private static DateTimeOffset? FromEpoch(long seconds) =>
        seconds >= DateTimeOffset.MinValue.ToUnixTimeSeconds() && seconds <= DateTimeOffset.MaxValue.ToUnixTimeSeconds()
            ? DateTimeOffset.FromUnixTimeSeconds(seconds)
            : null;

    /// <summary>Reads up to 100 keys at once, concurrently (Workers KV's <c>get</c> with an array
    /// of keys); a missing or expired key maps to <see langword="null"/>, any other error fails
    /// the call. The dictionary keeps the order of <paramref name="keys"/>.</summary>
    public async Task<IReadOnlyDictionary<string, KvValue?>> GetManyAsync(IEnumerable<string> keys, KvGetOptions? options = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(keys);
        var list = keys.ToList();
        if (list.Count > 100)
        {
            throw ErrorMap.Invalid(Name, "GetManyAsync takes at most 100 keys");
        }
        foreach (var key in list)
        {
            CheckKey(key);
        }
        var values = await Task.WhenAll(list.Select(async key =>
        {
            try
            {
                return await GetAsync(key, options, cancellationToken).ConfigureAwait(false);
            }
            catch (OpngwKeyNotFoundException)
            {
                return null;
            }
        })).ConfigureAwait(false);
        var result = new Dictionary<string, KvValue?>(StringComparer.Ordinal);
        for (var i = 0; i < list.Count; i++)
        {
            result[list[i]] = values[i];
        }
        return result;
    }

    /// <summary>Stores text (UTF-8) under <paramref name="key"/>; the last write wins.</summary>
    public Task PutAsync(string key, string value, KvPutOptions? options = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(value);
        return PutAsync(key, Encoding.UTF8.GetBytes(value), options, cancellationToken);
    }

    /// <summary>Stores a stream's bytes (read to its end, at most 2 MiB) under
    /// <paramref name="key"/>; the stream stays open.</summary>
    public async Task PutAsync(string key, Stream value, KvPutOptions? options = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(value);
        CheckKey(key);
        using var buffer = new MemoryStream();
        var chunk = new byte[81920];
        int n;
        while ((n = await value.ReadAsync(chunk, cancellationToken).ConfigureAwait(false)) > 0)
        {
            if (buffer.Length + n > MaxValueBytes)
            {
                throw ErrorMap.TooLarge(Name, "a value has at most 2 MiB");
            }
            buffer.Write(chunk, 0, n);
        }
        await PutAsync(key, buffer.ToArray(), options, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Stores <paramref name="value"/> (at most 2 MiB) under <paramref name="key"/>; the
    /// last write wins. <see cref="KvPutOptions.Expiration"/> or
    /// <see cref="KvPutOptions.ExpirationTtl"/> must lie at least 60 s ahead.</summary>
    public async Task PutAsync(string key, ReadOnlyMemory<byte> value, KvPutOptions? options = null, CancellationToken cancellationToken = default)
    {
        CheckKey(key);
        if (value.Length > MaxValueBytes)
        {
            throw ErrorMap.TooLarge(Name, "a value has at most 2 MiB");
        }
        var query = new List<string>();
        if (options?.Expiration is { } at)
        {
            query.Add("expiration=" + at.ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture));
        }
        if (options?.ExpirationTtl is { } ttl)
        {
            query.Add("expiration_ttl=" + ((long)ttl.TotalSeconds).ToString(CultureInfo.InvariantCulture));
        }
        string? metadata = null;
        if (options?.Metadata is { } meta)
        {
            string text;
            try
            {
                text = JsonSerializer.Serialize(meta, meta.GetType(), MetadataJson);
            }
            catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
            {
                throw ErrorMap.Invalid(Name, "the metadata is not JSON: " + error.Message);
            }
            if (Encoding.UTF8.GetByteCount(text) > MaxMetadataBytes)
            {
                throw ErrorMap.TooLarge(Name, "metadata has at most 1024 bytes as JSON");
            }
            metadata = Uri.EscapeDataString(text);
        }
        var rest = ValuePath(key);
        if (query.Count > 0)
        {
            rest += "?" + string.Join('&', query);
        }
        var content = new ReadOnlyMemoryContent(value);
        content.Headers.TryAddWithoutValidation("Content-Type", "application/octet-stream");
        var call = new RpcCall(HttpMethod.Put, Url(rest), Name) { Content = content };
        if (metadata is not null)
        {
            call.Headers.Add(new(MetadataHeader, metadata));
        }
        await DiscardAsync(call, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Removes <paramref name="key"/>; a missing key is no error.</summary>
    public async Task DeleteAsync(string key, CancellationToken cancellationToken = default)
    {
        CheckKey(key);
        await DiscardAsync(new RpcCall(HttpMethod.Delete, Url(ValuePath(key)), Name), cancellationToken).ConfigureAwait(false);
    }

    /// <summary>A page of keys in the order of their bytes.</summary>
    public async Task<KvList> ListAsync(KvListOptions? options = null, CancellationToken cancellationToken = default)
    {
        var query = new List<string>();
        if (!string.IsNullOrEmpty(options?.Prefix))
        {
            query.Add("prefix=" + Uri.EscapeDataString(options.Prefix));
        }
        if (!string.IsNullOrEmpty(options?.Cursor))
        {
            query.Add("cursor=" + Uri.EscapeDataString(options.Cursor));
        }
        if (options?.Limit is { } limit)
        {
            if (limit is < 1 or > 1000)
            {
                throw ErrorMap.Invalid(Name, "Limit is 1 to 1000");
            }
            query.Add("limit=" + limit.ToString(CultureInfo.InvariantCulture));
        }
        var rest = query.Count > 0 ? "keys?" + string.Join('&', query) : "keys";
        var call = new RpcCall(HttpMethod.Get, Url(rest), Name);
        var response = await SendAsync(call, cancellationToken).ConfigureAwait(false);
        using var doc = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
        var root = doc.RootElement;
        var keys = new List<KvKey>();
        if (Json.TryGet(root, "keys", out var found) && found.ValueKind == JsonValueKind.Array)
        {
            foreach (var k in found.EnumerateArray())
            {
                keys.Add(new KvKey
                {
                    Name = Json.TryGet(k, "name", out var name) && name.ValueKind == JsonValueKind.String ? name.GetString()! : "",
                    Expiration = Json.TryGet(k, "expiration", out var x) && Json.TryGetInt64(x, out var at) ? FromEpoch(at) : null,
                    Metadata = Json.TryGet(k, "metadata", out var m) && m.ValueKind != JsonValueKind.Null ? m.Clone() : null,
                });
            }
        }
        return new KvList
        {
            Keys = keys,
            ListComplete = Json.TryGet(root, "list_complete", out var complete) && complete.ValueKind == JsonValueKind.True,
            Cursor = Json.Text(root, "cursor"),
        };
    }

    /// <inheritdoc/>
    public override string ToString() => $"Kv({Name})";
}
