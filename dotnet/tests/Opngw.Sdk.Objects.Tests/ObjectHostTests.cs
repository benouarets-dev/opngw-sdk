using System.Net;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace Opngw.Sdk.Objects.Tests;

/// <summary>A Durable Object class of the tests (as Go's and Python's).</summary>
public sealed class Counter : DurableObject
{
    internal static int Constructed;
    internal static int Alarms;
    internal static TaskCompletionSource? Hold;

    public Counter(State ctx, Env env)
        : base(ctx, env) => Interlocked.Increment(ref Constructed);

    public long Increment(long by)
    {
        var n = Ctx.Storage.Get<long>("count") + by;
        Ctx.Storage.Put("count", n);
        return n;
    }

    public object?[] Echo(params object?[] args) => args;

    public void Fail() => throw new ObjectException("RangeError", "nope");

    public void Boom() => throw new InvalidOperationException("boom");

    public string? Name() => Ctx.Id.Name;

    public async Task<long> CallAsync(string other)
    {
        var stub = Env.DurableObject("counters").GetByName(other);
        return await stub.CallAsync<long>("increment", [1]);
    }

    public void SetAlarmAt(long ms) => Ctx.Storage.SetAlarm(ms);

    public async ValueTask<string> TypedAsync(int a, string b, CancellationToken cancellationToken, double c = 2.5)
    {
        await Task.Yield();
        return $"{a}|{b}|{c.ToString(System.Globalization.CultureInfo.InvariantCulture)}|{cancellationToken.CanBeCanceled}";
    }

    public async Task NothingAsync() => await Task.Yield();

    public async Task<string> HoldAsync()
    {
        await Hold!.Task;
        return "held";
    }

    public override Task<Response> FetchAsync(Request request, CancellationToken cancellationToken)
    {
        if (request.IsWebSocketUpgrade)
        {
            var ws = Ctx.AcceptWebSocket(request, "room", "a");
            ws.SerializeAttachmentAsync(new Dictionary<string, object?> { ["user"] = "ann" }, cancellationToken).GetAwaiter().GetResult();
            return Task.FromResult(new Response(299));
        }
        Ctx.Storage.SetAlarm(1800000000000);
        return Task.FromResult(Response.Json(new
        {
            url = request.Url,
            method = request.Method,
            authorization = request.Header("authorization"),
            headers = request.Headers.Select(h => h.Key.ToLowerInvariant()).ToArray(),
            body = request.Text(),
        }, 201));
    }

    public override Task AlarmAsync(AlarmInfo info, CancellationToken cancellationToken)
    {
        Interlocked.Increment(ref Alarms);
        if (info.RetryCount == 9)
        {
            throw new InvalidOperationException("alarm failed");
        }
        return Task.CompletedTask;
    }

    public override async Task WebSocketMessageAsync(ObjectWebSocket ws, object message, CancellationToken cancellationToken)
    {
        var attachment = (Dictionary<string, object?>)ws.DeserializeAttachment()!;
        await ws.SendAsync($"{message} from {attachment["user"]} {string.Join(",", Ctx.GetTags(ws))}", cancellationToken);
    }

    public override Task WebSocketCloseAsync(ObjectWebSocket ws, int code, string reason, bool wasClean, CancellationToken cancellationToken) =>
        ws.CloseAsync(code, reason, cancellationToken);
}

/// <summary>Blocks its first event until its setup is done, which fails while
/// <see cref="Fails"/> is set.</summary>
public sealed class Slow : DurableObject
{
    internal static bool Fails;

    public Slow(State ctx, Env env)
        : base(ctx, env) =>
        _ = ctx.BlockConcurrencyWhileAsync(async () =>
        {
            await Task.Delay(10);
            if (Fails)
            {
                throw new InvalidOperationException("setup failed");
            }
        });

    public string Ping() => "pong";
}

/// <summary>A fake bindings proxy: it records the class host's callbacks and client calls and
/// routes RPC calls to the host as the proxy does.</summary>
internal sealed class Proxy : HttpMessageHandler
{
    private readonly object _lock = new();
    private readonly List<string> _calls = [];

    public Invocations? Invocations { get; set; }

    public string Id { get; set; } = "";

