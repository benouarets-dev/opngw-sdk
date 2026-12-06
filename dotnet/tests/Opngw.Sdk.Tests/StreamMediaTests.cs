using System.Text;

namespace Opngw.Sdk.Tests;

/// <summary>Stream and media bindings against the fake proxy (js/sdk/test/stream.test.ts).</summary>
public class StreamMediaTests
{
    private const string Base = "/v1/stream/STREAM/";

    private const string VideoJson =
        """{"id":"v1","creator":null,"meta":{"name":"talk"},"allowedOrigins":[],"requireSignedURLs":false,"readyToStream":true,"status":{"state":"ready","pctComplete":"100","errorReasonCode":"","errorReasonText":""},"duration":12.5,"size":1000,"input":{"width":640,"height":360},"maxDurationSeconds":-1,"watermark":{"id":"w1"}}""";

    private static Dictionary<string, BindingConfig> Bindings() =>
        FakeProxy.Bindings(("STREAM", "stream"), ("MEDIA", "media"), ("cache", "sqlite"));

    private static FakeAnswer Failure(int status, string code, int number) =>
        new(status, new { error = new { code, message = code + " happened", status = number } }, new Dictionary<string, string> { ["x-opngw-error"] = code });

    /// <summary>The parts of a multipart/form-data body by name.</summary>
    private static Dictionary<string, byte[]> Parts(string contentType, byte[] body)
    {
        const string marker = "boundary=";
        var boundary = Encoding.ASCII.GetBytes("--" + contentType[(contentType.IndexOf(marker, StringComparison.Ordinal) + marker.Length)..]);
        var parts = new Dictionary<string, byte[]>();
        var at = 0;
        while (true)
        {
            var start = body.AsSpan(at).IndexOf(boundary);
            Assert.True(start >= 0);
            at += start + boundary.Length;
            if (body.AsSpan(at).StartsWith("--"u8))
            {
                return parts;
            }
            at += 2;
            var headEnd = body.AsSpan(at).IndexOf("\r\n\r\n"u8);
            var head = Encoding.UTF8.GetString(body.AsSpan(at, headEnd));
            at += headEnd + 4;
            var next = body.AsSpan(at).IndexOf(boundary);
            var data = body.AsSpan(at, next - 2).ToArray();
            var name = head[(head.IndexOf("name=\"", StringComparison.Ordinal) + 6)..];
            parts[name[..name.IndexOf('"', StringComparison.Ordinal)]] = data;
            at += next - 2;
        }
    }

    [Fact]
    public void Accessors()
    {
        using var env = new FakeProxy().Env(Bindings());
        Assert.Contains("stream", BindingKind.All);
        Assert.Contains("media", BindingKind.All);
        Assert.Equal("STREAM", env.Stream("STREAM").Name);
        Assert.Equal("MEDIA", env.Media("MEDIA").Name);
        Assert.Throws<WrongKindException>(() => env.Stream("cache"));
        Assert.Throws<WrongKindException>(() => env.Media("STREAM"));
        Assert.Throws<BindingNotFoundException>(() => env.Stream("missing"));
    }

