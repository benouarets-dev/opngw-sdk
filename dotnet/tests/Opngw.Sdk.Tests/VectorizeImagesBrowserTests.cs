using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class VectorizeImagesBrowserTests
{
    private static Dictionary<string, BindingConfig> Bindings() =>
        FakeProxy.Bindings(("docs", "vectorize"), ("media", "images"), ("web", "browser"), ("busy", "browser"), ("cache", "sqlite"));

    [Fact]
    public void Accessors()
    {
        using var env = new FakeProxy().Env(Bindings());
        Assert.Equal("vectorize", env.Kind("docs"));
        Assert.Contains("vectorize", BindingKind.All);
        Assert.Contains("images", BindingKind.All);
        Assert.Contains("browser", BindingKind.All);
        Assert.Throws<WrongKindException>(() => env.Vectorize("cache"));
        Assert.Throws<BindingNotFoundException>(() => env.Vectorize("nope"));
        Assert.Same(env.Vectorize("docs"), env.Vectorize("docs"));
        Assert.Throws<WrongKindException>(() => env.Images("cache"));
        Assert.Equal("media", env.Images("media").Name);
        Assert.Throws<WrongKindException>(() => env.Browser("cache"));
        Assert.Throws<BindingNotFoundException>(() => env.Browser("nope"));
        Assert.Throws<WrongKindException>(() => env.Email("cache"));
        Assert.Throws<BindingNotFoundException>(() => env.Workflow("nope"));
    }

    [Fact]
    public async Task Vectorize_writes()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/vectorize/docs/", new FakeAnswer(200, new { mutationId = "7", count = 1, ids = new[] { "a" } }));
        using var env = proxy.Env(Bindings());
        var index = env.Vectorize("docs");
        var m = await index.UpsertAsync(
        [
            new Vector("a", [1, 0.1f, 0]) { Namespace = "n" }.WithMetadata(new Dictionary<string, object> { ["genre"] = "doc", ["html"] = "<b>ä" }),
            new Vector("b", [0f, 1f, 0f]),
        ]);
        Assert.Equal(("7", 1), (m.MutationId, m.Count));
        Assert.Equal(["a"], m.Ids);
        var request = proxy.Last;
        Assert.Equal(("POST", "/v1/vectorize/docs/upsert"), (request.Method, request.Path));
        Assert.Equal("application/json", request.Header("content-type"));
        Assert.Equal("""{"vectors":[{"id":"a","values":[1,0.1,0],"namespace":"n","metadata":{"genre":"doc","html":"<b>ä"}},{"id":"b","values":[0,1,0]}]}""", request.Text());
        await index.InsertAsync([new Vector("a", [1, 2, 3])]);
        Assert.Equal("/v1/vectorize/docs/insert", proxy.Last.Path);
        proxy.On("POST", "/v1/vectorize/docs/delete_by_ids", new FakeAnswer(200, new { mutationId = "8", count = 0, ids = Array.Empty<string>() }));
        var deleted = await index.DeleteByIdsAsync([]);
        Assert.Equal(("8", 0), (deleted.MutationId, deleted.Count));
        Assert.Empty(deleted.Ids);
        Assert.Equal("""{"ids":[]}""", proxy.Last.Text());
    }

    public static TheoryData<int> LimitCases() => [.. Enumerable.Range(0, 22)];

    [Theory]
    [MemberData(nameof(LimitCases))]
    public async Task Vectorize_limits(int which)
    {
        var proxy = new FakeProxy();
        using var env = proxy.Env(Bindings());
        var i = env.Vectorize("docs");
        Func<Task> call = which switch
        {
            0 => () => i.InsertAsync([new Vector("", [1])]),
            1 => () => i.InsertAsync([new Vector(new string('x', 65), [1])]),
            2 => () => i.InsertAsync([new Vector(new string('ä', 33), [1])]),
            3 => () => i.InsertAsync([new Vector("a", [])]),
            4 => () => i.InsertAsync([new Vector("a", new float[1537])]),
            5 => () => i.UpsertAsync([new Vector("a", [float.NaN])]),
            6 => () => i.UpsertAsync([new Vector("a", [float.PositiveInfinity])]),
            7 => () => i.QueryAsync([float.NegativeInfinity]),
            8 => () => i.UpsertAsync([new Vector("a", [1]) { Namespace = new string('x', 65) }]),
            9 => () => i.UpsertAsync([new Vector("a", [1]).WithMetadata(new { t = new string('x', 10 << 10) })]),
            10 => () => i.UpsertAsync([new Vector("a", [1]).WithMetadata(new[] { 1, 2 })]),
            11 => () => i.UpsertAsync(Enumerable.Repeat(new Vector("a", [1]), 1001)),
            12 => () => i.GetByIdsAsync(Enumerable.Repeat("a", 1001)),
            13 => () => i.DeleteByIdsAsync([""]),
            14 => () => i.QueryAsync([1], new VectorQuery { TopK = 0 }),
            15 => () => i.QueryAsync([1], new VectorQuery { TopK = 101 }),
            16 => () => i.QueryAsync([1], new VectorQuery { TopK = 51, ReturnValues = true }),
            17 => () => i.QueryByIdAsync("a", new VectorQuery { TopK = 51, ReturnMetadata = ReturnMetadata.All }),
            18 => () => i.QueryAsync([1], new VectorQuery { ReturnMetadata = (ReturnMetadata)7 }),
            19 => () => i.QueryByIdAsync(""),
            20 => () => i.QueryAsync([1], new VectorQuery { Namespace = new string('x', 65) }),
            _ => () => i.QueryAsync([1], new VectorQuery { Filter = new[] { "not", "an", "object" } }),
        };
        var error = await Assert.ThrowsAnyAsync<OpngwException>(call);
        Assert.Equal(which is 11 or 12 ? "too_large" : "invalid", error.Code);
        Assert.Equal(0, error.Status);
        Assert.Empty(proxy.Requests);
    }

    [Fact]
    public void Vector_metadata_that_is_no_json()
    {
        Assert.ThrowsAny<ArgumentException>(() => new Vector("a", [1]).WithMetadata(new { t = double.NaN }));
    }

    [Fact]
    public async Task Vectorize_query()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/vectorize/docs/query", FakeAnswer.JsonText("""
            {"count": 2, "matches": [
              {"id": "a", "score": 0.99, "values": [1, 0.10000000149011612, 0], "namespace": "n", "metadata": {"genre": "doc", "year": 2001}},
              {"id": "b", "score": null}]}
            """));
        using var env = proxy.Env(Bindings());
        var index = env.Vectorize("docs");
        var found = await index.QueryAsync([1, 0, 0], new VectorQuery
        {
            TopK = 2,
            Namespace = "n",
            ReturnValues = true,
            ReturnMetadata = ReturnMetadata.All,
            Filter = new Dictionary<string, object> { ["genre"] = "doc", ["year"] = new Dictionary<string, object> { ["$gte"] = 2000 } },
        });
        Assert.Equal(2, found.Count);
        var (a, b) = (found.Matches[0], found.Matches[1]);
        Assert.Equal(("a", 0.99, "n"), (a.Id, a.Score, a.Namespace));
        Assert.Equal([1f, 0.1f, 0f], a.Values!);
        Assert.Equal(2001, a.Metadata!.Value.GetProperty("year").GetInt32());
        Assert.Equal("b", b.Id);
        Assert.True(double.IsNaN(b.Score));
        Assert.Null(b.Values);
        Assert.Null(b.Namespace);
        Assert.Null(b.Metadata);
        Assert.Equal("""{"vector":[1,0,0],"topK":2,"namespace":"n","returnValues":true,"returnMetadata":"all","filter":{"genre":"doc","year":{"$gte":2000}}}""", proxy.Last.Text());
        await index.QueryByIdAsync("a");
        Assert.Equal("""{"id":"a","topK":5}""", proxy.Last.Text());
        await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 51, ReturnMetadata = ReturnMetadata.Indexed });
        using var body = proxy.Last.Json();
        Assert.Equal("indexed", body.RootElement.GetProperty("returnMetadata").GetString());
        using var filter = JsonDocument.Parse("""{"genre": {"$in": ["a", "b"]}}""");
        await index.QueryAsync([1, 0, 0], new VectorQuery { Filter = filter.RootElement });
        Assert.Contains("\"filter\":{\"genre\":{\"$in\":[\"a\",\"b\"]}}", proxy.Last.Text(), StringComparison.Ordinal);
    }

    [Fact]
    public async Task Vectorize_get_and_describe()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/vectorize/docs/get_by_ids", FakeAnswer.JsonText("""
            {"vectors": [{"id": "b", "values": [0, 1, 0]}, {"id": "a", "values": [1, 0, 0], "namespace": "n", "metadata": {"g": 1}}]}
            """));
        proxy.On("GET", "/v1/vectorize/docs", FakeAnswer.JsonText("""
            {"dimensions": 3, "metric": "cosine", "vectorCount": 2, "processedUpToDatetime": 1764928800000, "processedUpToMutation": 8}
            """));
        using var env = proxy.Env(Bindings());
        var index = env.Vectorize("docs");
        var got = await index.GetByIdsAsync(["b", "a", "c"]);
        Assert.Equal(["b", "a"], got.Select(v => v.Id));
        Assert.Equal([0f, 1f, 0f], got[0].Values);
        Assert.Null(got[0].Namespace);
        Assert.Equal("n", got[1].Namespace);
        Assert.Equal(1, got[1].Metadata!.Value.GetProperty("g").GetInt32());
        Assert.Equal("""{"ids":["b","a","c"]}""", proxy.Last.Text());
        Assert.Equal(
            new VectorIndexInfo { Dimensions = 3, Metric = "cosine", VectorCount = 2, ProcessedUpToDatetime = 1764928800000, ProcessedUpToMutation = 8 },
            await index.DescribeAsync());
        Assert.Equal(("GET", "/v1/vectorize/docs"), (proxy.Last.Method, proxy.Last.Path));
    }

    [Fact]
    public async Task Vectorize_errors()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/vectorize/docs/query", FakeAnswer.Error(400, "invalid", "the index has 3 dimensions"));
        proxy.On("POST", "/v1/vectorize/docs/insert", FakeAnswer.Error(413, "too_large"));
        proxy.On("GET", "/v1/vectorize/docs", FakeAnswer.Error(502, "unavailable"));
        using var env = proxy.Env(Bindings());
        var index = env.Vectorize("docs");
        var raised = await Assert.ThrowsAsync<InvalidRequestException>(() => index.QueryAsync([1, 2]));
        Assert.Equal((400, "docs"), (raised.Status, raised.Binding));
        await Assert.ThrowsAsync<TooLargeException>(() => index.InsertAsync([new Vector("a", [1])]));
        await Assert.ThrowsAsync<UnavailableException>(() => index.DescribeAsync());
    }

    private static Dictionary<string, byte[]> Multipart(string contentType, byte[] body)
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
            at += 2; // CRLF
            var headEnd = body.AsSpan(at).IndexOf("\r\n\r\n"u8);
            var head = Encoding.UTF8.GetString(body.AsSpan(at, headEnd));
            at += headEnd + 4;
            var next = body.AsSpan(at).IndexOf(boundary);
            var data = body.AsSpan(at, next - 2).ToArray();
            var name = head[(head.IndexOf("name=\"", StringComparison.Ordinal) + 6)..];
            parts[name[..name.IndexOf('"', StringComparison.Ordinal)]] = data;
            Assert.Contains("Content-Type: ", head, StringComparison.Ordinal);
            at += next - 2;
        }
    }

    [Fact]
    public async Task Images_info_and_transform_wire()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/images/media/info", new FakeAnswer(200, new { format = "image/png", fileSize = 33, width = 4, height = 2 }));
        proxy.On("POST", "/v1/images/media/transform", new FakeAnswer(200, "webp!"u8.ToArray(), new Dictionary<string, string> { ["content-type"] = "image/webp" }));
        using var env = proxy.Env(Bindings());
        var images = env.Images("media");
        byte[] big = [0x89, 1, 2, 3], small = [0x89, 9];
        Assert.Equal(new ImageInfo { Format = "image/png", FileSize = 33, Width = 4, Height = 2 }, await images.InfoAsync(big));
        Assert.Equal(big, proxy.Last.Body);
        Assert.Equal("application/octet-stream", proxy.Last.Header("content-type"));
        await images.InfoAsync(new MemoryStream(small));
        Assert.Equal(small, proxy.Last.Body);

        var overlay = images.Input(small).Transform(new { width = 1, rotate = 90 });
        var result = await images.Input(new MemoryStream(big))
            .Transform(new Dictionary<string, object> { ["width"] = 2, ["fit"] = "cover" })
            .Draw(overlay, new ImageDrawOptions { Opacity = 0.5, Bottom = 1 })
            .Draw("jpeg"u8.ToArray())
            .OutputAsync(new ImageOutput { Format = "webp", Quality = 80 });
        Assert.Equal("image/webp", result.ContentType);
        Assert.Equal("webp!"u8.ToArray(), result.Bytes.ToArray());
        using (var stream = result.Image())
        {
            Assert.Equal(5, stream.Length);
        }
        var request = proxy.Last;
        var parts = Multipart(request.Header("content-type")!, request.Body);
        Assert.Equal(["options", "image", "draw-0", "draw-1"], parts.Keys);
        Assert.Equal(
            """{"transforms":[{"width":2,"fit":"cover"}],"draws":[{"image":"draw-0","transforms":[{"width":1,"rotate":90}],"opacity":0.5,"bottom":1},{"image":"draw-1","transforms":[]}],"output":{"format":"image/webp","quality":80}}""",
            Encoding.UTF8.GetString(parts["options"]));
        Assert.Equal(big, parts["image"]);
        Assert.Equal(small, parts["draw-0"]);
        Assert.Equal("jpeg"u8.ToArray(), parts["draw-1"]);
        Assert.StartsWith("multipart/form-data; boundary=opngw-", request.Header("content-type"), StringComparison.Ordinal);

        proxy.On("POST", "/v1/images/media/transform", new FakeAnswer(200, "png!"u8.ToArray()));
        var typed = await images.Input(big).OutputAsync("image/PNG");
        Assert.Equal("image/png", typed.ContentType);
        Assert.Contains("\"output\":{\"format\":\"image/png\"}", Encoding.UTF8.GetString(Multipart(proxy.Last.Header("content-type")!, proxy.Last.Body)["options"]), StringComparison.Ordinal);
    }

    [Fact]
    public async Task Images_errors()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/images/media/info", FakeAnswer.Error(413, "images_9413", "the image is too large"));
        using var env = proxy.Env(Bindings());
        var images = env.Images("media");
        byte[] png = [0x89, 1];
        var caught = await Assert.ThrowsAsync<ImagesException>(() => images.InfoAsync(png));
        Assert.Equal((9413, 413, "images_9413"), (caught.ImagesCode, caught.Status, caught.Code));
        Assert.Equal("IMAGES_TRANSFORM_ERROR 9413: the image is too large", caught.Message);
        Assert.IsAssignableFrom<OpngwException>(caught);
        proxy.On("POST", "/v1/images/media/info", FakeAnswer.Error(409, "wrong_kind", "not images"));
        await Assert.ThrowsAsync<WrongKindException>(() => images.InfoAsync(png));

        var seen = proxy.Requests.Count;
        var text = Assert.Throws<ImagesException>(() => images.Text("hi"));
        Assert.Equal("IMAGES_TRANSFORM_ERROR 9432: text overlays are not supported", text.Message);
        foreach (var (format, code) in new[] { ("rgba", 9432), ("rgb", 9432), ("tiff", 9401), ("", 9401) })
        {
            var refused = await Assert.ThrowsAsync<ImagesException>(() => images.Input(png).OutputAsync(format));
            Assert.Equal(code, refused.ImagesCode);
        }
        var composite = await Assert.ThrowsAsync<ImagesException>(() => images.Input(png).Draw(png, new ImageDrawOptions { Composite = "xor" }).OutputAsync("png"));
        Assert.Equal(9432, composite.ImagesCode);
        var nested = images.Input(png).Draw(png);
        var nestedError = await Assert.ThrowsAsync<ImagesException>(() => images.Input(png).Draw(nested).OutputAsync("png"));
        Assert.Equal(9432, nestedError.ImagesCode);
        Assert.Equal(9401, Assert.Throws<ImagesException>(() => images.Input(png).Transform(new[] { 1 })).ImagesCode);
        Assert.Equal(seen, proxy.Requests.Count);
    }

    [Fact]
    public async Task Browser_sessions()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/browser/web/v1/devtools/browser", new FakeAnswer(200, new { sessionId = "s1" }));
        proxy.On("GET", "/v1/browser/web/v1/devtools/browser/s1", new FakeAnswer(200, new { sessionId = "s1", startTime = 1000, connectionId = "c1" }));
        proxy.On("GET", "/v1/browser/web/v1/devtools/browser/gone", FakeAnswer.Error(404, "session_not_found"));
        proxy.On("DELETE", "/v1/browser/web/v1/devtools/browser/s1", new FakeAnswer(200, new { status = "closed" }));
        proxy.On("GET", "/v1/browser/web/v1/sessions", new FakeAnswer(200, new { sessions = new[] { new { sessionId = "s1", startTime = 1000 } } }));
        proxy.On("GET", "/v1/browser/web/v1/history", FakeAnswer.JsonText("""
            {"history": [{"sessionId": "s0", "startTime": 1, "endTime": 2, "closeReason": 2, "closeReasonText": "BrowserIdle"}]}
            """));
        proxy.On("GET", "/v1/browser/web/v1/limits", FakeAnswer.JsonText("""
            {"activeSessions": [{"id": "s1"}], "maxConcurrentSessions": 2, "allowedBrowserAcquisitions": 1, "timeUntilNextAllowedBrowserAcquisition": 1500}
            """));
        proxy.On("POST", "/v1/browser/busy/v1/devtools/browser", FakeAnswer.Error(429, "too_many_sessions", "maxConcurrentSessions reached"));
        using var env = proxy.Env(Bindings());
        var b = env.Browser("web");
        Assert.Equal("s1", await b.AcquireAsync(TimeSpan.FromSeconds(30)));
        Assert.Equal("/v1/browser/web/v1/devtools/browser?keep_alive=30000", proxy.Last.Target);
        Assert.Equal("s1", await b.AcquireAsync());
        Assert.Equal("/v1/browser/web/v1/devtools/browser", proxy.Last.Target);
        await Assert.ThrowsAsync<InvalidRequestException>(() => b.AcquireAsync(TimeSpan.FromMilliseconds(5)));
        await Assert.ThrowsAsync<InvalidRequestException>(() => b.AcquireAsync(TimeSpan.FromMinutes(21)));
        Assert.Equal(new BrowserSession { SessionId = "s1", StartTime = 1000, ConnectionId = "c1" }, await b.GetSessionAsync("s1"));
        Assert.Null(await b.GetSessionAsync("gone"));
        Assert.Equal("closed", await b.CloseSessionAsync("s1"));
        Assert.Equal([new BrowserSession { SessionId = "s1", StartTime = 1000 }], await b.SessionsAsync());
        Assert.Equal([new BrowserHistoryEntry { SessionId = "s0", StartTime = 1, EndTime = 2, CloseReason = 2, CloseReasonText = "BrowserIdle" }], await b.HistoryAsync());
        var limits = await b.LimitsAsync();
        Assert.Equal(["s1"], limits.ActiveSessions);
        Assert.Equal((2, 1, 1500L), (limits.MaxConcurrentSessions, limits.AllowedBrowserAcquisitions, limits.TimeUntilNextAllowedBrowserAcquisition));
        proxy.On("GET", "/v1/browser/web/v1/devtools/browser/s1/live_view", FakeAnswer.JsonText("""{"liveViewUrl": "https://c/l/t", "devtoolsFrontendUrl": "https://c/l/t", "expiresAt": 5}"""));
        Assert.Equal(
            new LiveView { LiveViewUrl = "https://c/l/t", DevtoolsFrontendUrl = "https://c/l/t", ExpiresAt = 5 },
            await b.LiveViewUrlAsync("s1", new LiveViewOptions { TargetId = "T1", Mode = LiveViewOptions.Interactive, ExpiresIn = TimeSpan.FromMinutes(1) }));
        Assert.Equal("/v1/browser/web/v1/devtools/browser/s1/live_view?mode=interactive&target_id=T1&expires_in_ms=60000", proxy.Last.Target);
        await b.LiveViewUrlAsync("s1");
        Assert.Equal("/v1/browser/web/v1/devtools/browser/s1/live_view?mode=view", proxy.Last.Target);
        var count = proxy.Requests.Count;
        await Assert.ThrowsAsync<InvalidRequestException>(() => b.LiveViewUrlAsync("s1", new LiveViewOptions { Mode = "drive" }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => b.LiveViewUrlAsync("s1", new LiveViewOptions { ExpiresIn = TimeSpan.FromHours(2) }));
        Assert.Equal(count, proxy.Requests.Count);
        Assert.Equal("ws://opngw-bindings/v1/browser/web/v1/devtools/browser/s%201", b.WebSocketUrl("s 1"));
        using (var secure = Env.Create(new EnvOptions { Url = "https://proxy.example/", Bindings = Bindings() }))
        {
            Assert.Equal("wss://proxy.example/v1/browser/web/v1/devtools/browser/s1", secure.Browser("web").WebSocketUrl("s1"));
        }
        var caught = await Assert.ThrowsAsync<RateLimitedException>(() => env.Browser("busy").AcquireAsync());
        Assert.Equal(("too_many_sessions", 429), (caught.Code, caught.Status));
        proxy.On("GET", "/v1/browser/web/v1/devtools/browser/s2", FakeAnswer.Error(404, "binding_not_found"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => b.GetSessionAsync("s2"));
    }

    [Fact]
    public async Task Browser_quick_actions()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/browser/web/quick/content", FakeAnswer.JsonText("""{"success": true, "result": "<p>hi</p>", "errors": []}"""));
        proxy.On("POST", "/v1/browser/web/quick/links", FakeAnswer.JsonText("""{"success": true, "result": ["https://a.example/"]}"""));
        proxy.On("POST", "/v1/browser/web/quick/scrape", FakeAnswer.JsonText("""
            {"success": true, "result": [{"selector": "h1", "results": [
              {"text": "Hi", "html": "Hi", "attributes": [{"name": "id", "value": "t"}], "height": 1, "width": 2, "top": 3, "left": 4}]}]}
            """));
        proxy.On("POST", "/v1/browser/web/quick/snapshot", FakeAnswer.JsonText("""{"success": true, "result": {"content": "<p/>", "screenshot": "iVBO"}}"""));
        proxy.On("POST", "/v1/browser/web/quick/accessibilityTree", FakeAnswer.JsonText("""{"success": true, "result": {"role": "RootWebArea"}}"""));
        proxy.On("POST", "/v1/browser/web/quick/screenshot", new FakeAnswer(200, new byte[] { 0x89, 0x50, 0x4e, 0x47 }, new Dictionary<string, string> { ["content-type"] = "image/png", ["x-browser-ms-used"] = "42" }));
        proxy.On("POST", "/v1/browser/web/quick/pdf", new FakeAnswer(200, "%PDF"u8.ToArray(), new Dictionary<string, string> { ["content-type"] = "application/pdf" }));
        proxy.On("POST", "/v1/browser/web/quick/json", new FakeAnswer(429,
            new { success = false, errors = new[] { new { code = 2001, message = "Rate limit exceeded" } } },
            new Dictionary<string, string> { ["retry-after"] = "3" }));
        proxy.On("POST", "/v1/browser/web/quick/broken", FakeAnswer.JsonText("""{"success": false, "errors": [{"code": 2002, "message": "page load"}]}"""));
        using var env = proxy.Env(Bindings());
        var b = env.Browser("web");
        Assert.Equal("<p>hi</p>", await b.ContentAsync(new { url = "https://example.com" }));
        Assert.Equal("""{"url":"https://example.com"}""", proxy.Last.Text());
        Assert.Equal(["https://a.example/"], await b.LinksAsync(new { url = "x" }));
        var scraped = await b.ScrapeAsync(new { url = "x", elements = new[] { new { selector = "h1" } } });
        Assert.Equal("h1", scraped[0].Selector);
        Assert.Equal([new ScrapedAttribute("id", "t")], scraped[0].Results[0].Attributes);
        Assert.Equal((1.0, 2.0, 3.0, 4.0), (scraped[0].Results[0].Height, scraped[0].Results[0].Width, scraped[0].Results[0].Top, scraped[0].Results[0].Left));
        Assert.Equal("iVBO", (await b.SnapshotAsync(new { url = "x" })).GetProperty("screenshot").GetString());
        Assert.Equal("RootWebArea", (await b.AccessibilityTreeAsync(new { url = "x" })).GetProperty("role").GetString());
        Assert.Equal(new byte[] { 0x89, 0x50, 0x4e, 0x47 }, await b.ScreenshotAsync(new { url = "x" }));
        Assert.Equal("%PDF"u8.ToArray(), await b.PdfAsync(new { url = "x" }));
        var raw = await b.QuickActionAsync("screenshot", new Dictionary<string, object> { ["url"] = "x" });
        Assert.Equal((200, "42", "image/png"), (raw.Status, raw.Headers["x-browser-ms-used"], raw.Headers["Content-Type"]));
        var limited = await Assert.ThrowsAsync<RateLimitedException>(() => b.JsonAsync(new { url = "x", prompt = "p" }));
        Assert.Equal(("2001", 429, (TimeSpan?)TimeSpan.FromSeconds(3)), (limited.Code, limited.Status, limited.RetryAfter));
        Assert.Equal("Rate limit exceeded", limited.Detail);
        // The raw answer passes a 200 failure envelope; the typed calls throw it.
        Assert.Equal(200, (await b.QuickActionAsync("broken", new { })).Status);
        proxy.On("POST", "/v1/browser/web/quick/links", FakeAnswer.JsonText("""{"success": false, "errors": [{"code": 2002, "message": "page load"}]}"""));
        var failed = await Assert.ThrowsAsync<OpngwException>(() => b.LinksAsync(new { url = "x" }));
        Assert.Equal(("2002", 200, "page load"), (failed.Code, failed.Status, failed.Detail));
        var unknown = await Assert.ThrowsAsync<UnknownCallException>(() => b.MarkdownAsync(new { url = "x" }));
        Assert.Equal("unknown_call", unknown.Code);
        proxy.On("POST", "/v1/browser/web/quick/content", FakeAnswer.JsonText("""{"success": true}"""));
        await Assert.ThrowsAsync<UnavailableException>(() => b.ContentAsync(new { url = "x" }));
    }
}
