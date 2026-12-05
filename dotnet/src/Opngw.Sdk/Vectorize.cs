using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>A vector of an index: <see cref="VectorizeIndex.InsertAsync"/> and
/// <see cref="VectorizeIndex.UpsertAsync"/> take it, <see cref="VectorizeIndex.GetByIdsAsync"/>
/// returns it. <see cref="Id"/> is 1–64 bytes, <see cref="Values"/> 1–1536 finite numbers (as many
/// as the index's dimensions).</summary>
public sealed record Vector(string Id, IReadOnlyList<float> Values)
{
    private static readonly JsonSerializerOptions MetadataJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    /// <summary>At most 64 bytes; partitions the index.</summary>
    public string? Namespace { get; init; }

    /// <summary>A JSON object of at most 10 KiB as compact JSON; queries filter on it.</summary>
    public JsonElement? Metadata { get; init; }

    /// <summary>A copy with <paramref name="metadata"/> (any object <see cref="JsonSerializer"/>
    /// writes, a dictionary or an anonymous object) as its metadata.</summary>
    public Vector WithMetadata(object? metadata) => this with
    {
        Metadata = metadata switch
        {
            null => null,
            JsonElement element => element.Clone(),
            _ => JsonSerializer.SerializeToElement(metadata, metadata.GetType(), MetadataJson),
        },
    };
}

/// <summary>What a query returns of the matches' metadata.</summary>
public enum ReturnMetadata
{
    /// <summary>No metadata (the default).</summary>
    None,

    /// <summary>The properties with a metadata index.</summary>
    Indexed,

    /// <summary>All metadata.</summary>
    All,
}

/// <summary>Options of <see cref="VectorizeIndex.QueryAsync"/> and
/// <see cref="VectorizeIndex.QueryByIdAsync"/>; the defaults ask for the 5 best matches with ids
/// and scores.</summary>
public sealed record VectorQuery
{
    /// <summary>1–100 matches (at most 50 with <see cref="ReturnValues"/> or
    /// <see cref="ReturnMetadata.All"/>); 5 by default.</summary>
    public int TopK { get; init; } = VectorizeIndex.DefaultTopK;

    /// <summary>Searches only that namespace; <see langword="null"/> searches all.</summary>
    public string? Namespace { get; init; }

    /// <summary>Returns each match's values.</summary>
    public bool ReturnValues { get; init; }

    /// <summary>Which metadata the matches carry.</summary>
    public ReturnMetadata ReturnMetadata { get; init; }

    /// <summary>A Vectorize metadata filter as any object <see cref="JsonSerializer"/> writes:
    /// <c>{"genre": "doc"}</c>, <c>{"year": {"$gte": 2000}}</c>, <c>$eq</c>, <c>$ne</c>,
    /// <c>$in</c>, <c>$nin</c>, <c>$lt</c>, <c>$lte</c>, <c>$gt</c>, <c>$gte</c>; keys are dot
    /// paths and combine with AND.</summary>
    public object? Filter { get; init; }
}

/// <summary>One match of a query.</summary>
public sealed record VectorMatch
{
    /// <summary>The vector's id.</summary>
    public required string Id { get; init; }

    /// <summary>Vectorize's score: cosine similarity (higher is closer), Euclidean distance or the
    /// negative dot product (lower is closer); NaN where it is no number.</summary>
    public double Score { get; init; }

    /// <summary>With <see cref="VectorQuery.ReturnValues"/>.</summary>
    public IReadOnlyList<float>? Values { get; init; }

    /// <summary>The vector's namespace, when it has one.</summary>
    public string? Namespace { get; init; }

    /// <summary>With <see cref="ReturnMetadata.Indexed"/> or <see cref="ReturnMetadata.All"/>,
    /// when the vector has metadata.</summary>
    public JsonElement? Metadata { get; init; }
}

/// <summary>What a query found, best first.</summary>
public sealed record VectorMatches(int Count, IReadOnlyList<VectorMatch> Matches);

/// <summary>What insert, upsert and delete did: the index's mutation counter after the call (a
/// decimal string) and the vectors written or deleted (insert leaves existing ids out).</summary>
public sealed record VectorMutation(string MutationId, int Count, IReadOnlyList<string> Ids);

/// <summary>What <see cref="VectorizeIndex.DescribeAsync"/> returns.</summary>
public sealed record VectorIndexInfo
{
    /// <summary>0 while neither the manifest nor a first write fixed them.</summary>
    public int Dimensions { get; init; }

    /// <summary><c>cosine</c>, <c>euclidean</c> or <c>dot-product</c>.</summary>
    public required string Metric { get; init; }

    /// <summary>The vectors in the index.</summary>
    public long VectorCount { get; init; }

