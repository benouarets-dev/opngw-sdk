using System.Globalization;
using System.Text.RegularExpressions;

namespace Opngw.Sdk.Dev;

/// <summary>The first and last byte of a range.</summary>
internal readonly record struct ByteRange(long Start, long End);

/// <summary>A request's conditions on an object (<c>if-match</c>, <c>if-none-match</c>,
/// <c>if-unmodified-since</c>, <c>if-modified-since</c>), checked like the bindings proxy: RFC
/// 9110's order, dates to the second, a date condition needs an object.</summary>
internal sealed partial record Conditions(string IfMatch, string IfNoneMatch, string IfUnmodifiedSince, string IfModifiedSince)
{
    [GeneratedRegex("^bytes=([0-9]*)-([0-9]*)$")]
    private static partial Regex RangePattern();

    public static Conditions Of(IReadOnlyDictionary<string, string> headers) => new(
        headers.GetValueOrDefault("if-match", ""),
        headers.GetValueOrDefault("if-none-match", ""),
        headers.GetValueOrDefault("if-unmodified-since", ""),
        headers.GetValueOrDefault("if-modified-since", ""));

    public bool Empty => IfMatch.Length == 0 && IfNoneMatch.Length == 0 && IfUnmodifiedSince.Length == 0 && IfModifiedSince.Length == 0;

    private static bool EtagListed(string list, string etag)
    {
        foreach (var item in list.Split(','))
        {
            var t = item.Trim();
            if (t == "*")
            {
                return true;
            }
            if (t.StartsWith("W/", StringComparison.Ordinal))
            {
                t = t[2..];
            }
            if (t.Trim('"') == etag)
            {
                return true;
            }
        }
        return false;
    }

    /// <summary>0 when the conditions hold, else 412, or 304 on a read.</summary>
    /// <param name="current">The object's current version (<see langword="null"/> for none).</param>
    /// <param name="write">Whether the request writes (a failed if-none-match is then 412).</param>
    public int Evaluate(StoredObject? current, bool write)
    {
        long unmodified = -1;
        long modified = -1;
        if (IfUnmodifiedSince.Length > 0)
        {
            unmodified = DevUtil.HttpSeconds(IfUnmodifiedSince, "if-unmodified-since");
        }
        if (IfModifiedSince.Length > 0)
        {
            modified = DevUtil.HttpSeconds(IfModifiedSince, "if-modified-since");
        }
        var uploaded = current is null ? 0 : (long)Math.Floor(current.Uploaded / 1000.0);
        if (IfMatch.Length > 0)
        {
            if (current is null || !EtagListed(IfMatch, current.Etag))
            {
                return 412;
            }
        }
        else if (unmodified >= 0 && (current is null || uploaded > unmodified))
        {
            return 412;
        }
        var notModified = write ? 412 : 304;
        if (IfNoneMatch.Length > 0)
        {
            if (current is not null && EtagListed(IfNoneMatch, current.Etag))
            {
                return notModified;
            }
        }
        else if (modified >= 0 && (current is null || uploaded <= modified))
        {
            return notModified;
        }
        return 0;
    }

    /// <summary>Reads <c>bytes=a-b</c>, <c>bytes=a-</c> or <c>bytes=-n</c> against a size: the
    /// first and last byte, or <see langword="null"/> when it cannot be satisfied.</summary>
    public static ByteRange? ParseRange(string header, long size)
    {
        var m = RangePattern().Match(header.Trim());
        if (!m.Success || (m.Groups[1].Length == 0 && m.Groups[2].Length == 0))
        {
            return null;
        }
        long start;
        long end;
        if (m.Groups[1].Length == 0)
        {
            if (!long.TryParse(m.Groups[2].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var suffix))
            {
                return null;
            }
            start = Math.Max(0, size - suffix);
            end = size - 1;
        }
        else
        {
            if (!long.TryParse(m.Groups[1].Value, NumberStyles.None, CultureInfo.InvariantCulture, out start))
            {
                return null;
            }
            end = size - 1;
            if (m.Groups[2].Length > 0)
            {
                if (!long.TryParse(m.Groups[2].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var last))
                {
                    return null;
                }
                end = Math.Min(last, size - 1);
            }
        }
        return start >= size || end < start ? null : new ByteRange(start, end);
    }
}
