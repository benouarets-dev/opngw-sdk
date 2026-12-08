using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading.Channels;

namespace Opngw.Sdk.Tests;

/// <summary>Runs the shared vectors of testdata/realtime-changes (see its README) against
/// <see cref="RealtimeClient"/> with a fake socket, a fake scheduler and a fixed clock, and
/// changes-token.json against <see cref="RealtimeBinding.CreateChangesTokenAsync"/> on the fake
/// proxy.</summary>
public class RealtimeChangesTests
{
    private static readonly string Vectors = Path.Combine(SdkTests.FindRepositoryRoot(), "testdata", "realtime-changes");

    public static TheoryData<string> VectorFiles()
    {
        var data = new TheoryData<string>();
        foreach (var file in Directory.GetFiles(Vectors, "*.json").Select(Path.GetFileName).Order(StringComparer.Ordinal))
        {
            if (file != "changes-token.json")
            {
                data.Add(file!);
            }
        }
        return data;
    }

    [Fact]
    public void EveryVectorIsFound() => Assert.True(VectorFiles().Count >= 10);

    [Theory]
    [MemberData(nameof(VectorFiles))]
    public void Vector(string file)
    {
        var vector = JsonNode.Parse(File.ReadAllText(Path.Combine(Vectors, file)))!.AsObject();
        new Harness(vector).Run();
    }

    [Fact]
    public void Endpoint()
    {
        Assert.Equal("wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=2.0.0", new RealtimeClient("wss://h/realtime/v1/", "rtpk_1").Endpoint);
        Assert.Equal(
            "wss://h/realtime/v1/websocket?apikey=rtpk_1&vsn=1.0.0",
            new RealtimeClient("wss://h/realtime/v1/websocket", "rtpk_1", new RealtimeClientOptions { Vsn = "1.0.0" }).Endpoint);
        Assert.Throws<ArgumentException>(() => new RealtimeClient("wss://h", "k", new RealtimeClientOptions { Vsn = "3" }));
    }

    [Fact]
    public async Task CreateChangesTokenVectors()
    {
        var vector = JsonNode.Parse(File.ReadAllText(Path.Combine(Vectors, "changes-token.json")))!.AsObject();
        var binding = (string)vector["binding"]!;
        foreach (var c in vector["cases"]!.AsArray())
        {
            var response = c!["response"]!;
            var headers = new Dictionary<string, string> { ["content-type"] = "application/json" };
            foreach (var (k, v) in response["headers"]?.AsObject() ?? [])
            {
                headers[k] = (string)v!;
            }
            var proxy = new FakeProxy();
            proxy.On("POST", $"/v1/realtime/{binding}/changes/tokens", new FakeAnswer((int)response["status"]!, Encoding.UTF8.GetBytes(response["body"]!.ToJsonString()), headers));
            using var env = proxy.Env(FakeProxy.Bindings((binding, "realtime")));
            var input = c["input"]!;
            int? ttl = input["ttl"] is { } t ? (int)t : null;
            var call = env.Realtime(binding).CreateChangesTokenAsync(input["claims"]!.AsObject(), ttl);
            if (c["error"] is { } error)
            {
                var e = await Assert.ThrowsAnyAsync<OpngwException>(() => call);
                Assert.Equal((string)error["code"]!, e.Code);
                Assert.Equal((int)error["status"]!, e.Status);
            }
            else
            {
                var token = await call;
                var got = new JsonObject { ["token"] = token.Token, ["expires_at"] = token.ExpiresAt, ["public_key"] = token.PublicKey };
                Assert.True(JsonEquals(got, c["result"]), $"result {got.ToJsonString()}");
            }
            var request = c["request"]!;
            var sent = proxy.Last;
            Assert.Equal((string)request["method"]!, sent.Method);
            Assert.Equal((string)request["path"]!, sent.Path);
            Assert.True(JsonEquals(JsonNode.Parse(sent.Body), request["body"]), $"body {sent.Text()}");
        }
    }

    // --- JSON --------------------------------------------------------------------------------------

    internal static bool JsonEquals(JsonNode? a, JsonNode? b) => (a, b) switch
    {
        (null, null) => true,
        (JsonObject x, JsonObject y) => x.Count == y.Count && x.All(p => y.TryGetPropertyValue(p.Key, out var v) && JsonEquals(p.Value, v)),
        (JsonArray x, JsonArray y) => x.Count == y.Count && x.Zip(y).All(p => JsonEquals(p.First, p.Second)),
        (JsonValue x, JsonValue y) => ValueEquals(x, y),
        _ => false,
    };