    public IReadOnlyList<string> Calls
    {
        get
        {
            lock (_lock)
            {
                return [.. _calls];
            }
        }
    }

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var body = request.Content is null ? [] : await request.Content.ReadAsByteArrayAsync(cancellationToken);
        var contentType = request.Content?.Headers.TryGetValues("content-type", out var types) == true ? string.Join(", ", types) : "";
        var chain = request.Headers.TryGetValues("x-opngw-object-chain", out var chains) ? string.Join(",", chains) : "";
        var uri = request.RequestUri!;
        lock (_lock)
        {
            _calls.Add($"{request.Method.Method} {uri.PathAndQuery} {contentType} {chain} {Encoding.UTF8.GetString(body)}");
        }
        var path = uri.AbsolutePath;
        if (path.Contains("/rpc/", StringComparison.Ordinal))
        {
            var parts = path.Split('/');
            var headers = new List<KeyValuePair<string, string>>
            {
                new("authorization", "Bearer token"),
                new("x-opngw-object-namespace", ObjectHostTests.UniqueKey),
            };
            if (request.Headers.TryGetValues("x-opngw-object-name", out var names))
            {
                headers.Add(new("x-opngw-object-name", names.First()));
            }
            var answer = await Invocations!.HandleAsync(new InvocationRequest("POST", $"/.opngw/v1/objects/Counter/{parts[4]}/rpc/{parts[6]}", headers, body), cancellationToken);
            return new HttpResponseMessage((HttpStatusCode)answer!.Status) { Content = new ByteArrayContent(answer.Body.ToArray()) };
        }
        if (path.EndsWith("/websockets", StringComparison.Ordinal))
        {
            return Json("""{"websockets": [{"id": "ws2", "tags": ["room"], "attachment": {"$opngw": "bytes", "v": "AQ=="}}]}""");
        }
        if (path.EndsWith("/auto-response-timestamp", StringComparison.Ordinal))
        {
            return Json("""{"time": 1800000000000}""");
        }
        return new HttpResponseMessage(HttpStatusCode.NoContent);
    }

    private static HttpResponseMessage Json(string text) =>
        new(HttpStatusCode.OK) { Content = new StringContent(text, Encoding.UTF8, "application/json") };
}

/// <summary>The class host (ported from Go's objects_test.go and Python's test_objects.py).</summary>
public sealed class ObjectHostTests : IDisposable
{
    internal const string UniqueKey = "app1-production-C";
    private const string Lobby = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";

    private readonly string _dir = Path.Combine(Path.GetTempPath(), "opngw-objects-" + Guid.NewGuid().ToString("N"));
    private readonly Proxy _proxy = new();
    private readonly Env _env;
    private readonly ObjectHost _host;
    private readonly Invocations _invocations;

    public ObjectHostTests()
    {
        Directory.CreateDirectory(_dir);
        _env = Env.Create(new EnvOptions
        {
            Url = "http://opngw-bindings",
            Handler = _proxy,
            Variables = new Dictionary<string, string> { ["OPNGW_OBJECTS_DIR"] = _dir, ["OPNGW_COMPONENT"] = "api" },
            Bindings = new Dictionary<string, BindingConfig>
            {
                ["counters"] = new() { Kind = "durable_object", ClassName = "Counter", Component = "api", Runtime = "container", UniqueKey = UniqueKey },
                ["slow"] = new() { Kind = "durable_object", ClassName = "Slow", Component = "api", Runtime = "container", UniqueKey = "app1-production-S" },
            },
        });
        _host = new ObjectHost(_env).Register<Counter>().Register<Slow>();
        _invocations = new Invocations { Objects = _host, Token = "token" };
        _proxy.Invocations = _invocations;
    }

    public void Dispose()
    {
        _host.Dispose();
        _env.Dispose();
        _proxy.Dispose();
        try
        {
            Directory.Delete(_dir, recursive: true);
        }
        catch (IOException)
        {
        }
    }

    private async Task<InvocationResponse> DoAsync(string method, string path, string body = "", params (string Name, string Value)[] headers)
    {
        var all = new List<KeyValuePair<string, string>> { new("authorization", "Bearer token") };
        all.AddRange(headers.Select(h => new KeyValuePair<string, string>(h.Name, h.Value)));
        var answer = await _invocations.HandleAsync(new InvocationRequest(method, path, all, Encoding.UTF8.GetBytes(body)));
        Assert.NotNull(answer);
        return answer;
    }