    /// <summary>The time of the last mutation in Unix milliseconds (0 before any).</summary>
    public long ProcessedUpToDatetime { get; init; }

    /// <summary>The mutation counter.</summary>
    public long ProcessedUpToMutation { get; init; }
}

/// <summary>A vector index binding (kind <c>vectorize</c>), like a Cloudflare Vectorize binding
/// (opngw ADR-0126 §5–§8). Its dimensions, metric and metadata indexes are the manifest's;
/// mutations are visible to the next query. The SDK checks Vectorize's limits before a call.
/// Thread-safe.
/// <code>
/// var index = env.Vectorize("docs");
/// await index.UpsertAsync([new Vector("a", embedding).WithMetadata(new { genre = "doc" })]);
/// var found = await index.QueryAsync(embedding, new VectorQuery { TopK = 3, Filter = new { genre = "doc" } });
/// </code></summary>
public sealed class VectorizeIndex
{
    /// <summary>The most vectors per insert or upsert.</summary>
    public const int MaxBatch = 1000;

    /// <summary>The most ids per get or delete.</summary>
    public const int MaxIds = 1000;

    /// <summary>The longest id and namespace, in UTF-8 bytes.</summary>
    public const int MaxIdBytes = 64;

    /// <summary>The most values of a vector.</summary>
    public const int MaxDimensions = 1536;

    /// <summary>The largest metadata of a vector, as compact JSON.</summary>
    public const int MaxMetadataBytes = 10 << 10;

    /// <summary>The most matches of a query.</summary>
    public const int MaxTopK = 100;

    /// <summary>The most matches of a query with values or all metadata.</summary>
    public const int MaxTopKWithData = 50;

    /// <summary>The matches of a query by default.</summary>
    public const int DefaultTopK = 5;

