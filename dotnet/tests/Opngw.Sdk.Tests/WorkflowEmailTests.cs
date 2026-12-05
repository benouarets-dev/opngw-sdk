using System.Text;
using System.Text.Json;

namespace Opngw.Sdk.Tests;

public class WorkflowEmailTests
{
    private const string MessageId = "<0193aa00bb11cc22dd33ee44ff550066@example.com>";

    private static readonly object Sent = new Dictionary<string, object>
    {
        ["message_id"] = MessageId,
        ["queued"] = new[] { "ada@example.com" },
        ["suppressed_recipients"] = Array.Empty<string>(),
    };

    [Fact]
    public async Task Workflow_binding()
    {
        var proxy = new FakeProxy();
        var created = new List<string>();
        proxy.On("POST", "/v1/workflow/checkout/instances", r =>
        {
            using var body = r.Json();
            if (body.RootElement.TryGetProperty("id", out var taken) && taken.GetString() == "taken")
            {
                return FakeAnswer.Error(409, "instance_exists");
            }
            created.Add(r.JsonText());
            var id = body.RootElement.TryGetProperty("id", out var given) ? given.GetString()! : "generated-uuid";
            return new FakeAnswer(201, new { id, status = "queued" });
        });
        proxy.On("GET", "/v1/workflow/checkout/instances/order-7", FakeAnswer.JsonText("""
            {"id": "order-7", "status": "errored", "output": null, "error": {"name": "Error", "message": "boom"}}
            """));
        proxy.On("GET", "/v1/workflow/checkout/instances/missing", FakeAnswer.Error(404, "instance_not_found"));
        proxy.On("POST", "/v1/workflow/checkout/instances/order-7/", new FakeAnswer(200, new { id = "order-7", status = "paused" }));
        proxy.On("POST", "/v1/workflow/checkout/instances/order-7/events", new FakeAnswer(204));
        proxy.On("POST", "/v1/workflow/checkout/instances/done/", FakeAnswer.Error(409, "instance_finished"));
        using var env = proxy.Env(new Dictionary<string, BindingConfig> { ["checkout"] = new() { Kind = "workflow", Workflow = "checkout" }, ["cache"] = new() { Kind = "sqlite" } });
        var checkout = env.Workflow("checkout");
        Assert.Same(checkout, env.Workflow("checkout"));
        Assert.Throws<WrongKindException>(() => env.Workflow("cache"));
        Assert.Throws<BindingNotFoundException>(() => env.Workflow("nope"));

        var instance = await checkout.CreateAsync(new WorkflowCreateOptions { Id = "order-7", Params = new { order = 7 } });
        Assert.Equal("order-7", instance.Id);
        Assert.Equal("""{"id":"order-7","params":{"order":7}}""", created[^1]);
        Assert.Equal("generated-uuid", (await checkout.CreateAsync()).Id);
        Assert.Equal("{}", created[^1]);
        using (var jsonNull = JsonDocument.Parse("null"))
        {
            await checkout.CreateAsync(new WorkflowCreateOptions { Params = jsonNull.RootElement });
        }
        Assert.Equal("""{"params":null}""", created[^1]);
        await Assert.ThrowsAsync<InstanceExistsException>(() => checkout.CreateAsync(new WorkflowCreateOptions { Id = "taken" }));
        var batch = await checkout.CreateBatchAsync([new() { Id = "taken" }, new() { Id = "b", Params = 1 }]);
        Assert.Equal(["taken", "b"], batch.Select(i => i.Id));
        var before = proxy.Requests.Count;
        foreach (var bad in new[] { "-x", "", new string('a', 101), "a b", "a\n" })
        {
            Assert.False(WorkflowBinding.ValidInstanceId(bad));
            await Assert.ThrowsAsync<InvalidRequestException>(() => checkout.CreateAsync(new WorkflowCreateOptions { Id = bad }));
        }
        Assert.True(WorkflowBinding.ValidInstanceId("A_b-1"));
        Assert.True(WorkflowBinding.ValidInstanceId(new string('a', 100)));
        await Assert.ThrowsAsync<InvalidRequestException>(() => checkout.CreateBatchAsync(Enumerable.Repeat(new WorkflowCreateOptions(), 101)));
        await Assert.ThrowsAsync<TooLargeException>(() => checkout.CreateAsync(new WorkflowCreateOptions { Params = new string('x', 1 << 20) }));
        Assert.Equal(before, proxy.Requests.Count);

        var status = await (await checkout.GetAsync("order-7")).StatusAsync();
        Assert.Equal(new InstanceStatus { Status = InstanceStatusNames.Errored, Error = new InstanceError("Error", "boom") }, status);
        await Assert.ThrowsAsync<InstanceNotFoundException>(() => checkout.GetAsync("missing"));
        foreach (var (action, run) in new (string, Func<Task>)[]
        {
            ("pause", () => instance.PauseAsync()),
            ("resume", () => instance.ResumeAsync()),
            ("terminate", () => instance.TerminateAsync()),
            ("restart", () => instance.RestartAsync()),
        })
        {
            await run();
            Assert.Equal($"/v1/workflow/checkout/instances/order-7/{action}", proxy.Last.Path);
            Assert.Equal("{}", proxy.Last.JsonText());
        }
        await instance.SendEventAsync("approved", new { by = "ops" });
        Assert.Equal("""{"type":"approved","payload":{"by":"ops"}}""", proxy.Last.JsonText());
        await instance.SendEventAsync("ping");
        Assert.Equal("""{"type":"ping"}""", proxy.Last.JsonText());
        await Assert.ThrowsAsync<InvalidRequestException>(() => instance.SendEventAsync(" "));
        await Assert.ThrowsAsync<InvalidRequestException>(() => instance.SendEventAsync(new string('t', 257)));
        var done = await checkout.CreateAsync(new WorkflowCreateOptions { Id = "done" });
        await Assert.ThrowsAsync<InstanceFinishedException>(() => done.PauseAsync());
    }

