using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class InvocationsTests
{
    private const string WorkflowCall = """{"version":1,"workflow":"checkout","instance":{"id":"i1","params":2,"created_at":"2026-12-04T09:00:00Z"},"steps":{}}""";

    private static readonly KeyValuePair<string, string>[] Auth = [new("authorization", "Bearer s3cret")];

    private static InvocationRequest Post(string path, string body, IReadOnlyList<KeyValuePair<string, string>>? headers = null) =>
        new("POST", path, headers ?? Auth, Encoding.UTF8.GetBytes(body));

    private static string Text(InvocationResponse answer) => Encoding.UTF8.GetString(answer.Body.Span);

    private static readonly IWorkflow DoubleFlow = new WorkflowFunc(async (e, step) => await step.DoAsync("double", () => e.Decode<int>() * 2));

    private static readonly IWorkflow TripleFlow = new WorkflowFunc(async (e, step) => await step.DoAsync("triple", async () =>
    {
        await Task.Yield();
        return e.Decode<int>() * 3;
    }));

    [Fact]
    public async Task Token_and_request_checks()
    {
        var invocations = new Invocations { Scheduled = (c, ct) => Task.CompletedTask };
        Assert.Null(await invocations.HandleAsync(new InvocationRequest("GET", Invocations.ScheduledPath, Auth, "{}"u8.ToArray())));
        Assert.Null(await invocations.HandleAsync(Post("/other", "{}")));
        Assert.False(Invocations.IsInvocation("GET", Invocations.QueuePath));
        Assert.True(Invocations.IsInvocation("post", Invocations.EmailPath));
        var saved = Environment.GetEnvironmentVariable(Invocations.TokenVariable);
        try
        {
            // No token configured: every invocation is refused.
            Environment.SetEnvironmentVariable(Invocations.TokenVariable, null);
            Assert.Equal(401, (await invocations.HandleAsync(Post(Invocations.ScheduledPath, "{}")))!.Status);
            Environment.SetEnvironmentVariable(Invocations.TokenVariable, "s3cret");
            foreach (var headers in new KeyValuePair<string, string>[][] { [], [new("authorization", "Bearer nope")], [new("authorization", "s3cret")] })
            {
                var refused = (await invocations.HandleAsync(Post(Invocations.ScheduledPath, "{}", headers)))!;
                Assert.Equal(401, refused.Status);
                using var doc = refused.Json();
                Assert.Equal("unauthorized", doc.RootElement.GetProperty("error").GetProperty("code").GetString());
            }
            var notObject = (await invocations.HandleAsync(Post(Invocations.ScheduledPath, "[]", [new("Authorization", "Bearer s3cret")])))!;
            Assert.Equal(400, notObject.Status);
            var tooLarge = (await invocations.HandleAsync(Post(Invocations.ScheduledPath, new string(' ', (1 << 20) + 1))))!;
            Assert.Equal(413, tooLarge.Status);
        }
        finally
        {
            Environment.SetEnvironmentVariable(Invocations.TokenVariable, saved);
        }
        var none = (await new Invocations { Token = "t" }.HandleAsync(Post(Invocations.QueuePath, "{}", [new("authorization", "Bearer t")])))!;
        Assert.Equal(501, none.Status);
        Assert.Equal("""{"error":{"code":"no_handler","message":"this component has no queue handler"}}""", Text(none));
        Assert.Equal("application/json", none.Headers.Single(h => h.Key == "content-type").Value);
    }

    [Fact]
    public async Task Scheduled()
    {
        var fired = new List<ScheduledController>();
        var invocations = new Invocations
        {
            Token = "s3cret",
            Scheduled = (c, ct) =>
            {
                fired.Add(c);
                return c.Cron == "fail" ? throw new InvalidOperationException("cleanup failed") : Task.CompletedTask;
            },
        };
        var answer = (await invocations.HandleAsync(Post(Invocations.ScheduledPath, """{"cron":"*/5 * * * *","scheduled_time":1800000000000}""")))!;
        Assert.Equal((200, """{"ok":true}"""), (answer.Status, Text(answer)));
        Assert.Equal("*/5 * * * *", fired[0].Cron);
        Assert.Equal(1_800_000_000, fired[0].ScheduledTime.ToUnixTimeSeconds());
        var failed = (await invocations.HandleAsync(Post(Invocations.ScheduledPath, """{"cron":"fail"}""")))!;
        Assert.Equal(500, failed.Status);
        Assert.Equal("""{"error":{"code":"failed","message":"cleanup failed"}}""", Text(failed));
    }

    [Fact]
    public async Task Queue()
    {
        var invocations = new Invocations
        {
            Token = "s3cret",
            Queue = async (batch, ct) =>
            {
                await Task.Yield();
                batch.Messages[0].Retry(TimeSpan.FromSeconds(10));
                if (batch.Messages[1].Text() == "boom")
                {
                    throw new InvalidOperationException("boom");
                }
            },
        };
        const string Messages = """[{"id":"a","timestamp":0,"attempts":1,"content_type":"json","body":1},{"id":"b","timestamp":0,"attempts":1,"content_type":"text","body":"%"}]""";
        var call = """{"version":1,"queue":"jobs","messages":%}""".Replace("%", Messages, StringComparison.Ordinal);
        var answer = (await invocations.HandleAsync(Post(Invocations.QueuePath, call.Replace("\"%\"", "\"ok\"", StringComparison.Ordinal))))!;
        Assert.Equal("""{"ack":["b"],"retry":[{"id":"a","delay_seconds":10}]}""", Text(answer));
        var failed = (await invocations.HandleAsync(Post(Invocations.QueuePath, call.Replace("\"%\"", "\"boom\"", StringComparison.Ordinal))))!;
        Assert.Equal(200, failed.Status);
        Assert.Equal("""{"ack":[],"retry":[{"id":"a","delay_seconds":10},{"id":"b"}],"error":"boom"}""", Text(failed));
        Assert.Equal(400, (await invocations.HandleAsync(Post(Invocations.QueuePath, """{"messages":"x"}""")))!.Status);
    }

    [Fact]
    public async Task Workflows()
    {
        var one = new Invocations { Workflow = DoubleFlow, Token = "s3cret" };
        var answer = (await one.HandleAsync(Post(Invocations.WorkflowPath, WorkflowCall)))!;
        Assert.Equal("""{"steps":[{"name":"double","output":4}],"next":{"kind":"complete","output":4}}""", Text(answer));
        var named = new Invocations { Workflows = new Dictionary<string, IWorkflow> { ["checkout"] = TripleFlow, ["other"] = DoubleFlow }, Token = "s3cret" };
        var tripled = (await named.HandleAsync(Post(Invocations.WorkflowPath, WorkflowCall)))!;
        Assert.Equal("""{"steps":[{"name":"triple","output":6}],"next":{"kind":"complete","output":6}}""", Text(tripled));
        var nope = (await named.HandleAsync(Post(Invocations.WorkflowPath, WorkflowCall.Replace("checkout", "nope", StringComparison.Ordinal))))!;
        Assert.Equal(500, nope.Status);
        using (var doc = nope.Json())
        {
            Assert.Equal("no workflow named nope in this component", doc.RootElement.GetProperty("error").GetProperty("message").GetString());
        }
        var version = (await one.HandleAsync(Post(Invocations.WorkflowPath, WorkflowCall.Replace("\"version\":1", "\"version\":9", StringComparison.Ordinal))))!;
        Assert.Equal(500, version.Status);
        Assert.Equal(501, (await new Invocations { Token = "s3cret" }.HandleAsync(Post(Invocations.WorkflowPath, WorkflowCall)))!.Status);
    }

    private static string Mail(string subject) => $$$"""
        {"version": 1, "id": "m1", "from": "alice@example.org", "to": "orders+42@example.com", "domain": "example.com",
         "received_at": "2026-12-04T10:00:00Z", "headers": [["Subject", {{{JsonSerializer.Serialize(subject)}}}]], "subject": "Order 42",
         "message_id": "<abc@example.org>", "text": "hello",
         "attachments": [{"filename": "a.pdf", "content_type": "application/pdf", "size": 3}],
         "raw": "U3ViamVjdDogT3JkZXIgNDINCg0KaGVsbG8=", "raw_size": 26, "truncated": false,
         "auth": {"spf": "pass", "dkim": "pass", "dmarc": "pass", "dmarc_policy": "none"}}
        """;

    private static Task OnMail(EmailMessage message, CancellationToken cancellationToken)
    {
        var subject = message.Header("subject");
        if (subject == "spam")
        {
            message.SetReject("no spam");
            message.Forward("me@example.net");
            return Task.CompletedTask;
        }
        if (subject == "boom")
        {
            throw new InvalidOperationException("mail boom");
        }
        if (subject == "raw")
        {
            message.Reply(new EmailReply { Raw = "Subject: x\r\n\r\nhi"u8.ToArray() });
            return Task.CompletedTask;
        }
        message.Forward("me@example.net", new Dictionary<string, string> { ["X-Ticket"] = message.Raw.Length.ToString(System.Globalization.CultureInfo.InvariantCulture) });
        var refused = Assert.Throws<ArgumentException>(() => message.Forward("x@example.net", new Dictionary<string, string> { ["Subject"] = "no" }));
        Assert.Contains("X- headers", refused.Message, StringComparison.Ordinal);
        Assert.Throws<ArgumentException>(() => message.Forward("x@example.net", new Dictionary<string, string> { ["X-Opngw-Tenant"] = "no" }));
        Assert.Throws<ArgumentException>(() => message.Forward("x@example.net", new Dictionary<string, string> { ["X-Bad"] = "a\r\nb" }));
        message.Reply(new EmailReply
        {
            Subject = $"Re: {message.Subject}",
            Text = $"{message.From}>{message.To}:{message.RawSize}:{message.Auth.Dmarc}",
            Headers = new Dictionary<string, string> { ["X-Ref"] = message.MessageId ?? "" },
        });
        var twice = Assert.Throws<InvalidOperationException>(() => message.Reply(new EmailReply { Text = "twice" }));
        Assert.Contains("once", twice.Message, StringComparison.Ordinal);
        Assert.Equal([new EmailAttachment("application/pdf", 3, "a.pdf")], message.Attachments);
        Assert.Equal(2026, message.ReceivedAt!.Value.Year);
        Assert.Equal(("m1", "example.com", false, "none"), (message.Id, message.Domain, message.Truncated, message.Auth.DmarcPolicy));
        Assert.Equal("hello", message.Text);
        Assert.Null(message.Html);
        return Task.CompletedTask;
    }

    [Fact]
    public async Task Email()
    {
        var invocations = new Invocations { Email = OnMail, Token = "s3cret" };
        async Task<InvocationResponse> Call(string subject) => (await invocations.HandleAsync(Post(Invocations.EmailPath, Mail(subject))))!;

        var answer = await Call("Order 42");
        Assert.Equal(200, answer.Status);
        Assert.Equal(
            """{"forward":[{"to":"me@example.net","headers":{"X-Ticket":"26"}}],"reply":[{"subject":"Re: Order 42","text":"alice@example.org>orders+42@example.com:26:pass","headers":{"X-Ref":"<abc@example.org>"}}]}""",
            Text(answer));
        Assert.Equal("""{"reply":[{"raw":"U3ViamVjdDogeA0KDQpoaQ=="}]}""", Text(await Call("raw")));
        Assert.Equal("""{"reject":"no spam"}""", Text(await Call("spam")));
        var failed = await Call("boom");
        Assert.Equal(500, failed.Status);
        Assert.Contains("mail boom", Text(failed), StringComparison.Ordinal);
        var quiet = new Invocations { Email = (m, ct) => Task.CompletedTask, Token = "s3cret" };
        var nothing = (await quiet.HandleAsync(Post(Invocations.EmailPath, Mail("x"))))!;
        Assert.Equal((200, "{}"), (nothing.Status, Text(nothing)));
        Assert.Equal(501, (await new Invocations { Token = "s3cret" }.HandleAsync(Post(Invocations.EmailPath, Mail("x"))))!.Status);
        Assert.Equal(400, (await quiet.HandleAsync(Post(Invocations.EmailPath, """{"raw":"not base64!"}""")))!.Status);
    }

    private sealed class Host : IObjectHost
    {
        public List<InvocationRequest> Requests { get; } = [];

        public Task<InvocationResponse> HandleAsync(InvocationRequest request, CancellationToken cancellationToken = default)
        {
            Requests.Add(request);
            return Task.FromResult(new InvocationResponse(299, "{}"u8.ToArray()));
        }
    }

    [Fact]
    public async Task Object_calls_go_to_the_host_with_the_token()
    {
        var host = new Host();
        var invocations = new Invocations { Objects = host, Token = "s3cret" };
        var answer = await invocations.HandleAsync(new InvocationRequest("POST", Invocations.ObjectsPath + "/Counter/abc/rpc/x?y=1", Auth, "{}"u8.ToArray()));
        Assert.Equal(299, answer!.Status);
        Assert.True(invocations.IsObjectCall(Invocations.ObjectsPath, "Bearer s3cret"));
        Assert.False(invocations.IsObjectCall(Invocations.ObjectsPath + "x", "Bearer s3cret"));
        // Without the token the path is the application's.
        Assert.Null(await invocations.HandleAsync(new InvocationRequest("GET", Invocations.ObjectsPath + "/x", [], default)));
        Assert.Null(await new Invocations { Token = "s3cret" }.HandleAsync(new InvocationRequest("GET", Invocations.ObjectsPath + "/x", Auth, default)));
        Assert.Single(host.Requests);
    }
}