    private static (string, string) Ns => ("x-opngw-object-namespace", UniqueKey);

    private static string Text(InvocationResponse answer) => Encoding.UTF8.GetString(answer.Body.Span);

    private static string? Header(InvocationResponse answer, string name) =>
        answer.Headers.Where(h => string.Equals(h.Key, name, StringComparison.OrdinalIgnoreCase)).Select(h => h.Value).FirstOrDefault();

    [Fact]
    public async Task Registry_and_errors()
    {
        var registry = await DoAsync("GET", "/.opngw/v1/objects");
        Assert.Equal(200, registry.Status);
        using (var doc = registry.Json())
        {
            Assert.Equal("dotnet", doc.RootElement.GetProperty("sdk").GetProperty("language").GetString());
            Assert.Equal(global::Opngw.Sdk.Sdk.Version, doc.RootElement.GetProperty("sdk").GetProperty("version").GetString());
            Assert.Equal(["Counter", "Slow"], doc.RootElement.GetProperty("classes").EnumerateArray().Select(c => c.GetString()));
        }
        var unknown = await DoAsync("POST", $"/.opngw/v1/objects/Nope/{Lobby}/rpc/x", """{"args":[]}""");
        Assert.Equal(404, unknown.Status);
        Assert.Contains("class_not_found", Text(unknown), StringComparison.Ordinal);
        Assert.Contains("registered: Counter, Slow", Text(unknown), StringComparison.Ordinal);
        var badId = await DoAsync("POST", "/.opngw/v1/objects/Counter/ABC/rpc/x", """{"args":[]}""");
        Assert.Equal(400, badId.Status);
        Assert.Contains("invalid", Text(badId), StringComparison.Ordinal);
        Assert.Equal(404, (await DoAsync("PUT", $"/.opngw/v1/objects/Counter/{Lobby}/alarm")).Status);
        Assert.Equal(405, (await DoAsync("POST", "/.opngw/v1/objects?x=1")).Status);
        // Without the token the path is the application's.
        var wrong = await _invocations.HandleAsync(new InvocationRequest("GET", "/.opngw/v1/objects", [new("authorization", "Bearer wrong")], ReadOnlyMemory<byte>.Empty));
        Assert.Null(wrong);
    }

    [Fact]
    public async Task Rpc_and_storage_file()
    {
        var path = $"/.opngw/v1/objects/Counter/{Lobby}/rpc/";
        foreach (var want in new[] { """{"result":2}""", """{"result":4}""" })
        {
            var answer = await DoAsync("POST", path + "increment", """{"args":[2]}""", Ns, ("x-opngw-object-name", "lobby"));
            Assert.Equal(200, answer.Status);
            Assert.Equal(want, Text(answer));
            Assert.Equal("none", Header(answer, "x-opngw-alarm"));
        }
        var echo = await DoAsync("POST", path + "echo", """{"args":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}""", Ns);
        Assert.Equal("""{"result":[{"$opngw":"bytes","v":"AQ=="},{"$opngw":"bigint","v":"18446744073709551616"},null]}""", Text(echo));
        Assert.Equal("""{"result":"lobby"}""", Text(await DoAsync("POST", path + "name", """{"args":[]}""", Ns, ("x-opngw-object-name", "lobby"))));
        foreach (var (method, want) in new[]
        {
            ("fail", """{"exception":{"name":"RangeError","message":"nope"}}"""),
            ("boom", """{"exception":{"name":"InvalidOperationException","message":"boom"}}"""),
            ("missing", """{"exception":{"name":"TypeError","message":"The RPC receiver does not implement the method \"missing\"."}}"""),
            ("fetch", """{"exception":{"name":"TypeError","message":"The RPC receiver does not implement the method \"fetch\"."}}"""),
            ("alarm", """{"exception":{"name":"TypeError","message":"The RPC receiver does not implement the method \"alarm\"."}}"""),
            ("toString", """{"exception":{"name":"TypeError","message":"The RPC receiver does not implement the method \"toString\"."}}"""),
        })
        {
            var answer = await DoAsync("POST", path + method, """{"args":[]}""", Ns);
            Assert.Equal(200, answer.Status);
            Assert.Equal(want, Text(answer));
        }
        Assert.Equal(400, (await DoAsync("POST", path + "increment", "not json", Ns)).Status);
        _host.Dispose();
        using var db = new SqliteConnection($"Data Source={Path.Combine(_dir, UniqueKey, Lobby + ".sqlite")};Pooling=False");
        db.Open();
        using var select = db.CreateCommand();
        select.CommandText = "SELECT value FROM _cf_KV WHERE key = 'count'";
        Assert.Equal("4", Encoding.UTF8.GetString((byte[])select.ExecuteScalar()!));
        using var mode = db.CreateCommand();
        mode.CommandText = "PRAGMA journal_mode";
        Assert.Equal("wal", mode.ExecuteScalar());
    }