    [Fact]
    public async Task Workflow_status_output()
    {
        var proxy = new FakeProxy();
        proxy.On("GET", "/v1/workflow/w/instances/a%20b", FakeAnswer.JsonText("""{"id": "x", "status": "complete", "output": {"total": 7}}"""));
        proxy.On("GET", "/v1/workflow/w/instances/odd", FakeAnswer.JsonText("""{"id": "odd", "status": "someNewStatus"}"""));
        using var env = proxy.Env(FakeProxy.Bindings(("w", "workflow")));
        var w = env.Workflow("w");
        // GetAsync checks the id; an instance object from elsewhere keeps its id as it is.
        await Assert.ThrowsAsync<InvalidRequestException>(() => w.GetAsync("a b"));
        var odd = await (await w.GetAsync("odd")).StatusAsync();
        Assert.Equal("someNewStatus", odd.Status);
        Assert.Null(odd.Output);
        Assert.Null(odd.Error);
    }

    private static EmailBinding MailOf(FakeProxy proxy) =>
        proxy.Env(FakeProxy.Bindings(("mail", "email"), ("jobs", "queue"))).Email("mail");

    private static EmailMessageBuilder Simple() => new()
    {
        From = "a@example.com",
        To = ["b@example.com"],
        Subject = "s",
        Text = "t",
    };

