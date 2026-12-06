using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Dev.Tests;

/// <summary>The dev runtime's vector indexes (python/tests/test_vectorize.py, dev/vectorize_test.go
/// and the Java SDK's VectorizeDevTest).</summary>
public sealed class VectorizeDevTests : IDisposable
{
    private static readonly DateTimeOffset Start = DateTimeOffset.Parse("2026-12-05T10:00:00Z", CultureInfo.InvariantCulture);

    private readonly string _dir = Path.Combine(Path.GetTempPath(), "opngw-dev-vec-" + Guid.NewGuid().ToString("N"));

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

    private static JsonElement Parse(string json)
    {
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.Clone();
    }

    private static readonly Vector[] Fixture =
    [
        new Vector("a", [1, 0, 0]) { Namespace = "x" }.WithMetadata(Parse("""{"genre":"doc","year":1999,"tags":["t1","t2"],"nested":{"k":"v"},"flag":true}""")),
        new Vector("b", [0.9f, 0.1f, 0]).WithMetadata(Parse("""{"genre":"news","year":2005,"score":null}""")),
        new Vector("c", [0, 1, 0]) { Namespace = "y" }.WithMetadata(Parse("""{"genre":"Doc","year":"2001"}""")),
        new Vector("d", [0, 0, 1]),
        new Vector("e", [-1, 0, 0]).WithMetadata(Parse("""{"genre":"doc","year":2010.5}""")),
    ];

