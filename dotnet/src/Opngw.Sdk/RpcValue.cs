using System.Collections;
using System.Globalization;
using System.Numerics;
using System.Text.Json;

namespace Opngw.Sdk;

// The values of Durable Object RPC and storage across languages (opngw ADR-0121 §4): JSON with
// tagged values, a subset of structured clone every SDK can represent.
//
//   JSON's own values                as themselves
//   integers beyond ±(2^53 − 1)      {"$opngw": "bigint", "v": "<decimal>"}
//   byte[], ReadOnlyMemory<byte>     {"$opngw": "bytes", "v": "<base64>"}
//   DateTimeOffset, DateTime         {"$opngw": "date", "v": <unix ms>}
//   Undefined                        {"$opngw": "undefined"}
//   RpcMap, dictionaries with other  {"$opngw": "map", "v": [[k, v], …]}
//   than string keys
//   RpcSet, sets                     {"$opngw": "set", "v": […]}
//   an exception                     {"$opngw": "error", "name", "message"}
//   an object with a "$opngw" key    {"$opngw": "object", "v": {…}}

/// <summary>JavaScript's <c>undefined</c>: what a method without a result returns, and a value
/// of its own in arrays and maps. Its only value is <see cref="Value"/>.</summary>
public sealed class Undefined
{
    private Undefined()
    {
    }

    /// <summary>JavaScript's <c>undefined</c>.</summary>
    public static Undefined Value { get; } = new();

    /// <inheritdoc/>
    public override string ToString() => "undefined";
}

/// <summary>A JavaScript <c>Map</c>: entries in insertion order, keys of any type.</summary>
/// <param name="Entries">The entries.</param>
public sealed record RpcMap(IReadOnlyList<KeyValuePair<object?, object?>> Entries);

/// <summary>A JavaScript <c>Set</c>: values in insertion order.</summary>
/// <param name="Items">The values.</param>
public sealed record RpcSet(IReadOnlyList<object?> Items);

/// <summary>The tagged JSON of Durable Object RPC and storage (opngw ADR-0121 §4).</summary>
public static class RpcValue
{
    private const string Tag = "$opngw";
    private const long MaxSafe = (1L << 53) - 1;
    private const int MaxDepth = 256;

    /// <summary>Turns a value into tagged JSON (UTF-8):
    /// <list type="bullet">
    /// <item><see langword="null"/>, <see cref="bool"/>, strings → themselves; integers → numbers,
    /// or bigint tags beyond ±(2^53 − 1) (also every <see cref="BigInteger"/> beyond);
    /// <see cref="float"/>, <see cref="double"/>, <see cref="decimal"/> → numbers (NaN and
    /// infinities are refused)</item>
    /// <item><c>byte[]</c>, <see cref="ReadOnlyMemory{T}"/> of bytes → bytes;
    /// <see cref="DateTimeOffset"/>, <see cref="DateTime"/> (unspecified counts as UTC) → date;
    /// <see cref="Undefined"/> → undefined; <see cref="RpcMap"/>, <see cref="RpcSet"/>, sets → map,
    /// set; an exception → error (an <see cref="ObjectException"/> keeps its name, others carry
    /// their type's name)</item>
    /// <item>dictionaries with string keys → objects (one with a <c>$opngw</c> key is wrapped);
    /// other dictionaries → map; other sequences → arrays; a <see cref="JsonElement"/> → as it
    /// is (already tagged JSON)</item>
    /// <item>other objects → their <see cref="JsonSerializer"/> form, then as above</item>
    /// </list>
    /// Delegates and values nested deeper than 256 levels throw <see cref="UnsupportedException"/>
    /// (<c>unsupported_value</c>).</summary>
    public static byte[] Encode(object? value) => Transport.WriteJson(writer => Write(writer, value));

    /// <summary>Writes a value's tagged JSON; see <see cref="Encode"/>.</summary>
    public static void Write(Utf8JsonWriter writer, object? value)
    {
        ArgumentNullException.ThrowIfNull(writer);
        Write(writer, value, 0);
    }

    private static UnsupportedException Unsupported(string message) =>
        new($"{message} (opngw ADR-0121 §4)", "unsupported_value");

    private static void Tagged(Utf8JsonWriter writer, string tag)
    {
        writer.WriteStartObject();
        writer.WriteString(Tag, tag);
    }

