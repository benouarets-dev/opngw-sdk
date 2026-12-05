using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

// Workflows, email and vector indexes against the contract server.
public partial class ContractTests
{
    private static async Task<(int Status, string Code)> RawAsync(string method, string path, string? body)
    {
        using var client = new HttpClient();
        using var request = new HttpRequestMessage(new HttpMethod(method), Url + path);
        if (body is not null)
        {
            request.Content = new StringContent(body, Encoding.UTF8, "application/json");
        }
        using var response = await client.SendAsync(request);
        var code = response.Headers.TryGetValues("x-opngw-error", out var values) ? string.Join(",", values) : "";
        return ((int)response.StatusCode, code);
    }

    /// <summary>JSON with the keys of every object sorted (jsonb and other servers reorder them).</summary>
    private static string Canonical(JsonElement? value)
    {
        static void Write(Utf8JsonWriter w, JsonElement e)
        {
            switch (e.ValueKind)
            {
                case JsonValueKind.Object:
                    w.WriteStartObject();
                    foreach (var p in e.EnumerateObject().OrderBy(p => p.Name, StringComparer.Ordinal))
                    {
                        w.WritePropertyName(p.Name);
                        Write(w, p.Value);
                    }
                    w.WriteEndObject();
                    break;
                case JsonValueKind.Array:
                    w.WriteStartArray();
                    foreach (var i in e.EnumerateArray())
                    {
                        Write(w, i);
                    }
                    w.WriteEndArray();
                    break;
                default:
                    e.WriteTo(w);
                    break;
            }
        }
        if (value is not { } element)
        {
            return "null";
        }
        using var buffer = new MemoryStream();
        using (var writer = new Utf8JsonWriter(buffer))
        {
            Write(writer, element);
        }
        return Encoding.UTF8.GetString(buffer.ToArray());
    }

    [ContractFact]
    public async Task Workflow()
    {
        using var env = await ContractEnvAsync();
        var checkout = env.Workflow("checkout");
        var instanceId = $"{Run}-order";
        var instance = await checkout.CreateAsync(new WorkflowCreateOptions { Id = instanceId, Params = new { order = 7, run = Run } });
        Assert.Equal(instanceId, instance.Id);
        var status = await instance.StatusAsync();
        Assert.Equal((InstanceStatusNames.Queued, (InstanceError?)null), (status.Status, status.Error));
        Assert.Equal(Run, status.Output!.Value.GetProperty("params").GetProperty("run").GetString());
        Assert.Equal(0, status.Output!.Value.GetProperty("events").GetArrayLength());
        var taken = await Assert.ThrowsAsync<InstanceExistsException>(() => checkout.CreateAsync(new WorkflowCreateOptions { Id = instanceId }));
        Assert.Equal("instance_exists", taken.Code);
        var generated = await checkout.CreateAsync();
        Assert.True(WorkflowBinding.ValidInstanceId(generated.Id));
        Assert.NotEqual(instanceId, generated.Id);
        var batch = await checkout.CreateBatchAsync([new() { Id = instanceId }, new() { Id = $"{Run}-second" }]);
        Assert.Equal([instanceId, $"{Run}-second"], batch.Select(i => i.Id));
        Assert.Equal(instanceId, (await checkout.GetAsync(instanceId)).Id);
        await Assert.ThrowsAsync<InstanceNotFoundException>(() => checkout.GetAsync($"{Run}-nothing"));

        await instance.SendEventAsync("approved", new { by = "ops" });
        var events = (await instance.StatusAsync()).Output!.Value.GetProperty("events");
        Assert.Equal("""[{"payload":{"by":"ops"},"type":"approved"}]""", Canonical(events));
        foreach (var (action, want) in new (Func<Task>, string)[]
        {
            (() => instance.PauseAsync(), "paused"),
            (() => instance.ResumeAsync(), "queued"),
            (() => instance.PauseAsync(), "paused"),
            (() => instance.RestartAsync(), "queued"),
            (() => instance.TerminateAsync(), "terminated"),
        })
        {
            await action();
            Assert.Equal(want, (await instance.StatusAsync()).Status);
        }
        await Assert.ThrowsAsync<InstanceFinishedException>(() => instance.PauseAsync());
        await Assert.ThrowsAsync<InstanceFinishedException>(() => instance.ResumeAsync());
        await Assert.ThrowsAsync<InvalidRequestException>(() => checkout.CreateAsync(new WorkflowCreateOptions { Id = "-" + Run }));
        foreach (var (method, path, body, code, statusCode) in new[]
        {
            ("POST", "/v1/workflow/checkout/instances", $$"""{"id":"-{{Run}}"}""", "invalid", 400),
            ("GET", $"/v1/workflow/checkout/instances/-{Run}", null, "instance_not_found", 404),
            ("POST", $"/v1/workflow/checkout/instances/{instanceId}/stop", "{}", "unknown_call", 404),
            ("GET", "/v1/workflow/checkout/instances", null, "method_not_allowed", 405),
            ("POST", "/v1/workflow/config/instances", "{}", "wrong_kind", 409),
            ("POST", "/v1/workflow/nope/instances", "{}", "binding_not_found", 404),
        })
        {
            Assert.Equal((statusCode, code), await RawAsync(method, path, body));
        }
        Assert.Throws<WrongKindException>(() => env.Workflow("config"));
    }

