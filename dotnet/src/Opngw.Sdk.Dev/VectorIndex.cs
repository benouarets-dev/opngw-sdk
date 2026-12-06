using System.Buffers.Binary;
using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Data.Sqlite;

namespace Opngw.Sdk.Dev;

/// <summary>One vector index binding's calls on the runtime's state (opngw ADR-0126 §8): the
/// binding's dimensions (or the first write's), metric and metadata indexes, exhaustive search
/// with the proxy's scores (pgvector's operators), metadata filters and Vectorize's limits.</summary>
internal sealed class DevVectorIndex
{
    public const int MaxDimensions = 1536;
    public const int MaxBatch = 1000;
    public const int MaxIds = 1000;
    public const int MaxId = 64;
    public const int MaxMetadata = 10 << 10;
    public const int MaxTopK = 100;
    public const int MaxTopKWithData = 50;
    public const int DefaultTopK = 5;
    public const int MaxFilter = 2048;
    public const int MaxKey = 512;
    public const int IndexedString = 64;
    public const int MaxIndexes = 10;
    public const int MaxRequest = 24 << 20;

    private static readonly string[] Metrics = ["cosine", "euclidean", "dot-product"];
    private static readonly string[] IndexTypes = ["string", "number", "boolean"];
    private static readonly string[] Calls = ["insert", "upsert", "query", "get_by_ids", "delete_by_ids"];
    private static readonly string[] VectorFields = ["id", "values", "namespace", "metadata"];
    private static readonly string[] QueryFields = ["vector", "id", "topK", "namespace", "returnValues", "returnMetadata", "filter"];

    private readonly State _state;
    private readonly string _name;
    private readonly int? _dimensions;
    private readonly string _metric;
    private readonly IReadOnlyDictionary<string, string> _indexes;

    public DevVectorIndex(State state, string name, DevBinding config)
    {
        _state = state;
        _name = name;
        _dimensions = config.Dimensions;
        _metric = config.Metric ?? "cosine";
        _indexes = config.MetadataIndexes ?? new Dictionary<string, string>();
    }

    /// <summary>Checks a vector index binding when the runtime starts.</summary>
    public static void CheckBinding(string name, DevBinding b)
    {
        if (!Metrics.Contains(b.Metric ?? "cosine"))
        {
            throw new ArgumentException($"dev: binding {name}: metric is cosine, euclidean or dot-product");
        }
        if (b.Dimensions is < 1 or > MaxDimensions)
        {
            throw new ArgumentException($"dev: binding {name}: dimensions are 1–{MaxDimensions.ToString(CultureInfo.InvariantCulture)}");
        }
        var indexes = b.MetadataIndexes ?? new Dictionary<string, string>();
        if (indexes.Count > MaxIndexes)
        {
            throw new ArgumentException($"dev: binding {name}: at most {MaxIndexes.ToString(CultureInfo.InvariantCulture)} metadata indexes");
        }
        foreach (var (prop, kind) in indexes)
        {
            if (!ValidFilterKey(prop))
            {
                throw new ArgumentException($"dev: binding {name}: metadata index '{prop}' is no valid property");
            }
            if (!IndexTypes.Contains(kind))
            {
                throw new ArgumentException($"dev: binding {name}: metadata index {prop} is string, number or boolean, not '{kind}'");
            }
        }
    }

    // --- the RPC ---------------------------------------------------------------------------------

    /// <summary><c>GET /v1/vectorize/{name}</c> and <c>POST …/{insert,upsert,query,…}</c>.</summary>
    public JsonObject Serve(string method, string call, byte[] body)
    {
        if (call.Length == 0)
        {
            DevRuntime.Allow(method, "GET");
            return Describe();
        }
        if (!Calls.Contains(call))
        {
            throw DevFailure.UnknownCall();
        }
        DevRuntime.Allow(method, "POST");
        if (body.Length > MaxRequest)
        {
            throw new DevFailure(413, "too_large", "the request is too large");
        }
        JsonElement data;
        try
        {
            using var doc = JsonDocument.Parse(body);
            data = doc.RootElement.Clone();
        }
        catch (JsonException error)
        {
            throw DevFailure.Invalid("the body is no JSON: " + error.Message);
        }
        return call switch
        {
            "insert" => Write(data, upsert: false),
            "upsert" => Write(data, upsert: true),
            "query" => Query(data),
            "get_by_ids" => Get(data),
            _ => Delete(data),
        };
    }