    private static bool ValueEquals(JsonValue x, JsonValue y)
    {
        var (ex, ey) = (x.GetValueKind(), y.GetValueKind());
        if (ex == JsonValueKind.Number && ey == JsonValueKind.Number)
        {
            return decimal.Parse(x.ToJsonString(), NumberStyles.Float, CultureInfo.InvariantCulture)
                == decimal.Parse(y.ToJsonString(), NumberStyles.Float, CultureInfo.InvariantCulture);
        }
        return ex == ey && x.ToJsonString() == y.ToJsonString();
    }

    /// <summary>Every field <paramref name="expected"/> names is equal; <c>change</c> compares
    /// exactly.</summary>
    private static string? Mismatch(JsonNode? actual, JsonNode? expected, string path)
    {
        if (expected is not JsonObject e)
        {
            return JsonEquals(actual, expected) ? null : $"{path}: got {actual?.ToJsonString() ?? "null"}, want {expected?.ToJsonString() ?? "null"}";
        }
        if (actual is not JsonObject a)
        {
            return $"{path}: got {actual?.ToJsonString() ?? "null"}, want an object";
        }
        foreach (var (k, v) in e)
        {
            var got = a.TryGetPropertyValue(k, out var g) ? g : null;
            var problem = k == "change"
                ? JsonEquals(got, v) ? null : $"{path}.{k}: got {got?.ToJsonString() ?? "null"}, want {v?.ToJsonString() ?? "null"}"
                : Mismatch(got, v, path + "." + k);
            if (problem is not null)
            {
                return problem;
            }
        }
        return null;
    }

    private static JsonNode? Node(JsonElement value) => JsonNode.Parse(value.GetRawText());

    private static JsonObject? RowJson(IReadOnlyDictionary<string, JsonElement>? row)
    {
        if (row is null)
        {
            return null;
        }
        var o = new JsonObject();
        foreach (var (k, v) in row)
        {
            o[k] = Node(v);
        }
        return o;
    }

    /// <summary>The DatabaseChange as the vectors write it: the eleven fields, too_large only when set.</summary>
    internal static JsonObject ChangeJson(DatabaseChange c)
    {
        var o = new JsonObject
        {
            ["id"] = c.Id,
            ["cursor"] = c.Cursor,
            ["database"] = c.Database,
            ["engine"] = c.Engine == DatabaseEngine.Postgres ? "postgres" : "sqlite",
            ["type"] = c.Type.ToString().ToUpperInvariant(),
            ["schema"] = c.Schema,
            ["table"] = c.Table,
            ["commit_timestamp"] = c.CommitTimestamp,
            ["primary_key"] = RowJson(c.PrimaryKey),
            ["record"] = RowJson(c.Record),
            ["old_record"] = RowJson(c.OldRecord),
        };
        if (c.TooLarge)
        {
            o["too_large"] = true;
        }
        return o;
    }

    private static string StatusText(RealtimeChannelStatus status) => status switch
    {
        RealtimeChannelStatus.Subscribed => "SUBSCRIBED",
        RealtimeChannelStatus.ChannelError => "CHANNEL_ERROR",
        _ => "CLOSED",
    };

    // --- the fakes ---------------------------------------------------------------------------------

    private sealed class FakeSocket(Harness harness, string url) : IRealtimeSocket
    {
        public string Url { get; } = url;

        public TaskCompletionSource<IRealtimeSocket> Ready { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public Channel<(string? Text, int Code, string Reason)> In { get; } = Channel.CreateUnbounded<(string?, int, string)>();

        public bool Opened { get; set; }

        public int CloseCode { get; private set; } = 1006;

        public string CloseReason { get; private set; } = "";

        public Task SendAsync(string text, CancellationToken cancellationToken)
        {
            lock (harness.Lock)
            {
                harness.Sent.Add(text);
            }
            return Task.CompletedTask;
        }

        public async Task<string?> ReceiveAsync(CancellationToken cancellationToken)
        {
            var (text, code, reason) = await In.Reader.ReadAsync(cancellationToken);
            if (text is null)
            {
                (CloseCode, CloseReason) = (code, reason);
            }
            return text;
        }

        public Task CloseAsync(int code, string reason, CancellationToken cancellationToken)
        {
            lock (harness.Lock)
            {
                harness.Closes.Add(code);
            }
            return Task.CompletedTask;
        }
    }

    private sealed record PendingTimer(long DelayMs, Action Fire);

    private sealed class Harness
    {
        private readonly JsonObject _vector;
        private readonly string _name;
        private readonly string _vsn;
        private readonly Queue<string?> _tokens = new();