    private static void WriteInteger(Utf8JsonWriter writer, BigInteger n)
    {
        if (n >= -MaxSafe && n <= MaxSafe)
        {
            writer.WriteNumberValue((long)n);
            return;
        }
        Tagged(writer, "bigint");
        writer.WriteString("v", n.ToString(CultureInfo.InvariantCulture));
        writer.WriteEndObject();
    }

    private static void WriteError(Utf8JsonWriter writer, string name, string message)
    {
        Tagged(writer, "error");
        writer.WriteString("name", string.IsNullOrEmpty(name) ? "Error" : name);
        writer.WriteString("message", message);
        writer.WriteEndObject();
    }

    private static void WriteFloat(Utf8JsonWriter writer, double d)
    {
        if (!double.IsFinite(d))
        {
            throw Unsupported("NaN and infinities have no JSON form");
        }
        writer.WriteNumberValue(d);
    }

    private static void Write(Utf8JsonWriter writer, object? value, int depth)
    {
        if (depth > MaxDepth)
        {
            throw Unsupported("the value nests deeper than 256 levels");
        }
        switch (value)
        {
            case null:
                writer.WriteNullValue();
                return;
            case bool b:
                writer.WriteBooleanValue(b);
                return;
            case string s:
                writer.WriteStringValue(s);
                return;
            case char c:
                writer.WriteStringValue(c.ToString());
                return;
            case Undefined:
                Tagged(writer, "undefined");
                writer.WriteEndObject();
                return;
            case sbyte or byte or short or ushort or int or uint or long:
                WriteInteger(writer, Convert.ToInt64(value, CultureInfo.InvariantCulture));
                return;
            case ulong u:
                WriteInteger(writer, u);
                return;
            case BigInteger big:
                WriteInteger(writer, big);
                return;
            case float f:
                WriteFloat(writer, f);
                return;
            case double d:
                WriteFloat(writer, d);
                return;
            case decimal m:
                writer.WriteNumberValue(m);
                return;
            case byte[] bytes:
                Tagged(writer, "bytes");
                writer.WriteBase64String("v", bytes);
                writer.WriteEndObject();
                return;
            case ReadOnlyMemory<byte> rom:
                Tagged(writer, "bytes");
                writer.WriteBase64String("v", rom.Span);
                writer.WriteEndObject();
                return;
            case Memory<byte> mem:
                Tagged(writer, "bytes");
                writer.WriteBase64String("v", mem.Span);
                writer.WriteEndObject();
                return;
            case DateTimeOffset at:
                Tagged(writer, "date");
                writer.WriteNumber("v", at.ToUnixTimeMilliseconds());
                writer.WriteEndObject();
                return;
            case DateTime dt:
                var utc = dt.Kind == DateTimeKind.Unspecified ? DateTime.SpecifyKind(dt, DateTimeKind.Utc) : dt.ToUniversalTime();
                Write(writer, new DateTimeOffset(utc), depth);
                return;
            case JsonElement element:
                element.WriteTo(writer);
                return;
            case ObjectException oe:
                WriteError(writer, oe.Name, oe.Detail);
                return;
            case Exception e:
                WriteError(writer, e.GetType().Name, e.Message);
                return;
            case RpcMap map:
                Tagged(writer, "map");
                writer.WriteStartArray("v");
                foreach (var (k, v) in map.Entries)
                {
                    writer.WriteStartArray();
                    Write(writer, k, depth + 1);
                    Write(writer, v, depth + 1);
                    writer.WriteEndArray();
                }
                writer.WriteEndArray();
                writer.WriteEndObject();
                return;
            case RpcSet set:
                WriteSet(writer, set.Items, depth);
                return;
            case Delegate:
                throw Unsupported($"a value of type {value.GetType().Name} cannot be sent");
            case IDictionary dictionary:
                WriteDictionary(writer, dictionary, depth);
                return;
        }
        var type = value.GetType();
        if (IsSet(type))
        {
            WriteSet(writer, ((IEnumerable)value).Cast<object?>(), depth);
            return;
        }
        if (value is IEnumerable sequence)
        {
            writer.WriteStartArray();
            foreach (var item in sequence)
            {
                Write(writer, item, depth + 1);
            }
            writer.WriteEndArray();
            return;
        }
        if (type.IsPointer || type == typeof(IntPtr) || type == typeof(UIntPtr))
        {
            throw Unsupported($"a value of type {type.Name} cannot be sent");
        }
        // Other objects: their JSON form, then as plain JSON.
        JsonElement plain;
        try
        {
            plain = JsonSerializer.SerializeToElement(value, type, WorkflowRunner.DefaultJson);
        }
        catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
        {
            throw Unsupported($"a value of type {type.Name} cannot be sent: {error.Message}");
        }
        WritePlain(writer, plain, depth + 1);
    }