    [Fact]
    public async Task Stream_wire()
    {
        var proxy = new FakeProxy();
        proxy.On("*", Base, FakeAnswer.JsonText(VideoJson));
        proxy.On("DELETE", Base, FakeAnswer.JsonText("{}"));
        proxy.On("GET", Base + "videos", FakeAnswer.JsonText("[" + VideoJson + "]"));
        proxy.On("POST", Base + "direct_upload", FakeAnswer.JsonText("""{"uploadURL":"https://up","id":"v2","watermark":null,"scheduledDeletion":null}"""));
        proxy.On("POST", Base + "videos/v%201/token", FakeAnswer.JsonText("""{"token":"tok"}"""));
        proxy.On("*", Base + "videos/v%201/downloads", FakeAnswer.JsonText("""{"default":{"status":"ready","url":"u","percentComplete":100}}"""));
        const string caption = """{"language":"de","label":"de","generated":false,"status":"ready"}""";
        proxy.On("GET", Base + "videos/v%201/captions", FakeAnswer.JsonText("[" + caption + "]"));
        proxy.On("*", Base + "videos/v%201/captions/", FakeAnswer.JsonText(caption));
        proxy.On("GET", Base + "videos/v%201/captions/de/vtt", new FakeAnswer(200, "WEBVTT\n", new Dictionary<string, string> { ["content-type"] = "text/vtt" }));
        proxy.On("*", Base + "watermarks", FakeAnswer.JsonText("""{"id":"w1","opacity":0.5}"""));
        proxy.On("GET", Base + "watermarks", FakeAnswer.JsonText("[]"));
        proxy.On("*", Base + "watermarks/", FakeAnswer.JsonText("""{"id":"w1"}"""));
        using var env = proxy.Env(Bindings());
        var s = env.Stream("STREAM");

        var v = await s.UploadAsync("https://example.com/a.mp4", new StreamVideoParams { Creator = "me", WatermarkId = "w1" });
        Assert.Equal("v1", v.Id);
        Assert.Equal("talk", v.Meta!["name"].GetString());
        Assert.Equal(640, v.Input!.Width);
        Assert.Equal("w1", v.Watermark!.Id);
        Assert.Equal("100", v.Status!.PctComplete);
        Assert.Equal(12.5, v.Duration);
        Assert.Equal(("POST", Base + "upload"), (proxy.Last.Method, proxy.Last.Path));
        Assert.Equal("application/json", proxy.Last.Header("content-type"));
        Assert.Equal("""{"creator":"me","watermarkId":"w1","url":"https://example.com/a.mp4"}""", proxy.Last.JsonText());

        var direct = await s.CreateDirectUploadAsync(new StreamVideoParams { MaxDurationSeconds = 60, WatermarkId = "w1" });
        Assert.Equal("https://up", direct.UploadURL);
        Assert.Equal("""{"maxDurationSeconds":60,"watermark":{"id":"w1"}}""", proxy.Last.JsonText());
        var count = proxy.Requests.Count;
        var refused = await Assert.ThrowsAsync<StreamBadRequestException>(() => s.CreateDirectUploadAsync(new StreamVideoParams()));
        Assert.Equal((10006, 400, "BadRequestError"), (refused.StreamCode, refused.StatusCode, refused.ErrorName));
        Assert.Equal(count, proxy.Requests.Count);

        await s.ClipAsync("v1", 1, 5);
        Assert.Equal("""{"id":"v1","startTimeSeconds":1,"endTimeSeconds":5}""", proxy.Last.JsonText());

        var list = await s.Videos.ListAsync(new StreamListParams { Limit = 2, After = DateTimeOffset.Parse("2026-01-01T00:00:00Z", System.Globalization.CultureInfo.InvariantCulture), AfterComp = "gt" });
        Assert.Single(list);
        Assert.Equal("limit=2&after=2026-01-01T00%3A00%3A00Z&afterComp=gt", proxy.Last.Query);
        await s.Videos.ListAsync();
        Assert.Equal("", proxy.Last.Query);

        var h = s.Video("v 1");
        Assert.Equal("v 1", h.Id);
        await h.DetailsAsync();
        Assert.Equal(("GET", Base + "videos/v%201"), (proxy.Last.Method, proxy.Last.Path));
        await h.UpdateAsync(new StreamVideoParams { RequireSignedURLs = true });
        Assert.Equal("""{"requireSignedURLs":true}""", proxy.Last.JsonText());
        await h.DeleteAsync();
        Assert.Equal("DELETE", proxy.Last.Method);

        var at = new DateTimeOffset(2026, 12, 5, 10, 0, 0, TimeSpan.Zero);
        Assert.Equal("tok", await h.GenerateTokenAsync(new StreamTokenOptions { ExpiresAt = at, SigningKeyId = "k", SigningKeyPem = "PEM" }));
        Assert.Equal("""{"signingKey":{"id":"k","pem":"PEM"},"expiresAt":"2026-12-05T10:00:00Z"}""", proxy.Last.JsonText());
        Assert.Equal("tok", await h.GenerateTokenAsync());

        var d = await h.Downloads.GenerateAsync();
        Assert.Equal("ready", d.DefaultDownload!.Status);
        Assert.Null(d.Audio);
        Assert.Equal("""{"type":"default"}""", proxy.Last.JsonText());
        await h.Downloads.GetAsync();
        Assert.Equal("GET", proxy.Last.Method);
        await h.Downloads.DeleteAsync();
        Assert.Equal("DELETE", proxy.Last.Method);
        await Assert.ThrowsAsync<StreamBadRequestException>(() => h.Downloads.GenerateAsync("audio"));
        await Assert.ThrowsAsync<StreamBadRequestException>(() => h.Downloads.DeleteAsync("audio"));

        Assert.Equal("de", (await h.Captions.UploadAsync("de", "WEBVTT\n")).Language);
        Assert.Equal(("PUT", Base + "videos/v%201/captions/de"), (proxy.Last.Method, proxy.Last.Path));
        Assert.Equal("text/vtt", proxy.Last.Header("content-type"));
        Assert.Equal("WEBVTT\n", proxy.Last.Text());
        Assert.Single(await h.Captions.ListAsync("de"));
        Assert.Equal("language=de", proxy.Last.Query);
        Assert.Single(await h.Captions.ListAsync());
        Assert.Equal("WEBVTT\n", await h.Captions.GetAsync("de"));
        await h.Captions.DeleteAsync("de");
        Assert.Equal("DELETE", proxy.Last.Method);
        await h.Captions.GenerateAsync("de");
        Assert.Equal(Base + "videos/v%201/captions/de/generate", proxy.Last.Path);

        var w = await s.Watermarks.GenerateAsync(new MemoryStream("PNG"u8.ToArray()), new StreamWatermarkParams { Name = "logo", Opacity = 0.5 });
        Assert.Equal("w1", w.Id);
        var parts = Parts(proxy.Last.Header("content-type")!, proxy.Last.Body);
        Assert.Equal(["file", "name", "opacity"], parts.Keys);
        Assert.Equal("PNG"u8.ToArray(), parts["file"]);
        Assert.Equal("logo", Encoding.UTF8.GetString(parts["name"]));
        Assert.Equal("0.5", Encoding.UTF8.GetString(parts["opacity"]));
        count = proxy.Requests.Count;
        await Assert.ThrowsAsync<StreamBadRequestException>(() => s.Watermarks.GenerateAsync("https://example.com/logo.png"));
        Assert.Equal(count, proxy.Requests.Count);
        Assert.Empty(await s.Watermarks.ListAsync());
        Assert.Equal("w1", (await s.Watermarks.GetAsync("w1")).Id);
        Assert.Equal(Base + "watermarks/w1", proxy.Last.Path);
        await s.Watermarks.DeleteAsync("w1");
        Assert.Equal("DELETE", proxy.Last.Method);
    }

