using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace Opngw.Sdk.Dev;

/// <summary>An image's format and dimensions (0 × 0 for SVG).</summary>
internal sealed record SniffedImage(string Format, long Width, long Height);

/// <summary>The dev runtime's images binding, low fidelity like wrangler dev (opngw ADR-0131 §2):
/// info reads format and dimensions from PNG, JPEG, GIF and WebP headers (SVG: the format only);
/// transform passes the input through in its own format and refuses a conversion with 9432.</summary>
internal static partial class DevImages
{
    private const string Svg = "image/svg+xml";

    private static readonly Dictionary<string, string> Mime = new(StringComparer.Ordinal)
    {
        ["avif"] = "image/avif",
        ["webp"] = "image/webp",
        ["jpeg"] = "image/jpeg",
        ["jpg"] = "image/jpeg",
        ["png"] = "image/png",
        ["gif"] = "image/gif",
    };

    [GeneratedRegex("boundary=\"?([^\";]+)\"?")]
    private static partial Regex Boundary();

    [GeneratedRegex("name=\"([^\"]*)\"")]
    private static partial Regex Name();

    internal static DevFailure Fail(int status, int code, string message) =>
        new(status, "images_" + code.ToString(CultureInfo.InvariantCulture), message);

    private static long Be(byte[] b, int from, int n)
    {
        long v = 0;
        for (var i = 0; i < n; i++)
        {
            v = (v << 8) | b[from + i];
        }
        return v;
    }

    private static long Le(byte[] b, int from, int n)
    {
        long v = 0;
        for (var i = n - 1; i >= 0; i--)
        {
            v = (v << 8) | b[from + i];
        }
        return v;
    }

    private static bool Starts(byte[] b, int at, string latin1)
    {
        var want = Encoding.Latin1.GetBytes(latin1);
        return b.Length >= at + want.Length && b.AsSpan(at, want.Length).SequenceEqual(want);
    }

    /// <summary>Format, width and height from an image's header; <see langword="null"/> for no image.</summary>
    internal static SniffedImage? SniffImage(byte[] b)
    {
        if (b.Length >= 24 && Starts(b, 0, "\u0089PNG"))
        {
            return new SniffedImage("image/png", Be(b, 16, 4), Be(b, 20, 4));
        }
        if (b.Length >= 10 && (Starts(b, 0, "GIF87a") || Starts(b, 0, "GIF89a")))
        {
            return new SniffedImage("image/gif", Le(b, 6, 2), Le(b, 8, 2));
        }
        if (b.Length >= 30 && Starts(b, 0, "RIFF") && Starts(b, 8, "WEBP"))
        {
            if (Starts(b, 12, "VP8 "))
            {
                return new SniffedImage("image/webp", Le(b, 26, 2) & 0x3fff, Le(b, 28, 2) & 0x3fff);
            }
            if (Starts(b, 12, "VP8L"))
            {
                long w = 1 + (((b[22] & 0x3f) << 8) | b[21]);
                long h = 1 + (((b[24] & 0x0f) << 10) | (b[23] << 2) | ((b[22] & 0xc0) >> 6));
                return new SniffedImage("image/webp", w, h);
            }
            if (Starts(b, 12, "VP8X"))
            {
                return new SniffedImage("image/webp", 1 + Le(b, 24, 3), 1 + Le(b, 27, 3));
            }
            return null;
        }
        if (b.Length >= 4 && b[0] == 0xff && b[1] == 0xd8)
        {
            var i = 2;
            while (i + 9 <= b.Length)
            {
                if (b[i] != 0xff)
                {
                    return null;
                }
                int marker = b[i + 1];
                if (marker == 0xff)
                {
                    i += 1;
                }
                else if (marker == 0x01 || (marker >= 0xd0 && marker <= 0xd9))
                {
                    i += 2;
                }
                else if (marker is >= 0xc0 and <= 0xcf and not 0xc4 and not 0xc8 and not 0xcc)
                {
                    return new SniffedImage("image/jpeg", Be(b, i + 7, 2), Be(b, i + 5, 2));
                }
                else
                {
                    i += 2 + (int)Be(b, i + 2, 2);
                }
            }
            return null;
        }
        var text = Encoding.UTF8.GetString(b, 0, Math.Min(b.Length, 1024));
        if (text.StartsWith('﻿'))
        {
            text = text[1..];
        }
        text = text.TrimStart();
        if ((text.StartsWith("<?xml", StringComparison.Ordinal) || text.StartsWith("<svg", StringComparison.Ordinal) || text.StartsWith("<!--", StringComparison.Ordinal))
            && text.Contains("<svg", StringComparison.Ordinal))
        {
            return new SniffedImage(Svg, 0, 0);
        }
        return null;
    }

