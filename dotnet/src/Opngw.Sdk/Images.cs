using System.Globalization;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>An error of the image engine, like Cloudflare's <c>ImagesError</c> (opngw ADR-0131
/// §2): <see cref="ImagesCode"/> is Cloudflare's number (9401 bad options, 9412 not an image, 9413
/// too large, 9432 not supported, 9520 input format, …), <see cref="OpngwException.Code"/> the
/// RPC's <c>images_&lt;number&gt;</c>, and <see cref="Message"/> reads
/// <c>IMAGES_TRANSFORM_ERROR &lt;number&gt;: &lt;message&gt;</c>.</summary>
public sealed class ImagesException(int imagesCode, string message, int status = 0, string? binding = null)
    : OpngwException(message, "images_" + imagesCode.ToString(CultureInfo.InvariantCulture), status, binding)
{
    /// <summary>Cloudflare's number (9401, 9412, 9413, 9432, …).</summary>
    public int ImagesCode { get; } = imagesCode;

    /// <summary><c>IMAGES_TRANSFORM_ERROR &lt;number&gt;: &lt;message&gt;</c>, as Cloudflare's.</summary>
    public override string Message => $"IMAGES_TRANSFORM_ERROR {ImagesCode.ToString(CultureInfo.InvariantCulture)}: {Detail}";
}

/// <summary>What <see cref="ImagesBinding.InfoAsync(byte[], CancellationToken)"/> returns; an SVG
/// image has its <see cref="Format"/> only.</summary>
public sealed record ImageInfo
{
    /// <summary>The MIME type (<c>image/png</c>, <c>image/svg+xml</c>, …).</summary>
    public required string Format { get; init; }

    /// <summary>The size in bytes.</summary>
    public long? FileSize { get; init; }

    /// <summary>The width in pixels.</summary>
    public int? Width { get; init; }

    /// <summary>The height in pixels.</summary>
    public int? Height { get; init; }
}

/// <summary>Options of <see cref="ImageTransformer.Draw(byte[], ImageDrawOptions?)"/>, like
/// Cloudflare's <c>ImageDrawOptions</c>.</summary>
public sealed record ImageDrawOptions
{
    /// <summary>0–1.</summary>
    public double? Opacity { get; init; }

    /// <summary><see langword="true"/>, <c>"x"</c> or <c>"y"</c>: tiles the overlay.</summary>
    public object? Repeat { get; init; }

    /// <summary>Pixels from the top edge.</summary>
    public int? Top { get; init; }

    /// <summary>Pixels from the left edge.</summary>
    public int? Left { get; init; }

    /// <summary>Pixels from the bottom edge.</summary>
    public int? Bottom { get; init; }

    /// <summary>Pixels from the right edge.</summary>
    public int? Right { get; init; }

    /// <summary>Only <c>over</c> (the default) is supported; others are refused with 9432.</summary>
    public string? Composite { get; init; }
}

/// <summary>Options of <see cref="ImageTransformer.OutputAsync(ImageOutput, CancellationToken)"/>,
/// like Cloudflare's <c>ImageOutputOptions</c>.</summary>
public sealed record ImageOutput
{
    /// <summary>A MIME type (<c>image/avif</c>, <c>image/webp</c>, <c>image/jpeg</c>,
    /// <c>image/png</c>, <c>image/gif</c>) or its short name (<c>avif</c>, <c>webp</c>,
    /// <c>jpeg</c>/<c>jpg</c>, <c>png</c>, <c>gif</c>).</summary>
    public required string Format { get; init; }

    /// <summary>1–100.</summary>
    public int? Quality { get; init; }

    /// <summary>A CSS color for transparent areas.</summary>
    public string? Background { get; init; }

    /// <summary>Whether animations are kept.</summary>
    public bool? Anim { get; init; }
}

/// <summary>The image <see cref="ImageTransformer.OutputAsync(ImageOutput, CancellationToken)"/>
/// returns.</summary>
public sealed class ImageResult
{
    private readonly byte[] _data;

    internal ImageResult(byte[] data, string contentType)
    {
        _data = data;
        ContentType = contentType;
    }

    /// <summary>The image's MIME type.</summary>
    public string ContentType { get; }

    /// <summary>The image's bytes.</summary>
    public ReadOnlyMemory<byte> Bytes => _data;

    /// <summary>The image as a read-only stream (Cloudflare's <c>image()</c>).</summary>
    public Stream Image() => new MemoryStream(_data, writable: false);
}