    public static TheoryData<int, string, int, string, int> ErrorCases => new()
    {
        { 400, "stream_bad_request", 10006, "BadRequestError", 10006 },
        { 404, "stream_not_found", 10005, "NotFoundError", 10005 },
        { 404, "binding_not_found", 0, "NotFoundError", 404 },
        { 404, "unknown_call", 0, "NotFoundError", 404 },
        { 403, "denied", 10000, "ForbiddenError", 10000 },
        { 429, "stream_rate_limited", 10011, "RateLimitedError", 10011 },
        { 413, "stream_max_file_size", 10004, "MaxFileSizeError", 10004 },
        { 500, "stream_internal", 10002, "InternalError", 10002 },
        { 502, "", 0, "InternalError", 502 },
    };

    [Theory]
    [MemberData(nameof(ErrorCases))]
    public async Task Stream_errors(int status, string code, int number, string name, int streamCode)
    {
        var proxy = new FakeProxy();
        proxy.On("*", "/", code.Length == 0
            ? new FakeAnswer(status, "bad gateway")
            : number == 0 ? FakeAnswer.Error(status, code) : Failure(status, code, number));
        using var env = proxy.Env(Bindings());
        var e = await Assert.ThrowsAnyAsync<StreamException>(() => env.Stream("STREAM").Video("v").DetailsAsync());
        Assert.Equal((name, streamCode, status), (e.ErrorName, e.StreamCode, e.StatusCode));
        Assert.IsType(name switch
        {
            "BadRequestError" => typeof(StreamBadRequestException),
            "NotFoundError" => typeof(StreamNotFoundException),
            "ForbiddenError" => typeof(StreamForbiddenException),
            "RateLimitedError" => typeof(StreamRateLimitedException),
            "MaxFileSizeError" => typeof(StreamMaxFileSizeException),
            _ => typeof(StreamInternalException),
        }, e);
    }

