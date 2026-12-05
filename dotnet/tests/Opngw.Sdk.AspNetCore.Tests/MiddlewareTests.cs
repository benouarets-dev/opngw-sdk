using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;

namespace Opngw.Sdk.AspNetCore.Tests;

public class MiddlewareTests
{
    private const string WorkflowCall = """{"version":1,"workflow":"checkout","instance":{"id":"i1","params":2,"created_at":"2026-12-04T09:00:00Z"},"steps":{}}""";

    private static readonly Invocations Handlers = new()
    {
        Token = "s3cret",
        Workflow = new WorkflowFunc(async (e, step) => await step.DoAsync("double", () => e.Decode<int>() * 2)),
        Scheduled = (c, ct) => Task.CompletedTask,
    };

    private static DefaultHttpContext Context(string method, string path, string body = "", string? authorization = "Bearer s3cret")
    {
        var context = new DefaultHttpContext();
        context.Request.Method = method;
        var query = path.IndexOf('?', StringComparison.Ordinal);
        context.Request.Path = query >= 0 ? path[..query] : path;
        if (query >= 0)
        {
            context.Request.QueryString = new QueryString(path[query..]);
        }
        if (authorization is not null)
        {
            context.Request.Headers.Authorization = authorization;
        }
        context.Request.Body = new MemoryStream(Encoding.UTF8.GetBytes(body));
        context.Response.Body = new MemoryStream();
        return context;
    }

    private static string Body(HttpContext context) => Encoding.UTF8.GetString(((MemoryStream)context.Response.Body).ToArray());

    private static async Task<HttpContext> RunAsync(RequestDelegate pipeline, HttpContext context)
    {
        await pipeline(context);
        return context;
    }

    private static RequestDelegate Pipeline(Invocations invocations)
    {
        using var services = new ServiceCollection().BuildServiceProvider();
        var app = new ApplicationBuilder(services);
        app.UseOpngwInvocations(invocations);
        app.Run(context => context.Response.WriteAsync("app"));
        return app.Build();
    }

    [Fact]
    public async Task Answers_invocations_and_passes_the_rest_on()
    {
        var pipeline = Pipeline(Handlers);
        var workflow = await RunAsync(pipeline, Context("POST", Invocations.WorkflowPath, WorkflowCall));
        Assert.Equal(200, workflow.Response.StatusCode);
        Assert.Equal("application/json", workflow.Response.ContentType);
        Assert.Equal("""{"steps":[{"name":"double","output":4}],"next":{"kind":"complete","output":4}}""", Body(workflow));

        var fired = await RunAsync(pipeline, Context("POST", Invocations.ScheduledPath, """{"cron":"* * * * *"}"""));
        Assert.Equal("""{"ok":true}""", Body(fired));

        var refused = await RunAsync(pipeline, Context("POST", Invocations.ScheduledPath, "{}", "Bearer nope"));
        Assert.Equal(401, refused.Response.StatusCode);

        var tooLarge = await RunAsync(pipeline, Context("POST", Invocations.ScheduledPath, new string(' ', (1 << 20) + 10)));
        Assert.Equal(413, tooLarge.Response.StatusCode);

        var noHandler = await RunAsync(pipeline, Context("POST", Invocations.QueuePath, "{}"));
        Assert.Equal(501, noHandler.Response.StatusCode);
        using (var doc = JsonDocument.Parse(Body(noHandler)))
        {
            Assert.Equal("no_handler", doc.RootElement.GetProperty("error").GetProperty("code").GetString());
        }

        Assert.Equal("app", Body(await RunAsync(pipeline, Context("GET", "/"))));
        Assert.Equal("app", Body(await RunAsync(pipeline, Context("GET", Invocations.WorkflowPath))));
        // Without a host the object paths are the application's.
        Assert.Equal("app", Body(await RunAsync(pipeline, Context("POST", Invocations.ObjectsPath + "/C/x/rpc/y"))));
    }

    private sealed class Host : IObjectHost
    {
        public InvocationRequest? Last { get; private set; }

        public Task<InvocationResponse> HandleAsync(InvocationRequest request, CancellationToken cancellationToken = default)
        {
            Last = request;
            return Task.FromResult(new InvocationResponse(201, "object"u8.ToArray()) { Headers = [new("content-type", "text/plain"), new("x-extra", "1")] });
        }
    }

    [Fact]
    public async Task Object_calls_with_the_token_go_to_the_host()
    {
        var host = new Host();
        var pipeline = Pipeline(new Invocations { Token = "s3cret", Objects = host });
        var answer = await RunAsync(pipeline, Context("POST", Invocations.ObjectsPath + "/Counter/abc/rpc/inc?x=1", """{"args":[]}"""));
        Assert.Equal(201, answer.Response.StatusCode);
        Assert.Equal("object", Body(answer));
        Assert.Equal("1", answer.Response.Headers["x-extra"].ToString());
        Assert.Equal(Invocations.ObjectsPath + "/Counter/abc/rpc/inc?x=1", host.Last!.Path);
        Assert.Equal("""{"args":[]}""", Encoding.UTF8.GetString(host.Last.Body.Span));
        Assert.Equal("Bearer s3cret", host.Last.Header("Authorization"));
        Assert.Equal("app", Body(await RunAsync(pipeline, Context("POST", Invocations.ObjectsPath + "/Counter/abc/rpc/inc", "{}", null))));
    }

    [Fact]
    public async Task Middleware_without_the_builder()
    {
        var passed = false;
        var middleware = new OpngwInvocationsMiddleware(_ =>
        {
            passed = true;
            return Task.CompletedTask;
        }, Handlers);
        await middleware.InvokeAsync(Context("GET", "/health"));
        Assert.True(passed);
        passed = false;
        var context = Context("POST", Invocations.WorkflowPath, WorkflowCall);
        await middleware.InvokeAsync(context);
        Assert.False(passed);
        Assert.Equal(200, context.Response.StatusCode);
    }

    private static string RepositoryRoot()
    {
        for (var dir = new DirectoryInfo(AppContext.BaseDirectory); dir is not null; dir = dir.Parent)
        {
            if (File.Exists(Path.Combine(dir.FullName, "parity.toml")))
            {
                return dir.FullName;
            }
        }
        throw new InvalidOperationException("no parity.toml above the tests");
    }

    [Fact]
    public async Task Identity_of_a_request()
    {
        using var vectors = JsonDocument.Parse(await File.ReadAllTextAsync(Path.Combine(RepositoryRoot(), "testdata", "identity.json")));
        var root = vectors.RootElement;
        var ok = root.GetProperty("cases").EnumerateArray().First(c => c.GetProperty("expect").GetString() == "ok");
        var options = new VerifyIdentityOptions
        {
            Keys = StaticIdentityKeys.FromJson(root.GetProperty("jwks").GetRawText()),
            Audience = root.GetProperty("audience").GetString()!,
            Now = DateTimeOffset.FromUnixTimeSeconds(ok.GetProperty("now").GetInt64()),
        };
        var context = Context("GET", "/me");
        context.Request.Headers[Identity.Header] = ok.GetProperty("token").GetString();
        var identity = await context.Request.IdentityOfAsync(options);
        Assert.False(string.IsNullOrEmpty(identity.Subject));
        var missing = await Assert.ThrowsAsync<IdentityException>(() => Context("GET", "/me").Request.IdentityOfAsync(options));
        Assert.Equal("missing", missing.Reason);
    }
}