    [Fact]
    public async Task Method_signatures()
    {
        var path = $"/.opngw/v1/objects/Counter/{Lobby}/rpc/";
        Assert.Equal("""{"result":"7|x|2.5|False"}""", Text(await DoAsync("POST", path + "typed", """{"args":[7,"x"]}""", Ns)));
        Assert.Equal("""{"result":"7|x|1.5|False"}""", Text(await DoAsync("POST", path + "TypedAsync", """{"args":[7,"x",1.5]}""", Ns)));
        Assert.Equal("""{"result":{"$opngw":"undefined"}}""", Text(await DoAsync("POST", path + "nothing", """{"args":[]}""", Ns)));
        Assert.Equal("""{"result":{"$opngw":"undefined"}}""", Text(await DoAsync("POST", path + "setAlarmAt", """{"args":[]}""", Ns)));
        var bad = Text(await DoAsync("POST", path + "typed", """{"args":["seven"]}""", Ns));
        Assert.StartsWith("""{"exception":{"name":"TypeError","message":"argument 1 of typed: """, bad, StringComparison.Ordinal);
    }

    [Fact]
    public async Task Chain_on_calls_from_events()
    {
        var answer = await DoAsync("POST", $"/.opngw/v1/objects/Counter/{Lobby}/rpc/call", """{"args":["other"]}""", Ns, ("x-opngw-object-chain", $"{UniqueKey}/{Lobby}"));
        Assert.Equal("""{"result":1}""", Text(answer));
        var call = Assert.Single(_proxy.Calls);
        Assert.StartsWith("POST /v1/objects/counters/", call, StringComparison.Ordinal);
        Assert.Contains($" {UniqueKey}/{Lobby} ", call, StringComparison.Ordinal);
        Assert.Null(ObjectChain.Current);
    }

    [Fact]
    public async Task Fetch_event()
    {
        var answer = await DoAsync("PUT", $"/.opngw/v1/objects/Counter/{Lobby}/fetch", "hello", Ns,
            ("x-opngw-object-url", "https://counters/x?y=1"), ("x-opngw-object-authorization", "Bearer user"),
            ("x-opngw-object-chain", "a/b"), ("x-custom", "1"));
        Assert.Equal(201, answer.Status);
        using var doc = answer.Json();
        var got = doc.RootElement;
        Assert.Equal("https://counters/x?y=1", got.GetProperty("url").GetString());
        Assert.Equal("PUT", got.GetProperty("method").GetString());
        Assert.Equal("Bearer user", got.GetProperty("authorization").GetString());
        Assert.Equal("hello", got.GetProperty("body").GetString());
        var names = got.GetProperty("headers").EnumerateArray().Select(h => h.GetString()!).ToList();
        Assert.Contains("x-custom", names);
        Assert.DoesNotContain(names, n => n.StartsWith("x-opngw-", StringComparison.Ordinal));
        Assert.Equal("1800000000000", Header(answer, "x-opngw-alarm"));
        Assert.Equal("application/json", Header(answer, "content-type"));
    }

