namespace Opngw.Sdk.Tests;

public class BucketPostgresTests
{
    private static readonly Dictionary<string, string> ObjectHeaders = new()
    {
        ["content-type"] = "text/plain",
        ["content-language"] = "de",
        ["cache-control"] = "max-age=60",
        ["etag"] = "\"abc\"",
        ["last-modified"] = "Fri, 04 Dec 2026 10:00:00 GMT",
        ["x-opngw-meta-owner"] = "ada",
        ["content-range"] = "bytes 6-10/11",
    };

    [Fact]
    public void Keys_are_encoded_per_segment()
    {
        Assert.Equal("a/b%20c/%C3%BC%3F%23%25.txt", Bucket.EncodeKey("a/b c/ü?#%.txt"));
        Assert.Equal("a/./b/../c~_-", Bucket.EncodeKey("a/./b/../c~_-"));
        Assert.Equal("%281%29%21%2A%27%2B%26%3D", Bucket.EncodeKey("(1)!*'+&="));
    }

    [Fact]
    public async Task Get_head_and_conditions()
    {
        var proxy = new FakeProxy();
        proxy.On("GET", "/v1/buckets/files/objects/", new FakeAnswer(206, "world"u8.ToArray(), ObjectHeaders));
        proxy.On("HEAD", "/v1/buckets/files/objects/", new FakeAnswer(200, null, new Dictionary<string, string>(ObjectHeaders) { ["content-length"] = "11", ["x-opngw-version-id"] = "v7" }));
        proxy.On("GET", "/v1/buckets/files/objects/missing", FakeAnswer.Error(404, "object_not_found"));
        proxy.On("GET", "/v1/buckets/files/objects/stale", FakeAnswer.Error(412, "precondition_failed"));
        proxy.On("GET", "/v1/buckets/files/objects/same", new FakeAnswer(304, null, new Dictionary<string, string> { ["etag"] = "\"abc\"" }));
        proxy.On("GET", "/v1/buckets/files/objects/far", new FakeAnswer(416, null, new Dictionary<string, string> { ["content-range"] = "bytes */11" }));
        using var env = proxy.Env(FakeProxy.Bindings(("files", "bucket"), ("cache", "sqlite")));
        var files = env.Bucket("files");
        var before = new DateTimeOffset(2026, 12, 4, 11, 0, 0, TimeSpan.FromHours(1));
        await using (var obj = await files.GetAsync("a b.txt", new BucketGetOptions
        {
            Range = new BucketRange { Offset = 6, Length = 5 },
            IfMatch = "abc",
            IfNoneMatch = "W/\"old\"",
            UploadedBefore = before,
            UploadedAfter = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero),
        }))
        {
            Assert.Equal("world", await obj.ReadTextAsync());
            var sent = proxy.Last;
            Assert.Equal("/v1/buckets/files/objects/a%20b.txt", sent.Path);
            Assert.Equal("bytes=6-10", sent.Header("range"));
            Assert.Equal("\"abc\"", sent.Header("if-match"));
            Assert.Equal("W/\"old\"", sent.Header("if-none-match"));
            Assert.Equal("Fri, 04 Dec 2026 10:00:00 GMT", sent.Header("if-unmodified-since"));
            Assert.Equal("Thu, 01 Jan 2026 00:00:00 GMT", sent.Header("if-modified-since"));
            Assert.Equal("identity", sent.Header("accept-encoding"));
            Assert.Equal(11, obj.Size);
            Assert.Equal(new ObjectRange(6, 5), obj.Range);
            Assert.Equal("abc", obj.Etag);
            Assert.Equal("\"abc\"", obj.HttpEtag);
            Assert.Equal(new DateTimeOffset(2026, 12, 4, 10, 0, 0, TimeSpan.Zero), obj.Uploaded);
            Assert.Equal("de", obj.HttpMetadata.ContentLanguage);
            Assert.Equal(new Dictionary<string, string>
            {
                ["Content-Type"] = "text/plain",
                ["Content-Language"] = "de",
                ["Cache-Control"] = "max-age=60",
            }, obj.HttpMetadata.Headers());
            Assert.Equal(new Dictionary<string, string> { ["owner"] = "ada" }, obj.CustomMetadata);
            Assert.Null(obj.VersionId);
        }
        var head = await files.HeadAsync("a b.txt");
        Assert.Equal(11, head.Size);
        Assert.Equal("v7", head.VersionId);
        Assert.IsNotType<BucketObjectBody>(head);
        await files.HeadAsync("k", new BucketHeadOptions { VersionId = "v 1" });
        Assert.Equal("/v1/buckets/files/objects/k?version_id=v%201", proxy.Last.Target);

