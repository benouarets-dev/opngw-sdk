using System.Buffers;
using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class SqliteTests
{
    private static string Result(string columns, string rows, string meta = "") =>
        $$$"""{"columns": {{{columns}}}, "rows": {{{rows}}}, "meta": {"changes": 0, "duration_ms": 0.5{{{meta}}}}}""";

    private static string Encode(object? value)
    {
        var buffer = new ArrayBufferWriter<byte>();
        using (var writer = new Utf8JsonWriter(buffer))
        {
            SqliteValue.Write(writer, value);
        }
        return Encoding.UTF8.GetString(buffer.WrittenSpan);
    }

    private static object? Decode(string json)
    {
        using var doc = JsonDocument.Parse(json);
        return SqliteValue.Read(doc.RootElement);
    }

    private enum Color
    {
        Red = 1,
        Blue = 2,
    }

    [Fact]
    public void Values_on_the_wire()
    {
        Assert.Equal("1", Encode(true));
        Assert.Equal("0", Encode(false));
        Assert.Equal("9223372036854775807", Encode(long.MaxValue));
        Assert.Equal("-9223372036854775808", Encode(long.MinValue));
        Assert.Equal("9223372036854775807", Encode(new BigInteger(long.MaxValue)));
        Assert.Contains("64 bits", Assert.Throws<ArgumentException>(() => Encode(ulong.MaxValue)).Message, StringComparison.Ordinal);
        Assert.Contains("64 bits", Assert.Throws<ArgumentException>(() => Encode(BigInteger.Pow(2, 63))).Message, StringComparison.Ordinal);
        Assert.Equal("7", Encode(7));
        Assert.Equal("3.0", Encode(3.0));
        Assert.Equal("2.5", Encode(2.5f));
        Assert.Equal("0.1", Encode(0.1));
        Assert.Equal("10000000000000000.0", Encode(1e16));
        Assert.Equal("1E+300", Encode(1e300));
        Assert.Equal("4.0", Encode(4m));
        Assert.Contains("NaN", Assert.Throws<ArgumentException>(() => Encode(double.NaN)).Message, StringComparison.Ordinal);
        Assert.Throws<ArgumentException>(() => Encode(double.PositiveInfinity));
        Assert.Equal("""{"blob":"AP8="}""", Encode(new byte[] { 0, 255 }));
        Assert.Equal("""{"blob":"YQ=="}""", Encode(new ReadOnlyMemory<byte>([97])));
        Assert.Equal("""{"blob":"YQ=="}""", Encode(new ArraySegment<byte>([0, 97], 1, 1)));
        Assert.Equal("null", Encode(null));
        Assert.Equal("\"x\"", Encode('x'));
        Assert.Equal("2", Encode(Color.Blue));
        Assert.Equal("\"2026-01-02T03:04:05Z\"", Encode(new DateTimeOffset(2026, 1, 2, 5, 4, 5, TimeSpan.FromHours(2))));
        Assert.Equal("\"2026-01-02T03:04:05.0005Z\"", Encode(new DateTime(2026, 1, 2, 3, 4, 5, DateTimeKind.Unspecified).AddTicks(5000)));
        Assert.Equal("\"2026-01-02\"", Encode(new DateOnly(2026, 1, 2)));
        Assert.Equal("\"00000000-0000-0000-0000-000000000000\"", Encode(Guid.Empty));
        Assert.Contains("cannot bind", Assert.Throws<ArgumentException>(() => Encode(new object())).Message, StringComparison.Ordinal);

        Assert.Equal(1L, Decode("true"));
        Assert.Equal(0L, Decode("false"));
        Assert.Equal(new byte[] { 0, 255 }, Decode("""{"blob": "AP8="}"""));
        Assert.Equal("9223372036854775807", Decode("\"9223372036854775807\""));
        Assert.Equal(3.0, Decode("3.0"));
        Assert.IsType<double>(Decode("3.0"));
        Assert.IsType<double>(Decode("1e3"));
        Assert.Equal(42L, Decode("42"));
        Assert.Null(Decode("null"));
        Assert.Contains("unexpected", Assert.Throws<FormatException>(() => Decode("[1]")).Message, StringComparison.Ordinal);
        Assert.Throws<FormatException>(() => Decode("""{"blob": "AP8=", "x": 1}"""));

        Assert.Equal(long.MaxValue, SqliteValue.ToInt64("9223372036854775807"));
        Assert.Equal(-5, SqliteValue.ToInt64(" -5 "));
        Assert.Equal(3, SqliteValue.ToInt64(3.0));
        Assert.Null(SqliteValue.ToInt64(null));
        Assert.Throws<FormatException>(() => SqliteValue.ToInt64(2.5));
        Assert.Throws<FormatException>(() => SqliteValue.ToInt64("x"));
    }

    [Fact]
    public async Task Statements_run_bind_and_read_rows()
    {
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", r =>
        {
            using var body = r.Json();
            if (body.RootElement.TryGetProperty("batch", out var batch))
            {
                var results = string.Join(",", batch.EnumerateArray().Select(_ => Result("[]", "[]")));
                return FakeAnswer.JsonText($$"""{"results": [{{results}}]}""");
            }
            return FakeAnswer.JsonText($$"""
                {"results": [{{Result("""["id", "big", "flag", "data"]""",
                    """[[1, "9223372036854775807", true, {"blob": "AP8="}], [2, null, 0, null]]""",
                    """, "changes": 1, "last_row_id": "9223372036854775807" """)}}]}
                """);
        });
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var db = env.Sqlite("cache");
        Assert.Equal("cache", db.Name);
        var stmt = db.Prepare("select * from t where id = ? and flag = ?");
        var bound = stmt.Bind(1, true);
        Assert.Empty(stmt.Parameters);
        Assert.Equal(new object?[] { 1, true }, bound.Parameters);
        var res = await bound.AllAsync();
        Assert.Equal("""{"sql":"select * from t where id = ? and flag = ?","params":[1,1]}""", proxy.Last.JsonText());
        Assert.Equal("application/json", proxy.Last.Header("content-type"));
        Assert.Null(proxy.Last.Header("x-opngw-session"));
        Assert.Null(proxy.Last.Header("authorization"));
        Assert.Equal(["id", "big", "flag", "data"], res.Columns);
        Assert.Equal(new object?[] { 1L, "9223372036854775807", 1L, new byte[] { 0, 255 } }, res.Rows[0].Values);
        Assert.Equal(new object?[] { 2L, null, 0L, null }, res.Rows[1].Values);
        Assert.Equal(long.MaxValue, res.Rows[0].GetInt64("big"));
        Assert.Null(res.Rows[1].GetInt64("big"));
        Assert.Equal(new SqliteMeta(1, long.MaxValue, TimeSpan.FromMilliseconds(0.5)), res.Meta);
        Assert.Null(res.Meta.ServedByPrimary);
        var first = await bound.FirstAsync();
        Assert.NotNull(first);
        Assert.Equal(1L, first["id"]);
        Assert.Equal(1L, first[0]);
        Assert.Throws<KeyNotFoundException>(() => first["nope"]);
        Assert.Equal("9223372036854775807", await bound.FirstAsync("big"));
        Assert.Equal(long.MaxValue, await bound.FirstAsync<long>("big"));
        var noColumn = await Assert.ThrowsAsync<InvalidRequestException>(() => bound.FirstAsync("nope"));
        Assert.Equal("cache", noColumn.Binding);
        Assert.Equal(new object?[] { 2L, null, 0L, null }, (await bound.RawAsync())[1]);
        Assert.Equal(1, (await bound.RunAsync()).Meta.Changes);

        var results = await db.BatchAsync([db.Prepare("insert 1"), db.Prepare("update 2").Bind("x")]);
        Assert.Equal(2, results.Count);
        Assert.Equal("""{"batch":[{"sql":"insert 1","params":[]},{"sql":"update 2","params":["x"]}]}""", proxy.Last.JsonText());
        var calls = proxy.Requests.Count;
        Assert.Empty(await db.BatchAsync([]));
        Assert.Equal(calls, proxy.Requests.Count);

        var ex = await db.ExecAsync("create table a (x); -- comment\n insert into a values (';'); ;");
        Assert.Equal(2, ex.Count);
        Assert.Equal(TimeSpan.FromMilliseconds(1), ex.Duration);
        using (var body = proxy.Last.Json())
        {
            Assert.Equal(
                ["create table a (x)", "-- comment\n insert into a values (';')"],
                body.RootElement.GetProperty("batch").EnumerateArray().Select(s => s.GetProperty("sql").GetString()));
        }
        Assert.Equal(new SqliteExecResult(0, TimeSpan.Zero), await db.ExecAsync(" ; -- only a comment"));

        var badParam = await Assert.ThrowsAsync<InvalidRequestException>(() => db.Prepare("select ?").Bind(new object()).AllAsync());
        Assert.Contains("parameter 1", badParam.Message, StringComparison.Ordinal);
        using var otherEnv = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var other = otherEnv.Sqlite("cache");
        var foreign = await Assert.ThrowsAsync<InvalidRequestException>(() => db.BatchAsync([other.Prepare("select 1")]));
        Assert.Contains("belongs to", foreign.Message, StringComparison.Ordinal);
    }

    private sealed record Item(long Id, long? Big, bool Flag, byte[]? Data);

    private sealed record Snake(long ItemId, string? DisplayName);

    [Fact]
    public async Task Rows_convert_and_map_to_types()
    {
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", FakeAnswer.JsonText($$"""
            {"results": [{{Result("""["id", "big", "flag", "data", "at", "day", "r", "id"]""",
                """[[1, "-9223372036854775808", 1, {"blob": "AP8="}, "2026-01-02T03:04:05Z", "2026-01-02", 2.5, 7]]""")}}]}
            """));
        proxy.On("POST", "/v1/sqlite/snake/query", FakeAnswer.JsonText($$"""
            {"results": [{{Result("""["item_id", "display_name"]""", """[["9007199254740993", "Ada"]]""")}}]}
            """));
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite"), ("snake", "sqlite")));
        var row = (await env.Sqlite("cache").Prepare("select").FirstAsync())!;
        // A later column of the same name wins.
        Assert.Equal(7L, row["id"]);
        Assert.Equal(7, row.Get<int>("id"));
        Assert.Equal(1L, row.Get<long>(0));
        Assert.Equal(long.MinValue, row.Get<long>("big"));
        Assert.Equal(BigInteger.Parse("-9223372036854775808", CultureInfo.InvariantCulture), row.Get<BigInteger>("big"));
        Assert.True(row.Get<bool>("flag"));
        Assert.Equal(new byte[] { 0, 255 }, row.Get<byte[]>("data"));
        Assert.Equal(new DateTimeOffset(2026, 1, 2, 3, 4, 5, TimeSpan.Zero), row.Get<DateTimeOffset>("at"));
        Assert.Equal(DateTimeKind.Utc, row.Get<DateTime>("at").Kind);
        Assert.Equal(new DateOnly(2026, 1, 2), row.Get<DateOnly>("day"));
        Assert.Equal(2.5, row.Get<double>("r"));
        Assert.Equal(2.5m, row.Get<decimal>("r"));
        Assert.Equal("2.5", row.Get<string>("r"));
        Assert.Equal(1L, row.Get<object>("flag"));
        Assert.Throws<InvalidCastException>(() => row.Get<int>("big"));
        Assert.Throws<InvalidCastException>(() => row.Get<Guid>("r"));
        Assert.Equal(7, row.ToDictionary().Count);
        Assert.Equal(7L, row.ToDictionary()["id"]);

        var item = row.Deserialize<Item>();
        Assert.Equal(7, item.Id);
        Assert.Equal(long.MinValue, item.Big);
        Assert.Equal(new byte[] { 0, 255 }, item.Data);
        var items = await env.Sqlite("cache").Prepare("select").AllAsAsync<Item>();
        Assert.Single(items);
        var snake = await env.Sqlite("snake").Prepare("select").FirstAsAsync<Snake>(new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.SnakeCaseLower });
        Assert.Equal(new Snake(9007199254740993, "Ada"), snake);
    }

    [Fact]
    public async Task Nulls_convert_to_defaults_only_where_a_type_holds_them()
    {
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", FakeAnswer.JsonText($$"""{"results": [{{Result("""["n"]""", "[[null]]")}}]}"""));
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var row = (await env.Sqlite("cache").Prepare("select").FirstAsync())!;
        Assert.Null(row.Get<long?>("n"));
        Assert.Null(row.Get<string>("n"));
        Assert.Throws<InvalidCastException>(() => row.Get<long>("n"));
        Assert.Null(await env.Sqlite("cache").Prepare("select").FirstAsync<long?>("n"));
    }

    [Fact]
    public async Task Empty_results_and_errors()
    {
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", FakeAnswer.JsonText($$"""{"results": [{{Result("""["n"]""", "[]")}}]}"""));
        proxy.On("POST", "/v1/sqlite/bad/query", FakeAnswer.Error(400, "sql", "no such table: x"));
        proxy.On("POST", "/v1/sqlite/short/query", FakeAnswer.JsonText("""{"results": []}"""));
        proxy.On("POST", "/v1/sqlite/broken/query", FakeAnswer.JsonText("""{"results": [{"columns": ["n"], "rows": [[[1]]]}]}"""));
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite"), ("bad", "sqlite"), ("short", "sqlite"), ("broken", "sqlite")));
        Assert.Null(await env.Sqlite("cache").Prepare("select 1").FirstAsync());
        Assert.Null(await env.Sqlite("cache").Prepare("select 1").FirstAsync("n"));
        Assert.Equal(0, await env.Sqlite("cache").Prepare("select 1").FirstAsync<int>("n"));
        Assert.Null(await env.Sqlite("cache").Prepare("select 1").FirstAsAsync<Item>());
        var sql = await Assert.ThrowsAsync<OpngwSqliteException>(() => env.Sqlite("bad").Prepare("select * from x").AllAsync());
        Assert.Equal("sql", sql.Code);
        Assert.Equal("no such table: x", sql.Detail);
        Assert.Equal(400, sql.Status);
        Assert.Equal("bad", sql.Binding);
        var shortAnswer = await Assert.ThrowsAsync<UnavailableException>(() => env.Sqlite("short").Prepare("select 1").AllAsync());
        Assert.Contains("returned 0 results for 1 statements", shortAnswer.Message, StringComparison.Ordinal);
        await Assert.ThrowsAsync<UnavailableException>(() => env.Sqlite("broken").Prepare("select 1").AllAsync());
    }

    [Fact]
    public async Task The_query_api_is_reached_directly_with_its_token()
    {
        using var proxy = new FakeProxy();
        proxy.On("POST", "/query", FakeAnswer.JsonText($$"""{"results": [{{Result("""["x"]""", "[[1]]")}}]}"""));
        using var env = Env.Create(new EnvOptions
        {
            Handler = proxy,
            Bindings = new Dictionary<string, BindingConfig>
            {
                ["local"] = new() { Kind = "sqlite", QueryUrl = FakeProxy.Url + "/query", Token = "s3" },
            },
        });
        Assert.Equal(1L, await env.Sqlite("local").Prepare("select 1 as x").FirstAsync("x"));
        Assert.Equal("Bearer s3", proxy.Last.Header("authorization"));
    }

    [Fact]
    public async Task A_binding_url_overrides_the_environment_and_names_are_escaped()
    {
        using var proxy = new FakeProxy();
        proxy.On("POST", "/other/v1/sqlite/a%20b/query", FakeAnswer.JsonText($$"""{"results": [{{Result("[]", "[]")}}]}"""));
        using var env = Env.Create(new EnvOptions
        {
            Url = "http://unused",
            Handler = proxy,
            Bindings = new Dictionary<string, BindingConfig> { ["a b"] = new() { Kind = "sqlite", Url = FakeProxy.Url + "/other/" } },
        });
        await env.Sqlite("a b").Prepare("select 1").RunAsync();
        Assert.Equal("/other/v1/sqlite/a%20b/query", proxy.Last.Path);
    }

    [Fact]
    public void Split_statements()
    {
        Assert.Empty(SqlSplitter.Split(""));
        Assert.Empty(SqlSplitter.Split(" ; -- x\n ; /* y; */"));
        Assert.Equal(["a", "b"], SqlSplitter.Split("a; b"));
        Assert.Equal(
            ["select 'a;b'", "select \"c;d\"", "select `e;f`", "select [g;h]"],
            SqlSplitter.Split("select 'a;b'; select \"c;d\"; select `e;f`; select [g;h]"));
        Assert.Equal(["select 'it''s;'", "x"], SqlSplitter.Split("select 'it''s;'; x"));
        Assert.Equal(["do $fn$ a; b $fn$", "select $$c;d$$", "e"], SqlSplitter.Split("do $fn$ a; b $fn$; select $$c;d$$; e"));
        Assert.Equal(["select 'open"], SqlSplitter.Split("select 'open"));
    }

    [Fact]
    public async Task Sessions_send_the_largest_bookmark()
    {
        var sessions = new List<string?>();
        var bookmarks = new Queue<string?>(["0000000000000001-0000000000000005", "0000000000000001-0000000000000003", null]);
        var primary = new Queue<bool>([true, false, true]);
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", r =>
        {
            sessions.Add(r.Header("x-opngw-session"));
            var bookmark = bookmarks.Dequeue();
            var tail = bookmark is null ? "" : $$""", "bookmark": "{{bookmark}}" """;
            var served = primary.Dequeue() ? "true" : "false";
            return FakeAnswer.JsonText($$$"""{"results": [{{{Result("[]", "[]", $", \"served_by_primary\": {served}")}}}]{{{tail}}}}""");
        });
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var db = env.Sqlite("cache");
        Assert.True((await db.Prepare("select 1").RunAsync()).Meta.ServedByPrimary);
        var session = db.WithSession();
        Assert.Null(session.Bookmark);
        Assert.False((await session.Prepare("select ?").Bind(1).AllAsync()).Meta.ServedByPrimary);
        Assert.Equal("0000000000000001-0000000000000003", session.Bookmark);
        await session.BatchAsync([session.Prepare("select 2")]);
        Assert.Equal("0000000000000001-0000000000000003", session.Bookmark);
        Assert.Equal(new string?[] { null, "first-unconstrained", "0000000000000001-0000000000000003" }, sessions);
    }

    [Fact]
    public async Task Sessions_from_a_bookmark_on_old_servers()
    {
        var sessions = new List<string?>();
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", r =>
        {
            sessions.Add(r.Header("x-opngw-session"));
            return FakeAnswer.JsonText($$"""{"results": [{{Result("[]", "[]")}}]}""");
        });
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var db = env.Sqlite("cache");
        var first = await db.WithSession(SqliteSession.FirstPrimary).Prepare("select 1").RunAsync();
        Assert.Null(first.Meta.ServedByPrimary);
        var later = db.WithSession("00000000000000aa-0000000000000001");
        await later.Prepare("select 1").FirstAsync();
        await later.Prepare("select 1").RawAsync();
        Assert.Null(later.Bookmark);
        Assert.Equal(["first-primary", "00000000000000aa-0000000000000001", "00000000000000aa-0000000000000001"], sessions);
    }

    [Fact]
    public async Task A_session_from_a_later_bookmark_keeps_it_until_it_sees_a_larger_one()
    {
        var sessions = new List<string?>();
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", r =>
        {
            sessions.Add(r.Header("x-opngw-session"));
            return FakeAnswer.JsonText($$"""{"results": [{{Result("[]", "[]")}}], "bookmark": "0000000000000000-0000000000000002"}""");
        });
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var session = env.Sqlite("cache").WithSession("0000000000000000-0000000000000009");
        await session.Prepare("select 1").RunAsync();
        await session.Prepare("select 1").RunAsync();
        Assert.Equal("0000000000000000-0000000000000002", session.Bookmark);
        Assert.Equal(["0000000000000000-0000000000000009", "0000000000000000-0000000000000009"], sessions);
    }

    [Fact]
    public async Task Sessions_are_safe_for_concurrent_use()
    {
        var count = 0;
        using var proxy = new FakeProxy();
        proxy.On("POST", "/v1/sqlite/cache/query", _ =>
        {
            var n = Interlocked.Increment(ref count);
            return FakeAnswer.JsonText($$"""{"results": [{{Result("[]", "[]")}}], "bookmark": "{{0:x16}}-{{n:x16}}"}""");
        });
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        var session = env.Sqlite("cache").WithSession();
        await Task.WhenAll(Enumerable.Range(0, 16).Select(_ => Task.Run(() => session.Prepare("select 1").RunAsync())));
        Assert.Equal($"{0:x16}-{16:x16}", session.Bookmark);
    }
}
