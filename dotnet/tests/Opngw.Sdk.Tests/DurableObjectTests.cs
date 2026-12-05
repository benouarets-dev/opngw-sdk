using System.Numerics;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

/// <summary>Durable Objects (opngw ADR-0121): ids, values and the client.</summary>
public class DurableObjectTests
{
    private const string UniqueKey = "app1-production-C";
    private const string Lobby = "4dd2a4f679bb2f3737da497b001bd923f5daf66bd8e387fcb2f1fcd4344644db";

    private static readonly Dictionary<string, BindingConfig> Bindings = new()
    {
        ["counters"] = new() { Kind = "durable_object", ClassName = "Counter", Component = "api", Runtime = "container", UniqueKey = UniqueKey },
        ["old"] = new() { Kind = "durable_object", ClassName = "Old", Component = "api" },
        ["cache"] = new() { Kind = "sqlite" },
    };

    [Fact]
    public void Ids_match_workerd()
    {
        using var env = Env.Create(new EnvOptions
        {
            Variables = new Dictionary<string, string>
            {
                ["OPNGW_BINDINGS_URL"] = "http://opngw-bindings",
                ["OPNGW_BINDINGS"] = $$$"""{"counters": {"kind": "durable_object", "class_name": "Counter", "component": "api", "runtime": "container", "unique_key": "{{{UniqueKey}}}"}}""",
            },
        });
        var ns = env.DurableObject("counters");
        Assert.Same(ns, env.DurableObject("counters"));
        Assert.Equal(("counters", "Counter", "api", "container", UniqueKey), (ns.Name, ns.ClassName, ns.Component, ns.Runtime, ns.UniqueKey));
        var lobby = ns.IdFromName("lobby");
        Assert.Equal(Lobby, lobby.ToString());
        Assert.Equal("lobby", lobby.Name);
        Assert.Equal("aed86df77dd95849edc8b86303119dcb3f9114ab4c2114945a7ad55c25e1184f", ns.IdFromName("").ToString());
        var back = ns.IdFromString(Lobby.ToUpperInvariant());
        Assert.Equal(lobby, back);
        Assert.Null(back.Name);
        Assert.Equal(Lobby, back.ToString());
        var unique = ns.NewUniqueId();
        Assert.Equal(64, unique.ToString().Length);
        Assert.Equal(unique, ns.IdFromString(unique.ToString()));
        Assert.NotEqual(unique, ns.NewUniqueId());
        var text = unique.ToString();
        var broken = (text.StartsWith("00", StringComparison.Ordinal) ? "11" : "00") + text[2..];
        foreach (var bad in new[] { broken, "xyz", text[2..], new string('g', 64) })
        {
            Assert.Throws<InvalidRequestException>(() => ns.IdFromString(bad));
        }
        Assert.Equal(Endpoint(lobby), ns.Endpoint(lobby));
    }

    private static string Endpoint(DurableObjectId id) => $"http://opngw-bindings/v1/objects/counters/{id}";

    [Fact]
    public void Accessor_errors()
    {
        using var env = new FakeProxy().Env(Bindings);
        Assert.Throws<ConfigurationException>(() => env.DurableObject("old"));
        Assert.Throws<WrongKindException>(() => env.DurableObject("cache"));
        Assert.Throws<BindingNotFoundException>(() => env.DurableObject("nope"));
    }

    private static readonly JsonDocument Nested = JsonDocument.Parse("""{"$opngw":1}""");

    private static string Wire(object? value) => Encoding.UTF8.GetString(RpcValue.Encode(value));

    private static object? Back(string wire)
    {
        using var doc = JsonDocument.Parse(wire);
        return RpcValue.Decode(doc.RootElement);
    }