        var missing = await Assert.ThrowsAsync<ObjectNotFoundException>(() => files.GetAsync("missing"));
        Assert.Equal(("object_not_found", 404), (missing.Code, missing.Status));
        await Assert.ThrowsAsync<PreconditionFailedException>(() => files.GetAsync("stale", new BucketGetOptions { IfMatch = "x" }));
        await Assert.ThrowsAsync<NotModifiedException>(() => files.GetAsync("same", new BucketGetOptions { IfNoneMatch = "abc" }));
        var far = await Assert.ThrowsAsync<RangeNotSatisfiableException>(() => files.GetAsync("far", new BucketGetOptions { Range = new BucketRange { Offset = 50, Length = 2 } }));
        Assert.Equal(11, far.Size);

        var calls = proxy.Requests.Count;
        foreach (var bad in new[] { new BucketRange { Offset = -1 }, new BucketRange { Suffix = 3, Offset = 1 }, new BucketRange { Length = 0 } })
        {
            await Assert.ThrowsAsync<InvalidRequestException>(() => files.GetAsync("x", new BucketGetOptions { Range = bad }));
        }
        foreach (var key in new[] { "", new string('k', 1025), "\ud800" })
        {
            await Assert.ThrowsAsync<InvalidRequestException>(() => files.HeadAsync(key));
        }
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.HeadAsync("k", new BucketHeadOptions { VersionId = "" }));
        Assert.Equal(calls, proxy.Requests.Count);
        await (await files.GetAsync("x", new BucketGetOptions { Range = new BucketRange { Suffix = 3 } })).DisposeAsync();
        Assert.Equal("bytes=-3", proxy.Last.Header("range"));
        (await files.GetAsync("x", new BucketGetOptions { Range = new BucketRange { Offset = 4 } })).Dispose();
        Assert.Equal("bytes=4-", proxy.Last.Header("range"));
        (await files.GetAsync("x/./y", new BucketGetOptions { VersionId = "v1" })).Dispose();
        Assert.Equal("/v1/buckets/files/objects/x/./y?version_id=v1", proxy.Last.Target);

        Assert.Throws<WrongKindException>(() => env.Bucket("cache"));
    }

    [Fact]
    public async Task Put()
    {
        var proxy = new FakeProxy();
        proxy.On("PUT", "/v1/buckets/files/objects/", r => new FakeAnswer(200, new { key = "k", size = r.Body.Length, etag = "e1", version_id = (string?)null }));
        proxy.On("PUT", "/v1/buckets/files/objects/versioned", FakeAnswer.JsonText("""{"key": "versioned", "size": 1, "etag": "\"e2\"", "version_id": "v9"}"""));
        proxy.On("PUT", "/v1/buckets/nope/objects/", FakeAnswer.Error(404, "binding_not_found"));
        proxy.On("DELETE", "/v1/buckets/nope/objects/", new FakeAnswer(404));
        using var env = proxy.Env(FakeProxy.Bindings(("files", "bucket"), ("nope", "bucket")));
        var files = env.Bucket("files");
        var obj = await files.PutAsync("k", "hallo", new BucketPutOptions
        {
            HttpMetadata = new HttpMetadata { ContentType = "text/plain", CacheControl = "no-store" },
            CustomMetadata = new Dictionary<string, string> { ["Owner"] = "ada", ["trace-id"] = "1 2 3" },
            IfNoneMatch = "*",
        });
        var sent = proxy.Last;
        Assert.Equal("hallo"u8.ToArray(), sent.Body);
        Assert.Equal("5", sent.Header("content-length"));
        Assert.Equal("text/plain", sent.Header("content-type"));
        Assert.Equal("no-store", sent.Header("cache-control"));
        Assert.Equal("ada", sent.Header("x-opngw-meta-owner"));
        Assert.Equal("*", sent.Header("if-none-match"));
        Assert.Equal("100-continue", sent.Header("expect"));
        Assert.Equal("close", sent.Header("connection"));
        Assert.Equal(5, obj.Size);
        Assert.Equal("\"e1\"", obj.HttpEtag);
        Assert.Null(obj.VersionId);
        Assert.Equal(new Dictionary<string, string> { ["owner"] = "ada", ["trace-id"] = "1 2 3" }, obj.CustomMetadata);
        Assert.Equal("text/plain", obj.HttpMetadata.ContentType);

        var stored = await files.PutAsync("versioned", "x");
        Assert.Equal(("e2", "v9"), (stored.Etag, stored.VersionId));
        Assert.Null(proxy.Last.Header("expect"));

        await files.PutAsync("k", new NonSeekable(Enumerable.Range(0, 3).SelectMany(i => Enumerable.Repeat((byte)i, 1000)).ToArray()));
        Assert.True(proxy.Last.Chunked);
        Assert.Equal(3000, proxy.Last.Body.Length);
        Assert.Equal(2, proxy.Last.Body[2999]);
        await files.PutAsync("k", new NonSeekable("file+"u8.ToArray()), new BucketPutOptions { Size = 4, IfMatch = "e1" });
        Assert.Equal("4", proxy.Last.Header("content-length"));
        Assert.Equal("file"u8.ToArray(), proxy.Last.Body);
        Assert.Equal("\"e1\"", proxy.Last.Header("if-match"));
        Assert.Equal("100-continue", proxy.Last.Header("expect"));
        var seekable = new MemoryStream("xstream"u8.ToArray()) { Position = 1 };
        await files.PutAsync("k", seekable);
        Assert.False(proxy.Last.Chunked);
        Assert.Equal("stream"u8.ToArray(), proxy.Last.Body);
        Assert.True(seekable.CanRead); // the caller's stream stays open
        await files.PutAsync("k", (Stream?)null, new BucketPutOptions { IfNoneMatch = "*" });
        Assert.Empty(proxy.Last.Body);
        Assert.Null(proxy.Last.Header("expect"));
        await files.PutAsync("k", new byte[] { 1, 2 }, new BucketPutOptions { UploadedAfter = new DateTimeOffset(2026, 12, 3, 9, 0, 0, TimeSpan.Zero) });
        Assert.Equal("Thu, 03 Dec 2026 09:00:00 GMT", proxy.Last.Header("if-modified-since"));

        var calls = proxy.Requests.Count;
        foreach (var meta in new[] { ("bad name", "x"), ("a", "ü"), ("a", " x"), ("a", "x\n") })
        {
            await Assert.ThrowsAsync<InvalidRequestException>(() => files.PutAsync("k", "", new BucketPutOptions { CustomMetadata = new Dictionary<string, string> { [meta.Item1] = meta.Item2 } }));
        }
        await Assert.ThrowsAsync<TooLargeException>(() => files.PutAsync("k", "", new BucketPutOptions
        {
            CustomMetadata = new Dictionary<string, string> { ["a"] = new string('x', 1024), ["b"] = new string('y', 1023) },
        }));
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.PutAsync("k", new MemoryStream(), new BucketPutOptions { Size = -1 }));
        await Assert.ThrowsAsync<TooLargeException>(() => files.PutAsync("k", new MemoryStream(), new BucketPutOptions { Size = (5L << 30) + 1 }));
        Assert.Equal(calls, proxy.Requests.Count);
        await files.PutAsync("k", "", new BucketPutOptions
        {
            CustomMetadata = new Dictionary<string, string> { ["a"] = new string('x', 1024), ["b"] = new string('y', 1022) },
        });

        var missing = env.Bucket("nope");
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.PutAsync("x", "y"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => missing.DeleteAsync("x"));
    }

    [Fact]
    public async Task Delete_and_list()
    {
        var proxy = new FakeProxy();
        proxy.On("DELETE", "/v1/buckets/files/objects/", new FakeAnswer(204));
        var pages = new Dictionary<string, string>
        {
            [""] = """{"objects": [{"key": "a", "size": 1, "etag": "e", "uploaded": "2026-12-04T10:00:00.123Z"}], "prefixes": ["d/"], "truncated": true, "cursor": "c1"}""",
            ["c1"] = """{"objects": [{"key": "b", "size": 2, "etag": "\"f\"", "uploaded": null}], "prefixes": [], "truncated": false, "cursor": null}""",
        };
        proxy.On("GET", "/v1/buckets/files/objects", r =>
        {
            var cursor = r.Query.Split('&').FirstOrDefault(p => p.StartsWith("cursor=", StringComparison.Ordinal))?["cursor=".Length..] ?? "";
            return FakeAnswer.JsonText(pages[cursor]);
        });
        proxy.On("GET", "/v1/buckets/files/versions", FakeAnswer.JsonText("""
            {"versions": [
              {"key": "a", "version_id": "m", "latest": true, "delete_marker": true, "size": 0, "etag": null, "uploaded": "2026-12-04T10:00:00.000Z"},
              {"key": "a", "version_id": "v2", "latest": false, "delete_marker": false, "size": 3, "etag": "e2", "uploaded": "2026-12-04T09:00:00.000Z"}
            ], "truncated": true, "cursor": "a"}
            """));
        using var env = proxy.Env(FakeProxy.Bindings(("files", "bucket")));
        var files = env.Bucket("files");
        await files.DeleteAsync(["x", "y/z"]);
        Assert.Equal(["/v1/buckets/files/objects/x", "/v1/buckets/files/objects/y/z"], proxy.Requests.Select(r => r.Target));
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.DeleteAsync(["ok", ""]));
        Assert.Equal(2, proxy.Requests.Count);
        await files.DeleteVersionAsync("x", "v1");
        Assert.Equal("/v1/buckets/files/objects/x?version_id=v1", proxy.Last.Target);
        Assert.Equal("DELETE", proxy.Last.Method);
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.DeleteVersionAsync("x", ""));

        var page = await files.ListAsync(new BucketListOptions { Prefix = "p/", Delimiter = "/", Limit = 1 });
        Assert.Equal("/v1/buckets/files/objects?prefix=p%2F&delimiter=%2F&limit=1", proxy.Last.Target);
        Assert.True(page.Truncated);
        Assert.Equal("c1", page.Cursor);
        Assert.Equal(["d/"], page.DelimitedPrefixes);
        Assert.Equal(new DateTimeOffset(2026, 12, 4, 10, 0, 0, 123, TimeSpan.Zero), page.Objects[0].Uploaded);
        var all = new List<string>();
        await foreach (var o in files.ListAllAsync(new BucketListOptions { Limit = 1 }))
        {
            all.Add(o.Key);
        }
        Assert.Equal(["a", "b"], all);
        var second = await files.ListAsync(new BucketListOptions { Cursor = "c1" });
        Assert.Equal("f", second.Objects[0].Etag);
        Assert.Null(second.Objects[0].Uploaded);
        Assert.Null(second.Cursor);
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.ListAsync(new BucketListOptions { Limit = 1001 }));

        var versions = await files.ListVersionsAsync(new BucketListVersionsOptions { Prefix = "a", Limit = 1 });
        Assert.Equal("/v1/buckets/files/versions?prefix=a&limit=1", proxy.Last.Target);
        Assert.True(versions.Truncated);
        Assert.Equal("a", versions.Cursor);
        Assert.Equal(new (bool, bool, string?)[] { (true, true, null), (false, false, "e2") }, versions.Versions.Select(v => (v.DeleteMarker, v.Latest, v.Etag)));
        Assert.Equal(3, versions.Versions[1].Size);
        Assert.Equal("v2", versions.Versions[1].VersionId);
        await Assert.ThrowsAsync<InvalidRequestException>(() => files.ListVersionsAsync(new BucketListVersionsOptions { Limit = 0 }));
    }

    [Fact]
    public async Task Answers_of_an_older_proxy()
    {
        // Before ADR-0083's codes: a bare 404 on HEAD, and not_found for objects and bindings alike.
        var proxy = new FakeProxy();
        proxy.On("HEAD", "/v1/buckets/files/objects/", new FakeAnswer(404));
        proxy.On("*", "/v1/buckets/files/", new FakeAnswer(404, new { error = new { code = "not_found", message = "no such object" } }));
        proxy.On("*", "/v1/buckets/gone/", new FakeAnswer(404, new { error = new { code = "not_found", message = "no binding gone" } }));
        using var env = proxy.Env(FakeProxy.Bindings(("files", "bucket"), ("gone", "bucket")));
        var files = env.Bucket("files");
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => files.HeadAsync("k"));
        await Assert.ThrowsAsync<ObjectNotFoundException>(() => files.GetAsync("k"));
        var gone = env.Bucket("gone");
        await Assert.ThrowsAsync<BindingNotFoundException>(() => gone.GetAsync("k"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => gone.ListAsync());
        // A 404 on PUT or DELETE is the binding, whatever the message says.
        await Assert.ThrowsAsync<BindingNotFoundException>(() => files.PutAsync("k", "x"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => files.DeleteAsync("k"));
    }

    [Fact]
    public async Task Postgres()
    {
        var proxy = new FakeProxy();
        var answers = new Dictionary<string, string>
        {
            ["app"] = """{"connection_string": "postgres://u:p%20w@h:6432/d?sslmode=disable&x=1", "host": "h", "port": 6432, "database": "d", "user": "u", "password": "p w"}""",
            ["owner"] = """{"connection_string": "postgres://o:a p@h/d", "host": "h", "port": 5432, "database": "d", "user": "o", "password": "a p@/"}""",
        };
        var status = 502;
        proxy.On("GET", "/v1/postgres/standalone", r => status == 200
            ? FakeAnswer.JsonText(answers[r.Query == "role=app" ? "app" : "owner"])
            : FakeAnswer.Error(status, "unavailable", "the database is not reachable"));
        proxy.On("GET", "/v1/postgres/gone", FakeAnswer.Error(404, "binding_not_found"));
        proxy.On("GET", "/v1/postgres/odd", FakeAnswer.JsonText("""{"connection_string": "postgres://x:y@z:7/w"}"""));
        proxy.On("GET", "/v1/postgres/empty", FakeAnswer.JsonText("{}"));
        using var env = Env.FromEnvironment(new EnvOptions
        {
            Handler = proxy,
            Variables = new Dictionary<string, string>
            {
                ["OPNGW_BINDINGS_URL"] = FakeProxy.Url,
                ["OPNGW_BINDINGS"] = """
                    {"own": {"kind": "postgres", "host": "db", "port": 5432, "database": "shop", "user": "shop_app"},
                     "standalone": {"kind": "postgres"}, "gone": {"kind": "postgres"}, "odd": {"kind": "postgres"}, "empty": {"kind": "postgres"},
                     "local": {"kind": "postgres", "connectionString": "postgresql://me:pw@localhost:5433/dev"},
                     "broken": {"kind": "postgres", "connectionString": "mysql://x"}}
                    """,
                ["OPNGW_BINDING_OWN_PASSWORD"] = "app p@ss/word",
            },
        });
        var own = await env.Postgres("own").InfoAsync();
        Assert.Equal("postgres://shop_app:app%20p%40ss%2Fword@db:5432/shop?sslmode=disable", own.ConnectionString);
        Assert.Equal("app p@ss/word", own.Password);
        Assert.Empty(proxy.Requests);
        Assert.DoesNotContain("app p@ss", own.ToString(), StringComparison.Ordinal);
        Assert.Contains("shop_app", own.ToString(), StringComparison.Ordinal);
        Assert.Equal("host=db port=5432 dbname=shop user=shop_app password='app p@ss/word' sslmode=disable", own.KeyValue());
        Assert.Equal("host=db port=5432 dbname=shop user=shop_app password=app sslmode=disable", (own with { Password = "app" }).KeyValue());
        Assert.Contains(" password='it\\'s' ", (own with { Password = "it's" }).KeyValue(), StringComparison.Ordinal);
        var npgsql = new System.Data.Common.DbConnectionStringBuilder { ConnectionString = own.NpgsqlConnectionString() };
        Assert.Equal("app p@ss/word", npgsql["Password"]);
        Assert.Equal("shop_app", npgsql["Username"]);
        Assert.Equal("Disable", npgsql["SSL Mode"]);

        var standalone = env.Postgres("standalone");
        Assert.IsType<UnavailableException>(await Assert.ThrowsAnyAsync<OpngwException>(() => standalone.ConnectionStringAsync()));
        status = 200;
        Assert.Equal("postgres://u:p%20w@h:6432/d?sslmode=disable&x=1", await standalone.ConnectionStringAsync());
        Assert.Equal("postgres://u:p%20w@h:6432/d?sslmode=disable&x=1", await standalone.ConnectionStringAsync());
        Assert.Equal(2, proxy.Requests.Count);
        var owner = await standalone.InfoAsync(PostgresRole.Owner);
        Assert.Equal("role=owner", proxy.Last.Query);
        // The proxy's string does not read back to its values: an escaped one is built.
        Assert.Equal("postgres://o:a%20p%40%2F@h:5432/d?sslmode=disable", owner.ConnectionString);
        Assert.Equal("a p@/", PostgresConnectionInfo.Parse(owner.ConnectionString).Password);
        await Assert.ThrowsAsync<InvalidRequestException>(() => standalone.InfoAsync((PostgresRole)7));

        var odd = await env.Postgres("odd").InfoAsync();
        Assert.Equal(("z", 7, "w", "x", "y"), (odd.Host, odd.Port, odd.Database, odd.User, odd.Password));
        await Assert.ThrowsAsync<UnavailableException>(() => env.Postgres("empty").InfoAsync());
        await Assert.ThrowsAsync<BindingNotFoundException>(() => env.Postgres("gone").InfoAsync());
        Assert.Throws<WrongKindException>(() => env.Sqlite("own"));

        var local = await env.Postgres("local").InfoAsync(PostgresRole.Owner);
        Assert.Equal(("localhost", 5433, "me", "dev"), (local.Host, local.Port, local.User, local.Database));
        Assert.Equal("postgresql://me:pw@localhost:5433/dev", local.ConnectionString);
        Assert.Equal("invalid", Assert.Throws<ConfigurationException>(() => env.Postgres("broken")).Code);
    }

    [Fact]
    public void Connection_strings()
    {
        Assert.Equal("OPNGW_BINDING_MY_DB_2_PASSWORD", global::Opngw.Sdk.Postgres.PasswordVariable("my-db.2"));
        Assert.Throws<InvalidRequestException>(() => PostgresConnectionInfo.Parse("mysql://x"));
        Assert.Throws<InvalidRequestException>(() => PostgresConnectionInfo.Parse("postgres://u@/d"));
        Assert.Contains("port", Assert.Throws<InvalidRequestException>(() => PostgresConnectionInfo.Parse("postgres://u@h:x/d")).Message, StringComparison.Ordinal);
        var v6 = PostgresConnectionInfo.Parse("postgres://u:p%3Aw@[::1]:6543/my%20db?sslmode=disable");
        Assert.Equal(("::1", 6543, "my db", "u", "p:w"), (v6.Host, v6.Port, v6.Database, v6.User, v6.Password));
        var bare = PostgresConnectionInfo.Parse("postgres://h");
        Assert.Equal(("h", 5432, "", "", ""), (bare.Host, bare.Port, bare.Database, bare.User, bare.Password));
        var built = PostgresConnectionInfo.Build("::1", 5432, "d", "u", "p", null);
        Assert.Equal("postgres://u:p@[::1]:5432/d?sslmode=disable", built.ConnectionString);
        Assert.Equal(built with { ConnectionString = "postgres://u:p@[::1]:5432/d?sslmode=disable" }, PostgresConnectionInfo.Parse(built.ConnectionString));
    }

    private sealed class NonSeekable(byte[] data) : MemoryStream(data)
    {
        public override bool CanSeek => false;
    }
}
