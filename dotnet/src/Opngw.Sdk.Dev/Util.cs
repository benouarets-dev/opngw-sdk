using System.Diagnostics.CodeAnalysis;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Data.Sqlite;

namespace Opngw.Sdk.Dev;

/// <summary>An answer of the bindings RPC that is not a success: a status, a code and a message
/// (and headers such as <c>allow</c> or <c>content-range</c>).</summary>
[SuppressMessage("Design", "CA1064:Exceptions should be public", Justification = "Control flow inside the dev runtime; it never leaves it.")]
[SuppressMessage("Design", "CA1032:Implement standard exception constructors", Justification = "Always made with a status and a code.")]
internal sealed class DevFailure : Exception
{
    public DevFailure(int status, string code, string message)
        : base(message)
    {
        Status = status;
        Code = code;
    }

    public int Status { get; }

    public string Code { get; }

    public Dictionary<string, string> Headers { get; } = new(StringComparer.Ordinal);

    public static DevFailure Invalid(string message) => new(400, "invalid", message);

    public static DevFailure UnknownCall() => new(404, "unknown_call", "no such call");

    public static DevFailure MethodNotAllowed(string allow) => new DevFailure(405, "method_not_allowed", "use " + allow).With("allow", allow);

    public DevFailure With(string name, string value)
    {
        Headers[name] = value;
        return this;
    }
}

/// <summary>Helpers of the dev runtime.</summary>
internal static class DevUtil
{
    /// <summary>The largest integer JSON numbers carry exactly in JavaScript (2^53 − 1).</summary>
    public const long MaxSafe = (1L << 53) - 1;

    /// <summary>Writes JSON as the other SDKs do: compact, without escaping non-ASCII text. The
    /// resolver is explicit: on .NET 8, JsonNode.ToJsonString makes the options read-only, which
    /// throws without a TypeInfoResolver.</summary>
    public static readonly JsonSerializerOptions Relaxed = new()
    {
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        TypeInfoResolver = new System.Text.Json.Serialization.Metadata.DefaultJsonTypeInfoResolver(),
    };

    private static readonly JsonWriterOptions RelaxedWriter = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    public static string Hex(int bytes) => Convert.ToHexString(RandomNumberGenerator.GetBytes(bytes)).ToLowerInvariant();

    /// <summary>A random id of 32 hex digits (leases, versions).</summary>
    public static string RandomId() => Hex(16);

    /// <summary>A random UUID (message ids).</summary>
    public static string Uuid4()
    {
        var b = RandomNumberGenerator.GetBytes(16);
        b[6] = (byte)((b[6] & 0x0f) | 0x40);
        b[8] = (byte)((b[8] & 0x3f) | 0x80);
        var h = Convert.ToHexString(b).ToLowerInvariant();
        return $"{h[..8]}-{h[8..12]}-{h[12..16]}-{h[16..20]}-{h[20..]}";
    }

    /// <summary>The entity tag of a body: the first 16 bytes of its SHA-256, in hex.</summary>
    public static string Etag(byte[] body) => Convert.ToHexString(SHA256.HashData(body).AsSpan(0, 16)).ToLowerInvariant();

    /// <summary>An integer as JSON: a number within ±(2^53 − 1), else its decimal string.</summary>
    public static JsonNode Exact(long v) => v > MaxSafe || v < -MaxSafe
        ? JsonValue.Create(v.ToString(CultureInfo.InvariantCulture))
        : JsonValue.Create(v);

    /// <summary>A finite float as JSON that stays a float (<c>2.0</c>, not <c>2</c>).</summary>
    public static JsonNode Float(double d)
    {
        var text = d.ToString("R", CultureInfo.InvariantCulture);
        if (text.All(c => c is '-' or (>= '0' and <= '9')))
        {
            text += ".0";
        }
        return JsonNode.Parse(text)!;
    }

    public static string HttpDate(long ms) =>
        DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime.ToString("ddd, dd MMM yyyy HH':'mm':'ss 'GMT'", CultureInfo.InvariantCulture);

    public static string Iso(long ms) =>
        DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime.ToString("yyyy'-'MM'-'dd'T'HH':'mm':'ss'.'fff'Z'", CultureInfo.InvariantCulture);

    private static readonly string[] DateForms =
    [
        "ddd, d MMM yyyy HH':'mm':'ss 'GMT'",
        "d MMM yyyy HH':'mm':'ss 'GMT'",
        "dddd, dd'-'MMM'-'yy HH':'mm':'ss 'GMT'",
    ];

    /// <summary>Seconds of an HTTP date (IMF-fixdate, RFC 850 or asctime) that ends in GMT.</summary>
    public static long HttpSeconds(string value, string name)
    {
        var v = value.Trim();
        if (v.EndsWith("GMT", StringComparison.Ordinal))
        {
            const DateTimeStyles styles = DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal | DateTimeStyles.AllowInnerWhite;
            if (DateTime.TryParseExact(v, DateForms, CultureInfo.InvariantCulture, styles, out var t)
                || DateTime.TryParseExact(v[..^3].Trim(), "ddd MMM d HH':'mm':'ss yyyy", CultureInfo.InvariantCulture, styles, out t))
            {
                return new DateTimeOffset(t, TimeSpan.Zero).ToUnixTimeSeconds();
            }
        }
        throw DevFailure.Invalid(name + " is an HTTP date (Sun, 06 Nov 1994 08:49:37 GMT)");
    }