    private static SniffedImage SniffOrFail(byte[] b) =>
        SniffImage(b) ?? throw Fail(415, 9412, "the input is not a supported image");

    /// <summary>The parts of a multipart/form-data body by name.</summary>
    internal static Dictionary<string, byte[]> Multipart(string contentType, byte[] body)
    {
        var m = Boundary().Match(contentType);
        if (!contentType.StartsWith("multipart/form-data", StringComparison.OrdinalIgnoreCase) || !m.Success)
        {
            throw Fail(400, 9401, "the request is not multipart/form-data");
        }
        var delimiter = Encoding.UTF8.GetBytes("--" + m.Groups[1].Value);
        var parts = new Dictionary<string, byte[]>(StringComparer.Ordinal);
        var at = body.AsSpan().IndexOf(delimiter);
        if (at < 0)
        {
            return parts;
        }
        at += delimiter.Length;
        var blank = "\r\n\r\n"u8.ToArray();
        while (true)
        {
            var found = body.AsSpan(at).IndexOf(delimiter);
            var next = found < 0 ? -1 : at + found;
            var end = next < 0 ? body.Length : next;
            var chunk = body[at..end];
            if (Starts(chunk, 0, "--"))
            {
                break;
            }
            var from = Starts(chunk, 0, "\r\n") ? 2 : 0;
            var sepFound = chunk.AsSpan(from).IndexOf(blank);
            if (sepFound < 0)
            {
                throw Fail(400, 9401, "the multipart body is not valid");
            }
            var sep = from + sepFound;
            var head = Encoding.UTF8.GetString(chunk, from, sep - from);
            var dataEnd = chunk.Length;
            if (dataEnd - (sep + 4) >= 2 && chunk[dataEnd - 2] == '\r' && chunk[dataEnd - 1] == '\n')
            {
                dataEnd -= 2;
            }
            var name = Name().Match(head);
            if (name.Success)
            {
                parts[name.Groups[1].Value] = chunk[(sep + 4)..dataEnd];
            }
            if (next < 0)
            {
                break;
            }
            at = next + delimiter.Length;
        }
        return parts;
    }

    /// <summary><c>info</c> and <c>transform</c> of <c>POST /v1/images/{name}/…</c>.</summary>
    internal static Reply Serve(string tail, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (tail == "info")
        {
            var image = SniffOrFail(body);
            var info = new JsonObject { ["format"] = image.Format };
            if (image.Format != Svg)
            {
                info["fileSize"] = body.Length;
                info["width"] = image.Width;
                info["height"] = image.Height;
            }
            return new Reply(200, new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = "application/json" }, DevUtil.WriteBytes(info));
        }
        var parts = Multipart(headers.GetValueOrDefault("content-type", ""), body);
        JsonElement options;
        try
        {
            using var doc = JsonDocument.Parse(parts.GetValueOrDefault("options", []));
            options = doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            throw Fail(400, 9401, "the options part is not valid JSON");
        }
        var data = parts.GetValueOrDefault("image") ?? throw Fail(400, 9401, "the image part is missing");
        var sniffed = SniffOrFail(data);
        var wanted = options.ValueKind == JsonValueKind.Object
            && options.TryGetProperty("output", out var output)
            && output.ValueKind == JsonValueKind.Object
            && output.TryGetProperty("format", out var format)
            && format.ValueKind == JsonValueKind.String
                ? format.GetString()!.ToLowerInvariant()
                : "";
        wanted = Mime.GetValueOrDefault(wanted, wanted);
        if (sniffed.Format != Svg && sniffed.Format != wanted)
        {
            throw Fail(415, 9432, $"format conversion ({sniffed.Format} to {(wanted.Length == 0 ? "none" : wanted)}) needs opngw (the dev runtime is low fidelity)");
        }
        var h = new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = sniffed.Format };
        if (sniffed.Format != Svg)
        {
            h["x-opngw-images-width"] = sniffed.Width.ToString(CultureInfo.InvariantCulture);
            h["x-opngw-images-height"] = sniffed.Height.ToString(CultureInfo.InvariantCulture);
        }
        return new Reply(200, h, data);
    }
}
