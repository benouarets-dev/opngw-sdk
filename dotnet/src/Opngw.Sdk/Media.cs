using System.Globalization;
using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>An error of a media transformation, like Cloudflare's <c>MediaError</c> (opngw
/// ADR-0131 §7): <see cref="MediaCode"/> is Cloudflare's number (9401 options, 9402 too large,
/// 9523 the job failed, …) and <see cref="OpngwException.Code"/> the RPC's
/// <c>media_&lt;number&gt;</c>.</summary>
public sealed class MediaException(int mediaCode, string message, int status = 0, string? binding = null)
    : OpngwException(message, "media_" + mediaCode.ToString(CultureInfo.InvariantCulture), status, binding)
{
    /// <summary>Cloudflare's number (9401, 9402, 9523, …).</summary>
    public int MediaCode { get; } = mediaCode;
}

/// <summary>The size of a media transformation's output (<c>transform</c> in Cloudflare's
/// binding); <see langword="null"/> members are not sent.</summary>
public sealed record MediaTransform
{
    /// <summary>10–2000 pixels.</summary>
    public int? Width { get; init; }

    /// <summary>10–2000 pixels.</summary>
    public int? Height { get; init; }

    /// <summary><c>contain</c>, <c>cover</c> or <c>scale-down</c>.</summary>
    public string? Fit { get; init; }
}

/// <summary>What a media transformation makes (<c>output</c> in Cloudflare's binding);
/// <see langword="null"/> members are not sent.</summary>
public sealed record MediaOutput
{
    /// <summary><c>video</c> (the default), <c>frame</c>, <c>spritesheet</c> or <c>audio</c>.</summary>
    public string? Mode { get; init; }

    /// <summary>Where to start, like <c>5s</c> or <c>2m</c>.</summary>
    public string? Time { get; init; }

    /// <summary>How long, like <c>5s</c>.</summary>
    public string? Duration { get; init; }

    /// <summary>The frames of a spritesheet (1–100).</summary>
    public int? ImageCount { get; init; }

    /// <summary><c>jpg</c> or <c>png</c> for frames, <c>m4a</c> for audio.</summary>
    public string? Format { get; init; }

    /// <summary>Whether a video keeps its audio.</summary>
    public bool? Audio { get; init; }
}

/// <summary>The output <see cref="MediaTransformer.OutputAsync"/> returns.</summary>
public sealed class MediaResult
{
    private readonly byte[] _data;

    internal MediaResult(byte[] data, string contentType)
    {
        _data = data;
        ContentType = contentType;
    }

    /// <summary>The output's MIME type (<c>video/mp4</c>, <c>image/jpeg</c>, <c>audio/mp4</c>, …).</summary>
    public string ContentType { get; }

    /// <summary>The output's bytes.</summary>
    public ReadOnlyMemory<byte> Bytes => _data;

    /// <summary>The output as a read-only stream (Cloudflare's <c>media()</c>).</summary>
    public Stream Media() => new MemoryStream(_data, writable: false);
}

/// <summary>One input of a media binding (Cloudflare's <c>MediaTransformer</c>):
/// <see cref="Transform"/> then <see cref="OutputAsync"/>. Single use, like Cloudflare's: a second
/// output is refused with 9401.</summary>
public sealed class MediaTransformer
{
    /// <summary>The largest input, 100 MB (Cloudflare's limit).</summary>
    internal const int MaxInput = 100_000_000;

    private static readonly string[] Modes = ["video", "frame", "spritesheet", "audio"];
    private static readonly string[] Fits = ["contain", "cover", "scale-down"];

    private readonly MediaBinding _binding;
    private readonly object _input;
    private MediaTransform _transform = new();
    private int _used;

    internal MediaTransformer(MediaBinding binding, object input)
    {
        _binding = binding;
        _input = input;
    }

    /// <summary>Sets the output's size.</summary>
    public MediaTransformer Transform(MediaTransform transform)
    {
        _transform = transform ?? new MediaTransform();
        return this;
    }

    /// <summary>Runs the transformation (a video without <paramref name="output"/>); options
    /// Cloudflare refuses and a used input are <see cref="MediaException"/> 9401 before a call, an
    /// input over 100 MB 9402.</summary>
    public async Task<MediaResult> OutputAsync(MediaOutput? output = null, CancellationToken cancellationToken = default)
    {
        output ??= new MediaOutput();
        if (Interlocked.Exchange(ref _used, 1) == 1)
        {
            throw Refused(9401, "the input was already used; call Input() again");
        }
        var options = Options(_transform, output);
        byte[] input;
        if (_input is byte[] bytes)
        {
            input = bytes;
        }
        else
        {
            using var buffer = new MemoryStream();
            var stream = (Stream)_input;
            var chunk = new byte[81920];
            int read;
            while ((read = await stream.ReadAsync(chunk, cancellationToken).ConfigureAwait(false)) > 0)
            {
                buffer.Write(chunk, 0, read);
                if (buffer.Length > MaxInput)
                {
                    break;
                }
            }
            input = buffer.ToArray();
        }
        if (input.Length > MaxInput)
        {
            throw Refused(9402, "the input is larger than 100 MB");
        }
        return await _binding.TransformAsync(options, input, cancellationToken).ConfigureAwait(false);
    }