/// <summary>A chain of transformations on one input (Cloudflare's <c>ImageTransformer</c>):
/// <see cref="Transform"/> and <see cref="Draw(byte[], ImageDrawOptions?)"/> add steps,
/// <see cref="OutputAsync(ImageOutput, CancellationToken)"/> runs them.</summary>
public sealed class ImageTransformer
{
    private static readonly JsonSerializerOptions OptionJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly ImagesBinding _binding;
    private readonly object _input;
    private readonly List<JsonElement> _transforms = [];
    private readonly List<(object Source, ImageDrawOptions Options)> _draws = [];
    private byte[]? _data;

    internal ImageTransformer(ImagesBinding binding, object input)
    {
        _binding = binding;
        _input = input;
    }

    /// <summary>Adds a transformation with Cloudflare's options as any object
    /// <see cref="JsonSerializer"/> writes to a JSON object: <c>new { width = 200, fit = "cover" }</c>,
    /// a dictionary or a <see cref="JsonElement"/> (<c>width</c>, <c>height</c>, <c>fit</c>,
    /// <c>gravity</c>, <c>rotate</c>, <c>blur</c>, …).</summary>
    public ImageTransformer Transform(object transform)
    {
        ArgumentNullException.ThrowIfNull(transform);
        JsonElement element;
        try
        {
            element = transform is JsonElement e ? e.Clone() : JsonSerializer.SerializeToElement(transform, transform.GetType(), OptionJson);
        }
        catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
        {
            throw new ImagesException(9401, "a transform is not JSON: " + error.Message, 0, _binding.Name);
        }
        if (element.ValueKind != JsonValueKind.Object)
        {
            throw new ImagesException(9401, "a transform is a JSON object", 0, _binding.Name);
        }
        _transforms.Add(element);
        return this;
    }

    private ImageTransformer AddDraw(object source, ImageDrawOptions? options)
    {
        ArgumentNullException.ThrowIfNull(source);
        _draws.Add((source, options ?? new ImageDrawOptions()));
        return this;
    }

    /// <summary>Draws an image over this one.</summary>
    public ImageTransformer Draw(byte[] image, ImageDrawOptions? options = null) => AddDraw(image, options);

    /// <summary>Draws an image read from a stream over this one.</summary>
    public ImageTransformer Draw(Stream image, ImageDrawOptions? options = null) => AddDraw(image, options);

    /// <summary>Draws another chain (its input with its transformations) over this one; a chain
    /// with draws of its own is refused with 9432.</summary>
    public ImageTransformer Draw(ImageTransformer image, ImageDrawOptions? options = null) => AddDraw(image, options);

    internal async Task<byte[]> BytesAsync(CancellationToken cancellationToken)
    {
        _data ??= await ImagesBinding.ReadAsync(_binding.Name, _input, cancellationToken).ConfigureAwait(false);
        return _data;
    }

    private static readonly Dictionary<string, string> Formats = new(StringComparer.Ordinal)
    {
        ["avif"] = "image/avif",
        ["webp"] = "image/webp",
        ["jpeg"] = "image/jpeg",
        ["jpg"] = "image/jpeg",
        ["png"] = "image/png",
        ["gif"] = "image/gif",
    };

    /// <summary>The MIME type of an output format; <c>rgb</c>, <c>rgba</c> (9432) and unknown
    /// formats (9401) are refused.</summary>
    internal static string MimeType(string? format, string binding)
    {
        if (string.IsNullOrEmpty(format))
        {
            throw new ImagesException(9401, "output format is missing", 0, binding);
        }
        var f = format.ToLowerInvariant();
        if (Formats.TryGetValue(f, out var mime))
        {
            return mime;
        }
        if (Formats.ContainsValue(f))
        {
            return f;
        }
        if (f is "rgb" or "rgba")
        {
            throw new ImagesException(9432, $"output format {format} is not supported", 0, binding);
        }
        throw new ImagesException(9401, $"unknown output format {format}", 0, binding);
    }

    /// <summary>Runs the chain in <paramref name="format"/> (a MIME type or <c>avif</c>,
    /// <c>webp</c>, …).</summary>
    public Task<ImageResult> OutputAsync(string format, CancellationToken cancellationToken = default) =>
        OutputAsync(new ImageOutput { Format = format }, cancellationToken);