    [Fact]
    public void Storage_api()
    {
        var s = _host.OpenStorage(UniqueKey, Lobby, "lobby");
        try
        {
            var when = DateTimeOffset.FromUnixTimeMilliseconds(1800000000123);
            s.Put(new Dictionary<string, object?> { ["a"] = 1, ["b"] = "two", ["c"] = new byte[] { 3 }, ["d"] = when, ["pre:1"] = true, ["pre:2"] = null });
            Assert.Equal("two", s.Get("b"));
            Assert.Equal("two", s.Get<string>("b"));
            Assert.True(s.TryGet("pre:2", out var stored));
            Assert.Null(stored);
            Assert.False(s.TryGet("zz", out _));
            Assert.Null(s.Get("zz"));
            var many = s.Get(["a", "c", "d", "zz"]);
            Assert.Equal(3, many.Count);
            Assert.Equal(1L, many["a"]);
            Assert.Equal(new byte[] { 3 }, many["c"]);
            Assert.Equal(when, many["d"]);
            string Keys(ListOptions? options) => string.Join(",", s.List(options).Select(e => e.Key));
            Assert.Equal("a,b,c,d,pre:1,pre:2", Keys(null));
            Assert.Equal("pre:1,pre:2", Keys(new ListOptions { Prefix = "pre:" }));
            Assert.Equal("b,c", Keys(new ListOptions { Start = "b", End = "d" }));
            Assert.Equal("c,d", Keys(new ListOptions { StartAfter = "b", Limit = 2 }));
            Assert.Equal("pre:2,pre:1,d", Keys(new ListOptions { Reverse = true, Limit = 3 }));
            Assert.True(s.Delete("a"));
            Assert.False(s.Delete("a"));
            Assert.Equal(2, s.Delete(["b", "c", "zz"]));
            Assert.Throws<TooLargeException>(() => s.Put(new string('k', 2049), 1));
            Assert.Throws<TooLargeException>(() => s.Put("big", new string('v', 2 << 20)));
            Assert.Throws<InvalidRequestException>(() => s.Get(Enumerable.Range(0, 129).Select(i => i.ToString(System.Globalization.CultureInfo.InvariantCulture))));
            Assert.Throws<UnsupportedException>(() => s.Put("f", new Func<int>(() => 1)));

            var q = s.Sql;
            q.Exec("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT, data BLOB, score REAL)");
            var c = q.Exec("INSERT INTO t (name, data, score) VALUES (?, ?, ?), (?, ?, ?)", "x", new byte[] { 1 }, 1.5, "y", null, 2);
            Assert.Equal(2, c.RowsWritten);
            c = q.Exec("SELECT id, name, data, score FROM t ORDER BY id -- comment; with a semicolon");
            Assert.Equal(["id", "name", "data", "score"], c.ColumnNames);
            Assert.Equal(2, c.RowsRead);
            Assert.Equal(0, c.RowsWritten);
            var first = c.Next()!;
            Assert.Equal(1L, first["id"]);
            Assert.Equal("x", first["name"]);
            Assert.Equal(new byte[] { 1 }, first["data"]);
            Assert.Equal(1.5, first["score"]);
            var rest = Assert.Single(c.Raw());
            Assert.Equal(new object?[] { 2L, "y", null, 2.0 }, rest);
            Assert.Null(c.Next());
            Assert.Equal(2L, q.Exec("SELECT count(*) AS n FROM t").One()["n"]);
            Assert.Throws<ObjectException>(() => q.Exec("SELECT * FROM t").One());
            Assert.Throws<ObjectException>(() => q.Exec("SELECT * FROM t WHERE id = ?", 99).One());
            Assert.Equal(2, q.Exec("SELECT * FROM t").ToArray().Count);
            foreach (var bad in new[] { "SELECT * FROM _cf_KV", "select * from \"_CF_kv\"", "SELECT 1; SELECT 2", "DELETE FROM [_cf_KV]", "SELECT * FROM `_cf_ALARM`" })
            {
                Assert.Throws<ObjectException>(() => q.Exec(bad));
            }
            Assert.Equal("_cf_KV; x", q.Exec("SELECT '_cf_KV; x' AS a;").One()["a"]);
            Assert.Throws<SqliteException>(() => q.Exec("SELECT * FROM nope"));
            Assert.Throws<ArgumentException>(() => q.Exec("SELECT ?", new object()));
            Assert.True(q.DatabaseSize > 0);

            Assert.Throws<InvalidOperationException>(() => s.Transaction(() =>
            {
                q.Exec("INSERT INTO t (name) VALUES ('z')");
                s.Put("tx", 1);
                throw new InvalidOperationException("roll back");
            }));
            Assert.Equal(2L, q.Exec("SELECT count(*) AS n FROM t").One()["n"]);
            Assert.False(s.TryGet("tx", out _));
            Assert.Equal(3, s.Transaction(() =>
            {
                s.Put("tx", 2);
                return 3;
            }));
            Assert.Equal(2L, s.Get("tx"));

            Assert.Null(s.GetAlarm());
            s.SetAlarm(DateTimeOffset.FromUnixTimeMilliseconds(1800000000000));
            using (var meta = new SqliteConnection($"Data Source={Path.Combine(_dir, UniqueKey, "metadata.sqlite")};Pooling=False"))
            {
                meta.Open();
                using var row = meta.CreateCommand();
                row.CommandText = $"SELECT scheduled_time, actor_name FROM _cf_ALARM WHERE actor_id = '{Lobby}'";
                using var reader = row.ExecuteReader();
                Assert.True(reader.Read());
                Assert.Equal(1800000000000000000L, reader.GetInt64(0));
                Assert.Equal("lobby", reader.GetString(1));
            }
            Assert.Equal(1800000000000, s.GetAlarm()!.Value.ToUnixTimeMilliseconds());
            s.DeleteAll();
            Assert.Empty(s.List());
            Assert.Throws<SqliteException>(() => q.Exec("SELECT * FROM t"));
            Assert.NotNull(s.GetAlarm());
            s.DeleteAlarm();
            Assert.Null(s.GetAlarm());
            s.Sync();
        }
        finally
        {
            s.Close();
        }
    }