    private static readonly JsonSerializerOptions FilterJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal VectorizeIndex(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    private async Task<JsonDocument> CallAsync(string rest, byte[]? body, CancellationToken cancellationToken)
    {
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/vectorize/{Uri.EscapeDataString(Name)}{rest}";
        var call = body is null
            ? new RpcCall(HttpMethod.Get, url, Name)
            : new RpcCall(HttpMethod.Post, url, Name) { Content = Transport.JsonContent(body) };
        return await _env.Transport.CallObjectAsync(call, cancellationToken).ConfigureAwait(false);
    }

    private string CheckId(string? value, string what)
    {
        if (value is null || value.Length == 0 || Encoding.UTF8.GetByteCount(value) > MaxIdBytes)
        {
            throw ErrorMap.Invalid(Name, $"{what} is 1–64 bytes of text");
        }
        return value;
    }

    private void CheckNamespace(string value, string what)
    {
        if (Encoding.UTF8.GetByteCount(value) > MaxIdBytes)
        {
            throw ErrorMap.Invalid(Name, $"{what} is text of at most 64 bytes");
        }
    }

    private void CheckValues(IReadOnlyList<float>? values, string what)
    {
        if (values is null || values.Count is < 1 or > MaxDimensions)
        {
            throw ErrorMap.Invalid(Name, $"{what}: 1–{MaxDimensions} values");
        }
        foreach (var v in values)
        {
            if (!float.IsFinite(v))
            {
                throw ErrorMap.Invalid(Name, $"{what}: values are finite numbers");
            }
        }
    }

    private static void WriteValues(Utf8JsonWriter w, string name, IReadOnlyList<float> values)
    {
        w.WriteStartArray(name);
        foreach (var v in values)
        {
            w.WriteNumberValue(v);
        }
        w.WriteEndArray();
    }

    private List<string> CheckIds(IEnumerable<string> ids)
    {
        ArgumentNullException.ThrowIfNull(ids);
        var list = ids.ToList();
        if (list.Count > MaxIds)
        {
            throw ErrorMap.TooLarge(Name, $"at most {MaxIds} ids per call");
        }
        foreach (var id in list)
        {
            CheckId(id, "an id");
        }
        return list;
    }

    private async Task<VectorMutation> WriteAsync(string call, IEnumerable<Vector> vectors, CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(vectors);
        var list = vectors.ToList();
        if (list.Count > MaxBatch)
        {
            throw ErrorMap.TooLarge(Name, $"at most {MaxBatch} vectors per call");
        }
        var metadata = new byte[list.Count][];
        for (var i = 0; i < list.Count; i++)
        {
            var what = $"vectors[{i}]";
            var v = list[i] ?? throw ErrorMap.Invalid(Name, $"{what} is null");
            CheckId(v.Id, what + ": id");
            CheckValues(v.Values, what);
            if (v.Namespace is not null)
            {
                CheckNamespace(v.Namespace, what + ": namespace");
            }
            if (v.Metadata is { } m)
            {
                if (m.ValueKind != JsonValueKind.Object)
                {
                    throw ErrorMap.Invalid(Name, $"{what}: metadata is an object");
                }
                metadata[i] = Transport.WriteJson(m.WriteTo);
                if (metadata[i].Length > MaxMetadataBytes)
                {
                    throw ErrorMap.Invalid(Name, $"{what}: metadata is at most 10 KiB");
                }
            }
        }
        var body = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WriteStartArray("vectors");
            for (var i = 0; i < list.Count; i++)
            {
                var v = list[i];
                w.WriteStartObject();
                w.WriteString("id", v.Id);
                WriteValues(w, "values", v.Values);
                if (v.Namespace is not null)
                {
                    w.WriteString("namespace", v.Namespace);
                }
                if (metadata[i] is { } json)
                {
                    w.WritePropertyName("metadata");
                    w.WriteRawValue(json, skipInputValidation: true);
                }
                w.WriteEndObject();
            }
            w.WriteEndArray();
            w.WriteEndObject();
        });
        using var doc = await CallAsync("/" + call, body, cancellationToken).ConfigureAwait(false);
        return MutationOf(doc.RootElement);
    }

    private static List<string> Strings(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var list) && list.ValueKind == JsonValueKind.Array
            ? list.EnumerateArray().Select(i => i.ValueKind == JsonValueKind.String ? i.GetString()! : i.GetRawText()).ToList()
            : [];

    private static long Long(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) && Json.TryGetInt64(v, out var n) ? n : 0;

    private static float[]? Floats(JsonElement obj, string name)
    {
        if (!Json.TryGet(obj, name, out var list) || list.ValueKind != JsonValueKind.Array)
        {
            return null;
        }
        return list.EnumerateArray().Where(v => v.ValueKind == JsonValueKind.Number).Select(v => (float)v.GetDouble()).ToArray();
    }

    private static JsonElement? Metadata(JsonElement obj) =>
        Json.TryGet(obj, "metadata", out var m) && m.ValueKind == JsonValueKind.Object ? m.Clone() : null;

    private static string? Text(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static VectorMutation MutationOf(JsonElement v)
    {
        var id = Json.TryGet(v, "mutationId", out var m) ? (m.ValueKind == JsonValueKind.String ? m.GetString()! : m.GetRawText()) : "";
        return new VectorMutation(id, (int)Long(v, "count"), Strings(v, "ids"));
    }

    private byte[] QueryBody(VectorQuery? options, Action<Utf8JsonWriter> target)
    {
        options ??= new VectorQuery();
        var data = options.ReturnValues || options.ReturnMetadata == ReturnMetadata.All;
        var most = data ? MaxTopKWithData : MaxTopK;
        if (options.TopK < 1 || options.TopK > most)
        {
            throw ErrorMap.Invalid(Name, data ? "TopK is 1–50 with ReturnValues or ReturnMetadata.All" : "TopK is 1–100");
        }
        if (options.ReturnMetadata is not (ReturnMetadata.None or ReturnMetadata.Indexed or ReturnMetadata.All))
        {
            throw ErrorMap.Invalid(Name, "ReturnMetadata is None, Indexed or All");
        }
        if (options.Namespace is not null)
        {
            CheckNamespace(options.Namespace, "namespace");
        }
        byte[]? filter = null;
        if (options.Filter is { } f)
        {
            JsonElement element;
            try
            {
                element = f is JsonElement e ? e : JsonSerializer.SerializeToElement(f, f.GetType(), FilterJson);
            }
            catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
            {
                throw ErrorMap.Invalid(Name, "the filter is not JSON: " + error.Message);
            }
            if (element.ValueKind != JsonValueKind.Object)
            {
                throw ErrorMap.Invalid(Name, "the filter is an object");
            }
            filter = Transport.WriteJson(element.WriteTo);
        }
        return Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            target(w);
            w.WriteNumber("topK", options.TopK);
            if (options.Namespace is not null)
            {
                w.WriteString("namespace", options.Namespace);
            }
            if (options.ReturnValues)
            {
                w.WriteBoolean("returnValues", true);
            }
            if (options.ReturnMetadata != ReturnMetadata.None)
            {
                w.WriteString("returnMetadata", options.ReturnMetadata == ReturnMetadata.All ? "all" : "indexed");
            }
            if (filter is not null)
            {
                w.WritePropertyName("filter");
                w.WriteRawValue(filter, skipInputValidation: true);
            }
            w.WriteEndObject();
        });
    }

    private async Task<VectorMatches> RunQueryAsync(byte[] body, CancellationToken cancellationToken)
    {
        using var doc = await CallAsync("/query", body, cancellationToken).ConfigureAwait(false);
        var root = doc.RootElement;
        var matches = new List<VectorMatch>();
        if (Json.TryGet(root, "matches", out var list) && list.ValueKind == JsonValueKind.Array)
        {
            foreach (var m in list.EnumerateArray())
            {
                if (m.ValueKind != JsonValueKind.Object)
                {
                    continue;
                }
                matches.Add(new VectorMatch
                {
                    Id = Text(m, "id") ?? "",
                    Score = Json.TryGet(m, "score", out var s) && s.ValueKind == JsonValueKind.Number ? s.GetDouble() : double.NaN,
                    Values = Floats(m, "values"),
                    Namespace = Text(m, "namespace"),
                    Metadata = Metadata(m),
                });
            }
        }
        return new VectorMatches((int)Long(root, "count"), matches);
    }

    /// <summary>Adds vectors; an id the index has already stays unchanged and is not in the
    /// answer's ids. Throws <see cref="InvalidRequestException"/> (limits, dimensions other than
    /// the index's) or <see cref="TooLargeException"/> (more than 1000 vectors).</summary>
    public Task<VectorMutation> InsertAsync(IEnumerable<Vector> vectors, CancellationToken cancellationToken = default) =>
        WriteAsync("insert", vectors, cancellationToken);

    /// <summary>Adds vectors and replaces those with the same id in full (values, namespace and
    /// metadata).</summary>
    public Task<VectorMutation> UpsertAsync(IEnumerable<Vector> vectors, CancellationToken cancellationToken = default) =>
        WriteAsync("upsert", vectors, cancellationToken);

    /// <summary>The vectors closest to <paramref name="vector"/>, best first, in the options'
    /// namespace and among those whose metadata matches its filter. Throws
    /// <see cref="InvalidRequestException"/> for a vector of other dimensions than the index's or
    /// an invalid filter.</summary>
    public Task<VectorMatches> QueryAsync(IReadOnlyList<float> vector, VectorQuery? options = null, CancellationToken cancellationToken = default)
    {
        CheckValues(vector, "vector");
        return RunQueryAsync(QueryBody(options, w => WriteValues(w, "vector", vector)), cancellationToken);
    }

    /// <summary>Queries with the values of the vector with that id (Vectorize's
    /// <c>queryById</c>); an unknown id finds nothing.</summary>
    public Task<VectorMatches> QueryByIdAsync(string id, VectorQuery? options = null, CancellationToken cancellationToken = default)
    {
        CheckId(id, "id");
        return RunQueryAsync(QueryBody(options, w => w.WriteString("id", id)), cancellationToken);
    }

    private static byte[] IdsBody(List<string> ids) => Transport.WriteJson(w =>
    {
        w.WriteStartObject();
        w.WriteStartArray("ids");
        foreach (var id in ids)
        {
            w.WriteStringValue(id);
        }
        w.WriteEndArray();
        w.WriteEndObject();
    });

    /// <summary>The vectors with those ids (values, namespace and all metadata) in the order asked
    /// for; unknown ids are left out.</summary>
    public async Task<IReadOnlyList<Vector>> GetByIdsAsync(IEnumerable<string> ids, CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync("/get_by_ids", IdsBody(CheckIds(ids)), cancellationToken).ConfigureAwait(false);
        var vectors = new List<Vector>();
        if (Json.TryGet(doc.RootElement, "vectors", out var list) && list.ValueKind == JsonValueKind.Array)
        {
            foreach (var v in list.EnumerateArray())
            {
                vectors.Add(new Vector(Text(v, "id") ?? "", Floats(v, "values") ?? [])
                {
                    Namespace = Text(v, "namespace"),
                    Metadata = Metadata(v),
                });
            }
        }
        return vectors;
    }

    /// <summary>Deletes the vectors with those ids; the answer names those that were there.</summary>
    public async Task<VectorMutation> DeleteByIdsAsync(IEnumerable<string> ids, CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync("/delete_by_ids", IdsBody(CheckIds(ids)), cancellationToken).ConfigureAwait(false);
        return MutationOf(doc.RootElement);
    }

    /// <summary>The index's dimensions, metric, vector count and last mutation.</summary>
    public async Task<VectorIndexInfo> DescribeAsync(CancellationToken cancellationToken = default)
    {
        using var doc = await CallAsync("", null, cancellationToken).ConfigureAwait(false);
        var root = doc.RootElement;
        return new VectorIndexInfo
        {
            Dimensions = (int)Long(root, "dimensions"),
            Metric = Text(root, "metric") ?? "",
            VectorCount = Long(root, "vectorCount"),
            ProcessedUpToDatetime = Long(root, "processedUpToDatetime"),
            ProcessedUpToMutation = Long(root, "processedUpToMutation"),
        };
    }

    /// <inheritdoc/>
    public override string ToString() => $"VectorizeIndex({Name})";
}
