using System.Net;
using System.Text;
using Microsoft.Data.Sqlite;

namespace Opngw.Sdk.Dev.Tests;

/// <summary>The dev runtime's Analytics Engine bindings: the write call's checks and the rows in
/// state.sqlite (python/tests, dev/ and the Java SDK test the same).</summary>
public sealed class AnalyticsEngineDevTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "opngw-dev-ae-" + Guid.NewGuid().ToString("N"));

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        try
        {
            Directory.Delete(_dir, recursive: true);
        }
        catch (DirectoryNotFoundException)
        {
            // nothing was written
        }
    }

    [Fact]
    public async Task WritesRowsIntoStateSqlite()
    {
        await using (var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Dir = _dir,
            Clock = DevClock.Virtual(DateTimeOffset.FromUnixTimeMilliseconds(1_700_000_000_000)),
            Bindings = new Dictionary<string, DevBinding>
            {
                ["events"] = new(BindingKind.AnalyticsEngine),
                ["clicks"] = new(BindingKind.AnalyticsEngine) { Dataset = "click_data" },
            },
        }))
        {
            Assert.Contains("\"events\":{\"dataset\":\"events\",\"kind\":\"analytics_engine\"}", dev.BindingsJson(), StringComparison.Ordinal);
            using (var env = dev.Env())
            {
                var ds = env.AnalyticsEngine("events");
                ds.WriteDataPoint(new DataPoint { Blobs = ["a", null, Encoding.UTF8.GetBytes("hi")], Doubles = [1, 2.5], Indexes = ["k"] });
                ds.WriteDataPoint();
                await ds.FlushAsync();
                env.AnalyticsEngine("clicks").WriteDataPoint(new DataPoint { Doubles = [7] });
                await env.AnalyticsEngine("clicks").FlushAsync();
            }

            using var client = new HttpClient();
            var bad = await client.PostAsync(dev.Url + "/v1/analytics_engine/events/write",
                new StringContent("""{"data_points":[{"doubles":[1]},{"indexes":["a","b"]}]}""", Encoding.UTF8, "application/json"));
            Assert.Equal(HttpStatusCode.BadRequest, bad.StatusCode);
            Assert.Contains("writeDataPoint(): Maximum of 1 indexes supported.", await bad.Content.ReadAsStringAsync(), StringComparison.Ordinal);
            var empty = await client.PostAsync(dev.Url + "/v1/analytics_engine/events/write",
                new StringContent("""{"data_points":[]}""", Encoding.UTF8, "application/json"));
            Assert.Equal(HttpStatusCode.BadRequest, empty.StatusCode);
            var unknown = await client.PostAsync(dev.Url + "/v1/analytics_engine/events/sql", new StringContent("{}"));
            Assert.Equal(HttpStatusCode.NotFound, unknown.StatusCode);
        }

        using var db = new SqliteConnection("Data Source=" + Path.Combine(_dir, "state.sqlite"));
        db.Open();
        using var command = db.CreateCommand();
        command.CommandText = "SELECT dataset, timestamp, index1, blob1, blob2, blob3, blob4, double1, double2, double3 FROM data_points ORDER BY dataset, double1 DESC";
        using var r = command.ExecuteReader();
        var rows = new List<string>();
        while (r.Read())
        {
            rows.Add(string.Join("|", Enumerable.Range(0, r.FieldCount).Select(i => Convert.ToString(r.GetValue(i), System.Globalization.CultureInfo.InvariantCulture))));
        }
        Assert.Equal(
            [
                "click_data|1700000000000||||||7|0|0",
                "events|1700000000000|k|a||hi||1|2.5|0",
                "events|1700000000000||||||0|0|0",
            ],
            rows);
    }
}