    private MediaException Refused(int code, string message) => new(code, message, 0, _binding.Name);

    /// <summary>Cloudflare's checks (9401) and the wire form <c>{transform, output}</c>.</summary>
    private byte[] Options(MediaTransform t, MediaOutput o)
    {
        foreach (var (name, value) in new[] { ("width", t.Width), ("height", t.Height) })
        {
            if (value is < 10 or > 2000)
            {
                throw Refused(9401, name + " must be 10–2000");
            }
        }
        if (t.Fit is not null && !Fits.Contains(t.Fit))
        {
            throw Refused(9401, "fit must be contain, cover or scale-down");
        }
        var mode = o.Mode ?? "video";
        if (!Modes.Contains(mode))
        {
            throw Refused(9401, "mode must be video, frame, spritesheet or audio");
        }
        if (o.Format is not null)
        {
            var ok = mode == "frame" ? o.Format is "jpg" or "png" : mode == "audio" && o.Format == "m4a";
            if (!ok)
            {
                throw Refused(9401, "format is jpg or png for frames and m4a for audio");
            }
        }
        if (o.Audio == false && mode == "audio")
        {
            throw Refused(9401, "audio cannot be false in audio mode");
        }
        if (o.ImageCount is < 1 or > 100)
        {
            throw Refused(9401, "imageCount must be 1–100");
        }
        return Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WriteStartObject("transform");
            if (t.Width is { } width)
            {
                w.WriteNumber("width", width);
            }
            if (t.Height is { } height)
            {
                w.WriteNumber("height", height);
            }
            if (t.Fit is not null)
            {
                w.WriteString("fit", t.Fit);
            }
            w.WriteEndObject();
            w.WriteStartObject("output");
            if (o.Mode is not null)
            {
                w.WriteString("mode", o.Mode);
            }
            if (o.Time is not null)
            {
                w.WriteString("time", o.Time);
            }
            if (o.Duration is not null)
            {
                w.WriteString("duration", o.Duration);
            }
            if (o.ImageCount is { } count)
            {
                w.WriteNumber("imageCount", count);
            }
            if (o.Format is not null)
            {
                w.WriteString("format", o.Format);
            }
            if (o.Audio is { } audio)
            {
                w.WriteBoolean("audio", audio);
            }
            w.WriteEndObject();
            w.WriteEndObject();
        });
    }
}

/// <summary>A media binding (kind <c>media</c>), Cloudflare's Workers <c>env.MEDIA</c> (opngw
/// ADR-0131 §7): <c>Input(video).Transform(…).OutputAsync(…)</c>; opngw's control plane runs the
/// job in its transcoder. Refusals throw <see cref="MediaException"/> with Cloudflare's number.
/// Thread-safe.
/// <code>
/// var frame = await env.Media("MEDIA").Input(video)
///     .Transform(new MediaTransform { Width = 640, Fit = "cover" })
///     .OutputAsync(new MediaOutput { Mode = "frame", Time = "5s", Format = "jpg" });
/// </code></summary>
public sealed partial class MediaBinding
{
    private readonly Env _env;
    private readonly BindingConfig _config;

    internal MediaBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    [GeneratedRegex(@"^media_(\d+)\z")]
    private static partial Regex MediaCodeRegex();

    /// <summary>Starts a transformation of a video (or audio) input.</summary>
    public MediaTransformer Input(byte[] media)
    {
        ArgumentNullException.ThrowIfNull(media);
        return new MediaTransformer(this, media);
    }

    /// <summary>Starts a transformation of an input read from a stream when it is output.</summary>
    public MediaTransformer Input(Stream media)
    {
        ArgumentNullException.ThrowIfNull(media);
        return new MediaTransformer(this, media);
    }

    internal async Task<MediaResult> TransformAsync(byte[] options, byte[] input, CancellationToken cancellationToken)
    {
        var form = new Multipart();
        form.File("options", "application/json", options);
        form.File("input", "application/octet-stream", input);
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/media/{Uri.EscapeDataString(Name)}/transform";
        var call = new RpcCall(HttpMethod.Post, url, Name) { Content = form.Content() };
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if ((int)response.StatusCode >= 300)
        {
            var error = await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
            var match = MediaCodeRegex().Match(error.Code);
            if (match.Success && int.TryParse(match.Groups[1].Value, NumberStyles.None, CultureInfo.InvariantCulture, out var code))
            {
                throw new MediaException(code, error.Detail, error.Status, Name);
            }
            throw error;
        }
        var contentType = Transport.Header(response, "content-type");
        var data = await Transport.ReadBytesAsync(response, Name, cancellationToken).ConfigureAwait(false);
        return new MediaResult(data, string.IsNullOrEmpty(contentType) ? "application/octet-stream" : contentType);
    }

    /// <inheritdoc/>
    public override string ToString() => $"MediaBinding({Name})";
}