    /// <summary>Runs the chain: the image in the output's format. Throws
    /// <see cref="ImagesException"/> for the engine's refusals (and, before a call, 9432 for
    /// <c>rgb</c>/<c>rgba</c>, a composite other than <c>over</c> or nested draws, 9401 for an
    /// unknown format).</summary>
    public async Task<ImageResult> OutputAsync(ImageOutput output, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(output);
        var mime = MimeType(output.Format, _binding.Name);
        foreach (var (source, options) in _draws)
        {
            if (options.Composite is not (null or "over"))
            {
                throw new ImagesException(9432, $"composite {options.Composite} is not supported", 0, _binding.Name);
            }
            if (source is ImageTransformer { _draws.Count: > 0 })
            {
                throw new ImagesException(9432, "nested draws are not supported", 0, _binding.Name);
            }
        }
        var parts = new List<byte[]>(_draws.Count);
        foreach (var (source, _) in _draws)
        {
            parts.Add(source is ImageTransformer chain
                ? await chain.BytesAsync(cancellationToken).ConfigureAwait(false)
                : await ImagesBinding.ReadAsync(_binding.Name, source, cancellationToken).ConfigureAwait(false));
        }
        var wire = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WriteStartArray("transforms");
            foreach (var t in _transforms)
            {
                t.WriteTo(w);
            }
            w.WriteEndArray();
            w.WriteStartArray("draws");
            for (var i = 0; i < _draws.Count; i++)
            {
                var (source, o) = _draws[i];
                w.WriteStartObject();
                w.WriteString("image", "draw-" + i.ToString(CultureInfo.InvariantCulture));
                w.WriteStartArray("transforms");
                if (source is ImageTransformer chain)
                {
                    foreach (var t in chain._transforms)
                    {
                        t.WriteTo(w);
                    }
                }
                w.WriteEndArray();
                if (o.Opacity is { } opacity)
                {
                    w.WriteNumber("opacity", opacity);
                }
                if (o.Repeat is { } repeat)
                {
                    w.WritePropertyName("repeat");
                    JsonSerializer.Serialize(w, repeat, repeat.GetType(), OptionJson);
                }
                foreach (var (name, value) in new[] { ("top", o.Top), ("left", o.Left), ("bottom", o.Bottom), ("right", o.Right) })
                {
                    if (value is { } v)
                    {
                        w.WriteNumber(name, v);
                    }
                }
                w.WriteEndObject();
            }
            w.WriteEndArray();
            w.WriteStartObject("output");
            w.WriteString("format", mime);
            if (output.Quality is { } quality)
            {
                w.WriteNumber("quality", quality);
            }
            if (output.Background is { } background)
            {
                w.WriteString("background", background);
            }
            if (output.Anim is { } anim)
            {
                w.WriteBoolean("anim", anim);
            }
            w.WriteEndObject();
            w.WriteEndObject();
        });
        var image = await BytesAsync(cancellationToken).ConfigureAwait(false);
        return await _binding.TransformAsync(wire, image, parts, mime, cancellationToken).ConfigureAwait(false);
    }
}

/// <summary>An images binding (kind <c>images</c>), Cloudflare's <c>env.IMAGES</c> (opngw
/// ADR-0131 §2): <see cref="InfoAsync(byte[], CancellationToken)"/> and the chain
/// <c>Input(image).Transform(…).Draw(…).OutputAsync(…)</c>; opngw's control plane runs the image
/// engine. Thread-safe.
/// <code>
/// var images = env.Images("media");
/// var result = await images.Input(data).Transform(new { width = 200, fit = "cover" }).OutputAsync("webp");
/// result.ContentType; result.Bytes;
/// </code></summary>
public sealed partial class ImagesBinding
{
    private readonly Env _env;
    private readonly BindingConfig _config;

    internal ImagesBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    [GeneratedRegex(@"^images_(\d+)\z")]
    private static partial Regex ImagesCode();

    internal static async Task<byte[]> ReadAsync(string binding, object image, CancellationToken cancellationToken)
    {
        switch (image)
        {
            case byte[] bytes:
                return bytes;
            case Stream stream:
                using (var buffer = new MemoryStream())
                {
                    await stream.CopyToAsync(buffer, cancellationToken).ConfigureAwait(false);
                    return buffer.ToArray();
                }
            default:
                throw ErrorMap.Invalid(binding, "an image is a byte[] or a Stream");
        }
    }