    [ContractFact]
    public async Task Email()
    {
        using var env = await ContractEnvAsync();
        Assert.Throws<WrongKindException>(() => env.Email("config"));
        if (env.Kind("mail") != BindingKind.Email)
        {
            return; // The test server has no email binding mail.
        }
        var mail = env.Email("mail");
        await Assert.ThrowsAsync<MessageNotFoundException>(() => mail.StatusAsync("00000000-0000-4000-8000-000000000000"));
        Assert.Equal((409, "wrong_kind"), await RawAsync("POST", "/v1/email/config/messages", "{}"));
        Assert.Equal((404, "binding_not_found"), await RawAsync("POST", "/v1/email/nope/messages", "{}"));
    }

    /// <summary>The vector index calls (ADR-0126) when the test server has a vector index vectors
    /// (3 dimensions, cosine, a metadata index on genre). Every SDK's suite uses the same index, so
    /// this one touches only ids cs-…, filters on lang = cs and cleans up.</summary>
    [ContractFact]
    public async Task Vectorize()
    {
        using var env = await ContractEnvAsync();
        Assert.Throws<WrongKindException>(() => env.Vectorize("config"));
        if (env.Kind("vectors") != BindingKind.Vectorize)
        {
            return; // The test server has no vector index vectors.
        }
        var index = env.Vectorize("vectors");
        var mine = new Dictionary<string, object> { ["lang"] = "cs" };
        Dictionary<string, object> With(string key, object value) => new(mine) { [key] = value };
        string[] every = ["cs-1", "cs-2", "cs-3", "cs-4", "cs-5"];
        try
        {
            var m = await index.UpsertAsync(
            [
                new Vector("cs-1", [1, 0, 0]) { Namespace = "cs-a" }.WithMetadata(new { genre = "doc", year = 2001, lang = "cs" }),
                new Vector("cs-2", [0.9f, 0.1f, 0]).WithMetadata(new { genre = "news", year = 2005, lang = "cs" }),
                new Vector("cs-3", [0, 1, 0]) { Namespace = "cs-b" }.WithMetadata(new { genre = "doc", year = 1999, lang = "cs" }),
                new Vector("cs-4", [0, 0, 1]).WithMetadata(mine),
            ]);
            Assert.Equal(4, m.Count);
            Assert.Equal(every[..4], m.Ids);
            var m2 = await index.InsertAsync([new Vector("cs-1", [0, 0, 1]), new Vector("cs-5", [0.5f, 0.5f, 0]).WithMetadata(mine)]);
            Assert.Equal(1, m2.Count);
            Assert.Equal(["cs-5"], m2.Ids);
            Assert.True(long.Parse(m2.MutationId, System.Globalization.CultureInfo.InvariantCulture) > long.Parse(m.MutationId, System.Globalization.CultureInfo.InvariantCulture));

            var found = await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 3, Filter = mine });
            Assert.Equal(["cs-1", "cs-2", "cs-5"], found.Matches.Select(x => x.Id));
            Assert.Equal(3, found.Count);
            Assert.Equal(1, found.Matches[0].Score, 1e-5);
            Assert.True(found.Matches[0].Score >= found.Matches[1].Score);
            Assert.Null(found.Matches[0].Values);
            Assert.Null(found.Matches[0].Metadata);
            Assert.Equal("cs-a", found.Matches[0].Namespace);