        public Harness(JsonObject vector)
        {
            _vector = vector;
            _name = (string)vector["name"]!;
            _vsn = (string)vector["client"]!["vsn"]!;
        }

        public object Lock { get; } = new();

        public List<string> Sent { get; } = [];

        public List<int> Closes { get; } = [];

        public List<FakeSocket> Connects { get; } = [];

        public List<JsonNode> Outputs { get; } = [];

        public Dictionary<string, PendingTimer> Timers { get; } = [];

        private void Output(JsonObject output)
        {
            lock (Lock)
            {
                Outputs.Add(output);
            }
        }

        private void Until(string what, Func<bool> ready)
        {
            var deadline = DateTime.UtcNow.AddSeconds(3);
            while (true)
            {
                lock (Lock)
                {
                    if (ready())
                    {
                        return;
                    }
                }
                if (DateTime.UtcNow > deadline)
                {
                    Assert.Fail($"timed out waiting for {what}");
                }
                Thread.Sleep(1);
            }
        }

        private static void Settle(RealtimeClient client)
        {
            for (var i = 0; i < 3; i++)
            {
                Thread.Sleep(5);
                client.Sync();
            }
        }

        private JsonObject Decode(string text)
        {
            var value = JsonNode.Parse(text);
            if (_vsn == "1.0.0")
            {
                Assert.True(value is JsonObject { Count: 5 }, $"vsn 1.0.0 frames are objects of five: {text}");
                return value!.AsObject();
            }
            Assert.True(value is JsonArray { Count: 5 }, $"vsn 2.0.0 frames are arrays of five: {text}");
            var a = value!.AsArray();
            return new JsonObject
            {
                ["join_ref"] = a[0]?.DeepClone(),
                ["ref"] = a[1]?.DeepClone(),
                ["topic"] = a[2]?.DeepClone(),
                ["event"] = a[3]?.DeepClone(),
                ["payload"] = a[4]?.DeepClone(),
            };
        }

        private string Encode(JsonObject frame) => _vsn == "1.0.0"
            ? frame.ToJsonString()
            : new JsonArray(frame["join_ref"]?.DeepClone(), frame["ref"]?.DeepClone(), frame["topic"]?.DeepClone(), frame["event"]?.DeepClone(), frame["payload"]?.DeepClone()).ToJsonString();