    [Fact]
    public void Values_round_trip()
    {
        var when = DateTimeOffset.FromUnixTimeMilliseconds(1800000000123);
        Assert.Equal("null", Wire(null));
        Assert.Equal("true", Wire(true));
        Assert.Equal("42", Wire(42));
        Assert.Equal("""{"$opngw":"bigint","v":"1152921504606846976"}""", Wire(1L << 60));
        Assert.Equal("""{"$opngw":"bigint","v":"18446744073709551615"}""", Wire(ulong.MaxValue));
        Assert.Equal("9007199254740991", Wire(new BigInteger(9007199254740991)));
        Assert.Equal("\"hé\"", Wire("hé"));
        Assert.Equal("1.5", Wire(1.5));
        Assert.Equal("""{"$opngw":"bytes","v":"AQL/"}""", Wire(new byte[] { 1, 2, 255 }));
        Assert.Equal("""{"$opngw":"date","v":1800000000123}""", Wire(when));
        Assert.Equal("""{"$opngw":"undefined"}""", Wire(Undefined.Value));
        Assert.Equal("""{"$opngw":"map","v":[[1,"a"]]}""", Wire(new Dictionary<int, string> { [1] = "a" }));
        Assert.Equal("""{"$opngw":"map","v":[[[1],{"$opngw":"undefined"}]]}""", Wire(new RpcMap([new(new[] { 1 }, Undefined.Value)])));
        Assert.Equal("""{"$opngw":"set","v":["a"]}""", Wire(new HashSet<string> { "a" }));
        Assert.Equal("""{"$opngw":"set","v":[1]}""", Wire(new RpcSet([1])));
        Assert.Equal("""{"$opngw":"object","v":{"$opngw":"x","a":[1]}}""", Wire(new Dictionary<string, object> { ["$opngw"] = "x", ["a"] = new[] { 1 } }));
        Assert.Equal("""{"name":"n","nested":{"$opngw":"object","v":{"$opngw":1}},"big":{"$opngw":"bigint","v":"9007199254740993"}}""",
            Wire(new { name = "n", nested = Nested.RootElement, big = 9007199254740993 }));
        Assert.Equal("""{"$opngw":"error","name":"InvalidOperationException","message":"no"}""", Wire(new InvalidOperationException("no")));
        Assert.Equal("""{"$opngw":"error","name":"RangeError","message":"far"}""", Wire(new ObjectException("RangeError", "far")));

        Assert.Equal(BigInteger.Pow(2, 60), Back("""{"$opngw":"bigint","v":"1152921504606846976"}"""));
        Assert.Equal(new byte[] { 1, 2, 255 }, Back("""{"$opngw":"bytes","v":"AQL/"}"""));
        Assert.Equal(when, Back("""{"$opngw":"date","v":1800000000123}"""));
        Assert.Same(Undefined.Value, Back("""{"$opngw":"undefined"}"""));
        Assert.Equal(42L, Back("42"));
        Assert.Equal(1.5, Back("1.5"));
        var map = Assert.IsType<RpcMap>(Back("""{"$opngw":"map","v":[[1,"a"]]}"""));
        Assert.Equal((1L, "a"), ((long)map.Entries[0].Key!, (string)map.Entries[0].Value!));
        var set = Assert.IsType<RpcSet>(Back("""{"$opngw":"set","v":["a"]}"""));
        Assert.Equal(["a"], set.Items);
        var wrapped = Assert.IsType<Dictionary<string, object?>>(Back("""{"$opngw":"object","v":{"$opngw":"x","a":[1]}}"""));
        Assert.Equal("x", wrapped["$opngw"]);
        Assert.Equal([1L], Assert.IsType<List<object?>>(wrapped["a"]));
        var error = Assert.IsType<ObjectException>(Back("""{"$opngw":"error","name":"ValueError","message":"no"}"""));
        Assert.Equal(("ValueError", "no"), (error.Name, error.Detail));
        foreach (var broken in new[] { """{"$opngw":"what"}""", """{"$opngw":"bigint","v":1}""", """{"$opngw":"map","v":[[1]]}""", """{"$opngw":3}""" })
        {
            Assert.Throws<UnsupportedException>(() => Back(broken));
        }

        foreach (var bad in new object[] { new Action(() => { }), double.NaN, float.PositiveInfinity })
        {
            var refused = Assert.Throws<UnsupportedException>(() => RpcValue.Encode(bad));
            Assert.Equal("unsupported_value", refused.Code);
        }
        object nested = 1;
        for (var i = 0; i < 300; i++)
        {
            nested = new[] { nested };
        }
        Assert.Throws<UnsupportedException>(() => RpcValue.Encode(nested));

        using var tagged = JsonDocument.Parse("""{"id":{"$opngw":"bigint","v":"9007199254740993"},"raw":{"$opngw":"bytes","v":"AQL/"},"at":{"$opngw":"date","v":1800000000123},"tags":{"$opngw":"set","v":["a"]},"meta":{"$opngw":"map","v":[["k","v"]]},"gone":{"$opngw":"undefined"}}""");
        var typed = RpcValue.Decode<Typed>(tagged.RootElement, new JsonSerializerOptions(JsonSerializerDefaults.Web))!;
        Assert.Equal(9007199254740993, typed.Id);
        Assert.Equal(new byte[] { 1, 2, 255 }, typed.Raw);
        Assert.Equal(when, typed.At);
        Assert.Equal(["a"], typed.Tags);
        Assert.Equal("v", typed.Meta!["k"]);
        Assert.Null(typed.Gone);
        Assert.Throws<InvalidRequestException>(() => RpcValue.Decode<int>(tagged.RootElement));
    }

    private sealed record Typed(long Id, byte[] Raw, DateTimeOffset At, string[] Tags, Dictionary<string, string>? Meta, string? Gone);