    // --- values and ids --------------------------------------------------------------------------

    private static int Utf8(string s) => Encoding.UTF8.GetByteCount(s);

    private static bool ValidId(JsonElement? v) =>
        v is { ValueKind: JsonValueKind.String } s && Utf8(s.GetString()!) is >= 1 and <= MaxId;

    private static JsonElement? Prop(JsonElement value, string name) =>
        value.ValueKind == JsonValueKind.Object && value.TryGetProperty(name, out var p) ? p : null;

    private static bool IsNull(JsonElement? v) => v is null || v.Value.ValueKind == JsonValueKind.Null;

    /// <summary>1–1536 finite numbers, as the 32-bit floats the index keeps.</summary>
    internal static float[] Values(JsonElement? value)
    {
        if (value is not { ValueKind: JsonValueKind.Array } list)
        {
            throw new ArgumentException("values are a list of numbers");
        }
        var n = list.GetArrayLength();
        if (n is < 1 or > MaxDimensions)
        {
            throw new ArgumentException($"1–{MaxDimensions.ToString(CultureInfo.InvariantCulture)} values");
        }
        var output = new float[n];
        var i = 0;
        foreach (var x in list.EnumerateArray())
        {
            if (x.ValueKind != JsonValueKind.Number || !x.TryGetDouble(out var d))
            {
                throw new ArgumentException("values are finite numbers");
            }
            var f = (float)d;
            if (!float.IsFinite(f))
            {
                throw new ArgumentException("values are finite numbers");
            }
            output[i++] = f;
        }
        return output;
    }

    internal static byte[] Pack(float[] values)
    {
        var b = new byte[values.Length * 4];
        for (var i = 0; i < values.Length; i++)
        {
            BinaryPrimitives.WriteSingleLittleEndian(b.AsSpan(i * 4), values[i]);
        }
        return b;
    }

    internal static float[] Unpack(byte[] data)
    {
        var output = new float[data.Length / 4];
        for (var i = 0; i < output.Length; i++)
        {
            output[i] = BinaryPrimitives.ReadSingleLittleEndian(data.AsSpan(i * 4));
        }
        return output;
    }

    private static JsonArray Wire(float[] values)
    {
        var output = new JsonArray();
        foreach (var f in values)
        {
            output.Add(DevUtil.Float(f));
        }
        return output;
    }

    /// <summary>A vector to write: id, namespace, values, metadata as compact JSON.</summary>
    private sealed record Entry(string Id, string? Namespace, float[] Values, string? Metadata);

    private static Entry ParseVector(JsonElement value)
    {
        if (value.ValueKind != JsonValueKind.Object)
        {
            throw new ArgumentException("a vector is an object");
        }
        foreach (var key in value.EnumerateObject().Select(p => p.Name).Order(StringComparer.Ordinal))
        {
            if (!VectorFields.Contains(key))
            {
                throw new ArgumentException("unknown field " + key);
            }
        }
        if (!ValidId(Prop(value, "id")))
        {
            throw new ArgumentException("id is 1–64 bytes of text");
        }
        if (Prop(value, "values") is null)
        {
            throw new ArgumentException("values are missing");
        }
        var values = Values(Prop(value, "values"));
        string? ns = null;
        var nsValue = Prop(value, "namespace");
        if (!IsNull(nsValue))
        {
            if (nsValue!.Value.ValueKind != JsonValueKind.String || Utf8(nsValue.Value.GetString()!) > MaxId)
            {
                throw new ArgumentException("namespace is text of at most 64 bytes");
            }
            ns = nsValue.Value.GetString();
        }
        string? text = null;
        var metadata = Prop(value, "metadata");
        if (!IsNull(metadata))
        {
            if (metadata!.Value.ValueKind != JsonValueKind.Object)
            {
                throw new ArgumentException("metadata is an object");
            }
            text = Encoding.UTF8.GetString(DevUtil.Compact(metadata.Value));
            if (Utf8(text) > MaxMetadata)
            {
                throw new ArgumentException("metadata is at most 10 KiB");
            }
        }
        return new Entry(Prop(value, "id")!.Value.GetString()!, ns, values, text);
    }