    [Fact]
    public async Task Email_builder_send()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/email/mail/send", new FakeAnswer(200, Sent));
        var mail = MailOf(proxy);
        var sent = await mail.SendAsync(new EmailMessageBuilder
        {
            From = new EmailAddress("noreply@example.com", "Shop"),
            To = ["ada@example.com", new EmailAddress("bob@example.com", "Bob")],
            Cc = ["c@example.com"],
            Bcc = [new EmailAddress("d@example.com", "")],
            ReplyTo = new EmailAddress("help@example.com", "Help"),
            Subject = "Receipt",
            Text = "Thanks",
            Html = "<p>Thanks</p>",
            Headers = new Dictionary<string, string> { ["X-Order"] = "7" },
            Attachments =
            [
                new Attachment("hi"u8.ToArray(), "a.txt", "text/plain"),
                new Attachment([0x89, 0x50, 0x4e, 0x47], "logo.png", "image/png") { Disposition = EmailDisposition.Inline, ContentId = "logo" },
            ],
            IdempotencyKey = "order-7",
        });
        Assert.Equal(new EmailSendResult(MessageId), sent);
        var request = proxy.Last;
        Assert.Equal(("POST", "/v1/email/mail/send"), (request.Method, request.Path));
        Assert.Equal("order-7", request.Header("idempotency-key"));
        Assert.Equal(
            """{"from":{"address":"noreply@example.com","name":"Shop"},"to":["ada@example.com",{"address":"bob@example.com","name":"Bob"}],"cc":["c@example.com"],"bcc":[{"address":"d@example.com","name":""}],"reply_to":{"address":"help@example.com","name":"Help"},"subject":"Receipt","text":"Thanks","html":"<p>Thanks</p>","headers":{"X-Order":"7"},"attachments":[{"content":"aGk=","filename":"a.txt","type":"text/plain","disposition":"attachment"},{"content":"iVBORw==","filename":"logo.png","type":"image/png","disposition":"inline","content_id":"logo"}]}""",
            request.Text());
        await mail.SendAsync(Simple() with { Unsubscribe = true, IdempotencyKey = "mine" }, idempotencyKey: "other");
        Assert.Equal("other", proxy.Last.Header("idempotency-key"));
        using var body = proxy.Last.Json();
        Assert.True(body.RootElement.GetProperty("unsubscribe").GetBoolean());
    }

    [Fact]
    public async Task Email_raw_send()
    {
        var proxy = new FakeProxy();
        proxy.On("POST", "/v1/email/mail/send_raw", new FakeAnswer(200, Sent));
        var mail = MailOf(proxy);
        const string mime = "From: a@example.com\r\nTo: b@example.com\r\nSubject: x\r\n\r\nhä\r\n";
        Assert.Equal(new EmailSendResult(MessageId), await mail.SendAsync(new RawEmail("a@example.com", ["b@example.com"], Encoding.UTF8.GetBytes(mime))));
        var first = proxy.Last;
        await mail.SendRawAsync("a@example.com", ["b@example.com", "c@example.com"], mime, idempotencyKey: "k");
        Assert.Equal("/v1/email/mail/send_raw", first.Path);
        using (var doc = first.Json())
        {
            Assert.Equal("a@example.com", doc.RootElement.GetProperty("from").GetString());
            Assert.Equal(["b@example.com"], doc.RootElement.GetProperty("recipients").EnumerateArray().Select(e => e.GetString()));
            Assert.Equal(mime, doc.RootElement.GetProperty("mime_message").GetString());
        }
        Assert.Null(first.Header("idempotency-key"));
        Assert.Equal("k", proxy.Last.Header("idempotency-key"));
        Assert.Contains("\"recipients\":[\"b@example.com\",\"c@example.com\"]", proxy.Last.Text(), StringComparison.Ordinal);
    }

    [Fact]
    public async Task Email_errors()
    {
        var proxy = new FakeProxy();
        var mail = MailOf(proxy);
        foreach (var (status, code) in new[]
        {
            (400, "E_VALIDATION_ERROR"), (400, "E_TOO_MANY_RECIPIENTS"), (400, "E_TOO_MANY_ATTACHMENTS"),
            (400, "E_HEADER_NOT_ALLOWED"), (400, "E_CONTENT_TOO_LARGE"), (400, "E_RECIPIENT_SUPPRESSED"),
            (403, "E_SENDER_NOT_VERIFIED"), (403, "E_RECIPIENT_NOT_ALLOWED"), (403, "E_SENDER_DOMAIN_NOT_AVAILABLE"),
            (409, "E_EMAIL_SENDING_NOT_READY"), (500, "E_INTERNAL_SERVER_ERROR"),
        })
        {
            proxy.On("POST", "/v1/email/mail/send", FakeAnswer.Error(status, code, $"{code} happened"));
            var caught = await Assert.ThrowsAsync<EmailSendException>(() => mail.SendAsync(Simple()));
            Assert.Equal((code, status), (caught.Code, caught.Status));
            Assert.Equal($"{code} happened", caught.Detail);
        }
        var limited = FakeAnswer.Error(429, "E_RATE_LIMIT_EXCEEDED");
        proxy.On("POST", "/v1/email/mail/send_raw", limited with { Headers = new Dictionary<string, string>(limited.Headers!) { ["Retry-After"] = "30" } });
        var limit = await Assert.ThrowsAsync<EmailSendException>(() => mail.SendRawAsync("a@example.com", ["b@example.com"], "x"));
        Assert.Equal(("E_RATE_LIMIT_EXCEEDED", (TimeSpan?)TimeSpan.FromSeconds(30)), (limit.Code, limit.RetryAfter));
        proxy.On("POST", "/v1/email/mail/send", FakeAnswer.Error(413, "too_large"));
        var big = await Assert.ThrowsAsync<EmailSendException>(() => mail.SendAsync(Simple()));
        Assert.Equal(("E_CONTENT_TOO_LARGE", 413), (big.Code, big.Status));
        proxy.On("POST", "/v1/email/mail/send", FakeAnswer.Error(404, "binding_not_found"));
        await Assert.ThrowsAsync<BindingNotFoundException>(() => mail.SendAsync(Simple()));
        proxy.On("POST", "/v1/email/mail/send", new FakeAnswer(503));
        await Assert.ThrowsAsync<UnavailableException>(() => mail.SendAsync(Simple()));
        proxy.On("POST", "/v1/email/mail/send", new FakeAnswer(200, new { queued = Array.Empty<string>() }));
        await Assert.ThrowsAsync<UnavailableException>(() => mail.SendAsync(Simple()));
        Assert.Throws<WrongKindException>(() => proxy.Env(FakeProxy.Bindings(("jobs", "queue"))).Email("jobs"));
    }

    [Fact]
    public async Task Email_argument_errors_before_any_request()
    {
        var proxy = new FakeProxy();
        var mail = MailOf(proxy);
        EmailMessageBuilder[] bad =
        [
            Simple() with { To = null },
            Simple() with { To = [] },
            Simple() with { From = "" },
            Simple() with { From = new EmailAddress("", "x") },
            Simple() with { To = [null!] },
            Simple() with { Subject = null! },
            Simple() with { Headers = new Dictionary<string, string> { ["X-A"] = null! } },
            Simple() with { Attachments = [null!] },
            Simple() with { Attachments = [new Attachment("hi"u8.ToArray(), "", "text/plain")] },
            Simple() with { Attachments = [new Attachment("hi"u8.ToArray(), "a", "")] },
            Simple() with { Attachments = [new Attachment(null!, "a", "t")] },
            Simple() with { Attachments = [new Attachment("hi"u8.ToArray(), "a", "t") { Disposition = "x" }] },
            Simple() with { Attachments = [new Attachment("hi"u8.ToArray(), "a", "t") { Disposition = EmailDisposition.Inline }] },
            Simple() with { IdempotencyKey = new string('k', 256) },
            Simple() with { IdempotencyKey = "" },
        ];
        foreach (var message in bad)
        {
            await Assert.ThrowsAnyAsync<ArgumentException>(() => mail.SendAsync(message));
        }
        await Assert.ThrowsAnyAsync<ArgumentException>(() => mail.SendAsync((EmailMessageBuilder)null!));
        await Assert.ThrowsAnyAsync<ArgumentException>(() => mail.SendRawAsync("", ["b@example.com"], "x"));
        await Assert.ThrowsAnyAsync<ArgumentException>(() => mail.SendRawAsync("a@example.com", [], "x"));
        await Assert.ThrowsAnyAsync<ArgumentException>(() => mail.SendRawAsync("a@example.com", ["b@example.com"], ""));
        await Assert.ThrowsAnyAsync<ArgumentException>(() => mail.SendRawAsync("a@example.com", ["b@example.com"], Array.Empty<byte>()));
        Assert.Empty(proxy.Requests);
    }

    [Fact]
    public async Task Email_status()
    {
        var proxy = new FakeProxy();
        proxy.On("GET", "/v1/email/mail/messages/0193aa00bb11cc22dd33ee44ff550066", FakeAnswer.JsonText("""
            {"id": "0193aa00-bb11-cc22-dd33-ee44ff550066", "status": "sent", "from": "noreply@example.com",
             "recipients": ["ada@example.com"], "size": 512, "attempts": 1, "last_error": null,
             "created_at": "2026-12-05T10:00:00.000Z", "sent_at": "t2", "events": [
               {"id": "e1", "type": "queued", "created_at": "t1"},
               {"id": "e2", "type": "sent", "recipient": "ada@example.com", "detail": "250 ok", "created_at": "t2"}]}
            """));
        proxy.On("GET", "/v1/email/mail/messages/nope", FakeAnswer.Error(404, "message_not_found"));
        var mail = MailOf(proxy);
        var status = await mail.StatusAsync(MessageId);
        Assert.Equal((EmailStatus.Sent, "t2", (string?)null), (status.Status, status.SentAt, status.LastError));
        Assert.Equal(("noreply@example.com", 512L, 1L), (status.From, status.Size, status.Attempts));
        Assert.Equal(["ada@example.com"], status.Recipients);
        Assert.Equal(
            [new EmailEvent("e1", "queued", "t1"), new EmailEvent("e2", "sent", "t2", "ada@example.com", "250 ok")],
            status.Events);
        Assert.False(status.View.TryGetProperty("events", out _));
        Assert.Equal("2026-12-05T10:00:00.000Z", status.View.GetProperty("created_at").GetString());
        var missing = await Assert.ThrowsAsync<MessageNotFoundException>(() => mail.StatusAsync("nope"));
        Assert.IsAssignableFrom<NotFoundException>(missing);
        await Assert.ThrowsAsync<InvalidRequestException>(() => mail.StatusAsync(""));
    }
}
