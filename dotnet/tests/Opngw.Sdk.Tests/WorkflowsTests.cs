using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

/// <summary>A clock that stands still.</summary>
internal sealed class FixedClock(DateTimeOffset now) : TimeProvider
{
    public override DateTimeOffset GetUtcNow() => now;
}

/// <summary>A small copy of opngw's engine (replay and apply, as workflows.rs does).</summary>
internal sealed class Engine(IWorkflow workflow, string paramsJson = "null", Dictionary<string, string>? events = null)
{
    public static readonly DateTimeOffset Now = new(2026, 12, 4, 10, 0, 0, TimeSpan.Zero);

    public Dictionary<string, string> Steps { get; } = new(StringComparer.Ordinal);

    public Dictionary<string, int> Attempts { get; } = new(StringComparer.Ordinal);

    public List<string> Log { get; } = [];

    public byte[] Body()
    {
        var steps = string.Join(",", Steps.Select(s => JsonSerializer.Serialize(s.Key) + ":" + s.Value));
        return Encoding.UTF8.GetBytes(
            """{"version":1,"workflow":"checkout","instance":{"id":"i1","params":""" + paramsJson + ""","created_at":"2026-12-04T09:00:00.000Z"},"steps":{""" + steps + "}}");
    }

    public async Task<JsonDocument> CallAsync()
    {
        var answer = await WorkflowRunner.RunAsync(workflow, Body(), new WorkflowRunOptions { Clock = new FixedClock(Now) });
        return JsonDocument.Parse(answer.ToJson());
    }

    public static string Text(JsonElement element) => JsonSerializer.Serialize(element);

    public async Task<string> RunAsync(int calls = 30)
    {
        for (var i = 0; i < calls; i++)
        {
            using var answer = await CallAsync();
            foreach (var s in answer.RootElement.GetProperty("steps").EnumerateArray())
            {
                var name = s.GetProperty("name").GetString()!;
                Assert.False(Steps.ContainsKey(name), $"step {name} ran twice");
                Steps[name] = $$"""{"output":{{Text(s.GetProperty("output"))}}}""";
            }
            var next = answer.RootElement.GetProperty("next");
            Log.Add(Text(next));
            var kind = next.GetProperty("kind").GetString();
            switch (kind)
            {
                case "complete" or "fail":
                    return Text(next);
                case "sleep":
                    Steps[next.GetProperty("name").GetString()!] = """{"output":null}""";
                    break;
                case "wait":
                    var name = next.GetProperty("name").GetString()!;
                    Steps[name] = events is not null && events.TryGetValue(next.GetProperty("event").GetString()!, out var payload)
                        ? $$"""{"output":{{payload}}}"""
                        : """{"error":"timeout","attempts":1}""";
                    break;
                case "retry":
                    var step = next.GetProperty("name").GetString()!;
                    Attempts[step] = Attempts.GetValueOrDefault(step) + 1;
                    var limit = next.TryGetProperty("retries", out var r) && r.TryGetProperty("limit", out var l) ? l.GetInt32() : 2;
                    if (Attempts[step] > limit)
                    {
                        Steps[step] = $$"""{"error":{{JsonSerializer.Serialize(next.GetProperty("error").GetString())}},"attempts":{{Attempts[step]}}}""";
                    }
                    break;
            }
        }
        throw new InvalidOperationException("the workflow did not end");
    }
}

public class WorkflowsTests
{
    private static int Fail(string message) => throw new InvalidOperationException(message);

    [Fact]
    public async Task Steps_sleep_wait_and_complete()
    {
        var reserved = 0;
        var flow = new WorkflowFunc(async (e, step) =>
        {
            var reservation = await step.DoAsync("reserve", () =>
            {
                reserved++;
                return new Dictionary<string, int> { ["id"] = e.Payload.GetProperty("order").GetInt32() };
            });
            await step.SleepAsync("cool-off", TimeSpan.FromMinutes(10));
            var approval = await step.WaitForEventAsync("approval", "approved", TimeSpan.FromDays(1));
            await step.SleepUntilAsync("later", Engine.Now.AddDays(1));
            return new
            {
                reservation,
                by = approval.Payload.GetProperty("by").GetString(),
                instance = e.InstanceId,
                workflow = e.Workflow,
                created = e.Timestamp.ToUnixTimeSeconds(),
            };
        });
        var engine = new Engine(flow, """{"order":7}""", new() { ["approved"] = """{"by":"ops"}""" });
        Assert.Equal("""{"kind":"complete","output":{"reservation":{"id":7},"by":"ops","instance":"i1","workflow":"checkout","created":1796374800}}""", await engine.RunAsync());
        Assert.Equal(1, reserved);
        Assert.Equal(
            [
                """{"kind":"sleep","name":"cool-off","until":"2026-12-04T10:10:00.000Z"}""",
                """{"kind":"wait","name":"approval","event":"approved","timeout_ms":86400000}""",
                """{"kind":"sleep","name":"later","until":"2026-12-05T10:00:00.000Z"}""",
            ],
            engine.Log.Take(3));
    }