    private static List<string> Ids(JsonElement data)
    {
        if (data.ValueKind != JsonValueKind.Object || Prop(data, "ids") is not { ValueKind: JsonValueKind.Array } list)
        {
            throw DevFailure.Invalid("ids is a list of ids");
        }
        if (list.GetArrayLength() > MaxIds)
        {
            throw new DevFailure(413, "too_large", $"at most {MaxIds.ToString(CultureInfo.InvariantCulture)} ids per call");
        }
        var output = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var v in list.EnumerateArray())
        {
            if (!ValidId(v))
            {
                throw DevFailure.Invalid("an id is 1–64 bytes of text");
            }
            if (seen.Add(v.GetString()!))
            {
                output.Add(v.GetString()!);
            }
        }
        return output;
    }

    // --- filters ---------------------------------------------------------------------------------

    internal static bool ValidFilterKey(string key)
    {
        if (key.Length == 0 || key.Length > MaxKey || key.StartsWith('$'))
        {
            return false;
        }
        if (key.Contains('"', StringComparison.Ordinal) || key.Contains('|', StringComparison.Ordinal))
        {
            return false;
        }
        return key.Split('.').All(part => part.Length > 0);
    }

    /// <summary><c>metadata #&gt; path</c>: object keys and array positions; <see langword="null"/>
    /// when missing.</summary>
    internal static JsonElement? LookupPath(JsonElement? metadata, string[] path)
    {
        if (IsNull(metadata))
        {
            return null;
        }
        var v = metadata!.Value;
        foreach (var part in path)
        {
            if (v.ValueKind == JsonValueKind.Object)
            {
                if (!v.TryGetProperty(part, out var next))
                {
                    return null;
                }
                v = next;
            }
            else if (v.ValueKind == JsonValueKind.Array)
            {
                if (!int.TryParse(part.Trim(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var i))
                {
                    return null;
                }
                var n = v.GetArrayLength();
                if (i < 0)
                {
                    i += n;
                }
                if (i < 0 || i >= n)
                {
                    return null;
                }
                v = v[i];
            }
            else
            {
                return null;
            }
        }
        return v;
    }

    /// <summary>Numbers by value: exactly as decimals where they fit, else as doubles.</summary>
    private static int CompareNumbers(JsonElement a, JsonElement b)
    {
        if (decimal.TryParse(a.GetRawText(), NumberStyles.Float, CultureInfo.InvariantCulture, out var x)
            && decimal.TryParse(b.GetRawText(), NumberStyles.Float, CultureInfo.InvariantCulture, out var y))
        {
            return x.CompareTo(y);
        }
        return a.GetDouble().CompareTo(b.GetDouble());
    }

    /// <summary>Code point order, which is UTF-8's byte order (COLLATE "C").</summary>
    internal static int CompareText(string a, string b) =>
        Encoding.UTF8.GetBytes(a).AsSpan().SequenceCompareTo(Encoding.UTF8.GetBytes(b));

    /// <summary>jsonb equality of a stored value and a filter's scalar (numbers by value).</summary>
    private static bool JsonEqual(JsonElement stored, JsonElement want) => want.ValueKind switch
    {
        JsonValueKind.Number => stored.ValueKind == JsonValueKind.Number && CompareNumbers(stored, want) == 0,
        JsonValueKind.True or JsonValueKind.False => stored.ValueKind == want.ValueKind,
        JsonValueKind.String => stored.ValueKind == JsonValueKind.String && stored.GetString() == want.GetString(),
        _ => false,
    };

    private static bool IsScalar(JsonElement v) =>
        v.ValueKind is JsonValueKind.Null or JsonValueKind.String or JsonValueKind.True or JsonValueKind.False or JsonValueKind.Number;

    /// <summary>The conditions of a Vectorize filter (ADR-0126 §6, the proxy's <c>filter_sql</c>).</summary>
    internal static List<Func<JsonElement?, bool>> CompileFilter(JsonElement spec)
    {
        var output = new List<Func<JsonElement?, bool>>();
        var members = new SortedDictionary<string, JsonElement>(StringComparer.Ordinal);
        foreach (var p in spec.EnumerateObject())
        {
            members[p.Name] = p.Value;
        }
        foreach (var (key, value) in members)
        {
            if (!ValidFilterKey(key))
            {
                throw DevFailure.Invalid($"filter key '{key}': 1–512 characters, without \" or |, not starting with $");
            }
            var path = key.Split('.');
            var ops = new SortedDictionary<string, JsonElement>(StringComparer.Ordinal);
            if (value.ValueKind == JsonValueKind.Object)
            {
                foreach (var p in value.EnumerateObject())
                {
                    ops[p.Name] = p.Value;
                }
            }
            else
            {
                ops["$eq"] = value;
            }
            if (ops.Count == 0)
            {
                throw DevFailure.Invalid($"filter key {key}: no operator");
            }
            int equality = 0, lower = 0, upper = 0;
            foreach (var op in ops.Keys)
            {
                switch (op)
                {
                    case "$eq" or "$ne" or "$in" or "$nin":
                        equality++;
                        break;
                    case "$gt" or "$gte":
                        lower++;
                        break;
                    case "$lt" or "$lte":
                        upper++;
                        break;
                }
            }
            if (equality + lower + upper != ops.Count)
            {
                throw DevFailure.Invalid($"filter key {key}: operators are $eq, $ne, $in, $nin, $lt, $lte, $gt and $gte");
            }
            if ((equality > 0 && ops.Count > 1) || lower > 1 || upper > 1)
            {
                throw DevFailure.Invalid($"filter key {key}: one of $eq, $ne, $in, $nin, or a lower and/or an upper bound");
            }
            foreach (var (op, operand) in ops)
            {
                output.Add(Condition(key, path, op, operand));
            }
        }
        return output;
    }

    private static Func<JsonElement?, bool> Condition(string key, string[] path, string op, JsonElement value)
    {
        if (op is "$eq" or "$ne")
        {
            if (!IsScalar(value))
            {
                throw DevFailure.Invalid($"filter key {key}: {op} takes a string, number, boolean or null");
            }
            bool Eq(JsonElement? m)
            {
                var v = LookupPath(m, path);
                if (value.ValueKind == JsonValueKind.Null)
                {
                    return IsNull(v);
                }
                return v is { } found && JsonEqual(found, value);
            }
            return op == "$eq" ? Eq : m => !Eq(m);
        }
        if (op is "$in" or "$nin")
        {
            if (value.ValueKind != JsonValueKind.Array || !value.EnumerateArray().All(IsScalar))
            {
                throw DevFailure.Invalid($"filter key {key}: {op} takes a list of strings, numbers, booleans or null");
            }
            var nulls = value.EnumerateArray().Any(x => x.ValueKind == JsonValueKind.Null);
            var listed = value.EnumerateArray().Where(x => x.ValueKind != JsonValueKind.Null).ToList();
            bool Contained(JsonElement? m)
            {
                var v = LookupPath(m, path);
                if (nulls && IsNull(v))
                {
                    return true;
                }
                return v is { } found && listed.Any(x => JsonEqual(found, x));
            }
            return op == "$in" ? Contained : m => !Contained(m);
        }
        Func<int, bool> holds = op switch
        {
            "$lt" => c => c < 0,
            "$lte" => c => c <= 0,
            "$gt" => c => c > 0,
            _ => c => c >= 0,
        };
        if (value.ValueKind == JsonValueKind.Number)
        {
            return m => LookupPath(m, path) is { ValueKind: JsonValueKind.Number } v && holds(CompareNumbers(v, value));
        }
        if (value.ValueKind == JsonValueKind.String)
        {
            var want = value.GetString()!;
            return m => LookupPath(m, path) is { ValueKind: JsonValueKind.String } v && holds(CompareText(v.GetString()!, want));
        }
        throw DevFailure.Invalid($"filter key {key}: {op} takes a string or a number");
    }

    // --- metadata, distances ---------------------------------------------------------------------

    /// <summary>The first <paramref name="max"/> bytes of <paramref name="s"/> on a character boundary.</summary>
    private static string Cut(string s, int max)
    {
        var b = Encoding.UTF8.GetBytes(s);
        if (b.Length <= max)
        {
            return s;
        }
        var end = max;
        while (end > 0 && (b[end] & 0xC0) == 0x80)
        {
            end--;
        }
        return Encoding.UTF8.GetString(b, 0, end);
    }

    /// <summary>The indexed properties of <paramref name="metadata"/>, strings cut to their first 64
    /// bytes on a character boundary (<c>returnMetadata: "indexed"</c>).</summary>
    internal static JsonObject Indexed(JsonElement metadata, IReadOnlyDictionary<string, string> indexes)
    {
        var output = new JsonObject();
        foreach (var prop in indexes.Keys.Order(StringComparer.Ordinal))
        {
            var path = prop.Split('.');
            JsonElement? v = metadata;
            foreach (var part in path)
            {
                v = v is { ValueKind: JsonValueKind.Object } o && o.TryGetProperty(part, out var next) ? next : null;
                if (v is null)
                {
                    break;
                }
            }
            if (v is not { } found)
            {
                continue;
            }
            JsonNode? node = found.ValueKind == JsonValueKind.String && Utf8(found.GetString()!) > IndexedString
                ? JsonValue.Create(Cut(found.GetString()!, IndexedString))
                : JsonNode.Parse(found.GetRawText());
            var target = output;
            for (var i = 0; i < path.Length; i++)
            {
                if (i + 1 == path.Length)
                {
                    target[path[i]] = node;
                    break;
                }
                if (!target.ContainsKey(path[i]))
                {
                    target[path[i]] = new JsonObject();
                }
                if (target[path[i]] is not JsonObject nested)
                {
                    break;
                }
                target = nested;
            }
        }
        return output;
    }

    /// <summary>pgvector's operator for the metric: cosine distance, L2 distance, negative inner
    /// product (lower is closer); NaN for a cosine with a zero vector.</summary>
    internal static double Distance(string metric, float[] a, float[] b)
    {
        if (metric == "euclidean")
        {
            var sum = 0.0;
            for (var i = 0; i < a.Length; i++)
            {
                var d = (double)a[i] - b[i];
                sum += d * d;
            }
            return Math.Sqrt(sum);
        }
        var dot = 0.0;
        for (var i = 0; i < a.Length; i++)
        {
            dot += (double)a[i] * b[i];
        }
        if (metric == "dot-product")
        {
            return -dot;
        }
        double na = 0, nb = 0;
        for (var i = 0; i < a.Length; i++)
        {
            na += (double)a[i] * a[i];
            nb += (double)b[i] * b[i];
        }
        var norms = Math.Sqrt(na * nb);
        if (norms == 0)
        {
            return double.NaN;
        }
        return 1 - Math.Max(-1.0, Math.Min(1.0, dot / norms));
    }

    internal static JsonNode? Score(string metric, double distance)
    {
        var score = metric == "cosine" ? 1 - distance : distance;
        return double.IsFinite(score) ? DevUtil.Float(score) : null;
    }

    // --- the state -------------------------------------------------------------------------------

    private static long? ScalarLong(SqliteTransaction tx, string sql, params object?[] args)
    {
        using var command = State.Command(tx, sql, args);
        var value = command.ExecuteScalar();
        return value is null or DBNull ? null : Convert.ToInt64(value, CultureInfo.InvariantCulture);
    }

    /// <summary>The index's dimensions (<see langword="null"/> while none are fixed), fixing them to
    /// <paramref name="first"/> when neither the state nor the binding has any. Runs in the state's
    /// transaction.</summary>
    private int? Ensure(SqliteTransaction tx, int? first)
    {
        var stored = ScalarLong(tx, "SELECT dimensions FROM vector_indexes WHERE name = ?", _name);
        if (stored is { } s && _dimensions is { } d && s != d)
        {
            throw DevFailure.Invalid(
                $"the index {_name} stores {s.ToString(CultureInfo.InvariantCulture)} dimensions, its manifest asks for {d.ToString(CultureInfo.InvariantCulture)}; an index's dimensions do not change");
        }
        var output = stored is { } x ? (int)x : _dimensions;
        output ??= first;
        State.Update(
            tx,
            "INSERT INTO vector_indexes (name, dimensions) VALUES (?, ?) ON CONFLICT (name) DO UPDATE SET dimensions = coalesce(vector_indexes.dimensions, excluded.dimensions)",
            _name,
            output);
        return output;
    }

    private long Mutation(SqliteTransaction tx)
    {
        State.Update(tx, "UPDATE vector_indexes SET mutation = mutation + 1, processed_at = ? WHERE name = ?", _state.Ms(), _name);
        return ScalarLong(tx, "SELECT mutation FROM vector_indexes WHERE name = ?", _name) ?? 0;
    }

    private static JsonObject MutationAnswer(long mutation, List<string> ids)
    {
        var list = new JsonArray();
        foreach (var i in ids)
        {
            list.Add(i);
        }
        return new JsonObject
        {
            ["mutationId"] = mutation.ToString(CultureInfo.InvariantCulture),
            ["count"] = ids.Count,
            ["ids"] = list,
        };
    }

    private JsonObject Write(JsonElement data, bool upsert)
    {
        if (data.ValueKind != JsonValueKind.Object || Prop(data, "vectors") is not { ValueKind: JsonValueKind.Array } vectors)
        {
            throw DevFailure.Invalid("vectors is a list of vectors");
        }
        if (vectors.GetArrayLength() > MaxBatch)
        {
            throw new DevFailure(413, "too_large", $"at most {MaxBatch.ToString(CultureInfo.InvariantCulture)} vectors per call");
        }
        var parsed = new List<Entry>();
        var n = 0;
        foreach (var v in vectors.EnumerateArray())
        {
            try
            {
                parsed.Add(ParseVector(v));
            }
            catch (ArgumentException error)
            {
                throw DevFailure.Invalid($"vectors[{n.ToString(CultureInfo.InvariantCulture)}]: {error.Message}");
            }
            n++;
        }
        // One per id: an insert keeps the first, an upsert the last (at the place of the last).
        var kept = new Dictionary<string, Entry>(StringComparer.Ordinal);
        var keptOrder = new List<Entry>();
        IEnumerable<Entry> order = upsert ? Enumerable.Reverse(parsed) : parsed;
        foreach (var v in order)
        {
            if (kept.TryAdd(v.Id, v))
            {
                keptOrder.Add(v);
            }
        }
        if (upsert)
        {
            keptOrder.Reverse();
        }
        int? first = keptOrder.Count == 0 ? null : keptOrder[0].Values.Length;
        foreach (var v in keptOrder)
        {
            if (v.Values.Length != first)
            {
                throw DevFailure.Invalid(
                    $"vector {v.Id} has {v.Values.Length.ToString(CultureInfo.InvariantCulture)} dimensions, the others {first?.ToString(CultureInfo.InvariantCulture)}");
            }
        }
        var conflict = upsert
            ? "DO UPDATE SET namespace = excluded.namespace, vector = excluded.vector, metadata = excluded.metadata"
            : "DO NOTHING";
        return _state.Tx(tx =>
        {
            var dims = Ensure(tx, first);
            if (dims is { } d && first is { } f && d != f)
            {
                throw DevFailure.Invalid($"the index has {d.ToString(CultureInfo.InvariantCulture)} dimensions, the vectors {f.ToString(CultureInfo.InvariantCulture)}");
            }
            var ids = new List<string>();
            foreach (var v in keptOrder)
            {
                var changed = State.Update(
                    tx,
                    "INSERT INTO vectors (vector_index, id, namespace, vector, metadata) VALUES (?, ?, ?, ?, ?) ON CONFLICT (vector_index, id) " + conflict,
                    _name,
                    v.Id,
                    v.Namespace,
                    Pack(v.Values),
                    v.Metadata);
                if (changed > 0)
                {
                    ids.Add(v.Id);
                }
            }
            return MutationAnswer(Mutation(tx), ids);
        });
    }

    /// <summary>topK, namespace, returnValues, returnMetadata and filter of a query.</summary>
    private sealed record Options(int TopK, string? Namespace, bool Values, string Metadata, JsonElement? Filter);

    private static bool IsInteger(JsonElement n)
    {
        var raw = n.GetRawText();
        return raw.IndexOfAny(['.', 'e', 'E']) < 0;
    }

    private static Options ParseOptions(JsonElement data)
    {
        foreach (var key in data.EnumerateObject().Select(p => p.Name).Order(StringComparer.Ordinal))
        {
            if (!QueryFields.Contains(key))
            {
                throw DevFailure.Invalid("unknown field " + key);
            }
        }
        var rv = Prop(data, "returnValues");
        bool values;
        if (IsNull(rv))
        {
            values = false;
        }
        else if (rv!.Value.ValueKind is JsonValueKind.True or JsonValueKind.False)
        {
            values = rv.Value.GetBoolean();
        }
        else
        {
            throw DevFailure.Invalid("returnValues is true or false");
        }
        var rm = Prop(data, "returnMetadata");
        string metadata;
        if (IsNull(rm) || rm!.Value.ValueKind == JsonValueKind.False)
        {
            metadata = "none";
        }
        else if (rm.Value.ValueKind == JsonValueKind.True)
        {
            metadata = "all";
        }
        else if (rm.Value.ValueKind == JsonValueKind.String && rm.Value.GetString() is "none" or "indexed" or "all")
        {
            metadata = rm.Value.GetString()!;
        }
        else
        {
            throw DevFailure.Invalid("returnMetadata is none, indexed or all");
        }
        var most = values || metadata == "all" ? MaxTopKWithData : MaxTopK;
        var k = Prop(data, "topK");
        int topK;
        if (IsNull(k))
        {
            topK = DefaultTopK;
        }
        else if (k!.Value.ValueKind == JsonValueKind.Number && IsInteger(k.Value) && k.Value.TryGetInt64(out var t) && t >= 1 && t <= most)
        {
            topK = (int)t;
        }
        else
        {
            var suffix = most < MaxTopK ? " with returnValues or returnMetadata: all" : "";
            throw DevFailure.Invalid($"topK is 1–{most.ToString(CultureInfo.InvariantCulture)}{suffix}");
        }
        string? ns = null;
        var nsValue = Prop(data, "namespace");
        if (!IsNull(nsValue))
        {
            if (nsValue!.Value.ValueKind != JsonValueKind.String || Utf8(nsValue.Value.GetString()!) > MaxId)
            {
                throw DevFailure.Invalid("namespace is text of at most 64 bytes");
            }
            ns = nsValue.Value.GetString();
        }
        JsonElement? filter = null;
        var f = Prop(data, "filter");
        if (!IsNull(f))
        {
            if (f!.Value.ValueKind != JsonValueKind.Object)
            {
                throw DevFailure.Invalid("filter is an object");
            }
            if (!f.Value.EnumerateObject().Any() || DevUtil.Compact(f.Value).Length >= MaxFilter)
            {
                throw DevFailure.Invalid("a filter is non-empty and under 2048 bytes");
            }
            filter = f;
        }
        return new Options(topK, ns, values, metadata, filter);
    }

    private sealed record Found(double Distance, string Id, string? Namespace, float[] Values, JsonElement? Meta);

    private sealed record Row(string Id, string? Namespace, byte[] Vector, string? Metadata);

    private static JsonElement? ParseMeta(string? text)
    {
        if (text is null)
        {
            return null;
        }
        using var doc = JsonDocument.Parse(text);
        return doc.RootElement.Clone();
    }

    private sealed record Candidates(float[] Vector, List<Func<JsonElement?, bool>> Conditions, List<Row> Rows);

    private JsonObject Query(JsonElement data)
    {
        if (data.ValueKind != JsonValueKind.Object)
        {
            throw DevFailure.Invalid("the query is an object");
        }
        var o = ParseOptions(data);
        float[]? given = null;
        var hasVector = data.TryGetProperty("vector", out var vectorValue);
        var hasId = data.TryGetProperty("id", out var idValue);
        if (hasVector && !hasId)
        {
            try
            {
                given = Values(vectorValue);
            }
            catch (ArgumentException error)
            {
                throw DevFailure.Invalid("vector: " + error.Message);
            }
        }
        else if (hasId && !hasVector)
        {
            if (!ValidId(idValue))
            {
                throw DevFailure.Invalid("id is 1–64 bytes of text");
            }
        }
        else
        {
            throw DevFailure.Invalid("give vector or id");
        }
        var result = _state.Tx<Candidates?>(tx =>
        {
            if (Ensure(tx, null) is not { } dims)
            {
                return null;
            }
            var vector = given;
            if (vector is not null)
            {
                if (vector.Length != dims)
                {
                    throw DevFailure.Invalid(
                        $"the index has {dims.ToString(CultureInfo.InvariantCulture)} dimensions, the query vector {vector.Length.ToString(CultureInfo.InvariantCulture)}");
                }
            }
            else
            {
                using var command = State.Command(tx, "SELECT vector FROM vectors WHERE vector_index = ? AND id = ?", _name, idValue.GetString());
                if (command.ExecuteScalar() is not byte[] stored)
                {
                    return null;
                }
                vector = Unpack(stored);
            }
            List<Func<JsonElement?, bool>> conditions = o.Filter is { } spec ? CompileFilter(spec) : [];
            var sql = "SELECT id, namespace, vector, metadata FROM vectors WHERE vector_index = ?";
            var args = new List<object?> { _name };
            if (o.Namespace is not null)
            {
                sql += " AND namespace = ?";
                args.Add(o.Namespace);
            }
            var rows = new List<Row>();
            using (var select = State.Command(tx, sql, [.. args]))
            using (var r = select.ExecuteReader())
            {
                while (r.Read())
                {
                    rows.Add(new Row(r.GetString(0), r.IsDBNull(1) ? null : r.GetString(1), (byte[])r.GetValue(2), r.IsDBNull(3) ? null : r.GetString(3)));
                }
            }
            return new Candidates(vector, conditions, rows);
        });
        if (result is null)
        {
            return new JsonObject { ["count"] = 0, ["matches"] = new JsonArray() };
        }
        var found = new List<Found>();
        foreach (var r in result.Rows)
        {
            var meta = ParseMeta(r.Metadata);
            if (!result.Conditions.All(p => p(meta)))
            {
                continue;
            }
            var stored = Unpack(r.Vector);
            if (stored.Length != result.Vector.Length)
            {
                continue;
            }
            found.Add(new Found(Distance(_metric, stored, result.Vector), r.Id, r.Namespace, stored, meta));
        }
        found.Sort((a, b) =>
        {
            var c = double.IsNaN(a.Distance).CompareTo(double.IsNaN(b.Distance));
            if (c != 0)
            {
                return c;
            }
            c = (double.IsNaN(a.Distance) ? 0.0 : a.Distance).CompareTo(double.IsNaN(b.Distance) ? 0.0 : b.Distance);
            return c != 0 ? c : CompareText(a.Id, b.Id);
        });
        var matches = new JsonArray();
        foreach (var f in found.Take(o.TopK))
        {
            var m = new JsonObject { ["id"] = f.Id, ["score"] = Score(_metric, f.Distance) };
            if (o.Values)
            {
                m["values"] = Wire(f.Values);
            }
            if (f.Namespace is not null)
            {
                m["namespace"] = f.Namespace;
            }
            if (o.Metadata != "none" && f.Meta is { } meta)
            {
                m["metadata"] = o.Metadata == "indexed" && meta.ValueKind == JsonValueKind.Object
                    ? Indexed(meta, _indexes)
                    : JsonNode.Parse(meta.GetRawText());
            }
            matches.Add(m);
        }
        return new JsonObject { ["count"] = matches.Count, ["matches"] = matches };
    }

    private JsonObject Get(JsonElement data)
    {
        var ids = Ids(data);
        return _state.Tx(tx =>
        {
            var vectors = new JsonArray();
            if (Ensure(tx, null) is null)
            {
                return new JsonObject { ["vectors"] = vectors };
            }
            foreach (var id in ids)
            {
                using var command = State.Command(tx, "SELECT namespace, vector, metadata FROM vectors WHERE vector_index = ? AND id = ?", _name, id);
                using var r = command.ExecuteReader();
                if (!r.Read())
                {
                    continue;
                }
                var v = new JsonObject { ["id"] = id, ["values"] = Wire(Unpack((byte[])r.GetValue(1))) };
                if (!r.IsDBNull(0))
                {
                    v["namespace"] = r.GetString(0);
                }
                if (!r.IsDBNull(2))
                {
                    v["metadata"] = JsonNode.Parse(r.GetString(2));
                }
                vectors.Add(v);
            }
            return new JsonObject { ["vectors"] = vectors };
        });
    }

    private JsonObject Delete(JsonElement data)
    {
        var ids = Ids(data);
        return _state.Tx(tx =>
        {
            Ensure(tx, null);
            var deleted = ids.Where(id => State.Update(tx, "DELETE FROM vectors WHERE vector_index = ? AND id = ?", _name, id) > 0).ToList();
            return MutationAnswer(Mutation(tx), deleted);
        });
    }

    private JsonObject Describe() => _state.Tx(tx =>
    {
        var dims = Ensure(tx, null);
        long mutation = 0, at = 0;
        using (var command = State.Command(tx, "SELECT mutation, processed_at FROM vector_indexes WHERE name = ?", _name))
        using (var r = command.ExecuteReader())
        {
            if (r.Read())
            {
                mutation = r.GetInt64(0);
                at = r.IsDBNull(1) ? 0 : r.GetInt64(1);
            }
        }
        var count = ScalarLong(tx, "SELECT count(*) FROM vectors WHERE vector_index = ?", _name) ?? 0;
        return new JsonObject
        {
            ["dimensions"] = dims ?? 0,
            ["metric"] = _metric,
            ["vectorCount"] = count,
            ["processedUpToDatetime"] = at,
            ["processedUpToMutation"] = mutation,
        };
    });
}
