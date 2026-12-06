using System.Collections.Concurrent;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Http;

namespace Opngw.Sdk.Dev.Tests;

/// <summary>The dev runtime (python/tests/test_dev.py, dev/dev_test.go and the Java SDK's DevRuntimeTest).</summary>
public sealed class DevRuntimeTests : IDisposable
{
    private static readonly DateTimeOffset Start = DateTimeOffset.Parse("2026-12-04T10:00:00Z", System.Globalization.CultureInfo.InvariantCulture);

    private readonly string _dir = Path.Combine(Path.GetTempPath(), "opngw-dev-" + Guid.NewGuid().ToString("N"));

    public void Dispose()
    {
        try
        {
            Directory.Delete(_dir, recursive: true);
        }
        catch (DirectoryNotFoundException)
        {
            // nothing was written
        }
    }

    private static Task<DevRuntime> DevAsync(DevRuntimeOptions options) =>
        DevRuntime.StartAsync(options with { Clock = options.Clock ?? DevClock.Virtual(Start) });

    private static Dictionary<string, DevBinding> Bindings(params (string Name, DevBinding Binding)[] bindings) =>
        bindings.ToDictionary(b => b.Name, b => b.Binding);

    private static byte[] Utf8(string text) => Encoding.UTF8.GetBytes(text);

    private static string Text(byte[] body) => Encoding.UTF8.GetString(body);

    private static Dictionary<string, string> NoHeaders() => [];

    [Fact]
    public async Task Sqlite_has_D1_semantics()
    {
        await using (var r = await DevAsync(new() { Dir = _dir, Bindings = Bindings(("db", new(BindingKind.Sqlite))) }))
        using (var env = r.Env())
        {
            var db = env.Sqlite("db");
            await db.ExecAsync("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB); INSERT INTO t (id, name) VALUES (9007199254740993, 'big')");
            var run = await db.Prepare("INSERT INTO t (name, data) VALUES (?, ?)").Bind("x", new byte[] { 1, 2 }).RunAsync();
            Assert.Equal(9007199254740994L, run.Meta.LastRowId);
            Assert.Equal(1, run.Meta.Changes);
            Assert.True(run.Meta.ServedByPrimary);
            var row = await db.Prepare("SELECT id, name, data FROM t WHERE name = ?").Bind("x").FirstAsync();
            Assert.NotNull(row);
            Assert.Equal(9007199254740994L, row.GetInt64("id"));
            Assert.Equal("x", row.Get<string>("name"));
            Assert.Equal(new byte[] { 1, 2 }, row.Get<byte[]>("data"));
            // A batch is one transaction.
            await Assert.ThrowsAsync<OpngwSqliteException>(() => db.BatchAsync([
                db.Prepare("INSERT INTO t (name) VALUES ('a')"),
                db.Prepare("INSERT INTO nope VALUES (1)"),
            ]));
            Assert.Equal(2L, await db.Prepare("SELECT count(*) AS n FROM t").FirstAsync<long>("n"));
            var types = await db.Prepare("SELECT 1.5 AS f, NULL AS z, ? AS t, 2.0 AS w").Bind(true).FirstAsync();
            Assert.NotNull(types);
            Assert.Equal(1.5, types.Get<double>("f"));
            Assert.Null(types["z"]);
            Assert.Equal(1L, types.GetInt64("t"));
            Assert.IsType<double>(types["w"]);
        }
        Assert.True(File.Exists(Path.Combine(_dir, "db.sqlite")));
    }

    [Fact]
    public async Task Sqlite_sessions_and_bookmarks()
    {
        await using var r = await DevAsync(new() { Dir = _dir, Bindings = Bindings(("db", new(BindingKind.Sqlite))) });
        using var env = r.Env();
        var db = env.Sqlite("db");
        var s = db.WithSession(SqliteSession.FirstPrimary);
        await s.Prepare("CREATE TABLE t (x)").RunAsync();
        var first = s.Bookmark;
        var meta = await s.Prepare("INSERT INTO t VALUES (1)").RunAsync();
        Assert.True(meta.Meta.ServedByPrimary);
        var second = s.Bookmark!;
        Assert.Equal("0000000000000000-0000000000000001", first);
        Assert.True(string.CompareOrdinal(second, first) > 0);
        var next = db.WithSession(second);
        Assert.Equal(1L, await next.Prepare("SELECT count(*) AS n FROM t").FirstAsync<long>("n"));
        Assert.True(string.CompareOrdinal(next.Bookmark, second) >= 0);
        using var client = new HttpClient();
        foreach (var header in new[] { "first-replica", "00000000000000AA-0000000000000001", "1-2" })
        {
            using var request = new HttpRequestMessage(HttpMethod.Post, r.Url + "/v1/sqlite/db/query")
            {
                Content = new StringContent("""{"sql":"SELECT 1","params":[]}"""),
            };
            request.Headers.TryAddWithoutValidation("x-opngw-session", header);
            using var response = await client.SendAsync(request);
            Assert.Equal(400, (int)response.StatusCode);
            Assert.Contains("\"invalid\"", await response.Content.ReadAsStringAsync(), StringComparison.Ordinal);
        }
    }