    [Fact]
    public async Task Client_calls()
    {
        var proxy = new FakeProxy();
        proxy.On("*", "/v1/objects/counters/", r => r.Path.Contains("/fetch/", StringComparison.Ordinal)
            ? new FakeAnswer(418, "object says hi", new Dictionary<string, string> { ["x-opngw-error"] = "teapot" })
            : FakeAnswer.JsonText("""{"result":{"$opngw":"bigint","v":"9007199254740993"}}"""));
        proxy.On("POST", $"/v1/objects/counters/{Lobby}/rpc/fail", FakeAnswer.JsonText("""{"exception":{"name":"RangeError","message":"too far"}}"""));
        proxy.On("POST", $"/v1/objects/counters/{Lobby}/rpc/nothing", FakeAnswer.JsonText("{}"));
        proxy.On("POST", $"/v1/objects/counters/{Lobby}/rpc/busy", FakeAnswer.Error(503, "overloaded"));
        using var env = proxy.Env(Bindings);
        var ns = env.DurableObject("counters");
        var stub = ns.GetByName("lö bby/1!");
        Assert.Equal("lö bby/1!", stub.Name);
        ObjectChain.Current = "uk/abc";
        try
        {
            Assert.Equal(9007199254740993L, await stub.CallAsync<long>("increment", [1, new byte[] { (byte)'x' }]));
        }
        finally
        {
            ObjectChain.Current = null;
        }
        var call = proxy.Last;
        Assert.Equal($"/v1/objects/counters/{stub.Id}/rpc/increment", call.Path);
        Assert.Equal("""{"args":[1,{"$opngw":"bytes","v":"eA=="}]}""", call.Text());
        Assert.Equal("application/json", call.Header("content-type"));
        Assert.Equal("l%C3%B6%20bby%2F1%21", call.Header("x-opngw-object-name"));
        Assert.Equal("uk/abc", call.Header("x-opngw-object-chain"));
        Assert.Equal(BigInteger.Parse("9007199254740993", System.Globalization.CultureInfo.InvariantCulture), (await stub.CallAsync("increment")).Value());
        Assert.Equal("""{"args":[]}""", proxy.Last.Text());

        var lobby = ns.GetByName("lobby");
        var raised = await Assert.ThrowsAsync<ObjectException>(() => lobby.CallAsync("fail"));
        Assert.Equal(("RangeError", "too far"), (raised.Name, raised.Detail));
        Assert.Null(proxy.Last.Header("x-opngw-object-chain"));
        Assert.True((await lobby.CallAsync("nothing")).IsUndefined);
        var busy = await Assert.ThrowsAsync<UnavailableException>(() => lobby.CallAsync("busy"));
        Assert.Equal(("overloaded", 503, "counters"), (busy.Code, busy.Status, busy.Binding));
        var before = proxy.Requests.Count;
        var unsupported = await Assert.ThrowsAsync<UnsupportedException>(() => lobby.CallAsync("x", [new Action(() => { })]));
        Assert.Equal("counters", unsupported.Binding);
        Assert.Equal(before, proxy.Requests.Count);

        var unique = ns.Get(ns.NewUniqueId());
        Assert.Null(unique.Name);
        using (var request = new HttpRequestMessage(HttpMethod.Put, "http://counters/a%2Fb/c?x=1") { Content = new StringContent("body") })
        {
            request.Headers.TryAddWithoutValidation("authorization", "Bearer user");
            using var res = await unique.SendAsync(request);
            Assert.Equal(418, (int)res.StatusCode);
            Assert.Equal("object says hi", await res.Content.ReadAsStringAsync());
            Assert.Same(request, res.RequestMessage);
        }
        var f = proxy.Last;
        Assert.Equal("PUT", f.Method);
        Assert.Equal($"/v1/objects/counters/{unique.Id}/fetch/a%2Fb/c?x=1", f.Target);
        Assert.Equal("body", f.Text());
        Assert.Equal("Bearer user", f.Header("authorization"));
        Assert.Equal("http://counters/a%2Fb/c?x=1", f.Header("x-opngw-object-url"));
        Assert.Null(f.Header("x-opngw-object-name"));

        using (var res = await lobby.FetchAsync("/state"))
        {
            Assert.Equal(418, (int)res.StatusCode);
        }
        Assert.Equal($"/v1/objects/counters/{Lobby}/fetch/state", proxy.Last.Path);
        Assert.Equal("http://counters/state", proxy.Last.Header("x-opngw-object-url"));
        Assert.Equal("lobby", proxy.Last.Header("x-opngw-object-name"));

        using var client = new HttpClient(lobby.CreateHandler());
        using (var res = await client.GetAsync(new Uri("http://counters/via-client")))
        {
            Assert.Equal(418, (int)res.StatusCode);
        }
        Assert.Equal($"/v1/objects/counters/{Lobby}/fetch/via-client", proxy.Last.Path);

        proxy.On("GET", $"/v1/objects/counters/{Lobby}/fetch/down", FakeAnswer.Error(503, "unavailable"));
        await Assert.ThrowsAsync<UnavailableException>(() => lobby.FetchAsync("/down"));
    }
}