    [Fact]
    public async Task Retries_and_failures()
    {
        var flaky = 0;
        var fatal = 0;
        Func<int> flakyStep = () => Fail($"flaky {++flaky}");
        Func<int> fatalStep = () =>
        {
            fatal++;
            throw new NonRetryableException("no way");
        };
        var flow = new WorkflowFunc(async (e, step) =>
        {
            object? caught = null;
            try
            {
                await step.DoAsync("flaky", flakyStep, new StepConfig { Retries = new RetryConfig { Limit = 2, Delay = TimeSpan.FromSeconds(30), Backoff = WorkflowBackoff.Linear } });
            }
            catch (WorkflowStepException error)
            {
                caught = new object[] { error.Step, error.Detail, error.Attempts };
            }
            try
            {
                await step.WaitForEventAsync("never", "nothing", TimeSpan.FromSeconds(60));
            }
            catch (WorkflowStepException error)
            {
                Assert.True(error.IsTimeout);
            }
            await step.DoAsync("fatal", fatalStep);
            return caught;
        });
        var engine = new Engine(flow);
        Assert.Equal("""{"kind":"fail","error":"step fatal: no way"}""", await engine.RunAsync());
        Assert.Equal((3, 1), (flaky, fatal));
        Assert.Equal("""{"kind":"retry","name":"flaky","error":"flaky 1","retries":{"limit":2,"delay_ms":30000,"backoff":"linear"}}""", engine.Log[0]);
        Assert.Equal("""{"kind":"wait","name":"never","event":"nothing","timeout_ms":60000}""", engine.Log[3]);
        Assert.Equal("""{"kind":"retry","name":"fatal","error":"no way","retries":{"limit":0}}""", engine.Log[4]);
        Assert.Equal("""{"error":"flaky 3","attempts":3}""", engine.Steps["flaky"]);
    }

    [Fact]
    public async Task Timeouts_and_outputs()
    {
        var flow = new WorkflowFunc(async (e, step) =>
        {
            await step.DoAsync("slow", async ct =>
            {
                await Task.Delay(300, ct);
                return "late";
            }, new StepConfig { Timeout = TimeSpan.FromMilliseconds(50), Retries = new RetryConfig { Limit = 0 } });
            return null;
        });
        using (var first = await new Engine(flow).CallAsync())
        {
            var next = first.RootElement.GetProperty("next");
            Assert.Equal("retry", next.GetProperty("kind").GetString());
            Assert.Contains("took longer than", next.GetProperty("error").GetString(), StringComparison.Ordinal);
        }
        var blocking = new WorkflowFunc(async (e, step) =>
        {
            await step.DoAsync("blocking", () =>
            {
                Thread.Sleep(300);
                return 1;
            }, new StepConfig { Timeout = TimeSpan.FromMilliseconds(50) });
            return null;
        });
        using (var first = await new Engine(blocking).CallAsync())
        {
            Assert.Contains("took longer than", first.RootElement.GetProperty("next").GetProperty("error").GetString(), StringComparison.Ordinal);
        }

        var notJson = new WorkflowFunc(async (e, step) =>
        {
            await step.DoAsync("nan", () => double.NaN);
            return null;
        });
        using (var answer = await new Engine(notJson).CallAsync())
        {
            Assert.Equal("""{"limit":0}""", Engine.Text(answer.RootElement.GetProperty("next").GetProperty("retries")));
        }
        var badOutput = new WorkflowFunc((e, step) => Task.FromResult<object?>(double.NaN));
        using (var answer = await new Engine(badOutput).CallAsync())
        {
            Assert.Equal("fail", answer.RootElement.GetProperty("next").GetProperty("kind").GetString());
        }
        var noOutput = new WorkflowFunc((e, step) => Task.FromResult<object?>(null));
        using (var answer = await new Engine(noOutput).CallAsync())
        {
            Assert.Equal("""{"kind":"complete","output":null}""", Engine.Text(answer.RootElement.GetProperty("next")));
        }
    }

