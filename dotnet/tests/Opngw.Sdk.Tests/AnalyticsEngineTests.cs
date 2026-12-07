using System.Text;

namespace Opngw.Sdk.Tests;

/// <summary>Analytics Engine (kind analytics_engine, opngw ADR-0140): checks, batching, flush.</summary>
public class AnalyticsEngineTests
{
    private static (FakeProxy Proxy, Env Env) Fake(FakeAnswer? answer = null)
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/analytics_engine/", answer ?? new FakeAnswer(204));
        return (proxy, proxy.Env(FakeProxy.Bindings(("events", "analytics_engine"), ("cache", "sqlite"))));
    }

    [Fact]
    public void ChecksPointsWithCloudflaresMessages()
    {
        var (_, env) = Fake();
        using (env)
        {
            var ds = env.AnalyticsEngine("events");
            void Fails(DataPoint p, string message) =>
                Assert.Equal(message, Assert.Throws<InvalidRequestException>(() => ds.WriteDataPoint(p)).Detail);
            Fails(new DataPoint { Blobs = Enumerable.Repeat<object?>("x", 21).ToList() }, "writeDataPoint(): Maximum of 20 blobs supported.");
            Fails(new DataPoint { Blobs = [new string('x', 8000), new string('y', 8001)] }, "writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes).");
            Fails(new DataPoint { Doubles = Enumerable.Repeat(1.0, 21).ToList() }, "writeDataPoint(): Maximum of 20 doubles supported.");
            Fails(new DataPoint { Indexes = ["a", "b"] }, "writeDataPoint(): Maximum of 1 indexes supported.");
            Fails(new DataPoint { Indexes = [new byte[97]] }, "writeDataPoint(): Size of indexes[0] exceeds 96 bytes).");
            Fails(new DataPoint { Doubles = [double.NaN] }, "writeDataPoint(): doubles are finite numbers");
            Fails(new DataPoint { Blobs = [42] }, "writeDataPoint(): a blob is a string, bytes or null");
            // UTF-8 bytes count: 48 two-byte characters fit, 49 do not.
            ds.WriteDataPoint(new DataPoint { Indexes = [new string('é', 48)] });
            Fails(new DataPoint { Indexes = [new string('é', 49)] }, "writeDataPoint(): Size of indexes[0] exceeds 96 bytes).");
        }
    }

    [Fact]
    public async Task BatchesPointsAndFlushes()
    {
        var (proxy, env) = Fake();
        using (env)
        {
            var ds = env.AnalyticsEngine("events");
            Assert.Same(ds, env.AnalyticsEngine("events"));
            ds.WriteDataPoint(new DataPoint { Blobs = ["a", null, Encoding.UTF8.GetBytes("hi")], Doubles = [1, 2.5], Indexes = ["k"] });
            ds.WriteDataPoint();
            await ds.FlushAsync();
            var sent = proxy.Requests.Sum(r => r.Json().RootElement.GetProperty("data_points").GetArrayLength());
            Assert.Equal(2, sent);
            Assert.All(proxy.Requests, r => Assert.Equal("POST /v1/analytics_engine/events/write", r.Method + " " + r.Path));
            Assert.Equal(
                """{"blobs":["a",null,{"base64":"aGk="}],"indexes":["k"],"doubles":[1,2.5]}""",
                System.Text.Json.JsonSerializer.Serialize(proxy.Requests[0].Json().RootElement.GetProperty("data_points")[0]));

            // The first send waits at the server; points written meanwhile go together, 250 at most.
            var before = proxy.Requests.Count;
            var arrived = new SemaphoreSlim(0);
            var gate = new SemaphoreSlim(0);
            proxy.On("POST", "/v1/analytics_engine/", _ =>
            {
                arrived.Release();
                gate.Wait();
                return new FakeAnswer(204);
            });
            ds.WriteDataPoint(new DataPoint { Doubles = [0] });
            Assert.True(await arrived.WaitAsync(TimeSpan.FromSeconds(10)));
            for (var i = 1; i < 300; i++)
            {
                ds.WriteDataPoint(new DataPoint { Doubles = [i] });
            }
            gate.Release(10);
            await ds.FlushAsync();
            var sizes = proxy.Requests.Skip(before).Select(r => r.Json().RootElement.GetProperty("data_points").GetArrayLength()).ToList();
            Assert.Equal([1, 250, 49], sizes);
        }
    }

    [Fact]
    public async Task FailedSendsAreNotThrown()
    {
        var (proxy, env) = Fake(FakeAnswer.Error(400, "invalid", "nope"));
        using (env)
        {
            var ds = env.AnalyticsEngine("events");
            ds.WriteDataPoint(new DataPoint { Blobs = ["x"] });
            await ds.FlushAsync();
            Assert.Single(proxy.Requests);
        }
    }

    [Fact]
    public void RefusesMissingAndOtherBindings()
    {
        var (_, env) = Fake();
        using (env)
        {
            Assert.Throws<BindingNotFoundException>(() => env.AnalyticsEngine("nope"));
            Assert.Throws<WrongKindException>(() => env.AnalyticsEngine("cache"));
        }
    }

    [Fact]
    public void ParsesTheDataset()
    {
        var parsed = BindingConfig.ParseBindings("""{"events":{"kind":"analytics_engine","dataset":"clicks"}}""");
        Assert.Equal("clicks", parsed["events"].Dataset);
        Assert.Equal(BindingKind.AnalyticsEngine, parsed["events"].Kind);
    }
}