    [Fact]
    public async Task Async_transactions()
    {
        var s = _host.OpenStorage(UniqueKey, Lobby, null);
        try
        {
            await Assert.ThrowsAsync<InvalidOperationException>(() => s.TransactionAsync(async () =>
            {
                s.Put("a", 1);
                await Task.Yield();
                await s.TransactionAsync(async () =>
                {
                    await Task.Yield();
                    s.Put("b", 2);
                });
                throw new InvalidOperationException("roll back");
            }));
            Assert.Empty(s.List());
            Assert.Equal(5, await s.TransactionAsync(async () =>
            {
                await Task.Yield();
                s.Put("c", 3);
                return 5;
            }));
            Assert.Equal(["c"], s.List().Select(e => e.Key));
        }
        finally
        {
            s.Close();
        }
    }

    [Fact]
    public async Task Alarms()
    {
        var answer = await DoAsync("POST", $"/.opngw/v1/objects/Counter/{Lobby}/rpc/setAlarmAt", """{"args":[1800000000000]}""", Ns, ("x-opngw-object-name", "lobby"));
        Assert.Equal("1800000000000", Header(answer, "x-opngw-alarm"));
        Assert.Equal(
            $$"""{"alarms":[{"namespace":"{{UniqueKey}}","id":"{{Lobby}}","name":"lobby","time":1800000000000}]}""",
            Text(await DoAsync("GET", "/.opngw/v1/objects/alarms")));
        var before = Counter.Alarms;
        answer = await DoAsync("POST", $"/.opngw/v1/objects/Counter/{Lobby}/alarm", """{"retry_count": 9, "is_retry": true}""", Ns);
        Assert.Equal(500, answer.Status);
        Assert.Contains("alarm failed", Text(answer), StringComparison.Ordinal);
        Assert.Equal("1800000000000", Header(answer, "x-opngw-alarm"));
        answer = await DoAsync("POST", $"/.opngw/v1/objects/Counter/{Lobby}/alarm", """{"retry_count": 0, "is_retry": false}""", Ns);
        Assert.Equal(204, answer.Status);
        Assert.Equal("none", Header(answer, "x-opngw-alarm"));
        Assert.Equal(before + 2, Counter.Alarms);
        Assert.Equal("""{"alarms":[]}""", Text(await DoAsync("GET", "/.opngw/v1/objects/alarms")));
    }