    [Fact]
    public async Task Bucket_versions_conditions_ranges()
    {
        await using var r = await DevAsync(new()
        {
            Bindings = Bindings(("files", new(BindingKind.Bucket)), ("archive", new(BindingKind.Bucket) { Versioning = true })),
        });
        using var env = r.Env();
        var files = env.Bucket("files");
        var put = await files.PutAsync("a/b.txt", "hello world", new BucketPutOptions
        {
            HttpMetadata = new HttpMetadata { ContentType = "text/plain" },
            CustomMetadata = new Dictionary<string, string> { ["owner"] = "ada" },
        });
        Assert.Null(put.VersionId);
        await using (var got = await files.GetAsync("a/b.txt", new BucketGetOptions { Range = new BucketRange { Offset = 6, Length = 5 } }))
        {
            Assert.Equal("world", await got.ReadTextAsync());
            Assert.Equal(11, got.Size);
            Assert.Equal("ada", got.CustomMetadata["owner"]);
            Assert.Equal("text/plain", got.HttpMetadata.ContentType);
        }
        await Assert.ThrowsAsync<NotModifiedException>(() => files.GetAsync("a/b.txt", new BucketGetOptions { IfNoneMatch = put.Etag }));
        await Assert.ThrowsAsync<PreconditionFailedException>(() => files.PutAsync("a/b.txt", "x", new BucketPutOptions { IfMatch = "nope" }));
        await Assert.ThrowsAsync<RangeNotSatisfiableException>(() => files.GetAsync("a/b.txt", new BucketGetOptions { Range = new BucketRange { Offset = 50 } }));
        await Assert.ThrowsAsync<NotModifiedException>(() => files.GetAsync("a/b.txt", new BucketGetOptions { UploadedAfter = Start.AddSeconds(1) }));
        Assert.Equal(["a/"], (await files.ListAsync(new BucketListOptions { Delimiter = "/" })).DelimitedPrefixes);
        await files.PutAsync("top", "x");
        Assert.Single((await files.ListAsync(new BucketListOptions { Delimiter = "/" })).Objects);
        Assert.Equal(1, (await files.HeadAsync("top")).Size);
        await files.DeleteAsync("top");
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => files.HeadAsync("top"));

