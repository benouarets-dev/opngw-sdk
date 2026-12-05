using System.Globalization;
using System.Numerics;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>JSON helpers of the wire format. Integers beyond ±(2^53 − 1) travel as decimal
/// strings (ADR-0083); these read numbers and such strings exactly and write integers as exact
/// JSON numbers and floats with a fraction (<c>3.0</c>, so SQLite stores a REAL).</summary>
internal static class Json
{
    /// <summary>A string property, <see langword="null"/> when missing, not a string or empty.</summary>
    internal static string? Text(JsonElement obj, string name) =>
        obj.ValueKind == JsonValueKind.Object
        && obj.TryGetProperty(name, out var value)
        && value.ValueKind == JsonValueKind.String
        && value.GetString() is { Length: > 0 } text ? text : null;

    /// <summary>A property of an object, when the object has it.</summary>
    internal static bool TryGet(JsonElement obj, string name, out JsonElement value)
    {
        if (obj.ValueKind == JsonValueKind.Object && obj.TryGetProperty(name, out value))
        {
            return true;
        }
        value = default;
        return false;
    }

    /// <summary>Whether a number's text is an integer (no fraction, no exponent).</summary>
    internal static bool IsIntegerText(string text) => text.AsSpan().IndexOfAny(".eE") < 0;

    /// <summary>A JSON number or a decimal string as an exact 64-bit integer.</summary>
    internal static bool TryGetInt64(JsonElement value, out long result)
    {
        switch (value.ValueKind)
        {
            case JsonValueKind.Number:
                if (value.TryGetInt64(out result))
                {
                    return true;
                }
                if (value.TryGetDouble(out var d) && Math.Floor(d) == d && d >= long.MinValue && d < 9.2233720368547758E18)
                {
                    result = (long)d;
                    return true;
                }
                break;
            case JsonValueKind.String:
                return long.TryParse(value.GetString()!.Trim(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out result);
        }
        result = 0;
        return false;
    }

    /// <summary>A JSON number or a decimal string as an exact integer of any size.</summary>
    internal static bool TryGetBigInteger(JsonElement value, out BigInteger result)
    {
        var text = value.ValueKind switch
        {
            JsonValueKind.Number => value.GetRawText(),
            JsonValueKind.String => value.GetString()!.Trim(),
            _ => null,
        };
        if (text is not null && IsIntegerText(text))
        {
            return BigInteger.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out result);
        }
        result = BigInteger.Zero;
        return false;
    }

    /// <summary>Writes a float with a fraction or an exponent, so it stays a float on the other
    /// side. NaN and infinities have no JSON form.</summary>
    internal static void WriteFloat(Utf8JsonWriter writer, double value)
    {
        if (!double.IsFinite(value))
        {
            throw new ArgumentException($"cannot bind {value.ToString(CultureInfo.InvariantCulture)}");
        }
        var text = value.ToString("R", CultureInfo.InvariantCulture);
        if (IsIntegerText(text))
        {
            text += ".0";
        }
        writer.WriteRawValue(text, skipInputValidation: true);
    }
}