    private static bool IsSet(Type type) =>
        type.GetInterfaces().Any(i => i.IsGenericType && (i.GetGenericTypeDefinition() == typeof(ISet<>) || i.GetGenericTypeDefinition() == typeof(IReadOnlySet<>)));

    private static void WriteSet(Utf8JsonWriter writer, IEnumerable<object?> items, int depth)
    {
        Tagged(writer, "set");
        writer.WriteStartArray("v");
        foreach (var item in items)
        {
            Write(writer, item, depth + 1);
        }
        writer.WriteEndArray();
        writer.WriteEndObject();
    }

    private static void WriteDictionary(Utf8JsonWriter writer, IDictionary dictionary, int depth)
    {
        var entries = new List<DictionaryEntry>();
        var stringKeys = true;
        foreach (DictionaryEntry entry in dictionary)
        {
            entries.Add(entry);
            stringKeys &= entry.Key is string;
        }
        if (!stringKeys)
        {
            Tagged(writer, "map");
            writer.WriteStartArray("v");
            foreach (var entry in entries)
            {
                writer.WriteStartArray();
                Write(writer, entry.Key, depth + 1);
                Write(writer, entry.Value, depth + 1);
                writer.WriteEndArray();
            }
            writer.WriteEndArray();
            writer.WriteEndObject();
            return;
        }
        var wrapped = entries.Any(e => (string)e.Key == Tag);
        if (wrapped)
        {
            Tagged(writer, "object");
            writer.WritePropertyName("v");
        }
        writer.WriteStartObject();
        foreach (var entry in entries)
        {
            writer.WritePropertyName((string)entry.Key);
            Write(writer, entry.Value, depth + 1);
        }
        writer.WriteEndObject();
        if (wrapped)
        {
            writer.WriteEndObject();
        }
    }

    /// <summary>Writes plain JSON as tagged JSON: objects with a <c>$opngw</c> key wrapped,
    /// integers beyond ±(2^53 − 1) as bigint tags.</summary>
    private static void WritePlain(Utf8JsonWriter writer, JsonElement value, int depth)
    {
        if (depth > MaxDepth)
        {
            throw Unsupported("the value nests deeper than 256 levels");
        }
        switch (value.ValueKind)
        {
            case JsonValueKind.Object:
                var wrapped = value.TryGetProperty(Tag, out _);
                if (wrapped)
                {
                    Tagged(writer, "object");
                    writer.WritePropertyName("v");
                }
                writer.WriteStartObject();
                foreach (var p in value.EnumerateObject())
                {
                    writer.WritePropertyName(p.Name);
                    WritePlain(writer, p.Value, depth + 1);
                }
                writer.WriteEndObject();
                if (wrapped)
                {
                    writer.WriteEndObject();
                }
                return;
            case JsonValueKind.Array:
                writer.WriteStartArray();
                foreach (var item in value.EnumerateArray())
                {
                    WritePlain(writer, item, depth + 1);
                }
                writer.WriteEndArray();
                return;
            case JsonValueKind.Number when Json.IsIntegerText(value.GetRawText()) && Json.TryGetBigInteger(value, out var n):
                WriteInteger(writer, n);
                return;
            default:
                value.WriteTo(writer);
                return;
        }
    }

