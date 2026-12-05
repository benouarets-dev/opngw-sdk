using System.Text.RegularExpressions;

namespace Opngw.Sdk.Tests;

/// <summary>A test against a real bindings proxy; skipped unless <c>OPNGW_SDK_TEST_RPC_URL</c> is set.</summary>
[AttributeUsage(AttributeTargets.Method)]
public sealed class ContractFactAttribute : FactAttribute
{
    public ContractFactAttribute()
    {
        if (string.IsNullOrEmpty(ContractTests.Url))
        {
            Skip = "OPNGW_SDK_TEST_RPC_URL is not set";
        }
    }
}

/// <summary>Contract tests against a real bindings proxy: opngw-agent's test-only RPC server
/// (scripts/bindings-rpc-test-server.sh there) in front of a real storage node and database node,
/// as python/tests/test_contract.py. The server's bindings: files and archive (buckets), cache
/// (SQLite), gone (SQLite without a database), db (PostgreSQL), payments (a service binding to an
/// echo server), down (a service binding without a target), config (a KV namespace), jobs and
/// jobs-dlq (queues), checkout (a workflow binding); in some setups also mail, vectors, images
/// and browser. Names and keys of this suite start with <c>cs-</c>.</summary>
[Trait("Category", "Contract")]
public partial class ContractTests
{
    internal static readonly string? Url = Environment.GetEnvironmentVariable("OPNGW_SDK_TEST_RPC_URL") is { Length: > 0 } url ? url : null;

    private static readonly string Run = $"cs-{DateTime.UtcNow.Ticks}";

    private static async Task<Env> ContractEnvAsync(IReadOnlyDictionary<string, BindingConfig>? extra = null)
    {
        var env = Env.Create(new EnvOptions { Url = Url, Bindings = extra });
        await env.DiscoverAsync();
        return env;
    }

    private static async Task<(int Status, string Code)> RawAsync(string method, string path)
    {
        using var client = new HttpClient();
        using var request = new HttpRequestMessage(new HttpMethod(method), Url + path);
        using var response = await client.SendAsync(request);
        var code = response.Headers.TryGetValues("x-opngw-error", out var values) ? string.Join(",", values) : "";
        return ((int)response.StatusCode, code);
    }

    [ContractFact]
    public async Task Discovery_and_calls()
    {
        // mail, vectors, images and browser are there in some setups only.
        string[] optional = ["mail", "vectors", "images", "browser"];
        using var env = await ContractEnvAsync();
        Assert.Equal(
            ["archive", "cache", "checkout", "config", "db", "down", "files", "gone", "jobs", "jobs-dlq", "payments"],
            env.Names().Where(n => !optional.Contains(n)));
        Assert.Equal("postgres", env.Kind("db"));
        Assert.Equal("shop_app", env.Config("db")!.User);
        Assert.Equal("checkout", env.Config("checkout")!.Workflow);
        foreach (var (method, path, code, status) in new[]
        {
            ("GET", "/v1/nope", "unknown_call", 404),
            ("POST", "/v1/bindings", "method_not_allowed", 405),
            ("PATCH", "/v1/buckets/files/objects/x", "method_not_allowed", 405),
            ("GET", "/v1/sqlite/cache/query", "method_not_allowed", 405),
            ("HEAD", "/v1/buckets/nope/objects/x", "binding_not_found", 404),
            ("HEAD", $"/v1/buckets/files/objects/{Run}-missing", "object_not_found", 404),
        })
        {
            Assert.Equal((status, code), await RawAsync(method, path));
        }
    }

    [GeneratedRegex("^[0-9a-f]{16}-[0-9a-f]{16}$")]
    private static partial Regex BookmarkPattern();

    [ContractFact]
    public async Task Sqlite()
    {
        using var env = await ContractEnvAsync(FakeProxy.Bindings(("nope", "sqlite")));
        var db = env.Sqlite("cache");
        var table = "t_" + Run.Replace('-', '_');
        await db.ExecAsync($"CREATE TABLE {table} (id INTEGER PRIMARY KEY, big INTEGER, flag INTEGER, data BLOB, r REAL, t TEXT)");
        try
        {
            var meta = (await db.Prepare($"INSERT INTO {table} (id, big, flag, data, r, t) VALUES (?, ?, ?, ?, ?, ?)")
                .Bind(long.MaxValue, long.MinValue, true, new byte[] { 0, 255 }, 3.0, "zwölf")
                .RunAsync()).Meta;
            Assert.Equal(1, meta.Changes);
            Assert.Equal(long.MaxValue, meta.LastRowId);
            var row = await db.Prepare($"SELECT id, big, flag, data, r, typeof(r) AS tr, t FROM {table}").FirstAsync();
            Assert.NotNull(row);
            Assert.Equal(new object?[] { "9223372036854775807", "-9223372036854775808", 1L, new byte[] { 0, 255 }, 3.0, "real", "zwölf" }, row.Values);
            Assert.Equal(["id", "big", "flag", "data", "r", "tr", "t"], row.Columns);
            Assert.Equal(long.MaxValue, row.GetInt64("id"));
            Assert.Equal(long.MinValue, row.GetInt64("big"));
            var sql = await Assert.ThrowsAsync<OpngwSqliteException>(() => db.Prepare("SELECT * FROM missing_table").AllAsync());
            Assert.Equal("sql", sql.Code);
            await Assert.ThrowsAsync<OpngwSqliteException>(() => db.BatchAsync(
                [db.Prepare($"INSERT INTO {table} (id) VALUES (1)"), db.Prepare("INSERT INTO nowhere VALUES (1)")]));
            Assert.Equal(1L, await db.Prepare($"SELECT count(*) AS n FROM {table}").FirstAsync("n"));
            // Sessions (opngw ADR-0125): servers before read replicas send no bookmark.
            var session = db.WithSession(SqliteSession.FirstPrimary);
            Assert.Equal(1, await session.Prepare($"SELECT count(*) AS n FROM {table}").FirstAsync<int>("n"));
            if (session.Bookmark is { } bookmark)
            {
                Assert.Matches(BookmarkPattern(), bookmark);
            }
            var results = await db.BatchAsync(
                [db.Prepare($"INSERT INTO {table} (id) VALUES (?)").Bind(1), db.Prepare($"SELECT id FROM {table} ORDER BY id")]);
            Assert.Equal(new object?[] { 1L }, results[1].Rows[0].Values);
            Assert.Equal(new object?[] { "9223372036854775807" }, results[1].Rows[1].Values);
            Assert.Equal(1L << 40, await db.Prepare("SELECT ? AS n").Bind(1L << 40).FirstAsync("n"));
            Assert.Equal((1L << 62).ToString(System.Globalization.CultureInfo.InvariantCulture), await db.Prepare("SELECT ? AS big").Bind(1L << 62).FirstAsync("big"));
        }
        finally
        {
            await db.ExecAsync($"DROP TABLE {table}");
        }
        await Assert.ThrowsAsync<BindingNotFoundException>(() => env.Sqlite("nope").Prepare("SELECT 1").AllAsync());
        await Assert.ThrowsAsync<UnavailableException>(() => env.Sqlite("gone").Prepare("SELECT 1").AllAsync());
        using var wrong = await ContractEnvAsync(FakeProxy.Bindings(("files", "sqlite")));
        await Assert.ThrowsAsync<WrongKindException>(() => wrong.Sqlite("files").Prepare("SELECT 1").AllAsync());
    }
}