    [Fact]
    public async Task Parallel_steps_keep_finished_outputs()
    {
        var order = new List<string>();
        // a finishes only after b has failed, however the machine schedules them.
        var bFailed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var flow = new WorkflowFunc(async (e, step) =>
        {
            var first = await step.DoAsync("same", () => 1);
            var same = await step.DoAsync("same", () => 2);
            var a = step.DoAsync("a", async () =>
            {
                await bFailed.Task;
                lock (order)
                {
                    order.Add("a");
                }
                return "a";
            });
            var b = step.DoAsync<string>("b", async () =>
            {
                await Task.Yield();
                lock (order)
                {
                    order.Add("b");
                }
                bFailed.SetResult();
                throw new InvalidOperationException("b failed");
            });
            var both = await Task.WhenAll(a, b);
            return new object[] { first, same, both };
        });
        using var answer = await new Engine(flow).CallAsync();
        // b's failure suspends the call, a still finishes and its output is kept.
        Assert.Equal("""[{"name":"same","output":1},{"name":"a","output":"a"}]""", Engine.Text(answer.RootElement.GetProperty("steps")));
        Assert.Equal("b", answer.RootElement.GetProperty("next").GetProperty("name").GetString());
        Assert.Equal(["b", "a"], order);
    }

    private sealed class Checkout(Env env) : WorkflowEntrypoint(env)
    {
        public override async Task<object?> RunAsync(WorkflowEvent workflowEvent, WorkflowStep workflowStep)
        {
            var doubled = await workflowStep.DoAsync("double", () => workflowEvent.Decode<int>() * 2, new StepConfig { Retries = new RetryConfig { Limit = 1 } });
            return new object[] { doubled, Env is not null };
        }
    }

    [Fact]
    public async Task Entrypoint_and_params()
    {
        using var env = Env.Create(new EnvOptions());
        Assert.Equal("""{"kind":"complete","output":[42,true]}""", await new Engine(new Checkout(env), "21").RunAsync());
    }

    [Fact]
    public async Task Output_budget_and_answer_size()
    {
        var big = new string('x', 200 << 10);
        var flow = new WorkflowFunc(async (e, step) =>
        {
            var lengths = new List<int>();
            for (var i = 0; i < 4; i++)
            {
                lengths.Add((await step.DoAsync($"s{i}", () => big)).Length);
            }
            return lengths;
        });
        var engine = new Engine(flow);
        using (var first = await engine.CallAsync())
        {
            Assert.Equal(["s0", "s1"], first.RootElement.GetProperty("steps").EnumerateArray().Select(s => s.GetProperty("name").GetString()));
            Assert.Equal("""{"kind":"continue"}""", Engine.Text(first.RootElement.GetProperty("next")));
        }
        var n = big.Length;
        Assert.Equal($$"""{"kind":"complete","output":[{{n}},{{n}},{{n}},{{n}}]}""", await engine.RunAsync());

        var huge = new string('y', 700 << 10);
        var flow2 = new WorkflowFunc(async (e, step) =>
        {
            await step.DoAsync("one", () => huge);
            await step.DoAsync("two", () => huge);
            return null;
        });
        using var answer = await new Engine(flow2).CallAsync();
        Assert.Equal(["one"], answer.RootElement.GetProperty("steps").EnumerateArray().Select(s => s.GetProperty("name").GetString()));
        Assert.Equal("""{"kind":"continue"}""", Engine.Text(answer.RootElement.GetProperty("next")));
    }

    [Fact]
    public async Task Finally_blocks_run_after_a_suspension()
    {
        var cleaned = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var flow = new WorkflowFunc(async (e, step) =>
        {
            try
            {
                await step.SleepAsync("nap", TimeSpan.FromSeconds(1));
                return 1;
            }
            finally
            {
                cleaned.TrySetResult();
            }
        });
        using var answer = await new Engine(flow).CallAsync();
        Assert.Equal("sleep", answer.RootElement.GetProperty("next").GetProperty("kind").GetString());
        await cleaned.Task.WaitAsync(TimeSpan.FromSeconds(5));
    }

    [Fact]
    public async Task Bad_calls()
    {
        var flow = new WorkflowFunc((e, step) => Task.FromResult<object?>(1));
        using (var v2 = JsonDocument.Parse("""{"version":2,"instance":{}}"""))
        {
            var error = await Assert.ThrowsAsync<FormatException>(() => WorkflowRunner.RunAsync(flow, v2.RootElement));
            Assert.Contains("version", error.Message, StringComparison.Ordinal);
        }
        using (var noInstance = JsonDocument.Parse("""{"version":1}"""))
        {
            var error = await Assert.ThrowsAsync<FormatException>(() => WorkflowRunner.RunAsync(flow, noInstance.RootElement));
            Assert.Contains("instance", error.Message, StringComparison.Ordinal);
        }
        var broken = await Assert.ThrowsAsync<FormatException>(() => WorkflowRunner.RunAsync(flow, "{"u8.ToArray()));
        Assert.Contains("JSON", broken.Message, StringComparison.Ordinal);

        var badName = new WorkflowFunc(async (e, step) => await step.DoAsync("", () => 1));
        using var answer = await new Engine(badName).CallAsync();
        Assert.Equal("fail", answer.RootElement.GetProperty("next").GetProperty("kind").GetString());
    }
}