    [Fact]
    public async Task WebSockets()
    {
        var b = $"/.opngw/v1/objects/Counter/{Lobby}";
        var accept = await DoAsync("GET", b + "/fetch", "", Ns, ("upgrade", "websocket"), ("sec-websocket-key", "k"),
            ("x-opngw-websocket-id", "0123456789abcdef0123456789abcdef"), ("x-opngw-object-url", "http://counters/ws"));
        Assert.Equal(200, accept.Status);
        Assert.Equal("""{"tags":["room","a"],"attachment":{"user":"ann"}}""", Header(accept, "x-opngw-websocket-accept"));
        Assert.Empty(_proxy.Calls);
        var message = await DoAsync("POST", b + "/websocket/message", """{"websocket": {"id": "ws1", "tags": ["room"], "attachment": {"user": "bob"}}, "message": "hi"}""", Ns);
        Assert.Equal(204, message.Status);
        var close = await DoAsync("POST", b + "/websocket/close", """{"websocket": {"id": "ws1", "tags": [], "attachment": null}, "code": 1000, "reason": "bye", "was_clean": true}""", Ns);
        Assert.Equal(204, close.Status);
        Assert.Equal(400, (await DoAsync("POST", b + "/websocket/error", """{"error": "x"}""", Ns)).Status);
        Assert.Equal(204, (await DoAsync("POST", b + "/websocket/error", """{"websocket": {"id": "ws1"}, "error": "x"}""", Ns)).Status);
        var notText = await DoAsync("POST", b + "/websocket/message", """{"websocket": {"id": "ws1"}, "message": 5}""", Ns);
        Assert.Equal(500, notText.Status);
        Assert.Contains("text or bytes", Text(notText), StringComparison.Ordinal);
        Assert.Equal(
            [
                $"POST /v1/objects/counters/{Lobby}/websockets/ws1/send text/plain; charset=utf-8  hi from bob room",
                $"POST /v1/objects/counters/{Lobby}/websockets/ws1/close application/json  {{\"code\":1000,\"reason\":\"bye\"}}",
            ],
            _proxy.Calls);

        // The handle's calls on the State.
        var instance = await _host.AcquireAsync("Counter", UniqueKey, Lobby, null, _env.DurableObject("counters"));
        try
        {
            var state = instance.State!;
            var sockets = await state.GetWebSocketsAsync("room");
            var socket = Assert.Single(sockets);
            Assert.Equal("ws2", socket.Id);
            Assert.Equal(["room"], state.GetTags(socket));
            Assert.Equal(new byte[] { 1 }, socket.DeserializeAttachment());
            Assert.Equal(new byte[] { 1 }, socket.DeserializeAttachment<byte[]>());
            await socket.SerializeAttachmentAsync(7);
            await socket.SendAsync(new byte[] { 9 });
            await state.SetWebSocketAutoResponseAsync(new WebSocketRequestResponsePair("ping", "pong"));
            await state.SetWebSocketAutoResponseAsync(null);
            Assert.Equal(1800000000000, (await state.GetWebSocketAutoResponseTimestampAsync(socket))!.Value.ToUnixTimeMilliseconds());
            await Assert.ThrowsAsync<ObjectException>(() => socket.SerializeAttachmentAsync(new string('x', 3000)));
            Assert.Throws<ObjectException>(() => state.AcceptWebSocket(new Request("GET", "http://x/")));
        }
        finally
        {
            instance.Release();
        }
        Assert.Equal(
            [
                $"GET /v1/objects/counters/{Lobby}/websockets?tag=room   ",
                $"PUT /v1/objects/counters/{Lobby}/websockets/ws2/attachment application/json  7",
                $"POST /v1/objects/counters/{Lobby}/websockets/ws2/send application/octet-stream  \t",
                $"PUT /v1/objects/counters/{Lobby}/auto-response application/json  {{\"request\":\"ping\",\"response\":\"pong\"}}",
                $"DELETE /v1/objects/counters/{Lobby}/auto-response   ",
                $"GET /v1/objects/counters/{Lobby}/websockets/ws2/auto-response-timestamp   ",
            ],
            _proxy.Calls.Skip(2));
    }