        var archive = env.Bucket("archive");
        var v1 = await archive.PutAsync("doc", "one");
        var v2 = await archive.PutAsync("doc", "two");
        Assert.NotNull(v1.VersionId);
        Assert.NotEqual(v1.VersionId, v2.VersionId);
        await using (var old = await archive.GetAsync("doc", new BucketGetOptions { VersionId = v1.VersionId }))
        {
            Assert.Equal("one", await old.ReadTextAsync());
            Assert.Equal(v1.VersionId, old.VersionId);
        }
        Assert.Equal(v2.VersionId, (await archive.HeadAsync("doc")).VersionId);
        await archive.PutAsync("other", "x");
        await archive.DeleteAsync("doc");
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => archive.HeadAsync("doc"));
        var page = await archive.ListVersionsAsync(new BucketListVersionsOptions { Limit = 1 });
        Assert.True(page.Truncated);
        Assert.Equal("doc", page.Cursor);
        Assert.Equal(3, page.Versions.Count);
        Assert.True(page.Versions[0].DeleteMarker);
        Assert.True(page.Versions[0].Latest);
        var marker = page.Versions[0].VersionId;
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => archive.HeadAsync("doc", new BucketHeadOptions { VersionId = marker }));
        var next = await archive.ListVersionsAsync(new BucketListVersionsOptions { Cursor = page.Cursor });
        Assert.Single(next.Versions);
        Assert.Equal("other", next.Versions[0].Key);
        Assert.False(next.Truncated);
        // Removing the marker brings the newest version back.
        await archive.DeleteVersionAsync("doc", marker);
        Assert.Equal(v2.VersionId, (await archive.HeadAsync("doc")).VersionId);
    }

    [Fact]
    public void Conditions_and_ranges()
    {
        Assert.Equal(0, new Conditions("", "", "", "").Evaluate(null, false));
        var o = new StoredObject(1, "k", null, true, false, [], 10, "abc", Start.ToUnixTimeMilliseconds(),
            new Dictionary<string, string>(), new Dictionary<string, string>());
        var date = Start.UtcDateTime.ToString("r", System.Globalization.CultureInfo.InvariantCulture);
        Assert.Equal(0, new Conditions("W/\"abc\", \"x\"", "", "", "").Evaluate(o, false));
        Assert.Equal(412, new Conditions("\"x\"", "", "", "").Evaluate(o, false));
        Assert.Equal(304, new Conditions("", "*", "", "").Evaluate(o, false));
        Assert.Equal(412, new Conditions("", "*", "", "").Evaluate(o, true));
        Assert.Equal(304, new Conditions("", "", "", date).Evaluate(o, false));
        Assert.Equal(0, new Conditions("", "", date, "").Evaluate(o, false));
        Assert.Equal(304, new Conditions("", "", "", "Friday, 04-Dec-26 10:00:00 GMT").Evaluate(o, false));
        Assert.Throws<DevFailure>(() => new Conditions("", "", "", "yesterday").Evaluate(o, false));
        Assert.Equal(new ByteRange(6, 9), Conditions.ParseRange("bytes=6-", 10));
        Assert.Equal(new ByteRange(7, 9), Conditions.ParseRange("bytes=-3", 10));
        Assert.Equal(new ByteRange(0, 9), Conditions.ParseRange("bytes=0-100", 10));
        Assert.Null(Conditions.ParseRange("bytes=10-", 10));
        Assert.Null(Conditions.ParseRange("bytes=-", 10));
        Assert.Null(Conditions.ParseRange("items=0-1", 10));
    }

    [Fact]
    public async Task Kv_expires_on_the_runtime_clock()
    {
        await using var r = await DevAsync(new() { Bindings = Bindings(("cache", new(BindingKind.Kv))) });
        using var env = r.Env();
        var kv = env.Kv("cache");
        await kv.PutAsync("k", "v", new KvPutOptions { ExpirationTtl = TimeSpan.FromMinutes(1), Metadata = new { n = 1 } });
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.PutAsync("short", "v", new KvPutOptions { ExpirationTtl = TimeSpan.FromSeconds(1) }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => kv.PutAsync("soon", "v", new KvPutOptions { Expiration = Start.AddSeconds(59) }));
        var got = await kv.GetAsync("k");
        Assert.Equal("v", got.Text());
        Assert.Equal("""{"n":1}""", got.Metadata!.Value.GetRawText());
        Assert.Equal(Start.AddSeconds(60), got.Expiration);
        Assert.Single((await kv.ListAsync()).Keys);
        r.Clock.Advance(TimeSpan.FromSeconds(61));
        await Assert.ThrowsAsync<OpngwKeyNotFoundException>(() => kv.GetAsync("k"));
        Assert.Empty((await kv.ListAsync()).Keys);
        await kv.PutAsync("a", "1");
        await kv.PutAsync("b", "2");
        await kv.PutAsync("c", "3");
        var page = await kv.ListAsync(new KvListOptions { Limit = 2 });
        Assert.False(page.ListComplete);
        Assert.Equal("b", page.Cursor);
        await kv.DeleteAsync("a");
        await Assert.ThrowsAsync<OpngwKeyNotFoundException>(() => kv.GetAsync("a"));
    }

    private static InvocationAnswer Answer(MessageBatch batch) => new(200, batch.Answer().ToJson());

    [Fact]
    public async Task Queue_consumer_retries_and_dead_letter()
    {
        var seen = new ConcurrentDictionary<string, int>();
        var tokens = new ConcurrentQueue<string>();
        Task<InvocationAnswer> Handler(InvocationCall call, CancellationToken cancellationToken)
        {
            Assert.Equal(InvocationCall.QueuePath, call.Path);
            tokens.Enqueue(call.Headers["authorization"]);
            var batch = MessageBatch.FromJson(call.Body.Span);
            foreach (var m in batch.Messages)
            {
                seen.AddOrUpdate(m.Text(), 1, (_, n) => n + 1);
                if (m.Text() == "bad")
                {
                    m.Retry(); // after the consumer's retry delay
                }
            }
            return Task.FromResult(Answer(batch));
        }
        await using var r = await DevAsync(new()
        {
            Token = "secret",
            Invocations = Handler,
            Bindings = Bindings(
                ("jobs", new(BindingKind.Queue) { Consumer = new() { BatchSize = 5, Retries = 1, RetryDelay = TimeSpan.FromSeconds(30), DeadLetter = "jobs-dlq" } }),
                ("jobs-dlq", new(BindingKind.Queue))),
        });
        using var env = r.Env();
        await env.Queue("jobs").SendAsync("good", new QueueSendOptions { ContentType = QueueContentType.Text });
        await env.Queue("jobs").SendAsync("bad", new QueueSendOptions { ContentType = QueueContentType.Text });
        await r.DrainAsync();
        Assert.Equal(1, seen["good"]);
        Assert.Equal(2, seen["bad"]);
        Assert.Equal("Bearer secret", tokens.First());
        // The retry waited for the consumer's delay on the virtual clock.
        Assert.Equal(Start.AddSeconds(30), r.Clock.Now);
        var dead = await env.Queue("jobs-dlq").PullAsync();
        Assert.Single(dead);
        Assert.Equal("bad", dead[0].Text());
        Assert.Equal(new Delivery(0, 0, 0, null), await r.DeliverQueueAsync("jobs"));
        await Assert.ThrowsAsync<ArgumentException>(() => r.DeliverQueueAsync("jobs-dlq"));
        await Assert.ThrowsAsync<ArgumentException>(() => r.DeliverQueueAsync("nope"));
    }

    [Fact]
    public async Task Failed_batches_are_retried_and_delayed_messages_wait()
    {
        var sizes = new ConcurrentQueue<int>();
        Task<InvocationAnswer> Failing(InvocationCall call, CancellationToken cancellationToken)
        {
            sizes.Enqueue(MessageBatch.FromJson(call.Body.Span).Messages.Count);
            throw new InvalidOperationException("boom");
        }
        await using var r = await DevAsync(new()
        {
            Invocations = Failing,
            Bindings = Bindings(("jobs", new(BindingKind.Queue) { DeliveryDelay = TimeSpan.FromMinutes(1), Consumer = new() { Retries = 2 } })),
        });
        using var env = r.Env();
        await env.Queue("jobs").SendAsync(new { n = 1 });
        Assert.False(await r.TickAsync());
        r.Clock.Advance(TimeSpan.FromMinutes(1));
        var d = await r.DeliverQueueAsync("jobs");
        Assert.Equal(1, d.Messages);
        Assert.Equal(1, d.Retried);
        Assert.Equal("boom", d.Error);
        await r.DrainAsync();
        // Three attempts (two retries), then the message is gone without a dead-letter queue.
        Assert.Equal([1, 1, 1], sizes);
        Assert.Empty(await env.Queue("jobs").PullAsync());
    }

    [Fact]
    public async Task Pulled_messages_settle_and_expire()
    {
        await using var r = await DevAsync(new()
        {
            Bindings = Bindings(("jobs", new(BindingKind.Queue) { Consumer = new() { Retries = 0, DeadLetter = "dlq" } }), ("dlq", new(BindingKind.Queue))),
        });
        using var env = r.Env();
        var q = env.Queue("jobs");
        await q.SendAsync(new byte[] { 1, 2, 3 });
        var got = await q.PullAsync();
        Assert.Single(got);
        Assert.Equal(new byte[] { 1, 2, 3 }, got[0].Bytes());
        Assert.Equal(1, got[0].Attempts);
        Assert.Empty(await q.PullAsync());
        // The lease runs out after its last attempt: the message is dead.
        r.Clock.Advance(TimeSpan.FromSeconds(31));
        Assert.Empty(await q.PullAsync());
        var dead = await env.Queue("dlq").PullAsync();
        Assert.Single(dead);
        Assert.Equal(1, (await env.Queue("dlq").AckAsync([dead[0].LeaseId!])).Acked);
    }

    /// <summary>A loopback HTTP server for a test.</summary>
    private static Task<HttpHost> ServerAsync(Func<HttpContext, Task> handle) => HttpHost.StartAsync("127.0.0.1", 0, handle);

    private static async Task<string> BodyAsync(HttpRequest request)
    {
        using var reader = new StreamReader(request.Body, Encoding.UTF8);
        return await reader.ReadToEndAsync();
    }

    [Fact]
    public async Task Cron_service_and_postgres_bindings()
    {
        var fires = new ConcurrentQueue<string>();
        Task<InvocationAnswer> Handler(InvocationCall call, CancellationToken cancellationToken)
        {
            using var doc = JsonDocument.Parse(call.Body);
            var at = DateTimeOffset.FromUnixTimeMilliseconds(doc.RootElement.GetProperty("scheduled_time").GetInt64());
            fires.Enqueue($"{doc.RootElement.GetProperty("cron").GetString()}@{at:yyyy-MM-ddTHH:mm:ssZ}");
            return Task.FromResult(InvocationAnswer.Ok);
        }
        await using var echo = await ServerAsync(async context =>
        {
            var line = $"{context.Request.Method} {context.Request.Path}{context.Request.QueryString} {context.Request.Headers["x-opngw-caller"]}";
            await BodyAsync(context.Request);
            context.Response.Headers["x-echo"] = "yes";
            await context.Response.WriteAsync(line);
        });
        await using var r = await DevAsync(new()
        {
            Invocations = Handler,
            Crons = ["*/15 * * * *"],
            Bindings = Bindings(
                ("payments", new(BindingKind.Service) { Target = echo.Url }),
                ("pg", new(BindingKind.Postgres) { ConnectionString = "postgres://app:s%40cret@db.local:6543/shop", OwnerConnectionString = "postgres://owner:pw@db.local/shop" })),
        });
        using var env = r.Env();
        // The first tick notes the minute; the next fires the quarters of the last five minutes.
        Assert.False(await r.TickAsync());
        r.Clock.Advance(TimeSpan.FromHours(1));
        Assert.True(await r.TickAsync());
        Assert.Equal(["*/15 * * * *@2026-12-04T11:00:00Z"], fires);
        r.Clock.Advance(TimeSpan.FromSeconds(30));
        await r.ScheduledAsync("0 3 * * *");
        Assert.Equal("0 3 * * *@2026-12-04T11:00:00Z", fires.Last());

        using (var response = await env.Service("payments").FetchAsync("http://payments/pay?x=1", HttpMethod.Post, new StringContent("hi")))
        {
            Assert.Equal("POST /pay?x=1 dev/local", await response.Content.ReadAsStringAsync());
            Assert.Equal("yes", response.Headers.GetValues("x-echo").Single());
        }
        var info = await env.Postgres("pg").InfoAsync();
        Assert.Equal("db.local", info.Host);
        Assert.Equal(6543, info.Port);
        Assert.Equal("app", info.User);
        Assert.Equal("s@cret", info.Password);
        Assert.Equal("shop", info.Database);
        // Env() hands the binding its connection string; the RPC answers both roles.
        var owner = Text((await r.AnswerAsync("GET", "/v1/postgres/pg?role=owner", NoHeaders(), [])).Body);
        Assert.Contains("\"user\":\"owner\",\"password\":\"pw\"", owner, StringComparison.Ordinal);
        Assert.Contains("\"port\":5432", owner, StringComparison.Ordinal);
        Assert.Equal(400, (await r.AnswerAsync("GET", "/v1/postgres/pg?role=root", NoHeaders(), [])).Status);
    }

    [Fact]
    public async Task The_sdks_invocations_in_this_process()
    {
        var fires = new ConcurrentQueue<string>();
        var bodies = new ConcurrentQueue<string>();
        var invocations = new Invocations
        {
            Token = "tok",
            Scheduled = (controller, ct) =>
            {
                fires.Enqueue($"{controller.Cron}@{controller.ScheduledTime:yyyy-MM-ddTHH:mm:ssZ}");
                return Task.CompletedTask;
            },
            Queue = (batch, ct) =>
            {
                foreach (var m in batch.Messages)
                {
                    bodies.Enqueue(m.Text());
                    if (m.Attempts == 1)
                    {
                        m.Retry();
                    }
                }
                return Task.CompletedTask;
            },
        };
        await using (var r = await DevAsync(new()
        {
            Token = "tok",
            Invocations = InvocationHandlers.From(invocations),
            Bindings = Bindings(("jobs", new(BindingKind.Queue) { Consumer = new() })),
        }))
        using (var env = r.Env())
        {
            await r.ScheduledAsync("0 * * * *");
            Assert.Equal(["0 * * * *@2026-12-04T10:00:00Z"], fires);
            await env.Queue("jobs").SendAsync("once more", new QueueSendOptions { ContentType = QueueContentType.Text });
            await r.DrainAsync();
            Assert.Equal(["once more", "once more"], bodies);
        }
        // A token the component does not expect: the fire fails.
        await using (var r = await DevAsync(new() { Token = "other", Invocations = InvocationHandlers.From(invocations) }))
        {
            await Assert.ThrowsAsync<InvalidOperationException>(() => r.ScheduledAsync("0 * * * *"));
        }
    }

    [Fact]
    public async Task Invocations_reach_a_target_url()
    {
        var requests = new ConcurrentQueue<string>();
        await using var server = await ServerAsync(async context =>
        {
            var body = await BodyAsync(context.Request);
            requests.Enqueue($"{context.Request.Path} {context.Request.Headers.Authorization}");
            if (context.Request.Path == InvocationCall.QueuePath)
            {
                var batch = MessageBatch.FromJson(Encoding.UTF8.GetBytes(body));
                batch.Messages[0].Retry(TimeSpan.FromSeconds(5));
                await context.Response.Body.WriteAsync(batch.Answer().ToJson());
            }
        });
        await using var r = await DevAsync(new()
        {
            Token = "t0",
            Target = server.Url + "/",
            Bindings = Bindings(("jobs", new(BindingKind.Queue) { Consumer = new() })),
        });
        using var env = r.Env();
        await r.ScheduledAsync("* * * * *");
        await env.Queue("jobs").SendBatchAsync([new QueueMessage(1), new QueueMessage(2)]);
        Assert.Equal(new Delivery(2, 1, 1, null), await r.DeliverQueueAsync("jobs"));
        Assert.Equal([InvocationCall.ScheduledPath + " Bearer t0", InvocationCall.QueuePath + " Bearer t0"], requests);
    }

    [Fact]
    public async Task Cron_failures_surface_after_the_tick()
    {
        static Task<InvocationAnswer> Broken(InvocationCall call, CancellationToken cancellationToken) =>
            Task.FromResult(new InvocationAnswer(500, Encoding.UTF8.GetBytes("no")));
        await using (var r = await DevAsync(new() { Invocations = Broken, Crons = ["* * * * *"] }))
        {
            Assert.False(await r.TickAsync());
            r.Clock.Advance(TimeSpan.FromMinutes(1));
            var e = await Assert.ThrowsAsync<InvalidOperationException>(() => r.TickAsync());
            Assert.Contains("status 500: no", e.Message, StringComparison.Ordinal);
            await Assert.ThrowsAsync<InvalidOperationException>(() => r.ScheduledAsync("0 0 * * *"));
        }
        await using (var r = await DevAsync(new()))
        {
            await Assert.ThrowsAsync<InvalidOperationException>(() => r.ScheduledAsync("0 0 * * *"));
        }
        await Assert.ThrowsAsync<FormatException>(() => DevAsync(new() { Crons = ["* * *"] }));
    }

    [Fact]
    public async Task Run_ticks_until_canceled()
    {
        var bodies = new ConcurrentQueue<string>();
        Task<InvocationAnswer> Handler(InvocationCall call, CancellationToken cancellationToken)
        {
            var batch = MessageBatch.FromJson(call.Body.Span);
            foreach (var m in batch.Messages)
            {
                bodies.Enqueue(m.Text());
            }
            return Task.FromResult(Answer(batch));
        }
        await using var r = await DevRuntime.StartAsync(new() { Invocations = Handler, Bindings = Bindings(("jobs", new(BindingKind.Queue) { Consumer = new() })) });
        using var env = r.Env();
        using var stop = new CancellationTokenSource();
        var running = r.RunAsync(stop.Token);
        await env.Queue("jobs").SendAsync("now", new QueueSendOptions { ContentType = QueueContentType.Text });
        for (var i = 0; i < 100 && bodies.IsEmpty; i++)
        {
            await Task.Delay(50);
        }
        await stop.CancelAsync();
        await running;
        Assert.Equal(["now"], bodies);
        Assert.False(r.Clock.IsVirtual);
    }

    [Fact]
    public void Cron_expressions()
    {
        var weekdays = Cron.Parse("0 9 * * 1-5");
        Assert.Equal(DateTimeOffset.Parse("2026-12-07T09:00:00Z", System.Globalization.CultureInfo.InvariantCulture), weekdays.Next(Start));
        var both = Cron.Parse("0 0 13 * 5");
        Assert.True(both.Matches(DateTimeOffset.Parse("2026-12-04T00:00:00Z", System.Globalization.CultureInfo.InvariantCulture)));
        Assert.True(both.Matches(DateTimeOffset.Parse("2026-12-13T00:00:00Z", System.Globalization.CultureInfo.InvariantCulture)));
        Assert.False(both.Matches(DateTimeOffset.Parse("2026-12-05T00:00:00Z", System.Globalization.CultureInfo.InvariantCulture)));
        Assert.True(Cron.Parse("0 0 * * 7").Matches(DateTimeOffset.Parse("2026-12-06T00:00:00Z", System.Globalization.CultureInfo.InvariantCulture)));
        Assert.Equal(DateTimeOffset.Parse("2026-12-04T10:15:00Z", System.Globalization.CultureInfo.InvariantCulture), Cron.Parse("*/15 * * * *").Next(Start));
        Assert.Equal(DateTimeOffset.Parse("2027-02-28T12:00:00Z", System.Globalization.CultureInfo.InvariantCulture), Cron.Parse("0 12 28 2 *").Next(Start));
        Assert.Null(Cron.Parse("0 0 31 2 *").Next(Start));
        Assert.Equal("5,10-20/5 * * * *", Cron.Parse("5,10-20/5 * * * *").ToString());
        Assert.Equal(Cron.Parse("0 * * * *"), Cron.Parse("0 * * * *"));
        foreach (var bad in new[] { "* * * *", "60 * * * *", "*/0 * * * *", "MON * * * *", "5-1 * * * *", "" })
        {
            var e = Assert.Throws<FormatException>(() => Cron.Parse(bad));
            Assert.Contains("cron", e.Message, StringComparison.Ordinal);
            Assert.False(Cron.TryParse(bad, out _));
        }
    }

    [Fact]
    public async Task Local_targets_and_other_processes()
    {
        var file = Path.Combine(_dir, "app.sqlite");
        using (var env = Env.Create(new EnvOptions
        {
            Bindings = new Dictionary<string, BindingConfig>
            {
                ["db"] = new() { Kind = BindingKind.Sqlite, File = file },
                ["files"] = new() { Kind = BindingKind.Bucket, Memory = true },
                ["cache"] = new() { Kind = BindingKind.Kv, Memory = true },
                ["jobs"] = new() { Kind = BindingKind.Queue, Memory = true },
                ["pg"] = new() { Kind = BindingKind.Postgres, Memory = true },
            },
        }))
        {
            await env.Sqlite("db").Prepare("CREATE TABLE x (a)").RunAsync();
            await env.Bucket("files").PutAsync("k", "v");
            Assert.Equal(1, (await env.Bucket("files").HeadAsync("k")).Size);
            await env.Kv("cache").PutAsync("k", "v");
            Assert.Equal("v", (await env.Kv("cache").GetAsync("k")).Text());
            await env.Queue("jobs").SendAsync("x");
            Assert.Single(await env.Queue("jobs").PullAsync());
            Assert.Throws<WrongKindException>(() => env.Postgres("files"));
            var none = Assert.Throws<ConfigurationException>(() => env.Postgres("pg"));
            Assert.Equal("unsupported", none.Code);
        }
        Assert.True(File.Exists(file));

        // Another process (a container) sees the same bindings through Environ().
        await using var r = await DevAsync(new() { Bindings = Bindings(("cache", new(BindingKind.Kv))) });
        var vars = r.Environ();
        using var other = Env.FromEnvironment(new EnvOptions { Variables = vars });
        using var mine = r.Env();
        Assert.Equal("""{"cache":{"kind":"kv"}}""", vars["OPNGW_BINDINGS"]);
        Assert.Equal(r.Url, vars["OPNGW_BINDINGS_URL"]);
        Assert.NotEmpty(vars["OPNGW_INVOCATION_TOKEN"]);
        await other.Kv("cache").PutAsync("shared", "yes");
        Assert.Equal("yes", (await mine.Kv("cache").GetAsync("shared")).Text());
        await other.DiscoverAsync();
    }

    [Fact]
    public async Task State_survives_in_its_directory()
    {
        await using (var r = await DevAsync(new() { Dir = _dir, Bindings = Bindings(("files", new(BindingKind.Bucket))) }))
        using (var env = r.Env())
        {
            await env.Bucket("files").PutAsync("k", "kept");
        }
        Assert.True(File.Exists(Path.Combine(_dir, "state.sqlite")));
        await using (var r = await DevAsync(new() { Dir = _dir, Bindings = Bindings(("files", new(BindingKind.Bucket))) }))
        using (var env = r.Env())
        {
            await using var got = await env.Bucket("files").GetAsync("k");
            Assert.Equal("kept", await got.ReadTextAsync());
        }
    }

    [Fact]
    public async Task Browsers_answer_unsupported_in_dev()
    {
        await using (var r = await DevAsync(new() { Bindings = Bindings(("web", new(BindingKind.Browser)), ("checkout", new(BindingKind.Workflow))) }))
        using (var env = r.Env())
        {
            Assert.Equal(BindingKind.Browser, env.Kind("web"));
            var e = await Assert.ThrowsAnyAsync<OpngwException>(() => env.Browser("web").AcquireAsync());
            Assert.Equal(501, e.Status);
            Assert.Equal("unsupported_in_dev", e.Code);
            // Workflows are served: an instance waits for its first call.
            var w = await env.Workflow("checkout").CreateAsync(new WorkflowCreateOptions { Id = "i-1" });
            Assert.Equal("queued", (await w.StatusAsync()).Status);
            Assert.Equal("""{"checkout":{"kind":"workflow","workflow":"checkout"},"web":{"kind":"browser"}}""", r.BindingsJson());
            using var client = new HttpClient();
            using var response = await client.GetAsync(r.Url + "/v1/kv/nope/keys");
            Assert.Equal(404, (int)response.StatusCode);
            Assert.Equal("binding_not_found", response.Headers.GetValues("x-opngw-error").Single());
        }
        await Assert.ThrowsAsync<ArgumentException>(() => DevAsync(new() { Bindings = Bindings(("q", new(BindingKind.Kv) { Consumer = new() })) }));
        await Assert.ThrowsAsync<ArgumentException>(() => DevAsync(new() { Bindings = Bindings(("o", new(BindingKind.DurableObject))) }));
        await Assert.ThrowsAsync<ArgumentException>(() => DevAsync(new() { Bindings = Bindings(("q", new(BindingKind.Queue) { Consumer = new() { BatchSize = 0 } })) }));
    }

    [Fact]
    public async Task Rpc_answers()
    {
        await using var r = await DevAsync(new() { Bindings = Bindings(("db", new(BindingKind.Sqlite)), ("q", new(BindingKind.Queue))) });
        var bindings = await r.AnswerAsync("GET", "/v1/bindings", NoHeaders(), []);
        Assert.Equal(200, bindings.Status);
        Assert.Equal("""{"version":1,"bindings":{"db":{"kind":"sqlite"},"q":{"kind":"queue"}}}""", Text(bindings.Body));
        var post = await r.AnswerAsync("POST", "/v1/bindings", NoHeaders(), []);
        Assert.Equal(405, post.Status);
        Assert.Equal("GET", post.Headers["allow"]);
        Assert.Equal(404, (await r.AnswerAsync("GET", "/v2/bindings", NoHeaders(), [])).Status);
        Assert.Equal(409, (await r.AnswerAsync("POST", "/v1/queue/db/pull", NoHeaders(), [])).Status);
        var bad = await r.AnswerAsync("POST", "/v1/sqlite/db/query", NoHeaders(), Utf8("{"));
        Assert.Equal(400, bad.Status);
        Assert.Equal("invalid", bad.Headers["x-opngw-error"]);
        var sql = await r.AnswerAsync("POST", "/v1/sqlite/db/query", NoHeaders(), Utf8("""{"sql":"SELEC 1"}"""));
        Assert.Equal(400, sql.Status);
        Assert.Equal("sql", sql.Headers["x-opngw-error"]);
        var two = await r.AnswerAsync("POST", "/v1/sqlite/db/query", NoHeaders(), Utf8("""{"sql":"SELECT 1; SELECT 2"}"""));
        Assert.Equal("sql", two.Headers["x-opngw-error"]);
        var big = await r.AnswerAsync("POST", "/v1/sqlite/db/query", NoHeaders(), Utf8("""{"sql":"SELECT ? AS a, ? AS b","params":[9007199254740993, {"blob":"AQI="}]}"""));
        Assert.Contains("""
            "rows":[["9007199254740993",{"blob":"AQI="}]]
            """, Text(big.Body), StringComparison.Ordinal);
        Assert.Equal(400, (await r.AnswerAsync("POST", "/v1/queue/q/messages", NoHeaders(), Utf8("""{"messages":[{"body":1,"delay_seconds":43201}]}"""))).Status);
        Assert.Equal(400, (await r.AnswerAsync("POST", "/v1/queue/q/messages", NoHeaders(), Utf8("""{"messages":[{"body":"x","content_type":"v8"}]}"""))).Status);
        Assert.Equal(400, (await r.AnswerAsync("POST", "/v1/queue/q/pull", NoHeaders(), Utf8("""{"batch_size":101}"""))).Status);
        var browser = await r.AnswerAsync("POST", "/v1/browser/web/sessions", NoHeaders(), []);
        Assert.Equal(501, browser.Status);
        Assert.Equal("unsupported_in_dev", browser.Headers["x-opngw-error"]);
    }
}