    private static async Task WithIndexAsync(DevBinding binding, Func<VectorizeIndex, Task> test, DevClock? clock = null)
    {
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Clock = clock ?? DevClock.Virtual(Start),
            Bindings = new Dictionary<string, DevBinding> { ["vectors"] = binding },
        });
        using var env = dev.Env();
        var index = env.Vectorize("vectors");
        await index.UpsertAsync(Fixture);
        await test(index);
    }

    private static string Ids(VectorMatches found) => string.Join(",", found.Matches.Select(m => m.Id));

    private static string SortedIds(VectorMatches found) => string.Join(",", found.Matches.Select(m => m.Id).Order(StringComparer.Ordinal));

    private static double Hypot(double a, double b) => Math.Sqrt((a * a) + (b * b));

    private static string Meta(JsonElement? value) => value is { } v ? v.GetRawText() : "<none>";

    public static TheoryData<string, double[]> Scores()
    {
        double f9 = 0.9f;
        double f1 = 0.1f;
        return new TheoryData<string, double[]>
        {
            { "cosine", [1, f9 / Hypot(f9, f1), 0, 0, -1] },
            { "euclidean", [0, Hypot(f1, f1), Math.Sqrt(2), Math.Sqrt(2), 2] },
            { "dot-product", [-1, -f9, 0, 0, 1] },
        };
    }

    [Theory]
    [MemberData(nameof(Scores))]
    public Task Scores_per_metric(string metric, double[] scores) => WithIndexAsync(new DevBinding(BindingKind.Vectorize) { Metric = metric }, async index =>
    {
        var found = await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 10 });
        Assert.Equal("a,b,c,d,e", Ids(found));
        Assert.Equal(5, found.Count);
        for (var i = 0; i < scores.Length; i++)
        {
            var m = found.Matches[i];
            Assert.Equal(scores[i], m.Score, 6);
            Assert.Null(m.Values);
            Assert.Null(m.Metadata);
        }
        var info = await index.DescribeAsync();
        Assert.Equal(metric, info.Metric);
        Assert.Equal(3, info.Dimensions);
        Assert.Equal(5, info.VectorCount);
        Assert.Equal(1, info.ProcessedUpToMutation);
    });

    [Theory]
    [InlineData("""{"genre":"doc"}""", "a,e")]
    [InlineData("""{"genre":{"$eq":"doc"}}""", "a,e")]
    [InlineData("""{"genre":{"$ne":"doc"}}""", "b,c,d")]
    [InlineData("""{"genre":{"$in":["doc","news"]}}""", "a,b,e")]
    [InlineData("""{"genre":{"$nin":["doc","news"]}}""", "c,d")]
    [InlineData("""{"genre":{"$in":[]}}""", "")]
    [InlineData("""{"genre":{"$nin":[]}}""", "a,b,c,d,e")]
    [InlineData("""{"genre":{"$in":["news",null]}}""", "b,d")]
    [InlineData("""{"genre":{"$nin":["news",null]}}""", "a,c,e")]
    [InlineData("""{"genre":null}""", "d")]
    [InlineData("""{"genre":{"$ne":null}}""", "a,b,c,e")]
    [InlineData("""{"score":null}""", "a,b,c,d,e")]
    [InlineData("""{"score":{"$ne":null}}""", "")]
    [InlineData("""{"year":{"$gte":2000}}""", "b,e")]
    [InlineData("""{"year":{"$gte":"2000"}}""", "c")]
    [InlineData("""{"year":{"$gt":1999,"$lt":2010}}""", "b")]
    [InlineData("""{"year":{"$lte":1999}}""", "a")]
    [InlineData("""{"year":1999.0}""", "a")]
    [InlineData("""{"year":1999,"genre":"doc"}""", "a")]
    [InlineData("""{"nested.k":"v"}""", "a")]
    [InlineData("""{"nested.k":{"$ne":"v"}}""", "b,c,d,e")]
    [InlineData("""{"tags.0":"t1"}""", "a")]
    [InlineData("""{"tags.-1":"t2"}""", "a")]
    [InlineData("""{"flag":true}""", "a")]
    [InlineData("""{"flag":1}""", "")]
    [InlineData("""{"genre":{"$lt":"doc"}}""", "c")]
    public Task Filters_match(string spec, string want) => WithIndexAsync(new DevBinding(BindingKind.Vectorize) { Dimensions = 3 }, async index =>
        Assert.Equal(want, SortedIds(await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 10, Filter = Parse(spec) }))));

    public static TheoryData<string> InvalidFilters() => new()
    {
        "{}",
        """{"genre":{}}""",
        """{"genre":{"$eq":"a","$ne":"b"}}""",
        """{"genre":{"$in":["a"],"$gt":"b"}}""",
        """{"year":{"$gt":1,"$gte":2}}""",
        """{"year":{"$lt":1,"$lte":2}}""",
        """{"genre":{"$foo":1}}""",
        """{"genre":{"plain":1}}""",
        """{"$genre":1}""",
        """{"a..b":1}""",
        """{"a|b":1}""",
        """{"genre":{"$in":"doc"}}""",
        """{"genre":{"$in":[["doc"]]}}""",
        """{"genre":{"$lt":true}}""",
        """{"genre":["doc"]}""",
        """{"genre":{"$eq":{"a":1}}}""",
        $$"""{"genre":"{{new string('x', 2048)}}"}""",
    };

    [Theory]
    [MemberData(nameof(InvalidFilters))]
    public Task Invalid_filters_are_refused(string spec) => WithIndexAsync(new DevBinding(BindingKind.Vectorize), async index =>
        await Assert.ThrowsAsync<InvalidRequestException>(() => index.QueryAsync([1, 0, 0], new VectorQuery { Filter = Parse(spec) })));

    [Fact]
    public Task Query_options()
    {
        var longText = new string('a', 63) + "é";
        var binding = new DevBinding(BindingKind.Vectorize)
        {
            MetadataIndexes = new Dictionary<string, string> { ["genre"] = "string", ["nested.k"] = "string", ["long"] = "string", ["missing"] = "number" },
        };
        return WithIndexAsync(binding, async index =>
        {
            await index.UpsertAsync([new Vector("f", [0, 1, 1]).WithMetadata(new Dictionary<string, object> { ["genre"] = "x", ["long"] = longText, ["other"] = 1 })]);
            var found = await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 2, Namespace = "y", ReturnValues = true, ReturnMetadata = ReturnMetadata.All });
            Assert.Equal("c", Ids(found));
            Assert.Equal("y", found.Matches[0].Namespace);
            Assert.Equal(new float[] { 0, 1, 0 }, found.Matches[0].Values);
            Assert.Equal("""{"genre":"Doc","year":"2001"}""", Meta(found.Matches[0].Metadata));
            found = await index.QueryAsync([0, 1, 1], new VectorQuery { TopK = 1, ReturnMetadata = ReturnMetadata.Indexed });
            Assert.Equal($$"""{"genre":"x","long":"{{new string('a', 63)}}"}""", Meta(found.Matches[0].Metadata));
            found = await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 1, ReturnMetadata = ReturnMetadata.Indexed });
            Assert.Equal("""{"genre":"doc","nested":{"k":"v"}}""", Meta(found.Matches[0].Metadata));
            found = await index.QueryAsync([0, 0, 1], new VectorQuery { TopK = 1, ReturnMetadata = ReturnMetadata.All });
            Assert.Equal("d", Ids(found));
            Assert.Null(found.Matches[0].Metadata);
            found = await index.QueryByIdAsync("c", new VectorQuery { TopK = 2 });
            Assert.Equal("c,f", Ids(found));
            Assert.Equal(1, found.Matches[0].Score, 6);
            Assert.Equal(0, (await index.QueryByIdAsync("zz")).Count);
            Assert.Equal(5, (await index.QueryAsync([1, 0, 0])).Count);
            await Assert.ThrowsAsync<InvalidRequestException>(() => index.QueryAsync([1, 0]));
        });
    }

    private static string Show(Vector v) => $"{v.Id} {string.Join(" ", v.Values.Select(f => f.ToString(CultureInfo.InvariantCulture)))}";

    [Fact]
    public Task Writes_and_reads()
    {
        var clock = DevClock.Virtual(Start);
        return WithIndexAsync(new DevBinding(BindingKind.Vectorize), async index =>
        {
            var m = await index.InsertAsync([new Vector("a", [0, 0, 1]), new Vector("g", [1, 1, 0]), new Vector("g", [0, 1, 1])]);
            Assert.Equal(("2", 1, "g"), (m.MutationId, m.Count, string.Join(",", m.Ids)));
            m = await index.UpsertAsync([new Vector("a", [0, 0, 2]), new Vector("h", [1, 1, 0]), new Vector("h", [0, 1, 2])]);
            Assert.Equal(("3", 2, "a,h"), (m.MutationId, m.Count, string.Join(",", m.Ids)));
            var got = await index.GetByIdsAsync(["h", "zz", "a", "g", "h"]);
            Assert.Equal(new[] { "h 0 1 2", "a 0 0 2", "g 1 1 0" }, got.Select(Show));
            var c = (await index.GetByIdsAsync(["c"]))[0];
            Assert.Equal("y", c.Namespace);
            Assert.Equal("""{"genre":"Doc","year":"2001"}""", Meta(c.Metadata));
            m = await index.DeleteByIdsAsync(["zz", "h", "g", "h"]);
            Assert.Equal(("4", 2, "h,g"), (m.MutationId, m.Count, string.Join(",", m.Ids)));
            var info = await index.DescribeAsync();
            Assert.Equal(5, info.VectorCount);
            Assert.Equal(4, info.ProcessedUpToMutation);
            Assert.Equal(clock.Now.ToUnixTimeMilliseconds(), info.ProcessedUpToDatetime);
            await Assert.ThrowsAsync<InvalidRequestException>(() => index.UpsertAsync([new Vector("x", [1, 2])]));
            await Assert.ThrowsAsync<InvalidRequestException>(() => index.UpsertAsync([new Vector("x", [1, 2, 3]), new Vector("y", [1, 2, 3, 4])]));
        }, clock);
    }

    [Fact]
    public async Task Dimensions()
    {
        await using (var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Bindings = new Dictionary<string, DevBinding>
            {
                ["open"] = new(BindingKind.Vectorize),
                ["fixed"] = new(BindingKind.Vectorize) { Dimensions = 4, Metric = "euclidean" },
            },
        }))
        {
            using var env = dev.Env();
            var open = env.Vectorize("open");
            Assert.Equal(0, (await open.QueryAsync([1, 2])).Count);
            Assert.Empty(await open.GetByIdsAsync(["a"]));
            var info = await open.DescribeAsync();
            Assert.Equal((0, "cosine", 0L, 0L, 0L), (info.Dimensions, info.Metric, info.VectorCount, info.ProcessedUpToDatetime, info.ProcessedUpToMutation));
            var deleted = await open.DeleteByIdsAsync(["a"]);
            Assert.Equal(("1", 0), (deleted.MutationId, deleted.Count));
            Assert.Equal("2", (await open.UpsertAsync([])).MutationId);
            await open.UpsertAsync([new Vector("a", [1, 2])]);
            Assert.Equal(2, (await open.DescribeAsync()).Dimensions);
            var fixedIndex = env.Vectorize("fixed");
            Assert.Equal(4, (await fixedIndex.DescribeAsync()).Dimensions);
            Assert.Equal("euclidean", (await fixedIndex.DescribeAsync()).Metric);
            await Assert.ThrowsAsync<InvalidRequestException>(() => fixedIndex.QueryAsync([1, 2, 3]));
            await Assert.ThrowsAsync<InvalidRequestException>(() => fixedIndex.InsertAsync([new Vector("a", [1, 2, 3])]));
        }
        foreach (var bad in new DevBinding[]
        {
            new(BindingKind.Vectorize) { Metric = "manhattan" },
            new(BindingKind.Vectorize) { Dimensions = 1537 },
            new(BindingKind.Vectorize) { MetadataIndexes = new Dictionary<string, string> { ["genre"] = "date" } },
            new(BindingKind.Vectorize) { MetadataIndexes = new Dictionary<string, string> { ["$genre"] = "string" } },
        })
        {
            var e = await Assert.ThrowsAsync<ArgumentException>(() => DevRuntime.StartAsync(new DevRuntimeOptions { Bindings = new Dictionary<string, DevBinding> { ["v"] = bad } }));
            Assert.Contains("binding v", e.Message, StringComparison.Ordinal);
        }
    }

    [Fact]
    public async Task Persists()
    {
        var binding = new DevBinding(BindingKind.Vectorize) { Metric = "dot-product" };
        await using (var dev = await DevRuntime.StartAsync(new DevRuntimeOptions { Dir = _dir, Bindings = new Dictionary<string, DevBinding> { ["vectors"] = binding } }))
        {
            using var env = dev.Env();
            await env.Vectorize("vectors").UpsertAsync(Fixture);
            Assert.Equal("""{"vectors":{"dimensions":null,"kind":"vectorize","metric":"dot-product"}}""", dev.BindingsJson());
        }
        await using (var dev = await DevRuntime.StartAsync(new DevRuntimeOptions { Dir = _dir, Bindings = new Dictionary<string, DevBinding> { ["vectors"] = binding } }))
        {
            using var env = dev.Env();
            var index = env.Vectorize("vectors");
            var info = await index.DescribeAsync();
            Assert.Equal((5L, 3, 1L), (info.VectorCount, info.Dimensions, info.ProcessedUpToMutation));
            var found = await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 1, ReturnMetadata = ReturnMetadata.All });
            Assert.Equal("a", Ids(found));
            Assert.Equal("1999", found.Matches[0].Metadata!.Value.GetProperty("year").GetRawText());
        }
        var changed = new DevBinding(BindingKind.Vectorize) { Dimensions = 5 };
        await using (var dev = await DevRuntime.StartAsync(new DevRuntimeOptions { Dir = _dir, Bindings = new Dictionary<string, DevBinding> { ["vectors"] = changed } }))
        {
            using var env = dev.Env();
            await Assert.ThrowsAsync<InvalidRequestException>(() => env.Vectorize("vectors").DescribeAsync());
        }
    }

    private static async Task<(string Status, string Code, string Body)> PostAsync(DevRuntime dev, string call, string body)
    {
        var r = await dev.AnswerAsync("POST", "/v1/vectorize/vectors/" + call, new Dictionary<string, string>(), Encoding.UTF8.GetBytes(body));
        return (r.Status.ToString(CultureInfo.InvariantCulture), r.Headers.GetValueOrDefault("x-opngw-error", ""), Encoding.UTF8.GetString(r.Body));
    }

    [Fact]
    public async Task Rpc()
    {
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions { Bindings = new Dictionary<string, DevBinding> { ["vectors"] = new(BindingKind.Vectorize) } });
        using var env = dev.Env();
        await env.Vectorize("vectors").UpsertAsync(Fixture);
        var many = JsonSerializer.Serialize(new { vectors = Enumerable.Range(0, 1001).Select(i => new { id = "v" + i.ToString(CultureInfo.InvariantCulture), values = new[] { 1, 2, 3 } }) });
        var manyIds = JsonSerializer.Serialize(new { ids = Enumerable.Repeat("a", 1001) });
        (string Call, string Body, string Want)[] cases =
        [
            ("upsert", many, "413 too_large"),
            ("get_by_ids", manyIds, "413 too_large"),
            ("delete_by_ids", manyIds, "413 too_large"),
            ("upsert", """{"vectors":[{"id":"a","values":[1,2,3],"extra":1}]}""", "400 invalid"),
            ("upsert", """{"vectors":[{"id":"a","values":[1,2,3],"metadata":[1]}]}""", "400 invalid"),
            ("upsert", """{"vectors":[{"id":"a","values":[1,"2",3]}]}""", "400 invalid"),
            ("upsert", """{"vectors":[{"id":"a","values":[1,2,1e39]}]}""", "400 invalid"),
            ("upsert", """{"vectors":[{"id":"a","values":[1,2,NaN]}]}""", "400 invalid"),
            ("upsert", """{"vectors":{}}""", "400 invalid"),
            ("upsert", "nope", "400 invalid"),
            ("query", """{"vector":[1,0,0],"topK":51,"returnValues":true}""", "400 invalid"),
            ("query", """{"vector":[1,0,0],"topK":51,"returnMetadata":true}""", "400 invalid"),
            ("query", """{"vector":[1,0,0],"topK":101}""", "400 invalid"),
            ("query", """{"vector":[1,0,0],"topK":0}""", "400 invalid"),
            ("query", """{"vector":[1,0,0],"topK":2.0}""", "400 invalid"),
            ("query", """{"vector":[1,0,0],"id":"a"}""", "400 invalid"),
            ("query", "{}", "400 invalid"),
            ("query", """{"vector":[1,0,0],"other":1}""", "400 invalid"),
            ("nope", "{}", "404 unknown_call"),
        ];
        foreach (var (call, body, want) in cases)
        {
            var got = await PostAsync(dev, call, body);
            Assert.Equal(want, got.Status + " " + got.Code);
        }
        var ok = await PostAsync(dev, "query", """{"vector":[1,0,0],"topK":51,"returnMetadata":"indexed"}""");
        Assert.Equal("200", ok.Status);
        Assert.Equal(5, Parse(ok.Body).GetProperty("count").GetInt32());
        var one = await PostAsync(dev, "query", """{"vector":[1,0,0],"topK":1,"returnMetadata":true,"returnValues":true}""");
        var match = Parse(one.Body).GetProperty("matches")[0];
        Assert.Equal("doc", match.GetProperty("metadata").GetProperty("genre").GetString());
        Assert.Equal("x", match.GetProperty("namespace").GetString());
        Assert.Equal("[1.0,0.0,0.0]", match.GetProperty("values").GetRawText());
        Assert.Equal(405, (await dev.AnswerAsync("POST", "/v1/vectorize/vectors", new Dictionary<string, string>(), [])).Status);
        Assert.Equal(405, (await dev.AnswerAsync("GET", "/v1/vectorize/vectors/query", new Dictionary<string, string>(), [])).Status);
        var e = await Assert.ThrowsAnyAsync<OpngwException>(() => env.Vectorize("vectors").QueryAsync([1, 0]));
        Assert.Equal(400, e.Status);
    }

    [Fact]
    public void Helpers()
    {
        Assert.Equal(0.0, DevVectorIndex.Distance("cosine", [1, 0], [2, 0]), 12);
        Assert.True(double.IsNaN(DevVectorIndex.Distance("cosine", [0, 0], [1, 0])));
        Assert.Null(DevVectorIndex.Score("cosine", double.NaN));
        Assert.Equal(5.0, DevVectorIndex.Distance("euclidean", [0, 0], [3, 4]), 12);
        Assert.Equal(-11.0, DevVectorIndex.Distance("dot-product", [1, 2], [3, 4]), 12);
        Assert.True(DevVectorIndex.CompareText("z", "😀") < 0);
        Assert.True(DevVectorIndex.CompareText("￿", "😀") < 0);
        Assert.True(DevVectorIndex.ValidFilterKey("a.b"));
        Assert.False(DevVectorIndex.ValidFilterKey("a."));
        Assert.Equal(new[] { 1.5f, -2f }, DevVectorIndex.Unpack(DevVectorIndex.Pack([1.5f, -2f])));
    }
}