    [Fact]
    public async Task Media_wire()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/media/MEDIA/transform", new FakeAnswer(200, "JPEG"u8.ToArray(), new Dictionary<string, string> { ["content-type"] = "image/jpeg" }));
        using var env = proxy.Env(Bindings());
        var m = env.Media("MEDIA");
        var result = await m.Input(new MemoryStream("MP4"u8.ToArray()))
            .Transform(new MediaTransform { Width = 320, Height = 240, Fit = "cover" })
            .OutputAsync(new MediaOutput { Mode = "frame", Time = "2s", Format = "jpg" });
        Assert.Equal("image/jpeg", result.ContentType);
        Assert.Equal("JPEG"u8.ToArray(), result.Bytes.ToArray());
        using (var stream = result.Media())
        {
            Assert.Equal(4, stream.Length);
        }
        var parts = Parts(proxy.Last.Header("content-type")!, proxy.Last.Body);
        Assert.Equal(["options", "input"], parts.Keys);
        Assert.Equal("""{"transform":{"width":320,"height":240,"fit":"cover"},"output":{"mode":"frame","time":"2s","format":"jpg"}}""", Encoding.UTF8.GetString(parts["options"]));
        Assert.Equal("MP4"u8.ToArray(), parts["input"]);
        await m.Input("MP4"u8.ToArray()).OutputAsync();
        Assert.Equal("""{"transform":{},"output":{}}""", Encoding.UTF8.GetString(Parts(proxy.Last.Header("content-type")!, proxy.Last.Body)["options"]));
    }

    [Fact]
    public async Task Media_checks_and_errors()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/media/MEDIA/transform", Failure(422, "media_9523", 9523));
        using var env = proxy.Env(Bindings());
        var m = env.Media("MEDIA");
        byte[] x = [1];
        Func<Task>[] bad =
        [
            () => m.Input(x).Transform(new MediaTransform { Width = 5 }).OutputAsync(),
            () => m.Input(x).Transform(new MediaTransform { Height = 2001 }).OutputAsync(),
            () => m.Input(x).Transform(new MediaTransform { Fit = "pad" }).OutputAsync(),
            () => m.Input(x).OutputAsync(new MediaOutput { Mode = "gif" }),
            () => m.Input(x).OutputAsync(new MediaOutput { Mode = "video", Format = "png" }),
            () => m.Input(x).OutputAsync(new MediaOutput { Mode = "frame", Format = "m4a" }),
            () => m.Input(x).OutputAsync(new MediaOutput { Mode = "audio", Audio = false }),
            () => m.Input(x).OutputAsync(new MediaOutput { Mode = "spritesheet", ImageCount = 0 }),
        ];
        foreach (var call in bad)
        {
            Assert.Equal(9401, (await Assert.ThrowsAsync<MediaException>(call)).MediaCode);
        }
        Assert.Empty(proxy.Requests);

        var t = m.Input(x);
        var failed = await Assert.ThrowsAsync<MediaException>(() => t.OutputAsync(new MediaOutput { Mode = "audio", Format = "m4a" }));
        Assert.Equal((9523, "media_9523", "media_9523 happened", 422), (failed.MediaCode, failed.Code, failed.Detail, failed.Status));
        Assert.Equal(9401, (await Assert.ThrowsAsync<MediaException>(() => t.OutputAsync())).MediaCode);

        proxy.On("POST", "/v1/media/MEDIA/transform", FakeAnswer.Error(404, "binding_not_found"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => m.Input(x).OutputAsync());

        var before = proxy.Requests.Count;
        var big = new MemoryStream(new byte[MediaTransformer.MaxInput + 1]);
        Assert.Equal(9402, (await Assert.ThrowsAsync<MediaException>(() => m.Input(big).OutputAsync())).MediaCode);
        Assert.Equal(before, proxy.Requests.Count);
    }
}