    /// <summary>Format, size and dimensions of an image (SVG: the format only).</summary>
    public async Task<ImageInfo> InfoAsync(byte[] image, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(image);
        var content = new ByteArrayContent(image);
        content.Headers.TryAddWithoutValidation("Content-Type", "application/octet-stream");
        var response = await PostAsync("info", content, cancellationToken).ConfigureAwait(false);
        using var doc = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
        var root = doc.RootElement;
        var format = Json.Text(root, "format")
            ?? throw new UnavailableException("the answer is not the expected JSON object", "unavailable", 200, Name);
        return new ImageInfo
        {
            Format = format,
            FileSize = Json.TryGet(root, "fileSize", out var size) && Json.TryGetInt64(size, out var s) ? s : null,
            Width = Json.TryGet(root, "width", out var width) && width.ValueKind == JsonValueKind.Number && width.TryGetInt32(out var w) ? w : null,
            Height = Json.TryGet(root, "height", out var height) && height.ValueKind == JsonValueKind.Number && height.TryGetInt32(out var h) ? h : null,
        };
    }

    /// <summary>Format, size and dimensions of an image read from a stream.</summary>
    public async Task<ImageInfo> InfoAsync(Stream image, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(image);
        return await InfoAsync(await ReadAsync(Name, image, cancellationToken).ConfigureAwait(false), cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Starts a chain of transformations on an image.</summary>
    public ImageTransformer Input(byte[] image)
    {
        ArgumentNullException.ThrowIfNull(image);
        return new ImageTransformer(this, image);
    }

    /// <summary>Starts a chain of transformations on an image read from a stream (when the chain
    /// runs).</summary>
    public ImageTransformer Input(Stream image)
    {
        ArgumentNullException.ThrowIfNull(image);
        return new ImageTransformer(this, image);
    }

    /// <summary>Text overlays are not supported on opngw: throws <see cref="ImagesException"/>
    /// 9432.</summary>
    public ImageTransformer Text(string content, object? options = null)
    {
        _ = content;
        _ = options;
        throw new ImagesException(9432, "text overlays are not supported", 0, Name);
    }

    internal async Task<ImageResult> TransformAsync(byte[] wire, byte[] image, List<byte[]> draws, string mime, CancellationToken cancellationToken)
    {
        var boundary = "opngw-" + Guid.NewGuid().ToString("N");
        using var body = new MemoryStream();
        void Part(string name, string contentType, byte[] data, bool filename)
        {
            var disposition = $"form-data; name=\"{name}\"" + (filename ? $"; filename=\"{name}\"" : "");
            var head = Encoding.UTF8.GetBytes($"--{boundary}\r\nContent-Disposition: {disposition}\r\nContent-Type: {contentType}\r\n\r\n");
            body.Write(head);
            body.Write(data);
            body.Write("\r\n"u8);
        }
        Part("options", "application/json", wire, false);
        Part("image", "application/octet-stream", image, true);
        for (var i = 0; i < draws.Count; i++)
        {
            Part("draw-" + i.ToString(CultureInfo.InvariantCulture), "application/octet-stream", draws[i], true);
        }
        body.Write(Encoding.UTF8.GetBytes($"--{boundary}--\r\n"));
        var content = new ByteArrayContent(body.ToArray());
        content.Headers.TryAddWithoutValidation("Content-Type", $"multipart/form-data; boundary={boundary}");
        var response = await PostAsync("transform", content, cancellationToken).ConfigureAwait(false);
        var contentType = Transport.Header(response, "content-type");
        var data = await Transport.ReadBytesAsync(response, Name, cancellationToken).ConfigureAwait(false);
        return new ImageResult(data, string.IsNullOrEmpty(contentType) ? mime : contentType);
    }

    private async Task<HttpResponseMessage> PostAsync(string op, HttpContent content, CancellationToken cancellationToken)
    {
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/images/{Uri.EscapeDataString(Name)}/{op}";
        var call = new RpcCall(HttpMethod.Post, url, Name) { Content = content };
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if ((int)response.StatusCode >= 300)
        {
            var error = await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
            var match = ImagesCode().Match(error.Code);
            if (match.Success && int.TryParse(match.Groups[1].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var code))
            {
                throw new ImagesException(code, error.Detail, error.Status, Name);
            }
            throw error;
        }
        return response;
    }

    /// <inheritdoc/>
    public override string ToString() => $"ImagesBinding({Name})";
}
