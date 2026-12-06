using System.Collections.Concurrent;
using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Dev.Tests;

/// <summary>The workflow test engine and the runtime's workflow bindings (python/tests/test_dev.py,
/// dev/dev_test.go and the Java SDK's WorkflowEngineTest).</summary>
public sealed class WorkflowEngineTests
{
    private static readonly DateTimeOffset Start = DateTimeOffset.Parse("2026-12-04T10:00:00Z", CultureInfo.InvariantCulture);

    private static readonly IWorkflow Checkout = new WorkflowFunc(async (e, step) =>
    {
        var id = e.Payload.GetProperty("id").GetString();
        var charged = await step.DoAsync("charge", () => "charged " + id);
        await step.SleepAsync("cool down", TimeSpan.FromHours(1));
        var approved = await step.WaitForEventAsync("approval", "approved", TimeSpan.FromDays(1));
        return new Dictionary<string, object?> { ["charged"] = charged, ["approved"] = approved.Payload };
    });

    private static Dictionary<string, string> NoHeaders() => [];

    private static string Raw(JsonElement? value) => value is { } v ? v.GetRawText() : "<none>";

    [Fact]
    public async Task Workflows_cron_and_the_runtime()
    {
        var fires = new ConcurrentQueue<(string Cron, DateTimeOffset At)>();
        var inv = new Invocations
        {
            Token = "tok",
            Scheduled = (c, _) =>
            {
                fires.Enqueue((c.Cron, c.ScheduledTime));
                return Task.CompletedTask;
            },
            Workflows = new Dictionary<string, IWorkflow> { ["checkout"] = Checkout },
        };
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Clock = DevClock.Virtual(Start),
            Token = "tok",
            Invocations = InvocationHandlers.From(inv),
            Crons = ["*/15 * * * *"],
            Bindings = new Dictionary<string, DevBinding> { ["checkout"] = new(BindingKind.Workflow) },
        });
        using var env = dev.Env();
        var instance = await env.Workflow("checkout").CreateAsync(new WorkflowCreateOptions { Id = "o-1", Params = new { id = "o-1" } });
        await dev.DrainAsync();
        Assert.Equal("waiting", (await instance.StatusAsync()).Status);
        await instance.SendEventAsync("approved", true);
        await dev.DrainAsync();
        var status = await instance.StatusAsync();
        Assert.Equal("complete", status.Status);
        Assert.Equal("""{"charged":"charged o-1","approved":true}""", Raw(status.Output));
        // The clock moved an hour (the sleep): the first tick noted 10:00, the next fires the
        // quarters of the last five minutes only, as opngw catches up.
        await dev.TickAsync();
        await dev.ScheduledAsync("0 3 * * *");
        Assert.Equal(("0 3 * * *", Start.AddHours(1)), fires.Last());
        var kept = dev.Workflow("checkout").Instance("o-1");
        Assert.NotNull(kept);
        Assert.Equal(new[] { "charge", "cool down", "approval" }, kept.Steps.Select(s => s.Name));
        Assert.Throws<ArgumentException>(() => dev.Workflow("nope"));
    }

    [Fact]
    public async Task The_engine_retries_steps()
    {
        var attempts = 0;
        var engine = new WorkflowEngine(new WorkflowFunc(async (e, step) => (object?)await step.DoAsync(
            "flaky",
            () => Interlocked.Increment(ref attempts) < 3 ? throw new InvalidOperationException("not yet") : attempts,
            new StepConfig { Retries = new RetryConfig { Limit = 2, Delay = TimeSpan.FromMinutes(1), Backoff = WorkflowBackoff.Constant } })));
        var start = engine.Clock.Now;
        var instance = await engine.Create().RunAsync();
        Assert.Equal("complete", instance.Status);
        Assert.Equal(3, instance.OutputAs<int>());
        Assert.Equal(TimeSpan.FromMinutes(2), engine.Clock.Now - start);
        var flaky = instance.Steps[0];
        Assert.Equal("complete", flaky.Status);
        Assert.Equal(3, flaky.Attempts);
    }

    [Fact]
    public async Task Steps_that_fail_for_good_and_calls_that_fail()
    {
        Func<int> broken = () => throw new InvalidOperationException("broken");
        var engine = new WorkflowEngine(new WorkflowFunc(async (e, step) =>
            (object?)await step.DoAsync("never", broken, new StepConfig { Retries = new RetryConfig { Limit = 1 } })));
        var i = await engine.Create("i-1").RunAsync();
        Assert.Equal("errored", i.Status);
        Assert.Contains("broken", i.Error, StringComparison.Ordinal);
        Assert.Equal("failed", i.Steps[0].Status);
        Assert.Equal(2, i.Steps[0].Attempts);

        // A caller that keeps failing: the engine retries the call (10 s, 20 s, 40 s), then errors.
        var calls = 0;
        var failing = new WorkflowEngine(new WorkflowEngineOptions
        {
            Clock = DevClock.Virtual(Start),
            Retries = 3,
            Caller = (body, _) =>
            {
                Interlocked.Increment(ref calls);
                return Task.FromResult(new InvocationAnswer(500, "down"u8.ToArray()));
            },
        });
        var f = await failing.Create().RunAsync();
        Assert.Equal("errored", f.Status);
        Assert.Equal("status 500: down", f.Error);
        Assert.Equal(4, calls);
        Assert.Equal(Start.AddSeconds(70), failing.Clock.Now);
        Assert.Throws<ArgumentException>(() => new WorkflowEngine(new WorkflowEngineOptions()));
    }

    [Fact]
    public async Task Events_pause_resume_terminate_and_restart()
    {
        var engine = new WorkflowEngine(new WorkflowEngineOptions
        {
            Clock = DevClock.Virtual(Start),
            Name = "approvals",
            Workflow = new WorkflowFunc(async (e, step) => (object?)(await step.WaitForEventAsync("wait", "go", TimeSpan.FromMinutes(5))).Payload),
        });
        var i = engine.Create("a-1", new Dictionary<string, int> { ["n"] = 1 });
        Assert.Equal("""{"n":1}""", i.Params.GetRawText());
        await i.RunAsync();
        Assert.Equal("waiting", i.Status);
        Assert.Equal((DateTimeOffset?)Start.AddMinutes(5), i.NextAt);
        i.Pause();
        Assert.Equal("paused", i.Status);
        i.SendEvent("go", "early");
        await i.RunAsync();
        Assert.Equal("paused", i.Status);
        i.Resume();
        await i.RunAsync();
        Assert.Equal("complete", i.Status);
        Assert.Equal("\"early\"", Raw(i.Output));
        Assert.Throws<InstanceFinishedException>(() => i.SendEvent("go"));
        Assert.Throws<InstanceFinishedException>(i.Pause);
        i.Restart();
        Assert.Equal("queued", i.Status);
        Assert.Empty(i.Steps);
        await i.RunAsync(timeouts: true);
        Assert.Equal("errored", i.Status);
        Assert.Equal(Start.AddMinutes(5), engine.Clock.Now);
        Assert.Equal("timeout", i.Steps[0].Error);

        var t = engine.Create("a-2");
        t.Terminate();
        Assert.Equal("terminated", t.Status);
        Assert.Null(t.NextAt);
        Assert.Throws<InstanceFinishedException>(t.Terminate);
        Assert.Throws<InstanceExistsException>(() => engine.Create("a-2"));
        Assert.Throws<InvalidRequestException>(() => engine.Create("-bad"));
        Assert.Equal(2, engine.Instances.Count);
        Assert.Null(engine.Instance("zz"));
        Assert.Equal(0, await engine.RunDueAsync());

        // A restart while a call is under way is refused.
        DevWorkflowInstance? slowInstance = null;
        var slow = new WorkflowEngine(new WorkflowEngineOptions
        {
            Caller = (body, _) =>
            {
                var e = Assert.Throws<BusyException>(() => slowInstance!.Restart());
                Assert.Equal(409, e.Status);
                return Task.FromResult(new InvocationAnswer(200, """{"steps":[],"next":{"kind":"complete","output":1}}"""u8.ToArray()));
            },
        });
        slowInstance = slow.Create();
        await slowInstance.CallAsync();
        Assert.Equal("complete", slowInstance.Status);
        Assert.Single(slowInstance.Answers);
    }

    [Fact]
    public async Task The_runtimes_workflow_rpc()
    {
        var bodies = new ConcurrentQueue<string>();
        // Without the workflow in this process, each call reaches the invocations target.
        InvocationHandler target = (call, _) =>
        {
            Assert.Equal(InvocationCall.WorkflowPath, call.Path);
            var text = Encoding.UTF8.GetString(call.Body.Span);
            bodies.Enqueue(text);
            using var doc = JsonDocument.Parse(text);
            if (!doc.RootElement.GetProperty("steps").TryGetProperty("ask", out var ask))
            {
                return Task.FromResult(new InvocationAnswer(200, """{"steps":[],"next":{"kind":"wait","name":"ask","event":"answer"}}"""u8.ToArray()));
            }
            var answer = $$$"""{"steps":[],"next":{"kind":"complete","output":{{{ask.GetProperty("output").GetRawText()}}}}}""";
            return Task.FromResult(new InvocationAnswer(200, Encoding.UTF8.GetBytes(answer)));
        };
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Clock = DevClock.Virtual(Start),
            Invocations = target,
            Bindings = new Dictionary<string, DevBinding> { ["flow"] = new(BindingKind.Workflow) { Workflow = "ask", Retries = 1 } },
        });
        using var env = dev.Env();
        Assert.Equal("""{"flow":{"kind":"workflow","workflow":"ask"}}""", dev.BindingsJson());
        var i = await env.Workflow("flow").CreateAsync(new WorkflowCreateOptions { Id = "q-1", Params = new[] { 1, 2 } });
        await Assert.ThrowsAsync<InstanceExistsException>(() => env.Workflow("flow").CreateAsync(new WorkflowCreateOptions { Id = "q-1" }));
        await dev.DrainAsync();
        Assert.Equal("waiting", (await i.StatusAsync()).Status);
        var first = bodies.First();
        Assert.Contains("\"workflow\":\"ask\"", first, StringComparison.Ordinal);
        Assert.Contains("\"params\":[1,2]", first, StringComparison.Ordinal);
        await i.PauseAsync();
        Assert.Equal("paused", (await i.StatusAsync()).Status);
        await i.ResumeAsync();
        await i.SendEventAsync("answer", new { ok = true });
        await dev.DrainAsync();
        var done = await i.StatusAsync();
        Assert.Equal("complete", done.Status);
        Assert.Equal("""{"ok":true}""", Raw(done.Output));
        await Assert.ThrowsAsync<InstanceFinishedException>(() => i.TerminateAsync());
        await i.RestartAsync();
        await dev.DrainAsync();
        Assert.Equal("waiting", (await i.StatusAsync()).Status);
        await i.TerminateAsync();
        Assert.Equal("terminated", (await i.StatusAsync()).Status);
        Assert.Equal(404, (await dev.AnswerAsync("GET", "/v1/workflow/flow/instances/zz", NoHeaders(), [])).Status);
        Assert.Equal(404, (await dev.AnswerAsync("POST", "/v1/workflow/flow/nope", NoHeaders(), [])).Status);
        Assert.Equal(404, (await dev.AnswerAsync("POST", "/v1/workflow/flow/instances/q-1/nope", NoHeaders(), [])).Status);
        var bad = await dev.AnswerAsync("POST", "/v1/workflow/flow/instances/q-1/events", NoHeaders(), """{"type":""}"""u8.ToArray());
        Assert.Equal(400, bad.Status);
        var finished = await dev.AnswerAsync("POST", "/v1/workflow/flow/instances/q-1/events", NoHeaders(), """{"type":"answer"}"""u8.ToArray());
        Assert.Equal(409, finished.Status);
        Assert.Equal("instance_finished", finished.Headers["x-opngw-error"]);
    }

    [Fact]
    public async Task A_workflow_that_throws_reports_its_error()
    {
        var inv = new Invocations
        {
            Token = "tok",
            Workflow = new WorkflowFunc((e, step) => throw new InvalidOperationException("no stock")),
        };
        await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Clock = DevClock.Virtual(Start),
            Token = "tok",
            Invocations = InvocationHandlers.From(inv),
            Bindings = new Dictionary<string, DevBinding> { ["orders"] = new(BindingKind.Workflow) },
        });
        using var env = dev.Env();
        var i = await env.Workflow("orders").CreateAsync();
        await dev.DrainAsync();
        var s = await i.StatusAsync();
        Assert.Equal("errored", s.Status);
        Assert.NotNull(s.Error);
        Assert.Contains("no stock", s.Error.Message, StringComparison.Ordinal);
    }
}