        public void Run()
        {
            var config = _vector["client"]!.AsObject();
            var nowMs = config["now_ms"] is { } now ? (long)now : 0;
            Func<CancellationToken, Task<string?>>? getAccessToken = null;
            if (config["token_source"] is JsonArray source)
            {
                foreach (var t in source)
                {
                    _tokens.Enqueue(t is null ? null : (string)t!);
                }
                getAccessToken = _ =>
                {
                    Output(new JsonObject { ["type"] = "token_request" });
                    lock (Lock)
                    {
                        return Task.FromResult(_tokens.Count > 0 ? _tokens.Dequeue() : null);
                    }
                };
            }
            var client = new RealtimeClient((string)config["url"]!, (string)config["api_key"]!, new RealtimeClientOptions
            {
                Vsn = _vsn,
                AccessToken = config["access_token"] is { } token ? (string)token! : null,
                GetAccessToken = getAccessToken,
                SocketFactory = (url, _) =>
                {
                    var socket = new FakeSocket(this, url);
                    lock (Lock)
                    {
                        Connects.Add(socket);
                    }
                    return socket.Ready.Task;
                },
                OnError = e => Output(new JsonObject { ["type"] = "error", ["kind"] = e.Kind, ["code"] = e.CloseCode, ["fatal"] = e.Fatal }),
            })
            {
                Schedule = (kind, delayMs, fire) =>
                {
                    var timer = new PendingTimer(delayMs, fire);
                    lock (Lock)
                    {
                        Timers[kind] = timer;
                    }
                    return () =>
                    {
                        lock (Lock)
                        {
                            if (Timers.TryGetValue(kind, out var current) && current == timer)
                            {
                                Timers.Remove(kind);
                            }
                        }
                    };
                },
                Now = () => nowMs,
            };

            var channels = new Dictionary<string, RealtimeChannel>();
            foreach (var c in _vector["channels"]!.AsArray())
            {
                var name = (string)c!["name"]!;
                var channel = client.Channel(name, new RealtimeChannelOptions { Database = (string?)c["database"], After = (string?)c["after"] });
                var index = 0;
                foreach (var b in c["bindings"]!.AsArray())
                {
                    var i = index++;
                    channel.OnPostgresChanges(
                        new PostgresChangesFilter { Event = (string)b!["event"]!, Schema = (string)b["schema"]!, Table = (string?)b["table"], Filter = (string?)b["filter"] },
                        change => Output(new JsonObject { ["type"] = "change", ["channel"] = name, ["binding"] = i, ["change"] = ChangeJson(change) }));
                }
                channel.OnSystem(n => Output(new JsonObject { ["type"] = "system", ["channel"] = name, ["payload"] = Node(n.Payload) }));
                channels[name] = channel;
            }

            FakeSocket? socket = null;
            void Idle(string where)
            {
                Settle(client);
                lock (Lock)
                {
                    Assert.True(
                        Sent.Count == 0 && Outputs.Count == 0 && Connects.Count == 0 && Closes.Count == 0,
                        $"{where}: not idle: sent [{string.Join(", ", Sent)}], outputs [{string.Join(", ", Outputs.Select(o => o.ToJsonString()))}], connects {Connects.Count}, closes [{string.Join(", ", Closes)}]");
                }
            }

            var steps = _vector["steps"]!.AsArray();
            for (var n = 0; n < steps.Count; n++)
            {
                var step = steps[n]!.AsObject();
                var op = (string)step["op"]!;
                var at = $"{_name} step {n} ({op})";
                string Str(string key) => (string)step[key]!;
                switch (op)
                {
                    case "subscribe":
                        {
                            var name = Str("channel");
                            channels[name].Subscribe((status, error) =>
                            {
                                var o = new JsonObject { ["type"] = "status", ["channel"] = name, ["status"] = StatusText(status) };
                                if (error is not null)
                                {
                                    o["error"] = new JsonObject { ["kind"] = error.Kind, ["message"] = error.Detail };
                                }
                                Output(o);
                            });
                            break;
                        }
                    case "unsubscribe":
                        channels[Str("channel")].Unsubscribe();
                        break;
                    case "set_auth":
                        client.SetAuth(Str("token"));
                        break;
                    case "disconnect":
                        client.Disconnect();
                        break;
                    case "expect_connect":
                        Until(at + ": a connect", () => Connects.Count > 0);
                        lock (Lock)
                        {
                            socket = Connects[0];
                            Connects.RemoveAt(0);
                        }
                        Assert.True(socket.Url == Str("url"), $"{at}: url {socket.Url}, want {Str("url")}");
                        break;
                    case "open":
                        socket!.Opened = true;
                        socket.Ready.SetResult(socket);
                        break;
                    case "close":
                        if (socket!.Opened)
                        {
                            socket.In.Writer.TryWrite((null, (int)step["code"]!, (string?)step["reason"] ?? ""));
                        }
                        else
                        {
                            socket.Ready.SetException(new IOException("connection refused"));
                        }
                        break;
                    case "expect_closed":
                        {
                            Until(at + ": a close", () => Closes.Count > 0);
                            int code;
                            lock (Lock)
                            {
                                code = Closes[0];
                                Closes.RemoveAt(0);
                            }
                            Assert.True(code == (int)step["code"]!, $"{at}: closed with {code}, want {step["code"]}");
                            break;
                        }
                    case "expect_send":
                        {
                            Until(at + ": a frame", () => Sent.Count > 0);
                            string text;
                            lock (Lock)
                            {
                                text = Sent[0];
                                Sent.RemoveAt(0);
                            }
                            Assert.True(JsonEquals(Decode(text), step["frame"]), $"{at}: sent {text}, want {step["frame"]!.ToJsonString()}");
                            break;
                        }
                    case "receive":
                        socket!.In.Writer.TryWrite((step["text"] is { } raw ? (string)raw! : Encode(step["frame"]!.AsObject()), 0, ""));
                        break;
                    case "expect":
                        {
                            Until(at + ": an output", () => Outputs.Count > 0);
                            JsonNode got;
                            lock (Lock)
                            {
                                got = Outputs[0];
                                Outputs.RemoveAt(0);
                            }
                            var problem = Mismatch(got, step["output"], at);
                            Assert.True(problem is null, problem);
                            break;
                        }
                    case "expect_cursor":
                        {
                            Settle(client);
                            var want = (string?)step["cursor"];
                            var got = channels[Str("channel")].Cursor;
                            Assert.True(got == want, $"{at}: cursor {got}, want {want}");
                            break;
                        }
                    case "expect_timer":
                        {
                            var kind = Str("timer");
                            Until(at + ": timer " + kind, () => Timers.ContainsKey(kind));
                            long delay;
                            lock (Lock)
                            {
                                delay = Timers[kind].DelayMs;
                            }
                            Assert.True(delay == (long)step["delay_ms"]!, $"{at}: delay {delay}, want {step["delay_ms"]}");
                            break;
                        }
                    case "expect_no_timer":
                        {
                            Settle(client);
                            bool pending;
                            lock (Lock)
                            {
                                pending = Timers.ContainsKey(Str("timer"));
                            }
                            Assert.False(pending, $"{at}: timer pending");
                            break;
                        }
                    case "fire":
                        {
                            var kind = Str("timer");
                            Until(at + ": timer " + kind, () => Timers.ContainsKey(kind));
                            PendingTimer timer;
                            lock (Lock)
                            {
                                timer = Timers[kind];
                                Timers.Remove(kind);
                            }
                            timer.Fire();
                            break;
                        }
                    case "expect_idle":
                        Idle(at);
                        break;
                    default:
                        Assert.Fail($"{at}: unknown op");
                        break;
                }
            }
            Idle(_name + ": end");
            client.Disconnect();
        }
    }
}

/// <summary>The default socket (<see cref="System.Net.WebSockets.ClientWebSocket"/>) against a
/// real WebSocket server.</summary>
public class RealtimeDefaultSocketTests
{
    [Fact]
    public async Task TalksToAWebSocketServer()
    {
        var probe = new System.Net.Sockets.TcpListener(System.Net.IPAddress.Loopback, 0);
        probe.Start();
        var port = ((System.Net.IPEndPoint)probe.LocalEndpoint).Port;
        probe.Stop();
        using var listener = new System.Net.HttpListener();
        listener.Prefixes.Add($"http://127.0.0.1:{port}/");
        listener.Start();
        var server = Task.Run(async () =>
        {
            var context = await listener.GetContextAsync();
            var ws = (await context.AcceptWebSocketAsync(null)).WebSocket;
            var buffer = new byte[64 * 1024];
            var received = await ws.ReceiveAsync(buffer, CancellationToken.None);
            var join = JsonNode.Parse(Encoding.UTF8.GetString(buffer, 0, received.Count))!.AsArray();
            async Task Send(string text) =>
                await ws.SendAsync(Encoding.UTF8.GetBytes(text), System.Net.WebSockets.WebSocketMessageType.Text, true, CancellationToken.None);
            var joinRef = (string)join[0]!;
            await Send($$$"""["{{{joinRef}}}","{{{joinRef}}}","realtime:todos","phx_reply",{"status":"ok","response":{"postgres_changes":[{"event":"*","schema":"public","table":"todos","id":7}]}}]""");
            // A large frame, so the client reads it in parts.
            var big = new string('x', 40_000);
            await Send($$$"""["{{{joinRef}}}",null,"realtime:todos","postgres_changes",{"ids":[7],"data":{"schema":"public","table":"todos","commit_timestamp":"2026-12-08T10:00:00Z","type":"INSERT","record":{"id":1,"title":"{{{big}}}"},"old_record":null,"cursor":"0/16B3748-0"}}]""");
            await ws.CloseOutputAsync((System.Net.WebSockets.WebSocketCloseStatus)4001, "kicked", CancellationToken.None);
            return (context.Request.Url!.Query, join);
        });

        var outputs = new System.Collections.Concurrent.BlockingCollection<string>();
        var client = new RealtimeClient($"ws://127.0.0.1:{port}/realtime/v1", "rtpk_test", new RealtimeClientOptions
        {
            AccessToken = "tok",
            OnError = e => outputs.Add($"error {e.Kind} {e.CloseCode} {e.Fatal}"),
        });
        client.Channel("todos", new RealtimeChannelOptions { Database = "app" })
            .OnPostgresChanges(new PostgresChangesFilter { Table = "todos" }, c => outputs.Add($"change {c.Id} {c.Engine} {c.Record!["title"].GetString()!.Length}"))
            .Subscribe((status, error) => outputs.Add($"status {status} {error?.Kind}"));
        string Next() => outputs.TryTake(out var item, TimeSpan.FromSeconds(10)) ? item : "timeout";
        Assert.Equal("status Subscribed ", Next());
        Assert.Equal("change app:0/16B3748-0 Postgres 40000", Next());
        Assert.Equal("error kicked 4001 True", Next());
        Assert.Equal("status Closed kicked", Next());
        var (query, join) = await server;
        Assert.Equal("?apikey=rtpk_test&vsn=2.0.0", query);
        Assert.Equal("""{"config":{"postgres_changes":[{"event":"*","schema":"public","table":"todos"}],"opngw":{"database":"app"}},"access_token":"tok"}""", join[4]!.ToJsonString());
        client.Disconnect();
    }
}
