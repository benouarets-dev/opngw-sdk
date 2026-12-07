using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Dev;

/// <summary>Analytics Engine bindings (opngw ADR-0140): <c>POST /v1/analytics_engine/{name}/write</c>
/// with the proxy's checks and Cloudflare's messages; the rows go to <c>state.sqlite</c>'s
/// <c>data_points</c>, the table of opngw's database nodes. The SQL API is not served.</summary>
public sealed partial class DevRuntime
{
    private const int AnalyticsMaxRequest = 8 << 20;

    /// <summary>A checked data point as stored.</summary>
    private sealed record AnalyticsPoint(string Index, List<string> Blobs, List<double> Doubles);

    private Reply AnalyticsEngineWrite(string method, Bound b, string? tail, byte[] body)
    {
        if (tail != "write")
        {
            throw DevFailure.UnknownCall();
        }
        Allow(method, "POST");
        if (body.Length > AnalyticsMaxRequest)
        {
            throw new DevFailure(413, "too_large", "the request is larger than 8 MiB");
        }
        const string shape = """the body is {"data_points": [...]}""";
        JsonElement data;
        try
        {
            using var doc = JsonDocument.Parse(body);
            data = doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            throw DevFailure.Invalid(shape);
        }
        if (data.ValueKind != JsonValueKind.Object
            || !data.TryGetProperty("data_points", out var points)
            || points.ValueKind != JsonValueKind.Array)
        {
            throw DevFailure.Invalid(shape);
        }
        var n = points.GetArrayLength();
        if (n is < 1 or > 250)
        {
            throw DevFailure.Invalid("1 to 250 data points per request");
        }
        var checkedPoints = points.EnumerateArray().Select(CheckPoint).ToList();
        _state.AnalyticsWrite(b.Config.Dataset ?? b.Name, checkedPoints.Select(p => (p.Index, (IReadOnlyList<string>)p.Blobs, (IReadOnlyList<double>)p.Doubles)).ToList());
        return new Reply(204, new Dictionary<string, string>(StringComparer.Ordinal), []);
    }

    private static DevFailure PointInvalid(string message) => DevFailure.Invalid("writeDataPoint(): " + message);

    private static (string Text, int Size) PointText(JsonElement value, string what)
    {
        switch (value.ValueKind)
        {
            case JsonValueKind.Null:
                return ("", 0);
            case JsonValueKind.String:
                var s = value.GetString()!;
                return (s, Encoding.UTF8.GetByteCount(s));
            case JsonValueKind.Object when value.TryGetProperty("base64", out var b64) && b64.ValueKind == JsonValueKind.String:
                byte[] bytes;
                try
                {
                    bytes = Convert.FromBase64String(b64.GetString()!);
                }
                catch (FormatException)
                {
                    throw PointInvalid(what + " is a string, {\"base64\": …} or null");
                }
                return (Encoding.UTF8.GetString(bytes), bytes.Length);
            default:
                throw PointInvalid(what + " is a string, {\"base64\": …} or null");
        }
    }

    private static List<JsonElement> PointList(JsonElement point, string key)
    {
        if (!point.TryGetProperty(key, out var value) || value.ValueKind == JsonValueKind.Null)
        {
            return [];
        }
        if (value.ValueKind != JsonValueKind.Array)
        {
            throw PointInvalid(key + " is an array");
        }
        return [.. value.EnumerateArray()];
    }

    /// <summary>Checks a data point with Cloudflare's limits and messages, in the proxy's order.</summary>
    private static AnalyticsPoint CheckPoint(JsonElement point)
    {
        if (point.ValueKind != JsonValueKind.Object)
        {
            throw PointInvalid("a data point is an object");
        }
        var blobs = PointList(point, "blobs");
        var doubles = PointList(point, "doubles");
        var indexes = PointList(point, "indexes");
        if (doubles.Count > 20)
        {
            throw PointInvalid("Maximum of 20 doubles supported.");
        }
        if (blobs.Count > 20)
        {
            throw PointInvalid("Maximum of 20 blobs supported.");
        }
        if (indexes.Count > 1)
        {
            throw PointInvalid("Maximum of 1 indexes supported.");
        }
        var size = 0;
        var texts = new List<string>(blobs.Count);
        foreach (var blob in blobs)
        {
            var (t, n) = PointText(blob, "a blob");
            size += n;
            texts.Add(t);
        }
        if (size > 16_000)
        {
            throw PointInvalid("Cumulative size of blobs exceeds 16000 bytes).");
        }
        var index = "";
        if (indexes.Count == 1)
        {
            var (t, n) = PointText(indexes[0], "an index");
            if (n > 96)
            {
                throw PointInvalid("Size of indexes[0] exceeds 96 bytes).");
            }
            index = t;
        }
        var values = new List<double>(doubles.Count);
        foreach (var d in doubles)
        {
            if (d.ValueKind != JsonValueKind.Number || !d.TryGetDouble(out var f) || !double.IsFinite(f))
            {
                throw PointInvalid("doubles are finite numbers");
            }
            values.Add(f);
        }
        return new AnalyticsPoint(index, texts, values);
    }
}

/// <summary>The rows of Analytics Engine bindings.</summary>
internal sealed partial class State
{
    /// <summary>Stores a request's points in one transaction, stamped with the runtime's clock.</summary>
    public void AnalyticsWrite(string dataset, IReadOnlyList<(string Index, IReadOnlyList<string> Blobs, IReadOnlyList<double> Doubles)> points) => Tx(tx =>
    {
        var now = Ms();
        foreach (var (index, blobs, doubles) in points)
        {
            var columns = new List<string> { "dataset", "timestamp", "index1" };
            var args = new List<object?> { dataset, now, index };
            for (var i = 0; i < blobs.Count; i++)
            {
                columns.Add("blob" + (i + 1).ToString(CultureInfo.InvariantCulture));
                args.Add(blobs[i]);
            }
            for (var i = 0; i < doubles.Count; i++)
            {
                columns.Add("double" + (i + 1).ToString(CultureInfo.InvariantCulture));
                args.Add(doubles[i]);
            }
            var marks = string.Join(", ", Enumerable.Repeat("?", columns.Count));
            Update(tx, $"INSERT INTO data_points ({string.Join(", ", columns)}) VALUES ({marks})", [.. args]);
        }
        return 0;
    });
}