    /// <summary>Percent-decodes a path segment as UTF-8 (<c>+</c> stays); <see langword="null"/>
    /// when it is not valid.</summary>
    public static string? PathUnescape(string text)
    {
        if (!text.Contains('%', StringComparison.Ordinal))
        {
            return text;
        }
        var bytes = new List<byte>(text.Length);
        Span<byte> one = stackalloc byte[4];
        for (var i = 0; i < text.Length; i++)
        {
            var c = text[i];
            if (c == '%')
            {
                if (i + 2 >= text.Length
                    || !byte.TryParse(text.AsSpan(i + 1, 2), NumberStyles.AllowHexSpecifier, CultureInfo.InvariantCulture, out var b))
                {
                    return null;
                }
                bytes.Add(b);
                i += 2;
                continue;
            }
            var length = char.IsHighSurrogate(c) && i + 1 < text.Length
                ? Encoding.UTF8.GetBytes(text.AsSpan(i++, 2), one)
                : Encoding.UTF8.GetBytes(text.AsSpan(i, 1), one);
            for (var k = 0; k < length; k++)
            {
                bytes.Add(one[k]);
            }
        }
        try
        {
            return new UTF8Encoding(false, true).GetString([.. bytes]);
        }
        catch (DecoderFallbackException)
        {
            return null;
        }
    }

    /// <summary>The parameters of a query (<c>+</c> is a space); the first value of a name counts.</summary>
    public static Dictionary<string, string> Query(string raw)
    {
        var output = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var pair in raw.Split('&'))
        {
            if (pair.Length == 0)
            {
                continue;
            }
            var eq = pair.IndexOf('=', StringComparison.Ordinal);
            var key = PathUnescape((eq < 0 ? pair : pair[..eq]).Replace('+', ' '));
            var value = PathUnescape((eq < 0 ? "" : pair[(eq + 1)..]).Replace('+', ' '));
            if (key is not null && value is not null)
            {
                output.TryAdd(key, value);
            }
        }
        return output;
    }

    /// <summary>JSON text of a node: compact, non-ASCII as it is.</summary>
    public static string Write(JsonNode? node) => node is null ? "null" : node.ToJsonString(Relaxed);

    public static byte[] WriteBytes(JsonNode? node) => Encoding.UTF8.GetBytes(Write(node));

    /// <summary>A parsed value as compact JSON bytes.</summary>
    public static byte[] Compact(JsonElement element)
    {
        using var stream = new MemoryStream();
        using (var writer = new Utf8JsonWriter(stream, RelaxedWriter))
        {
            element.WriteTo(writer);
        }
        return stream.ToArray();
    }

    /// <summary>A string property, or <see langword="null"/>.</summary>
    public static string? Text(JsonElement value, string name) =>
        value.ValueKind == JsonValueKind.Object && value.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String ? p.GetString() : null;

    /// <summary>A property, or <see langword="null"/> when absent or JSON null.</summary>
    public static JsonElement? Get(JsonElement value, string name) =>
        value.ValueKind == JsonValueKind.Object && value.TryGetProperty(name, out var p) && p.ValueKind != JsonValueKind.Null ? p : null;

    /// <summary>An optional whole number of a JSON object; <see langword="null"/> when absent or null.</summary>
    public static long? OptionalLong(JsonElement value, string name, string message)
    {
        if (Get(value, name) is not { } x)
        {
            return null;
        }
        if (x.ValueKind == JsonValueKind.Number && x.TryGetInt64(out var n))
        {
            return n;
        }
        throw DevFailure.Invalid(message);
    }

    /// <summary>Opens a SQLite database: a file (made with its directory) or <see langword="null"/>
    /// for memory.</summary>
    public static SqliteConnection Open(string? file)
    {
        var memory = string.IsNullOrEmpty(file) || file == ":memory:";
        var builder = new SqliteConnectionStringBuilder { DataSource = ":memory:", Pooling = false };
        if (!memory)
        {
            var parent = Path.GetDirectoryName(Path.GetFullPath(file!));
            if (!string.IsNullOrEmpty(parent))
            {
                Directory.CreateDirectory(parent);
            }
            builder.DataSource = file;
        }
        var connection = new SqliteConnection(builder.ToString());
        try
        {
            connection.Open();
            Execute(connection, "PRAGMA foreign_keys = ON");
            if (!memory)
            {
                Execute(connection, "PRAGMA busy_timeout = 5000");
                Execute(connection, "PRAGMA journal_mode = WAL");
            }
            return connection;
        }
        catch (SqliteException error)
        {
            connection.Dispose();
            throw new InvalidOperationException($"dev: open {(memory ? ":memory:" : file)}: {error.Message}", error);
        }
    }

    public static void Execute(SqliteConnection connection, string sql)
    {
        using var command = connection.CreateCommand();
        command.CommandText = sql;
        command.ExecuteNonQuery();
    }
}
