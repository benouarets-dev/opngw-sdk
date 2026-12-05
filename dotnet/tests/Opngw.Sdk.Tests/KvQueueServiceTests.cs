using System.Net;
using System.Net.Http.Json;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class KvQueueServiceTests
{
    private const string Metadata = "%7B%22plan%22%3A%22pro%C3%A9%22%7D";

    [Fact]
    public async Task Kv()
    {
        var proxy = new FakeProxy();
        proxy.On("PUT", "/v1/kv/config/values/", new FakeAnswer(204));
        proxy.On("DELETE", "/v1/kv/config/values/", new FakeAnswer(204));
        proxy.On("GET", "/v1/kv/config/values/", new FakeAnswer(200, new byte[] { 0, 1 }, new Dictionary<string, string>
        {
            ["x-opngw-kv-metadata"] = Metadata,
            ["x-opngw-kv-expiration"] = "1800000000",
        }));
        proxy.On("GET", "/v1/kv/config/values/missing", FakeAnswer.Error(404, "key_not_found"));
        proxy.On("GET", "/v1/kv/config/values/bare", new FakeAnswer(404));
        proxy.On("GET", "/v1/kv/config/keys", FakeAnswer.JsonText("""
            {"keys": [{"name": "a", "expiration": 1800000000, "metadata": {"x": 1}}, {"name": "b"}], "list_complete": false, "cursor": "c"}
            """));
        using var env = proxy.Env(FakeProxy.Bindings(("config", "kv")));
        var kv = env.Kv("config");
        Assert.Same(kv, env.Kv("config"));

        await kv.PutAsync("user/1 ä", new byte[] { 0, 1 }, new KvPutOptions { ExpirationTtl = TimeSpan.FromHours(1), Metadata = new { plan = "proé" } });
        var sent = proxy.Last;
        Assert.Equal("/v1/kv/config/values/user%2F1%20%C3%A4?expiration_ttl=3600", sent.Target);
        Assert.Equal(Metadata, sent.Header("x-opngw-kv-metadata"));
        Assert.Equal(new byte[] { 0, 1 }, sent.Body);
        Assert.Equal("application/octet-stream", sent.Header("content-type"));
        var at = new DateTimeOffset(2027, 1, 1, 0, 0, 0, TimeSpan.Zero);
        await kv.PutAsync("k", "text", new KvPutOptions { Expiration = at });
        Assert.Equal($"/v1/kv/config/values/k?expiration={at.ToUnixTimeSeconds()}", proxy.Last.Target);
        Assert.Equal("text"u8.ToArray(), proxy.Last.Body);
        Assert.Null(proxy.Last.Header("x-opngw-kv-metadata"));
        using (var nullJson = JsonDocument.Parse("null"))
        {
            await kv.PutAsync("k", "v", new KvPutOptions { Metadata = nullJson.RootElement });
        }
        Assert.Equal("null", proxy.Last.Header("x-opngw-kv-metadata"));
        await kv.PutAsync("k", new MemoryStream("stream"u8.ToArray()));
        Assert.Equal("stream"u8.ToArray(), proxy.Last.Body);

        var value = await kv.GetAsync("k", new KvGetOptions { CacheTtl = TimeSpan.FromMinutes(1) });
        Assert.Equal("/v1/kv/config/values/k?cache_ttl=60", proxy.Last.Target);
        Assert.Equal(new byte[] { 0, 1 }, value.Value);
        Assert.Equal("proé", value.Metadata!.Value.GetProperty("plan").GetString());
        Assert.Equal(DateTimeOffset.FromUnixTimeSeconds(1800000000), value.Expiration);
        Assert.Equal("\0\u0001", value.Text());
        using (var stream = value.OpenRead())
        {
            Assert.Equal(2, stream.Length);
        }
        await Assert.ThrowsAsync<OpngwKeyNotFoundException>(() => kv.GetAsync("missing"));
        var bare = await Assert.ThrowsAsync<OpngwKeyNotFoundException>(() => kv.GetAsync("bare"));
        Assert.Equal(("key_not_found", 404), (bare.Code, bare.Status));

        var many = await kv.GetManyAsync(["k", "missing"]);
        Assert.Null(many["missing"]);
        Assert.Equal(new byte[] { 0, 1 }, many["k"]!.Value);
        Assert.Equal(["k", "missing"], many.Keys);
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.GetManyAsync(Enumerable.Range(0, 101).Select(i => i.ToString(System.Globalization.CultureInfo.InvariantCulture))));

        var calls = proxy.Requests.Count;
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.GetAsync("k", new KvGetOptions { CacheTtl = TimeSpan.FromSeconds(10) }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.GetAsync(""));
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.GetAsync("a\0b"));
        await Assert.ThrowsAsync<TooLargeException>(() => kv.GetAsync(new string('k', 513)));
        await Assert.ThrowsAsync<TooLargeException>(() => kv.GetAsync(new string('ä', 257)));
        await Assert.ThrowsAsync<TooLargeException>(() => kv.PutAsync("k", new byte[(2 << 20) + 1]));
        await Assert.ThrowsAsync<TooLargeException>(() => kv.PutAsync("k", new MemoryStream(new byte[(2 << 20) + 1])));
        await Assert.ThrowsAsync<TooLargeException>(() => kv.PutAsync("k", "", new KvPutOptions { Metadata = new { x = new string('y', 1100) } }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.PutAsync("k", "", new KvPutOptions { Metadata = double.NaN }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.ListAsync(new KvListOptions { Limit = 0 }));
        Assert.Equal(calls, proxy.Requests.Count);

        await kv.DeleteAsync("k");
        Assert.Equal("DELETE", proxy.Last.Method);
        var page = await kv.ListAsync(new KvListOptions { Prefix = "a", Limit = 2, Cursor = "x" });
        Assert.Equal("/v1/kv/config/keys?prefix=a&cursor=x&limit=2", proxy.Last.Target);
        Assert.Equal("a", page.Keys[0].Name);
        Assert.Equal(DateTimeOffset.FromUnixTimeSeconds(1800000000), page.Keys[0].Expiration);
        Assert.Equal(1, page.Keys[0].Metadata!.Value.GetProperty("x").GetInt32());
        Assert.Null(page.Keys[1].Expiration);
        Assert.Null(page.Keys[1].Metadata);
        Assert.False(page.ListComplete);
        Assert.Equal("c", page.Cursor);
        await kv.ListAsync();
        Assert.Equal("/v1/kv/config/keys", proxy.Last.Target);
    }

    [Fact]
    public async Task Queue()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/queue/jobs/messages", r =>
        {
            using var doc = r.Json();
            var n = doc.RootElement.GetProperty("messages").GetArrayLength();
            return new FakeAnswer(200, new { ids = Enumerable.Range(0, n).Select(i => $"m{i}").ToArray() });
        });
        proxy.On("POST", "/v1/queue/jobs/pull", FakeAnswer.JsonText("""
            {"messages": [
              {"id": "m0", "lease_id": "l0", "timestamp": 1800000000000, "attempts": 1, "content_type": "json", "body": {"a": 1}},
              {"id": "m1", "lease_id": "l1", "timestamp": 0, "attempts": 2, "content_type": "bytes", "body": "AAE="},
              {"id": "m2", "lease_id": "l2", "timestamp": 0, "attempts": 1, "content_type": "text", "body": "zwei"}
            ]}
            """));
        proxy.On("POST", "/v1/queue/jobs/ack", FakeAnswer.JsonText("""{"acked": 2, "retried": 1}"""));
        proxy.On("POST", "/v1/queue/full/messages", FakeAnswer.Error(507, "full"));
        using var env = proxy.Env(FakeProxy.Bindings(("jobs", "queue"), ("full", "queue")));
        var jobs = env.Queue("jobs");

        Assert.Equal("m0", await jobs.SendAsync(new { order = 7 }, new QueueSendOptions { Delay = TimeSpan.FromSeconds(30) }));
        Assert.Equal("""{"messages":[{"body":{"order":7},"content_type":"json","delay_seconds":30}]}""", proxy.Last.JsonText());
        Assert.Equal("application/json", proxy.Last.Header("content-type"));
        var ids = await jobs.SendBatchAsync(
        [
            new QueueMessage("zwei") { ContentType = QueueContentType.Text },
            new QueueMessage(new byte[] { 0, 1 }),
            new QueueMessage(4) { Delay = TimeSpan.FromHours(1) },
            new QueueMessage(new[] { 1 }) { ContentType = QueueContentType.V8 },
            new QueueMessage(null),
            new QueueMessage("ünï+") { ContentType = QueueContentType.Text },
        ], TimeSpan.FromSeconds(5));
        Assert.Equal(["m0", "m1", "m2", "m3", "m4", "m5"], ids);
        Assert.Equal(
            """{"messages":[{"body":"zwei","content_type":"text","delay_seconds":5},{"body":"AAE=","content_type":"bytes","delay_seconds":5},{"body":4,"content_type":"json","delay_seconds":3600},{"body":[1],"content_type":"json","delay_seconds":5},{"body":null,"content_type":"json","delay_seconds":5},{"body":"ünï+","content_type":"text","delay_seconds":5}]}""",
            Encoding.UTF8.GetString(proxy.Last.Body));
        Assert.Empty(await jobs.SendBatchAsync([]));

        var calls = proxy.Requests.Count;
        await Assert.ThrowsAsync<TooLargeException>(() => jobs.SendAsync(new string('x', (128 * 1024) + 1), new QueueSendOptions { ContentType = QueueContentType.Text }));
        await Assert.ThrowsAsync<TooLargeException>(() => jobs.SendBatchAsync(Enumerable.Range(0, 101).Select(i => new QueueMessage(i))));
        await Assert.ThrowsAsync<TooLargeException>(() => jobs.SendBatchAsync(Enumerable.Range(0, 3).Select(_ => new QueueMessage(new byte[100_000]))));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.SendAsync("x", new QueueSendOptions { ContentType = QueueContentType.Bytes }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.SendAsync(new byte[] { 1 }, new QueueSendOptions { ContentType = QueueContentType.Text }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.SendAsync(1, new QueueSendOptions { ContentType = "xml" }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.SendAsync(1, new QueueSendOptions { Delay = TimeSpan.FromHours(13) }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.SendAsync(1, new QueueSendOptions { Delay = TimeSpan.FromSeconds(-1) }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.SendAsync(double.NaN));
        await Assert.ThrowsAsync<InvalidRequestException>(() => jobs.PullAsync(new QueuePullOptions { BatchSize = 101 }));
        Assert.Equal(calls, proxy.Requests.Count);
        await Assert.ThrowsAsync<FullException>(() => env.Queue("full").SendAsync(1));

        var pulled = await jobs.PullAsync(new QueuePullOptions { BatchSize = 3, VisibilityTimeout = TimeSpan.FromMilliseconds(500) });
        Assert.Equal("""{"batch_size":3,"visibility_timeout_ms":500}""", proxy.Last.JsonText());
        Assert.Equal(1, Assert.IsType<JsonElement>(pulled[0].Body).GetProperty("a").GetInt32());
        Assert.Equal(new byte[] { 0, 1 }, pulled[1].Body);
        Assert.Equal("zwei", pulled[2].Body);
        Assert.Equal("l0", pulled[0].LeaseId);
        Assert.Equal(DateTimeOffset.FromUnixTimeSeconds(1800000000), pulled[0].Timestamp);
        Assert.Equal(2, pulled[1].Attempts);
        Assert.Equal(new Dictionary<string, int> { ["a"] = 1 }, pulled[0].Json<Dictionary<string, int>>());
        await jobs.PullAsync();
        Assert.Equal("{}", proxy.Last.JsonText());

        Assert.Equal(new QueueAckResult(2, 1), await jobs.AckAsync(["l0", "l1"], [new QueueRetry("l2", TimeSpan.FromMinutes(1)), new QueueRetry("l3")]));
        Assert.Equal("""{"acks":["l0","l1"],"retries":[{"lease_id":"l2","delay_seconds":60},{"lease_id":"l3"}]}""", proxy.Last.JsonText());
        await jobs.AckAsync([]);
        Assert.Equal("""{"acks":[],"retries":[]}""", proxy.Last.JsonText());
    }

    [Fact]
    public void Message_batch()
    {
        var body = """
            {"version": 1, "queue": "jobs", "messages": [
              {"id": "0", "timestamp": 0, "attempts": 1, "content_type": "json", "body": 0},
              {"id": "1", "timestamp": 0, "attempts": 1, "content_type": "json", "body": 1},
              {"id": "2", "timestamp": 0, "attempts": 1, "content_type": "text", "body": "zwei"},
              {"id": "3", "timestamp": 1800000000000, "attempts": 4, "content_type": "bytes", "body": "AAE="}
            ]}
            """u8;
        var batch = MessageBatch.FromJson(body);
        Assert.Equal("jobs", batch.Queue);
        Assert.Equal(4, batch.Messages.Count);
        Assert.Null(batch.Messages[0].LeaseId);
        Assert.Equal("zwei", batch.Messages[2].Text());
        Assert.Equal(new byte[] { 0, 1 }, batch.Messages[3].Bytes());
        Assert.Equal(4, batch.Messages[3].Attempts);
        Assert.Equal(DateTimeOffset.FromUnixTimeSeconds(1800000000), batch.Messages[3].Timestamp);
        batch.Messages[0].Retry(TimeSpan.FromSeconds(30));
        batch.Messages[0].Ack(); // the first decision wins
        batch.Messages[1].Ack();
        Assert.Equal("""{"ack":["1","2","3"],"retry":[{"id":"0","delay_seconds":30}]}""", Encoding.UTF8.GetString(batch.Answer().ToJson()));
        var failed = batch.Answer(new InvalidOperationException("boom"));
        Assert.Equal(["1"], failed.Ack);
        Assert.Equal([new QueueAnswerRetry("0", 30), new QueueAnswerRetry("2"), new QueueAnswerRetry("3")], failed.Retry);
        Assert.Equal("boom", failed.Error);
        Assert.Equal("""{"ack":["1"],"retry":[{"id":"0","delay_seconds":30},{"id":"2"},{"id":"3"}],"error":"boom"}""", Encoding.UTF8.GetString(failed.ToJson()));
        Assert.Equal(4096, batch.Answer(new InvalidOperationException(new string('x', 5000))).Error!.Length);
        batch.RetryAll();
        Assert.Equal([new QueueAnswerRetry("2"), new QueueAnswerRetry("3")], batch.Answer().Retry.Skip(1));
        Assert.Throws<InvalidRequestException>(() => batch.Messages[2].Retry(TimeSpan.FromHours(13)));

        var all = MessageBatch.FromJson("""{"queue": "q", "messages": [{"id": "a"}, {"id": "b"}]}"""u8);
        all.AckAll();
        Assert.Equal(["a", "b"], all.Answer(new InvalidOperationException("late")).Ack);
        Assert.Empty(MessageBatch.FromJson("""{"queue": "q"}"""u8).Messages);
        Assert.Contains("queue batch", Assert.Throws<FormatException>(() => MessageBatch.FromJson("""{"messages": 1}"""u8)).Message, StringComparison.Ordinal);
        Assert.Throws<FormatException>(() => MessageBatch.FromJson("[]"u8));
        Assert.Throws<FormatException>(() => MessageBatch.FromJson("nope"u8));
    }

    [Fact]
    public async Task Service()
    {
        var proxy = new FakeProxy();
        static FakeAnswer Echo(FakeRequest r) => new(201, new
        {
            path = r.Target,
            method = r.Method,
            body = r.Text(),
            type = r.Header("content-type"),
            caller = r.Header("x-custom"),
        }, new Dictionary<string, string> { ["x-echo"] = "1" });
        proxy.On("*", "/v1/service/payments/", Echo);
        proxy.On("*", "/v1/service/teapot/", new FakeAnswer(418, "short and stout", new Dictionary<string, string> { ["x-opngw-error"] = "teapot" }));
        proxy.On("GET", "/v1/service/down/", FakeAnswer.Error(503, "unavailable"));
        proxy.On("GET", "/v1/service/gone/", FakeAnswer.Error(404, "binding_not_found"));
        proxy.On("*", "/local/", Echo);
        using var env = proxy.Env(new Dictionary<string, BindingConfig>
        {
            ["payments"] = new() { Kind = "service" },
            ["teapot"] = new() { Kind = "service" },
            ["down"] = new() { Kind = "service" },
            ["gone"] = new() { Kind = "service" },
            ["local"] = new() { Kind = "service", Target = FakeProxy.Url + "/local/" },
            ["bad"] = new() { Kind = "service", Target = "nope" },
        });
        var payments = env.Service("payments");
        using (var request = new HttpRequestMessage(HttpMethod.Post, "http://payments/charges/7%2F8?currency=EUR") { Content = JsonContent.Create(new { amount = 7 }) })
        {
            request.Headers.Add("x-custom", "c");
            using var response = await payments.SendAsync(request);
            Assert.Equal(HttpStatusCode.Created, response.StatusCode);
            Assert.Equal(["1"], response.Headers.GetValues("X-Echo"));
            Assert.Same(request, response.RequestMessage);
            var echo = await response.Content.ReadFromJsonAsync<JsonElement>();
            Assert.Equal("/v1/service/payments/charges/7%2F8?currency=EUR", echo.GetProperty("path").GetString());
            Assert.Equal("POST", echo.GetProperty("method").GetString());
            Assert.Equal("""{"amount":7}""", echo.GetProperty("body").GetString());
            Assert.StartsWith("application/json", echo.GetProperty("type").GetString(), StringComparison.Ordinal);
            Assert.Equal("c", echo.GetProperty("caller").GetString());
            // The caller's content is not disposed by the binding.
            Assert.NotNull(await request.Content!.ReadAsStringAsync());
        }
        using (var upload = await payments.FetchAsync("/upload", HttpMethod.Put, new StreamContent(new NonSeekable("ab"u8.ToArray()))))
        {
            Assert.Equal("ab", (await upload.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("body").GetString());
            Assert.True(proxy.Last.Chunked);
            Assert.Equal("/v1/service/payments/upload", proxy.Last.Target);
        }
        using (var client = payments.CreateClient())
        {
            var text = await client.GetStringAsync(new Uri("/x?y=1", UriKind.Relative));
            Assert.Contains("/v1/service/payments/x?y=1", text, StringComparison.Ordinal);
        }
        // The target's own error answers are answers, also with an x-opngw-error of its own.
        using (var teapot = await env.Service("teapot").FetchAsync("http://teapot/"))
        {
            Assert.Equal(418, (int)teapot.StatusCode);
            Assert.Equal("short and stout", await teapot.Content.ReadAsStringAsync());
        }
        var down = await Assert.ThrowsAsync<UnavailableException>(() => env.Service("down").FetchAsync("http://down/"));
        Assert.Equal(503, down.Status);
        await Assert.ThrowsAsync<BindingNotFoundException>(() => env.Service("gone").FetchAsync("http://gone/"));
        using (var local = await env.Service("local").FetchAsync("http://whatever/x?y=1"))
        {
            Assert.Equal("/local/x?y=1", (await local.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("path").GetString());
        }
        Assert.Throws<ConfigurationException>(() => env.Service("bad"));
        Assert.Throws<WrongKindException>(() => env.Kv("payments"));
        Assert.Throws<BindingNotFoundException>(() => env.Queue("nope"));
    }

    private sealed class NonSeekable(byte[] data) : MemoryStream(data)
    {
        public override bool CanSeek => false;
    }
}
