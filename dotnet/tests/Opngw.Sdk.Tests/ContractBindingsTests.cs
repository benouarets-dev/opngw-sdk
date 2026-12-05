using System.Net;
using System.Net.Http.Json;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

// Buckets, KV, queues, PostgreSQL and service bindings against the contract server.
public partial class ContractTests
{
    /// <summary>A stream of <paramref name="size"/> copies of <paramref name="value"/> that cannot
    /// seek (so it goes chunked).</summary>
    private sealed class Repeat(byte value, long size) : Stream
    {
        private long _left = size;

        public override bool CanRead => true;

        public override bool CanSeek => false;

        public override bool CanWrite => false;

        public override long Length => throw new NotSupportedException();

        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }

        public override int Read(byte[] buffer, int offset, int count)
        {
            var n = (int)Math.Min(count, _left);
            buffer.AsSpan(offset, n).Fill(value);
            _left -= n;
            return n;
        }

        public override void Flush()
        {
        }

        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();

        public override void SetLength(long value) => throw new NotSupportedException();

        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }

    [ContractFact]
    public async Task Bucket_versions()
    {
        using var env = await ContractEnvAsync();
        var archive = env.Bucket("archive");
        var key = $"{Run}/versions/doc";
        var v1 = await archive.PutAsync(key, "one");
        var v2 = await archive.PutAsync(key, "two");
        Assert.NotNull(v1.VersionId);
        Assert.NotNull(v2.VersionId);
        Assert.NotEqual(v1.VersionId, v2.VersionId);
        Assert.Equal(v2.VersionId, (await archive.HeadAsync(key)).VersionId);
        await using (var old = await archive.GetAsync(key, new BucketGetOptions { VersionId = v1.VersionId }))
        {
            Assert.Equal("one", await old.ReadTextAsync());
            Assert.Equal(v1.VersionId, old.VersionId);
        }
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => archive.HeadAsync(key, new BucketHeadOptions { VersionId = "no-such-version" }));
        await archive.PutAsync($"{Run}/versions/other", "x");
        await archive.DeleteAsync(key);
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => archive.HeadAsync(key));
        var page = await archive.ListVersionsAsync(new BucketListVersionsOptions { Prefix = $"{Run}/versions/", Limit = 1 });
        Assert.True(page.Truncated);
        Assert.NotNull(page.Cursor);
        Assert.Equal([(true, true), (false, false), (false, false)], page.Versions.Select(v => (v.DeleteMarker, v.Latest)));
        Assert.Equal([v2.VersionId!, v1.VersionId!], page.Versions.Skip(1).Select(v => v.VersionId));
        var marker = page.Versions[0].VersionId;
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => archive.HeadAsync(key, new BucketHeadOptions { VersionId = marker }));
        var rest = await archive.ListVersionsAsync(new BucketListVersionsOptions { Prefix = $"{Run}/versions/", Cursor = page.Cursor });
        Assert.Equal([$"{Run}/versions/other"], rest.Versions.Select(v => v.Key));
        Assert.False(rest.Truncated);
        await archive.DeleteVersionAsync(key, marker);
        Assert.Equal(v2.VersionId, (await archive.HeadAsync(key)).VersionId);
        await archive.DeleteVersionAsync(key, v1.VersionId!);
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => archive.GetAsync(key, new BucketGetOptions { VersionId = v1.VersionId }));
        var files = env.Bucket("files");
        Assert.Null((await files.PutAsync($"{Run}/plain", "p")).VersionId);
        Assert.Equal(["null"], (await files.ListVersionsAsync(new BucketListVersionsOptions { Prefix = $"{Run}/plain" })).Versions.Select(v => v.VersionId));
    }

    [ContractFact]
    public async Task Bucket()
    {
        using var env = await ContractEnvAsync(FakeProxy.Bindings(("nobucket", "bucket")));
        var files = env.Bucket("files");
        string K(string k) => $"{Run}/{k}";
        var meta = new HttpMetadata
        {
            ContentType = "text/plain; charset=utf-8",
            ContentLanguage = "de",
            ContentDisposition = "attachment; filename=\"a.txt\"",
            CacheControl = "max-age=60",
        };
        var put = await files.PutAsync(K("a.txt"), "hello world", new BucketPutOptions
        {
            HttpMetadata = meta,
            CustomMetadata = new Dictionary<string, string> { ["Owner"] = "ada", ["trace-id"] = "1 2 3" },
        });
        Assert.Equal((11L, K("a.txt")), (put.Size, put.Key));
        DateTimeOffset at;
        await using (var got = await files.GetAsync(K("a.txt")))
        {
            Assert.Equal("hello world", await got.ReadTextAsync());
            Assert.Equal(put.Etag, got.Etag);
            Assert.Equal(meta, got.HttpMetadata);
            Assert.Equal(new Dictionary<string, string> { ["owner"] = "ada", ["trace-id"] = "1 2 3" }, got.CustomMetadata);
            Assert.NotNull(got.Uploaded);
            Assert.True(DateTimeOffset.UtcNow - got.Uploaded!.Value < TimeSpan.FromMinutes(10));
        }
        var head = await files.HeadAsync(K("a.txt"));
        Assert.Equal(11, head.Size);
        Assert.Equal(meta, head.HttpMetadata);
        at = head.Uploaded!.Value;
        await using (var part = await files.GetAsync(K("a.txt"), new BucketGetOptions { Range = new BucketRange { Offset = 6 } }))
        {
            Assert.Equal("world", await part.ReadTextAsync());
            Assert.Equal((11L, new ObjectRange(6, 5)), (part.Size, part.Range));
        }
        var unsatisfiable = await Assert.ThrowsAsync<RangeNotSatisfiableException>(() => files.GetAsync(K("a.txt"), new BucketGetOptions { Range = new BucketRange { Offset = 50, Length = 2 } }));
        Assert.Equal((11L, 416), (unsatisfiable.Size, unsatisfiable.Status));

        // Conditions.
        await Assert.ThrowsAsync<PreconditionFailedException>(() => files.GetAsync(K("a.txt"), new BucketGetOptions { IfMatch = "nope" }));
        await Assert.ThrowsAsync<NotModifiedException>(() => files.GetAsync(K("a.txt"), new BucketGetOptions { IfNoneMatch = put.Etag }));
        (await files.GetAsync(K("a.txt"), new BucketGetOptions { IfMatch = put.HttpEtag, IfNoneMatch = "old" })).Dispose();
        var second = TimeSpan.FromSeconds(1);
        (await files.GetAsync(K("a.txt"), new BucketGetOptions { UploadedBefore = at })).Dispose();
        await Assert.ThrowsAsync<PreconditionFailedException>(() => files.GetAsync(K("a.txt"), new BucketGetOptions { UploadedBefore = at - second }));
        (await files.GetAsync(K("a.txt"), new BucketGetOptions { UploadedAfter = at - second })).Dispose();
        await Assert.ThrowsAsync<NotModifiedException>(() => files.GetAsync(K("a.txt"), new BucketGetOptions { UploadedAfter = at }));
        foreach (var conditions in new[]
        {
            new BucketPutOptions { IfNoneMatch = "*" },
            new BucketPutOptions { IfMatch = "other" },
            new BucketPutOptions { IfNoneMatch = put.Etag },
            new BucketPutOptions { UploadedBefore = at - second },
            new BucketPutOptions { UploadedAfter = at },
        })
        {
            var failed = await Assert.ThrowsAsync<PreconditionFailedException>(() => files.PutAsync(K("a.txt"), new byte[] { 1, 2 }, conditions));
            Assert.Equal(412, failed.Status);
        }
        await Assert.ThrowsAsync<PreconditionFailedException>(() => files.PutAsync(K("none"), "x", new BucketPutOptions { IfMatch = "*" }));
        var cond = await files.PutAsync(K("cond"), "v1", new BucketPutOptions { IfNoneMatch = "*" });
        await Assert.ThrowsAsync<PreconditionFailedException>(() => files.PutAsync(K("cond"), new Repeat(1, 9 << 20), new BucketPutOptions { IfMatch = "stale" }));
        var big = await files.PutAsync(K("cond"), new Repeat(1, 9 << 20), new BucketPutOptions { IfMatch = cond.Etag });
        Assert.EndsWith("-2", big.Etag, StringComparison.Ordinal);

        // Metadata limits.
        await files.PutAsync(K("m1"), "x", new BucketPutOptions { CustomMetadata = new Dictionary<string, string> { ["a"] = new string('x', 1024), ["b"] = new string('y', 1022) } });
        await Assert.ThrowsAsync<TooLargeException>(() => files.PutAsync(K("m2"), "x", new BucketPutOptions { CustomMetadata = new Dictionary<string, string> { ["a"] = new string('x', 1024), ["b"] = new string('y', 1023) } }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.PutAsync(K("m3"), "x", new BucketPutOptions { CustomMetadata = new Dictionary<string, string> { ["a"] = "ü" } }));

        // Keys.
        string[] keys = ["ü/ß €.txt", "a b+c%20d?e#f&g=h", "a/./b", "x/../y", "../up", "trail/", "a//b", "(1)!*'~", new string('k', 1024 - Run.Length - 1)];
        foreach (var k in keys)
        {
            await files.PutAsync(K(k), k);
            await using var obj = await files.GetAsync(K(k));
            Assert.Equal(k, await obj.ReadTextAsync());
        }
        var listed = new List<string>();
        await foreach (var o in files.ListAllAsync(new BucketListOptions { Prefix = Run + "/", Limit = 3 }))
        {
            listed.Add(o.Key);
        }
        foreach (var k in keys)
        {
            Assert.Contains(K(k), listed);
        }
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.PutAsync(K(new string('k', 1024)), "x"));

        // Folders, a streamed body in parts, delete.
        foreach (var k in new[] { "dir/one", "dir/sub/two" })
        {
            await files.PutAsync(K(k), k);
        }
        var page = await files.ListAsync(new BucketListOptions { Prefix = K("dir/"), Delimiter = "/" });
        Assert.Equal([K("dir/one")], page.Objects.Select(o => o.Key));
        Assert.Equal([K("dir/sub/")], page.DelimitedPrefixes);
        Assert.Equal((false, (string?)null), (page.Truncated, page.Cursor));
        var stream = await files.PutAsync(K("big.bin"), new Repeat(9, 9 << 20));
        Assert.Equal(9 << 20, stream.Size);
        Assert.EndsWith("-2", stream.Etag, StringComparison.Ordinal);
        await using (var tail = await files.GetAsync(K("big.bin"), new BucketGetOptions { Range = new BucketRange { Suffix = 4 } }))
        {
            Assert.Equal(new byte[] { 9, 9, 9, 9 }, await tail.ReadAllBytesAsync());
        }
        await files.DeleteAsync([K("dir/one"), K("never")]);
        var gone = await Assert.ThrowsAsync<ObjectNotFoundException>(() => files.GetAsync(K("dir/one")));
        Assert.Equal("object_not_found", gone.Code);
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => files.HeadAsync(K("dir/one")));

        var missing = env.Bucket("nobucket");
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.GetAsync("x"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.HeadAsync("x"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.PutAsync("x", "y"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.DeleteAsync("x"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.ListAsync());
    }

    [ContractFact]
    public async Task Postgres_accessor()
    {
        using var env = await ContractEnvAsync();
        var db = env.Postgres("db");
        var app = await db.InfoAsync();
        Assert.Equal(new PostgresConnectionInfo
        {
            ConnectionString = "postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable",
            Host = "db",
            Port = 5432,
            Database = "shop",
            User = "shop_app",
            Password = "app p@ss/word",
        }, app);
        var owner = await db.InfoAsync(PostgresRole.Owner);
        Assert.Equal(("shop_owner", "owner-secret"), (owner.User, owner.Password));
        var parsed = PostgresConnectionInfo.Parse(owner.ConnectionString);
        Assert.Equal(("shop_owner", "owner-secret"), (parsed.User, parsed.Password));
        using var client = new HttpClient();
        var answer = await client.GetFromJsonAsync<JsonElement>(Url + "/v1/postgres/db?role=app");
        var proxy = PostgresConnectionInfo.Parse(answer.GetProperty("connection_string").GetString()!);
        Assert.Equal(("shop_app", "app p@ss/word", "shop"), (proxy.User, proxy.Password, proxy.Database));
    }

    [ContractFact]
    public async Task Service()
    {
        using var env = await ContractEnvAsync();
        var payments = env.Service("payments");
        JsonElement echo;
        using (var request = new HttpRequestMessage(HttpMethod.Post, "http://payments/charges/7?currency=EUR") { Content = new StringContent("7 EUR", Encoding.UTF8, "text/plain") })
        {
            request.Content.Headers.ContentType!.CharSet = null;
            request.Headers.TryAddWithoutValidation("x-opngw-caller", "forged/production");
            using var res = await payments.SendAsync(request);
            Assert.Equal(HttpStatusCode.OK, res.StatusCode);
            Assert.Equal("1", string.Join(",", res.Headers.GetValues("x-echo")));
            echo = await res.Content.ReadFromJsonAsync<JsonElement>();
        }
        foreach (var (k, v) in new Dictionary<string, string>
        {
            ["method"] = "POST",
            ["path"] = "/charges/7",
            ["query"] = "currency=EUR",
            ["host"] = "api",
            ["caller"] = "a/production",
            ["content_type"] = "text/plain",
            ["body"] = "7 EUR",
        })
        {
            Assert.Equal(v, echo.GetProperty(k).GetString());
        }
        using (var teapot = await payments.FetchAsync("http://payments/status/418"))
        {
            Assert.Equal(418, (int)teapot.StatusCode);
        }
        using (var upload = await payments.FetchAsync("http://payments/upload", HttpMethod.Put, new StreamContent(new Repeat(97, 3 << 20))))
        {
            Assert.Equal(3 << 20, (await upload.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("size").GetInt32());
        }
        await Assert.ThrowsAsync<UnavailableException>(() => env.Service("down").FetchAsync("http://down/"));
        Assert.Throws<WrongKindException>(() => env.Service("files"));
    }

    [ContractFact]
    public async Task Kv()
    {
        using var env = await ContractEnvAsync();
        var config = env.Kv("config");
        string K(string name) => $"{Run}/{name}";
        await Assert.ThrowsAsync<OpngwKeyNotFoundException>(() => config.GetAsync(K("nothing")));
        await config.PutAsync(K("user/1 ä"), new byte[] { 0, 1, 255 }, new KvPutOptions { ExpirationTtl = TimeSpan.FromHours(1), Metadata = new { plan = "proé" } });
        var value = await config.GetAsync(K("user/1 ä"));
        Assert.Equal(new byte[] { 0, 1, 255 }, value.Value);
        Assert.Equal("proé", value.Metadata!.Value.GetProperty("plan").GetString());
        Assert.True(value.Expiration > DateTimeOffset.UtcNow);
        foreach (var name in new[] { "user/2", "user/3" })
        {
            await config.PutAsync(K(name), name);
        }
        var first = await config.ListAsync(new KvListOptions { Prefix = K("user/"), Limit = 2 });
        Assert.False(first.ListComplete);
        Assert.Equal([K("user/1 ä"), K("user/2")], first.Keys.Select(k => k.Name));
        Assert.Equal("proé", first.Keys[0].Metadata!.Value.GetProperty("plan").GetString());
        var rest = await config.ListAsync(new KvListOptions { Prefix = K("user/"), Cursor = first.Cursor });
        Assert.Equal((true, (string?)null), (rest.ListComplete, rest.Cursor));
        Assert.Equal([K("user/3")], rest.Keys.Select(k => k.Name));
        await config.DeleteAsync(K("user/3"));
        await Assert.ThrowsAsync<OpngwKeyNotFoundException>(() => config.GetAsync(K("user/3"), new KvGetOptions { CacheTtl = TimeSpan.FromSeconds(30) }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => config.PutAsync(K("x"), "v", new KvPutOptions { ExpirationTtl = TimeSpan.FromSeconds(5) }));
        var at = DateTimeOffset.FromUnixTimeSeconds(DateTimeOffset.UtcNow.ToUnixTimeSeconds() + 7200);
        await config.PutAsync(K("absolute"), "a", new KvPutOptions { Expiration = at });
        Assert.Equal(at, (await config.GetAsync(K("absolute"))).Expiration);
        Assert.Equal(at, (await config.ListAsync(new KvListOptions { Prefix = K("absolute") })).Keys[0].Expiration);
        await Assert.ThrowsAsync<InvalidRequestException>(() => config.PutAsync(K("x"), "v", new KvPutOptions { Expiration = DateTimeOffset.UtcNow.AddSeconds(10) }));
        var many = await config.GetManyAsync([K("absolute"), K("nothing")]);
        Assert.Equal("a", many[K("absolute")]!.Text());
        Assert.Null(many[K("nothing")]);
        await config.DeleteAsync(K("absolute"));
    }

    [ContractFact]
    public async Task Queue()
    {
        using var env = await ContractEnvAsync();
        var jobs = env.Queue("jobs");
        // Leftovers of earlier runs.
        for (var left = await jobs.PullAsync(new QueuePullOptions { BatchSize = 100 }); left.Count > 0; left = await jobs.PullAsync(new QueuePullOptions { BatchSize = 100 }))
        {
            await jobs.AckAsync(left.Select(m => m.LeaseId!));
        }
        await jobs.SendAsync(new { run = Run });
        await jobs.SendBatchAsync(
        [
            new QueueMessage("zwei") { ContentType = QueueContentType.Text },
            new QueueMessage(new byte[] { 0, 1 }),
            new QueueMessage(4) { Delay = TimeSpan.FromHours(1) },
        ]);
        var pulled = await jobs.PullAsync(new QueuePullOptions { BatchSize = 10, VisibilityTimeout = TimeSpan.FromMilliseconds(1) });
        Assert.Equal(3, pulled.Count);
        Assert.Equal(Run, pulled[0].Json<JsonElement>().GetProperty("run").GetString());
        Assert.Equal("zwei", pulled[1].Body);
        Assert.Equal(new byte[] { 0, 1 }, pulled[2].Body);
        Assert.Equal(1, pulled[0].Attempts);
        await Task.Delay(10);
        var again = await jobs.PullAsync();
        Assert.Equal(3, again.Count);
        Assert.Equal(2, again[0].Attempts);
        Assert.Equal(new QueueAckResult(2, 1), await jobs.AckAsync([again[0].LeaseId!, again[1].LeaseId!], [new QueueRetry(again[2].LeaseId!)]));
        Assert.Equal(0, (await jobs.AckAsync([pulled[0].LeaseId!])).Acked);
        var last = await jobs.PullAsync();
        Assert.Single(last);
        Assert.Equal(3, last[0].Attempts);
        await jobs.AckAsync([last[0].LeaseId!]);
        await Assert.ThrowsAsync<TooLargeException>(() => jobs.SendAsync(new string('x', 140_000), new QueueSendOptions { ContentType = QueueContentType.Text }));
        Assert.Throws<WrongKindException>(() => env.Queue("config"));
    }
}