    [Fact]
    public async Task Eviction()
    {
        var old = ObjectHost.EvictAfter;
        ObjectHost.EvictAfter = TimeSpan.FromMilliseconds(50);
        try
        {
            var start = Counter.Constructed;
            async Task<string> Call(int by) => Text(await DoAsync("POST", $"/.opngw/v1/objects/Counter/{Lobby}/rpc/increment", $$"""{"args":[{{by}}]}""", Ns));
            await Call(1);
            await Call(1);
            Assert.Equal(start + 1, Counter.Constructed);
            for (var i = 0; i < 100 && _host.LiveCount > 0; i++)
            {
                await Task.Delay(20);
            }
            Assert.Equal(0, _host.LiveCount);
            await Call(1);
            Assert.Equal(start + 2, Counter.Constructed);
            Assert.Equal("""{"result":3}""", await Call(0));
        }
        finally
        {
            ObjectHost.EvictAfter = old;
        }
    }

    [Fact]
    public async Task Block_concurrency_while_failure_resets()
    {
        var path = $"/.opngw/v1/objects/Slow/{Lobby}/rpc/ping";
        Slow.Fails = true;
        try
        {
            var first = await DoAsync("POST", path, """{"args":[]}""", ("x-opngw-object-namespace", "app1-production-S"));
            Assert.Equal(500, first.Status);
            Assert.Contains("setup failed", Text(first), StringComparison.Ordinal);
        }
        finally
        {
            Slow.Fails = false;
        }
        var again = await DoAsync("POST", path, """{"args":[]}""", ("x-opngw-object-namespace", "app1-production-S"));
        Assert.Equal(200, again.Status);
        Assert.Equal("""{"result":"pong"}""", Text(again));
        Assert.True(File.Exists(Path.Combine(_dir, "app1-production-S", Lobby + ".sqlite")));
    }

    [Fact]
    public async Task Block_concurrency_while_holds_events()
    {
        var instance = await _host.AcquireAsync("Counter", UniqueKey, Lobby, null, null);
        var release = new TaskCompletionSource();
        var started = new TaskCompletionSource();
        var blocked = instance.State!.BlockConcurrencyWhileAsync(async () =>
        {
            started.SetResult();
            await release.Task;
        });
        await started.Task;
        var held = DoAsync("POST", $"/.opngw/v1/objects/Counter/{Lobby}/rpc/increment", """{"args":[1]}""", Ns);
        Assert.NotSame(held, await Task.WhenAny(held, Task.Delay(100)));
        release.SetResult();
        await blocked;
        Assert.Equal(200, (await held).Status);
        instance.Release();
    }

    [Fact]
    public async Task One_event_at_a_time_except_through_the_chain()
    {
        Counter.Hold = new TaskCompletionSource();
        var path = $"/.opngw/v1/objects/Counter/{Lobby}/rpc/";
        var holding = DoAsync("POST", path + "hold", """{"args":[]}""", Ns, ("x-opngw-object-chain", $"{UniqueKey}/{Lobby}"));
        var queued = DoAsync("POST", path + "increment", """{"args":[1]}""", Ns, ("x-opngw-object-chain", $"{UniqueKey}/{Lobby}"));
        Assert.NotSame(queued, await Task.WhenAny(queued, Task.Delay(100)));
        // A call back through the object's own chain (A → B → A) is delivered at once.
        var reentrant = await DoAsync("POST", path + "increment", """{"args":[10]}""", Ns, ("x-opngw-object-chain", $"{UniqueKey}/{Lobby},other/x,{UniqueKey}/{Lobby}"));
        Assert.Equal("""{"result":10}""", Text(reentrant));
        Assert.False(queued.IsCompleted);
        Counter.Hold.SetResult();
        Assert.Equal("""{"result":"held"}""", Text(await holding));
        Assert.Equal("""{"result":11}""", Text(await queued));
    }

    [Fact]
    public void Rpc_names()
    {
        Assert.Equal("increment", RpcMethods.RpcName("IncrementAsync"));
        Assert.Equal("getCount", RpcMethods.RpcName("GetCount"));
        Assert.Equal("async", RpcMethods.RpcName("Async"));
        Assert.False(ObjectHost.IsObjectHost && Environment.GetEnvironmentVariable("OPNGW_OBJECT_HOST") != "1");
    }
}