            async Task<IEnumerable<string>> Matched(VectorQuery query) =>
                (await index.QueryAsync([1, 0, 0], query with { TopK = 10 })).Matches.Select(x => x.Id);

            Assert.Equal(["cs-1", "cs-3"], await Matched(new VectorQuery { Filter = With("genre", "doc") }));
            Assert.Equal(["cs-1", "cs-2"], await Matched(new VectorQuery { Filter = With("year", new Dictionary<string, object> { ["$gte"] = 2000 }) }));
            // cs-4 and cs-5 have no genre: a missing key matches $ne.
            Assert.Equal(["cs-2", "cs-5", "cs-4"], await Matched(new VectorQuery { Filter = With("genre", new Dictionary<string, object> { ["$ne"] = "doc" }) }));
            found = await index.QueryAsync([1, 0, 0], new VectorQuery { Namespace = "cs-b", ReturnValues = true, ReturnMetadata = ReturnMetadata.All });
            Assert.Equal(["cs-3"], found.Matches.Select(x => x.Id));
            Assert.Equal([0f, 1f, 0f], found.Matches[0].Values!);
            Assert.Equal("""{"genre":"doc","lang":"cs","year":1999}""", Canonical(found.Matches[0].Metadata));
            Assert.Equal("cs-b", found.Matches[0].Namespace);
            found = await index.QueryAsync([1, 0, 0], new VectorQuery { TopK = 1, Filter = mine, ReturnMetadata = ReturnMetadata.Indexed });
            Assert.Equal("cs-1", found.Matches[0].Id);
            Assert.Equal("""{"genre":"doc"}""", Canonical(found.Matches[0].Metadata));
            found = await index.QueryByIdAsync("cs-3", new VectorQuery { TopK = 1, Filter = mine });
            Assert.Equal(["cs-3"], found.Matches.Select(x => x.Id));
            Assert.Equal(1, found.Matches[0].Score, 1e-5);
            Assert.Equal(0, (await index.QueryByIdAsync("cs-missing")).Count);

            var got = await index.GetByIdsAsync(["cs-3", "cs-missing", "cs-1"]);
            Assert.Equal(["cs-3", "cs-1"], got.Select(v => v.Id));
            Assert.Equal([1f, 0f, 0f], got[1].Values);
            Assert.Equal("cs-a", got[1].Namespace);
            Assert.Equal("""{"genre":"doc","lang":"cs","year":2001}""", Canonical(got[1].Metadata));
            var m3 = await index.DeleteByIdsAsync(["cs-4", "cs-missing"]);
            Assert.Equal(1, m3.Count);
            Assert.Equal(["cs-4"], m3.Ids);
            var info = await index.DescribeAsync();
            Assert.Equal((3, "cosine"), (info.Dimensions, info.Metric));
            Assert.True(info.VectorCount >= 4);
            Assert.True(info.ProcessedUpToMutation >= 3);
            Assert.True(info.ProcessedUpToDatetime > 0);

            await Assert.ThrowsAsync<InvalidRequestException>(() => index.QueryAsync([1, 0]));
            await Assert.ThrowsAsync<InvalidRequestException>(() => index.UpsertAsync([new Vector("cs-1", [1, 0])]));
            await Assert.ThrowsAsync<InvalidRequestException>(() => index.QueryAsync([1, 0, 0], new VectorQuery
            {
                Filter = new Dictionary<string, object> { ["genre"] = new Dictionary<string, object> { ["$eq"] = "a", ["$ne"] = "b" } },
            }));
            const string body = """{"vector":[1,0,0]}""";
            Assert.Equal((409, "wrong_kind"), await RawAsync("POST", "/v1/vectorize/config/query", body));
            Assert.Equal((404, "binding_not_found"), await RawAsync("POST", "/v1/vectorize/nope/query", body));
        }
        finally
        {
            await index.DeleteByIdsAsync(every);
        }
    }
}