    /// <summary>Reads tagged JSON into the generic value: <see langword="null"/>,
    /// <see cref="bool"/>, <see cref="long"/> (integers) or <see cref="double"/>, strings,
    /// <c>List&lt;object?&gt;</c>, <c>Dictionary&lt;string, object?&gt;</c>,
    /// <see cref="BigInteger"/> (bigint), <c>byte[]</c> (bytes), <see cref="DateTimeOffset"/>
    /// (date), <see cref="Undefined"/>, <see cref="RpcMap"/>, <see cref="RpcSet"/> and
    /// <see cref="ObjectException"/> (error). Throws <see cref="UnsupportedException"/> for an
    /// unknown or broken tag.</summary>
    public static object? Decode(JsonElement value)
    {
        switch (value.ValueKind)
        {
            case JsonValueKind.Null or JsonValueKind.Undefined:
                return null;
            case JsonValueKind.True:
                return true;
            case JsonValueKind.False:
                return false;
            case JsonValueKind.String:
                return value.GetString();
            case JsonValueKind.Number:
                return value.TryGetInt64(out var l) && Json.IsIntegerText(value.GetRawText()) ? l : (object)value.GetDouble();
            case JsonValueKind.Array:
                return value.EnumerateArray().Select(Decode).ToList();
        }
        if (!value.TryGetProperty(Tag, out var tag))
        {
            return value.EnumerateObject().ToDictionary(p => p.Name, p => Decode(p.Value), StringComparer.Ordinal);
        }
        if (tag.ValueKind != JsonValueKind.String)
        {
            throw Unsupported($"the tag {tag.GetRawText()} is not a string");
        }
        value.TryGetProperty("v", out var v);
        switch (tag.GetString())
        {
            case "bigint":
                if (v.ValueKind == JsonValueKind.String && Json.IsIntegerText(v.GetString()!)
                    && BigInteger.TryParse(v.GetString(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var big))
                {
                    return big;
                }
                throw Unsupported($"bigint {(v.ValueKind == JsonValueKind.Undefined ? "without a value" : v.GetRawText())}");
            case "bytes":
                if (v.ValueKind == JsonValueKind.String && v.TryGetBytesFromBase64(out var bytes))
                {
                    return bytes;
                }
                throw Unsupported("bytes without base64 text");
            case "date":
                if (v.ValueKind == JsonValueKind.Number && v.TryGetDouble(out var ms))
                {
                    return DateTimeOffset.FromUnixTimeMilliseconds((long)Math.Floor(ms));
                }
                throw Unsupported("date without a number");
            case "undefined":
                return Undefined.Value;
            case "map":
                if (v.ValueKind != JsonValueKind.Array)
                {
                    throw Unsupported("map without entries");
                }
                var entries = new List<KeyValuePair<object?, object?>>();
                foreach (var pair in v.EnumerateArray())
                {
                    if (pair.ValueKind != JsonValueKind.Array || pair.GetArrayLength() != 2)
                    {
                        throw Unsupported("a map entry is not a [key, value] pair");
                    }
                    entries.Add(new(Decode(pair[0]), Decode(pair[1])));
                }
                return new RpcMap(entries);
            case "set":
                if (v.ValueKind != JsonValueKind.Array)
                {
                    throw Unsupported("set without items");
                }
                return new RpcSet(v.EnumerateArray().Select(Decode).ToList());
            case "error":
                return new ObjectException(Json.Text(value, "name") ?? "Error", value.TryGetProperty("message", out var m) && m.ValueKind == JsonValueKind.String ? m.GetString()! : "");
            case "object":
                if (v.ValueKind != JsonValueKind.Object)
                {
                    throw Unsupported("object tag without an object");
                }
                return v.EnumerateObject().ToDictionary(p => p.Name, p => Decode(p.Value), StringComparer.Ordinal);
            default:
                throw Unsupported($"unknown tag {tag.GetRawText()}");
        }
    }

    /// <summary>Reads tagged JSON into <typeparamref name="T"/> through <see cref="JsonSerializer"/>:
    /// bytes as base64 text (which reads into <c>byte[]</c>), dates as RFC 3339 text
    /// (<see cref="DateTimeOffset"/>), bigints as numbers (<see cref="long"/>,
    /// <see cref="BigInteger"/> needs a converter), undefined as <c>null</c>, maps with string
    /// keys as objects (others as <c>[key, value]</c> pairs), sets as arrays and errors as
    /// <c>{"name", "message"}</c>. Throws <see cref="UnsupportedException"/> for a broken tag and
    /// <see cref="InvalidRequestException"/> when the value does not fit.</summary>
    public static T? Decode<T>(JsonElement value, JsonSerializerOptions? options = null)
    {
        var plain = Transport.WriteJson(writer => Plain(writer, value));
        try
        {
            return JsonSerializer.Deserialize<T>(plain, options ?? WorkflowRunner.DefaultJson);
        }
        catch (JsonException error)
        {
            throw new InvalidRequestException($"the value does not decode into {typeof(T).Name}: {error.Message}");
        }
    }

