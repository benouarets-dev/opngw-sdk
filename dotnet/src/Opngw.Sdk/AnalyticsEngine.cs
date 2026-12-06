using System.Text;
using System.Text.Json.Nodes;

namespace Opngw.Sdk;

/// <summary>One data point of an Analytics Engine dataset, like Cloudflare's
/// <c>AnalyticsEngineDataPoint</c>. <see cref="Blobs"/> and <see cref="Indexes"/> hold strings,
/// <see cref="byte"/> arrays (or <see cref="ReadOnlyMemory{T}"/> of bytes) or
/// <see langword="null"/>.</summary>
public sealed record DataPoint
{
    /// <summary>Up to 20 blobs, 16,000 bytes together.</summary>
    public IReadOnlyList<object?>? Blobs { get; init; }

    /// <summary>Up to 20 finite numbers.</summary>
    public IReadOnlyList<double>? Doubles { get; init; }

    /// <summary>At most one index of up to 96 bytes.</summary>
    public IReadOnlyList<object?>? Indexes { get; init; }
}

/// <summary>An Analytics Engine dataset (opngw ADR-0140), like Cloudflare Workers Analytics
/// Engine's <c>analytics_engine_datasets</c>. <see cref="WriteDataPoint"/> checks a point and
/// sends it in the background; points written back to back go out together (at most 250 per
/// request) to <c>POST /v1/analytics_engine/{name}/write</c>. Failed sends are logged to standard
/// error, never thrown; <see cref="FlushAsync"/> waits for everything written so far. Safe for
/// concurrent use.</summary>
public sealed class AnalyticsEngineDataset
{
    /// <summary>Cloudflare's limits.</summary>
    internal const int MaxBlobs = 20;
    internal const int MaxDoubles = 20;
    internal const int MaxIndexes = 1;
    internal const int MaxIndexBytes = 96;
    internal const int MaxBlobBytes = 16_000;

    /// <summary>Data points of one request.</summary>
    internal const int MaxPoints = 250;

    private readonly Env _env;
    private readonly BindingConfig _config;
    private readonly object _lock = new();
    private readonly List<JsonObject> _pending = [];
    private Task _drain = Task.CompletedTask;
    private bool _draining;

    internal AnalyticsEngineDataset(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>Checks the point (throws <see cref="InvalidRequestException"/> with Cloudflare's
    /// message) and sends it in the background without waiting.</summary>
    public void WriteDataPoint(DataPoint? point = null)
    {
        var wire = Encode(point ?? new DataPoint());
        lock (_lock)
        {
            _pending.Add(wire);
            if (_draining)
            {
                return;
            }
            _draining = true;
            _drain = Task.Run(DrainAsync);
        }
    }

    /// <summary>Waits until every point written so far is sent (or its send failed).</summary>
    public async Task FlushAsync(CancellationToken cancellationToken = default)
    {
        while (true)
        {
            Task drain;
            lock (_lock)
            {
                if (!_draining && _pending.Count == 0)
                {
                    return;
                }
                drain = _drain;
            }
            await drain.WaitAsync(cancellationToken).ConfigureAwait(false);
        }
    }

    private async Task DrainAsync()
    {
        while (true)
        {
            List<JsonObject> batch;
            lock (_lock)
            {
                if (_pending.Count == 0)
                {
                    _draining = false;
                    return;
                }
                var n = Math.Min(_pending.Count, MaxPoints);
                batch = _pending.GetRange(0, n);
                _pending.RemoveRange(0, n);
            }
            try
            {
                await SendAsync(batch).ConfigureAwait(false);
            }
#pragma warning disable CA1031 // failed sends are logged, never thrown (Cloudflare's behaviour)
            catch (Exception error)
#pragma warning restore CA1031
            {
                await Console.Error.WriteLineAsync(
                    $"opngw: analytics engine {Name}: {batch.Count} data points not written: {error.Message}").ConfigureAwait(false);
            }
        }
    }

    private async Task SendAsync(List<JsonObject> batch)
    {
        var points = new JsonArray();
        foreach (var p in batch)
        {
            points.Add(p);
        }
        var body = new JsonObject { ["data_points"] = points };
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/analytics_engine/{Uri.EscapeDataString(Name)}/write";
        var call = new RpcCall(HttpMethod.Post, url, Name)
        {
            Content = Transport.JsonContent(Encoding.UTF8.GetBytes(body.ToJsonString())),
        };
        await _env.Transport.CallJsonAsync(call, CancellationToken.None, expectJson: false).ConfigureAwait(false);
    }

    private static InvalidRequestException Invalid(string message) => new("writeDataPoint(): " + message);

    /// <summary>A blob's or index's wire value and its size in bytes.</summary>
    private static (JsonNode? Node, int Size) Value(object? value, string what) => value switch
    {
        null => (null, 0),
        string s => (JsonValue.Create(s), Encoding.UTF8.GetByteCount(s)),
        byte[] b => (new JsonObject { ["base64"] = Convert.ToBase64String(b) }, b.Length),
        ReadOnlyMemory<byte> m => (new JsonObject { ["base64"] = Convert.ToBase64String(m.Span) }, m.Length),
        Memory<byte> m => (new JsonObject { ["base64"] = Convert.ToBase64String(m.Span) }, m.Length),
        _ => throw Invalid($"{what} is a string, bytes or null"),
    };

    /// <summary>Checks a point with Cloudflare's limits and messages; its wire form.</summary>
    internal static JsonObject Encode(DataPoint point)
    {
        ArgumentNullException.ThrowIfNull(point);
        if (point.Doubles is { Count: > MaxDoubles })
        {
            throw Invalid($"Maximum of {MaxDoubles} doubles supported.");
        }
        if (point.Blobs is { Count: > MaxBlobs })
        {
            throw Invalid($"Maximum of {MaxBlobs} blobs supported.");
        }
        if (point.Indexes is { Count: > MaxIndexes })
        {
            throw Invalid($"Maximum of {MaxIndexes} indexes supported.");
        }
        var wire = new JsonObject();
        if (point.Blobs is { } blobs)
        {
            var size = 0;
            var list = new JsonArray();
            foreach (var blob in blobs)
            {
                var (node, n) = Value(blob, "a blob");
                size += n;
                list.Add(node);
            }
            if (size > MaxBlobBytes)
            {
                throw Invalid($"Cumulative size of blobs exceeds {MaxBlobBytes} bytes).");
            }
            wire["blobs"] = list;
        }
        if (point.Indexes is { } indexes)
        {
            var list = new JsonArray();
            foreach (var index in indexes)
            {
                var (node, n) = Value(index, "an index");
                if (n > MaxIndexBytes)
                {
                    throw Invalid($"Size of indexes[0] exceeds {MaxIndexBytes} bytes).");
                }
                list.Add(node);
            }
            wire["indexes"] = list;
        }
        if (point.Doubles is { } doubles)
        {
            var list = new JsonArray();
            foreach (var d in doubles)
            {
                if (!double.IsFinite(d))
                {
                    throw Invalid("doubles are finite numbers");
                }
                list.Add(d);
            }
            wire["doubles"] = list;
        }
        return wire;
    }
}
