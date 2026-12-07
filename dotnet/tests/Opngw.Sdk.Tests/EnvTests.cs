using System.Net;
using System.Net.Sockets;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class EnvTests
{
    [Fact]
    public void ParseBindings_reads_every_kind_and_its_fields()
    {
        var parsed = BindingConfig.ParseBindings("""
            {"db": {"kind": "postgres", "host": "db", "port": 5432, "database": "shop", "user": "shop_app"},
             "local": {"kind": "sqlite", "queryUrl": "http://n/q", "token": "t"},
             "rooms": {"kind": "durable_object", "class_name": "ChatRoom", "component": "chat", "runtime": "isolate", "unique_key": "k1"},
             "vectors": {"kind": "vectorize", "dimensions": 3, "metric": "cosine"},
             "checkout": {"kind": "workflow", "workflow": "checkout"},
             "pg": {"kind": "postgres", "connectionString": "postgres://u:p@h/d"},
             "pay": {"kind": "service", "target": "http://localhost:8081", "url": ""},
             "mem": {"kind": "kv", "memory": true},
             "file": {"kind": "sqlite", "file": ":memory:"},
             "future": {"kind": "teleporter", "port": "x"}}
            """);
        Assert.Equal(5432, parsed["db"].Port);
        Assert.Equal("db", parsed["db"].Host);
        Assert.Equal("shop", parsed["db"].Database);
        Assert.Equal("shop_app", parsed["db"].User);
        Assert.Null(parsed["db"].Password);
        Assert.Equal("http://n/q", parsed["local"].QueryUrl);
        Assert.Equal("t", parsed["local"].Token);
        Assert.Equal("ChatRoom", parsed["rooms"].ClassName);
        Assert.Equal("chat", parsed["rooms"].Component);
        Assert.Equal("isolate", parsed["rooms"].Runtime);
        Assert.Equal("k1", parsed["rooms"].UniqueKey);
        Assert.Equal(3, parsed["vectors"].Dimensions);
        Assert.Equal("cosine", parsed["vectors"].Metric);
        Assert.Equal("checkout", parsed["checkout"].Workflow);
        Assert.Equal("postgres://u:p@h/d", parsed["pg"].ConnectionString);
        Assert.Equal("http://localhost:8081", parsed["pay"].Target);
        Assert.Null(parsed["pay"].Url); // empty strings count as missing
        Assert.True(parsed["mem"].Memory);
        Assert.Equal(":memory:", parsed["file"].File);
        Assert.Equal("teleporter", parsed["future"].Kind);
        Assert.Null(parsed["future"].Port);
        // Secrets stay out of ToString.
        Assert.DoesNotContain("postgres://", parsed["pg"].ToString(), StringComparison.Ordinal);
        Assert.DoesNotContain("Token", parsed["local"].ToString(), StringComparison.Ordinal);
        Assert.Contains("QueryUrl = http://n/q", parsed["local"].ToString(), StringComparison.Ordinal);

        Assert.Equal("invalid", Assert.Throws<ConfigurationException>(() => BindingConfig.ParseBindings("[]")).Code);
        Assert.Throws<ConfigurationException>(() => BindingConfig.ParseBindings("not json"));
        var noKind = Assert.Throws<ConfigurationException>(() => BindingConfig.ParseBindings("""{"x": {"nokind": 1}}"""));
        Assert.Equal("x", noKind.Binding);
    }

    [Fact]
    public void BindingKind_lists_every_kind()
    {
        Assert.Equal(
            ["sqlite", "bucket", "postgres", "service", "kv", "queue", "workflow", "durable_object", "email", "vectorize", "images", "browser", "stream", "media", "realtime", "analytics_engine"],
            BindingKind.All);
    }

    [Fact]
    public void Accessors_check_name_and_kind()
    {
        using var env = Env.Create(new EnvOptions
        {
            Variables = new Dictionary<string, string>
            {
                ["OPNGW_BINDINGS_URL"] = "http://opngw-bindings",
                ["OPNGW_BINDINGS"] = """
                    {"cache": {"kind": "sqlite"}, "rooms": {"kind": "durable_object", "component": "chat"},
                     "local": {"kind": "sqlite", "file": ":memory:"}}
                    """,
            },
            Bindings = FakeProxy.Bindings(("files", "bucket")),
        });
        Assert.Equal("http://opngw-bindings", env.Url);
        Assert.Equal(["cache", "files", "local", "rooms"], env.Names());
        Assert.Equal("bucket", env.Kind("files"));
        Assert.Null(env.Kind("nope"));
        Assert.Equal("chat", env.Config("rooms")!.Component);
        Assert.Null(env.Config("nope"));
        Assert.Same(env.Sqlite("cache"), env.Sqlite("cache"));
        var missing = Assert.Throws<BindingNotFoundException>(() => env.Sqlite("nope"));
        Assert.Contains("cache, files, local, rooms", missing.Message, StringComparison.Ordinal);
        Assert.Equal("binding_not_found", missing.Code);
        Assert.Equal("nope", missing.Binding);
        var wrong = Assert.Throws<WrongKindException>(() => env.Sqlite("files"));
        Assert.Contains("it is a bucket binding, not sqlite", wrong.Message, StringComparison.Ordinal);
        // A local file needs the dev runtime (Opngw.Sdk.Dev), which is not loaded here.
        Assert.Equal("unsupported", Assert.Throws<ConfigurationException>(() => env.Sqlite("local")).Code);

        using var none = Env.Create(new EnvOptions());
        var empty = Assert.Throws<BindingNotFoundException>(() => none.Sqlite("x"));
        Assert.Contains("OPNGW_BINDINGS is not set", empty.Message, StringComparison.Ordinal);
        Assert.IsAssignableFrom<NotFoundException>(empty);
    }

    [Fact]
    public void FromEnvironment_reads_the_variables_and_the_options_override_them()
    {
        using var env = Env.FromEnvironment(new EnvOptions
        {
            Variables = new Dictionary<string, string>
            {
                ["OPNGW_BINDINGS_URL"] = "http://a",
                ["OPNGW_BINDINGS"] = """{"cache": {"kind": "sqlite"}, "files": {"kind": "bucket"}}""",
            },
            Url = "http://b",
            Bindings = FakeProxy.Bindings(("files", "sqlite")),
        });
        Assert.Equal("http://b", env.Url);
        Assert.Equal("sqlite", env.Kind("files"));
        Assert.Throws<ConfigurationException>(() => Env.Create(new EnvOptions
        {
            Variables = new Dictionary<string, string> { ["OPNGW_BINDINGS"] = "{\"x\": 1}" },
        }));
    }

    [Fact]
    public async Task A_missing_url_is_a_configuration_error()
    {
        using var env = Env.Create(new EnvOptions
        {
            Variables = new Dictionary<string, string> { ["OPNGW_BINDINGS"] = """{"cache": {"kind": "sqlite"}}""" },
        });
        var error = await Assert.ThrowsAsync<ConfigurationException>(() => env.Sqlite("cache").Prepare("select 1").AllAsync());
        Assert.Equal("not_configured", error.Code);
        Assert.Equal("cache", error.Binding);
        await Assert.ThrowsAsync<ConfigurationException>(() => env.DiscoverAsync());
    }

    [Fact]
    public async Task Discover_adds_what_is_not_configured()
    {
        using var proxy = new FakeProxy();
        proxy.On("GET", "/v1/bindings", FakeAnswer.JsonText("""
            {"version": 1, "bindings": {"cache": {"kind": "bucket"}, "q": {"kind": "queue"},
             "db": {"kind": "postgres", "host": "db", "port": 5432, "database": "shop", "user": "shop_app"}}}
            """));
        using var env = proxy.Env(FakeProxy.Bindings(("cache", "sqlite")));
        await env.DiscoverAsync();
        Assert.Equal(["cache", "db", "q"], env.Names());
        Assert.Equal("sqlite", env.Kind("cache"));
        Assert.Equal("shop_app", env.Config("db")!.User);
        Assert.Equal("GET", proxy.Last.Method);

        using var failing = new FakeProxy();
        failing.On("GET", "/v1/bindings", FakeAnswer.Error(502, "unavailable"));
        using var down = failing.Env();
        await Assert.ThrowsAsync<UnavailableException>(() => down.DiscoverAsync());
    }

    public static TheoryData<int, string?, string?, string, string, Type, string> ErrorCases => new()
    {
        // status, x-opngw-error, JSON body, call flags, method, exception, code
        { 404, null, """{"error": {"code": "binding_not_found"}}""", "", "GET", typeof(BindingNotFoundException), "binding_not_found" },
        { 404, "object_not_found", null, "", "GET", typeof(ObjectNotFoundException), "object_not_found" },
        { 404, null, null, "object", "GET", typeof(ObjectNotFoundException), "object_not_found" },
        { 404, null, null, "key", "GET", typeof(OpngwKeyNotFoundException), "key_not_found" },
        { 404, null, null, "", "GET", typeof(BindingNotFoundException), "binding_not_found" },
        { 404, null, """{"error": {"code": "not_found", "message": "no object"}}""", "object", "GET", typeof(ObjectNotFoundException), "not_found" },
        { 404, null, """{"error": {"code": "not_found", "message": "no binding x"}}""", "object", "GET", typeof(BindingNotFoundException), "not_found" },
        { 404, null, """{"error": {"code": "not_found", "message": "no object"}}""", "", "GET", typeof(BindingNotFoundException), "not_found" },
        { 404, null, """{"error": {"code": "unknown_call"}}""", "", "GET", typeof(UnknownCallException), "unknown_call" },
        { 409, null, null, "", "GET", typeof(WrongKindException), "wrong_kind" },
        { 400, null, null, "sqlite", "GET", typeof(OpngwSqliteException), "sql" },
        { 400, null, null, "", "GET", typeof(InvalidRequestException), "invalid" },
        { 409, null, """{"error": {"code": "busy"}}""", "sqlite", "GET", typeof(OpngwSqliteException), "busy" },
        { 507, null, """{"error": {"code": "full"}}""", "sqlite", "GET", typeof(OpngwSqliteException), "full" },
        { 409, null, """{"error": {"code": "busy"}}""", "", "GET", typeof(BusyException), "busy" },
        { 507, null, null, "", "GET", typeof(FullException), "full" },
        { 412, null, null, "", "GET", typeof(PreconditionFailedException), "precondition_failed" },
        { 304, null, null, "", "GET", typeof(NotModifiedException), "not_modified" },
        { 413, null, null, "", "GET", typeof(TooLargeException), "too_large" },
        { 502, null, null, "", "GET", typeof(UnavailableException), "unavailable" },
        { 503, null, """{"error": {"code": "overloaded"}}""", "sqlite", "GET", typeof(UnavailableException), "overloaded" },
        { 504, null, null, "", "GET", typeof(OpngwTimeoutException), "timeout" },
        { 408, null, null, "", "GET", typeof(OpngwTimeoutException), "timeout" },
        { 400, null, """{"error": {"code": "unsupported_value"}}""", "", "GET", typeof(UnsupportedException), "unsupported_value" },
        { 404, null, """{"error": {"code": "instance_not_found"}}""", "", "GET", typeof(InstanceNotFoundException), "instance_not_found" },
        { 404, null, """{"error": {"code": "workflow_not_found"}}""", "", "GET", typeof(WorkflowNotFoundException), "workflow_not_found" },
        { 404, null, """{"error": {"code": "message_not_found"}}""", "", "GET", typeof(MessageNotFoundException), "message_not_found" },
        { 409, null, """{"error": {"code": "instance_exists"}}""", "", "GET", typeof(InstanceExistsException), "instance_exists" },
        { 409, null, """{"error": {"code": "instance_finished"}}""", "", "GET", typeof(InstanceFinishedException), "instance_finished" },
        { 409, null, """{"error": {"code": "idempotency_conflict"}}""", "", "GET", typeof(OpngwException), "idempotency_conflict" },
        { 403, null, """{"error": {"code": "from_not_allowed"}}""", "", "GET", typeof(RejectedException), "from_not_allowed" },
        { 422, "recipient_suppressed", null, "", "GET", typeof(RejectedException), "recipient_suppressed" },
        { 429, null, null, "", "GET", typeof(RateLimitedException), "rate_limited" },
        { 429, null, """{"error": {"code": "queue_full"}}""", "", "GET", typeof(RateLimitedException), "queue_full" },
        { 429, null, """{"error": {"code": "too_many_sessions"}}""", "", "GET", typeof(RateLimitedException), "too_many_sessions" },
        { 400, null, """{"error": {"code": "E_VALIDATION_ERROR"}}""", "", "GET", typeof(EmailSendException), "E_VALIDATION_ERROR" },
        { 404, "binding_not_found", null, "object", "HEAD", typeof(BindingNotFoundException), "binding_not_found" },
        { 404, null, null, "object", "HEAD", typeof(ObjectNotFoundException), "object_not_found" },
        { 418, null, "not json", "", "GET", typeof(OpngwException), "http_418" },
    };

    [Theory]
    [MemberData(nameof(ErrorCases))]
    public async Task Responses_map_to_their_errors(int status, string? header, string? body, string flags, string method, Type type, string code)
    {
        using var proxy = new FakeProxy();
        var headers = new Dictionary<string, string>();
        if (header is not null)
        {
            headers["x-opngw-error"] = header;
        }
        proxy.On(method, "/x", new FakeAnswer(status, body, headers));
        using var transport = new Transport(proxy, null);
        var call = new RpcCall(new HttpMethod(method), FakeProxy.Url + "/x", "b")
        {
            Sqlite = flags == "sqlite",
            Object = flags == "object",
            Key = flags == "key",
        };
        var response = await transport.SendAsync(call, default);
        var error = await Transport.ErrorAsync(response, call, default);
        Assert.IsType(type, error);
        Assert.Equal(status, error.Status);
        Assert.Equal("b", error.Binding);
        Assert.Equal(code, error.Code);
        Assert.Contains($"({code})", error.Message, StringComparison.Ordinal);
    }

    [Fact]
    public async Task Errors_carry_size_allow_and_retry_after()
    {
        using var proxy = new FakeProxy();
        proxy.On("GET", "/range", new FakeAnswer(416, "", new Dictionary<string, string> { ["content-range"] = "bytes */11" }));
        proxy.On("GET", "/method", new FakeAnswer(405, "", new Dictionary<string, string> { ["allow"] = "GET, HEAD" }));
        proxy.On("GET", "/limited", new FakeAnswer(429, "", new Dictionary<string, string> { ["retry-after"] = "2.5" }));
        proxy.On("GET", "/mail", new FakeAnswer(429, """{"error": {"code": "E_RATE_LIMIT_EXCEEDED", "message": "slow down"}}""",
            new Dictionary<string, string> { ["retry-after"] = "7" }));
        using var transport = new Transport(proxy, null);

        async Task<OpngwException> Error(string path, string? binding = null)
        {
            var call = new RpcCall(HttpMethod.Get, FakeProxy.Url + path, binding);
            return await Transport.ErrorAsync(await transport.SendAsync(call, default), call, default);
        }

        var range = Assert.IsType<RangeNotSatisfiableException>(await Error("/range", "files"));
        Assert.Equal(11, range.Size);
        Assert.Equal("opngw: binding files: Range Not Satisfiable (range_not_satisfiable)", range.Message);
        var method = Assert.IsType<MethodNotAllowedException>(await Error("/method"));
        Assert.Equal("GET, HEAD", method.Allow);
        Assert.Equal("opngw: Method Not Allowed (method_not_allowed)", method.Message);
        Assert.Equal(TimeSpan.FromSeconds(2.5), Assert.IsType<RateLimitedException>(await Error("/limited")).RetryAfter);
        var mail = Assert.IsType<EmailSendException>(await Error("/mail"));
        Assert.Equal(TimeSpan.FromSeconds(7), mail.RetryAfter);
        Assert.Equal("slow down", mail.Detail);
        Assert.Null(Assert.IsType<RateLimitedException>(ErrorMap.Create("rate_limited", "x", 429, null)).RetryAfter);
        Assert.Equal("E_HEADER_NOT_ALLOWED", Assert.IsType<EmailSendException>(ErrorMap.Create("E_HEADER_NOT_ALLOWED", "x", 400, null)).Code);
        Assert.IsType<OpngwException>(ErrorMap.Create("E_lower", "x", 400, null));
        var remote = new ObjectException("TypeError", "boom");
        Assert.Equal("TypeError: boom", remote.Message);
        Assert.Equal("TypeError", remote.Name);
    }

    [Fact]
    public async Task Network_failures_are_unavailable_or_timeouts()
    {
        int port;
        using (var probe = new TcpListener(IPAddress.Loopback, 0))
        {
            probe.Start();
            port = ((IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
        }
        using (var transport = new Transport(null, null))
        {
            var error = await Assert.ThrowsAsync<UnavailableException>(() => transport.SendAsync(new RpcCall(HttpMethod.Get, $"http://127.0.0.1:{port}/", "b"), default));
            Assert.Equal("unavailable", error.Code);
            Assert.Equal("b", error.Binding);
            Assert.NotNull(error.InnerException);
            await Assert.ThrowsAsync<UnavailableException>(() => transport.SendAsync(new RpcCall(HttpMethod.Get, "ftp://x/"), default));
        }
        // A server that accepts and never answers.
        using var silent = new TcpListener(IPAddress.Loopback, 0);
        silent.Start();
        var url = $"http://127.0.0.1:{((IPEndPoint)silent.LocalEndpoint).Port}/";
        using (var transport = new Transport(null, TimeSpan.FromMilliseconds(200)))
        {
            var error = await Assert.ThrowsAsync<OpngwTimeoutException>(() => transport.SendAsync(new RpcCall(HttpMethod.Get, url), default));
            Assert.Equal("timeout", error.Code);
        }
        // The caller's cancellation stays a cancellation.
        using (var transport = new Transport(null, null))
        {
            using var cancel = new CancellationTokenSource(TimeSpan.FromMilliseconds(200));
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => transport.SendAsync(new RpcCall(HttpMethod.Get, url), cancel.Token));
        }
    }

    [Fact]
    public async Task An_answer_that_is_not_json_is_unavailable()
    {
        using var proxy = new FakeProxy();
        proxy.On("GET", "/v1/bindings", new FakeAnswer(200, "<html>"));
        using var env = proxy.Env();
        var error = await Assert.ThrowsAsync<UnavailableException>(() => env.DiscoverAsync());
        Assert.Contains("not the expected JSON", error.Message, StringComparison.Ordinal);
        Assert.Equal(200, error.Status);
        Assert.IsAssignableFrom<JsonException>(error.InnerException);
    }
}