    /// <summary>Reads tagged JSON into a value of <paramref name="type"/>, as
    /// <see cref="Decode{T}"/> does (class hosts use it for the parameters of RPC
    /// methods).</summary>
    public static object? Decode(JsonElement value, Type type, JsonSerializerOptions? options = null)
    {
        ArgumentNullException.ThrowIfNull(type);
        var plain = Transport.WriteJson(writer => Plain(writer, value));
        try
        {
            return JsonSerializer.Deserialize(plain, type, options ?? WorkflowRunner.DefaultJson);
        }
        catch (JsonException error)
        {
            throw new InvalidRequestException($"the value does not decode into {type.Name}: {error.Message}");
        }
    }

    /// <summary>Writes tagged JSON as plain JSON for <see cref="JsonSerializer"/>.</summary>
    private static void Plain(Utf8JsonWriter writer, JsonElement value)
    {
        switch (value.ValueKind)
        {
            case JsonValueKind.Array:
                writer.WriteStartArray();
                foreach (var item in value.EnumerateArray())
                {
                    Plain(writer, item);
                }
                writer.WriteEndArray();
                return;
            case JsonValueKind.Object:
                break;
            case JsonValueKind.Undefined:
                writer.WriteNullValue();
                return;
            default:
                value.WriteTo(writer);
                return;
        }
        if (!value.TryGetProperty(Tag, out var tag))
        {
            PlainObject(writer, value);
            return;
        }
        value.TryGetProperty("v", out var v);
        switch (tag.ValueKind == JsonValueKind.String ? tag.GetString() : null)
        {
            case "bigint":
                if (v.ValueKind != JsonValueKind.String || !Json.IsIntegerText(v.GetString()!) || !BigInteger.TryParse(v.GetString(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out _))
                {
                    throw Unsupported("bigint without a decimal");
                }
                writer.WriteRawValue(v.GetString()!.Trim(), skipInputValidation: true);
                return;
            case "bytes":
                v.WriteTo(writer);
                return;
            case "date":
                if (v.ValueKind != JsonValueKind.Number || !v.TryGetDouble(out var ms))
                {
                    throw Unsupported("date without a number");
                }
                writer.WriteStringValue(DateTimeOffset.FromUnixTimeMilliseconds((long)Math.Floor(ms)));
                return;
            case "undefined":
                writer.WriteNullValue();
                return;
            case "map":
                PlainMap(writer, v);
                return;
            case "set":
                Plain(writer, v);
                return;
            case "error":
                writer.WriteStartObject();
                writer.WriteString("name", Json.Text(value, "name") ?? "Error");
                writer.WriteString("message", value.TryGetProperty("message", out var m) && m.ValueKind == JsonValueKind.String ? m.GetString() : "");
                writer.WriteEndObject();
                return;
            case "object":
                if (v.ValueKind != JsonValueKind.Object)
                {
                    throw Unsupported("object tag without an object");
                }
                PlainObject(writer, v);
                return;
            default:
                throw Unsupported($"unknown tag {tag.GetRawText()}");
        }
    }

    private static void PlainObject(Utf8JsonWriter writer, JsonElement value)
    {
        writer.WriteStartObject();
        foreach (var p in value.EnumerateObject())
        {
            writer.WritePropertyName(p.Name);
            Plain(writer, p.Value);
        }
        writer.WriteEndObject();
    }

    private static void PlainMap(Utf8JsonWriter writer, JsonElement pairs)
    {
        if (pairs.ValueKind != JsonValueKind.Array)
        {
            throw Unsupported("map without entries");
        }
        var stringKeys = true;
        foreach (var pair in pairs.EnumerateArray())
        {
            if (pair.ValueKind != JsonValueKind.Array || pair.GetArrayLength() != 2)
            {
                throw Unsupported("a map entry is not a [key, value] pair");
            }
            stringKeys &= pair[0].ValueKind == JsonValueKind.String;
        }
        if (stringKeys)
        {
            writer.WriteStartObject();
            foreach (var pair in pairs.EnumerateArray())
            {
                writer.WritePropertyName(pair[0].GetString()!);
                Plain(writer, pair[1]);
            }
            writer.WriteEndObject();
            return;
        }
        writer.WriteStartArray();
        foreach (var pair in pairs.EnumerateArray())
        {
            writer.WriteStartArray();
            Plain(writer, pair[0]);
            Plain(writer, pair[1]);
            writer.WriteEndArray();
        }
        writer.WriteEndArray();
    }
}
