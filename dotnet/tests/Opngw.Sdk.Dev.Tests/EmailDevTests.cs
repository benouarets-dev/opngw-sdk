using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk.Dev.Tests;

/// <summary>The dev runtime's email binding (python/tests/test_email_binding.py, dev/email_test.go
/// and the Java SDK's EmailDevTest).</summary>
public sealed class EmailDevTests : IDisposable
{
    private static readonly DateTimeOffset Start = DateTimeOffset.Parse("2026-12-04T10:00:00Z", CultureInfo.InvariantCulture);

    private readonly string _dir = Path.Combine(Path.GetTempPath(), "opngw-dev-mail-" + Guid.NewGuid().ToString("N"));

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

    private static Task<DevRuntime> DevAsync(string? dir = null) => DevRuntime.StartAsync(new DevRuntimeOptions
    {
        Dir = dir,
        Clock = DevClock.Virtual(Start),
        Bindings = new Dictionary<string, DevBinding>
        {
            ["mail"] = new(BindingKind.Email)
            {
                AllowedSenderAddresses = ["noreply@example.com", "example.org"],
                AllowedDestinationAddresses = ["Ada@example.com", "bob@example.com"],
            },
            ["ops"] = new(BindingKind.Email) { DestinationAddress = "ops@example.com" },
            ["open"] = new(BindingKind.Email),
        },
    });

    private static EmailMessageBuilder Simple(string from, string to) => new() { From = from, To = [to], Subject = "Hi", Text = "Hello" };

    private static Dictionary<string, string> NoHeaders() => [];

    private static byte[] JsonBytes(object value) => JsonSerializer.SerializeToUtf8Bytes(value);

    [Fact]
    public async Task Keeps_messages_and_applies_the_policy()
    {
        await using var r = await DevAsync(_dir);
        using var env = r.Env();
        var mail = env.Email("mail");
        var message = new EmailMessageBuilder
        {
            From = new EmailAddress("NoReply@example.com", "Shop"),
            To = ["ada@example.com"],
            Bcc = ["bob@example.com"],
            Subject = "Receipt",
            Text = "Thanks",
            Headers = new Dictionary<string, string> { ["X-Order"] = "7", ["List-Unsubscribe"] = "<https://example.com/u>" },
            Attachments = [new Attachment("hi"u8.ToArray(), "a.txt", "text/plain")],
            IdempotencyKey = "order-7",
        };
        var sent = await mail.SendAsync(message);
        Assert.Matches(new Regex("^<[0-9a-f]{32}@example\\.com>$"), sent.MessageId);
        var status = await mail.StatusAsync(sent.MessageId);
        Assert.Equal(new[] { "ada@example.com", "bob@example.com" }, status.Recipients);
        Assert.Equal(new[] { "queued", "sent" }, status.Events.Select(e => e.Type));
        var eml = await File.ReadAllBytesAsync(Path.Combine(_dir, "email", "mail", status.Id + ".eml"));
        var text = Encoding.UTF8.GetString(eml);
        Assert.Contains("From: \"Shop\" <NoReply@example.com>\r\n", text, StringComparison.Ordinal);
        Assert.Contains("To: ada@example.com\r\n", text, StringComparison.Ordinal);
        Assert.Contains("Message-ID: " + sent.MessageId + "\r\n", text, StringComparison.Ordinal);
        Assert.Contains("Date: Fri, 04 Dec 2026 10:00:00 +0000\r\n", text, StringComparison.Ordinal);
        Assert.Contains("X-Order: 7\r\n", text, StringComparison.Ordinal);
        Assert.DoesNotContain("bob@example.com", text, StringComparison.Ordinal);
        Assert.Contains("Content-Disposition: attachment; filename=\"a.txt\"", text, StringComparison.Ordinal);
        Assert.Contains(Convert.ToBase64String("hi"u8.ToArray()), text, StringComparison.Ordinal);
        Assert.Equal(eml.Length, status.Size);

        Assert.Equal(sent, await mail.SendAsync(message));
        var conflict = await Assert.ThrowsAsync<EmailSendException>(() => mail.SendAsync(Simple("noreply@example.com", "ada@example.com"), "order-7"));
        Assert.Equal(("E_VALIDATION_ERROR", 409), (conflict.Code, conflict.Status));

        const string raw = "From: noreply@example.com\r\nSubject: raw\r\n\r\nbody\r\n";
        var sentRaw = await mail.SendRawAsync("noreply@example.com", ["ada@example.com"], raw);
        var rawStatus = await mail.StatusAsync(sentRaw.MessageId);
        Assert.Equal("Message-ID: " + sentRaw.MessageId + "\r\n" + raw, await File.ReadAllTextAsync(Path.Combine(_dir, "email", "mail", rawStatus.Id + ".eml")));
        const string own = "Message-ID: <own@example.org>\r\nFrom: x@example.org\r\n\r\nbody\r\n";
        Assert.Equal("<own@example.org>", (await mail.SendAsync(new RawEmail("x@example.org", ["bob@example.com"], Encoding.UTF8.GetBytes(own)))).MessageId);

        var sender = await Assert.ThrowsAsync<EmailSendException>(() => mail.SendAsync(Simple("eve@example.net", "ada@example.com")));
        Assert.Equal(("E_SENDER_NOT_VERIFIED", 403), (sender.Code, sender.Status));
        var dest = await Assert.ThrowsAsync<EmailSendException>(() => mail.SendRawAsync("noreply@example.com", ["ada@example.com", "eve@example.com"], raw));
        Assert.Equal(("E_RECIPIENT_NOT_ALLOWED", 403), (dest.Code, dest.Status));
        var ops = env.Email("ops");
        const string mime = "From: x@anywhere.com\r\n\r\nx";
        Assert.NotEmpty((await ops.SendRawAsync("x@anywhere.com", ["OPS@example.com"], mime)).MessageId);
        await Assert.ThrowsAsync<EmailSendException>(() => ops.SendRawAsync("x@anywhere.com", ["other@example.com"], mime));
        await Assert.ThrowsAsync<MessageNotFoundException>(() => mail.StatusAsync("nope"));
    }

    private static Dictionary<string, object?> Builder(params (string Key, object? Value)[] changes)
    {
        var m = new Dictionary<string, object?>
        {
            ["from"] = "a@example.com",
            ["to"] = new[] { "b@example.org" },
            ["subject"] = "Hi",
            ["text"] = "Hello",
        };
        foreach (var (k, v) in changes)
        {
            m[k] = v;
        }
        return m;
    }

    private static async Task<string> CodeAsync(DevRuntime r, string call, object body)
    {
        var reply = await r.AnswerAsync("POST", "/v1/email/open/" + call, NoHeaders(), JsonBytes(body));
        return reply.Status == 200 ? "ok" : reply.Headers["x-opngw-error"];
    }

    private static Dictionary<string, string> AttachmentOf(string content) => new()
    {
        ["content"] = content,
        ["filename"] = "a.txt",
        ["type"] = "text/plain",
        ["disposition"] = "attachment",
    };

    [Fact]
    public async Task Limits_and_header_rules()
    {
        var many = Enumerable.Range(0, 51).Select(i => $"r{i.ToString(CultureInfo.InvariantCulture)}@example.org").ToArray();
        var listed = new Dictionary<string, string>();
        foreach (var n in new[]
        {
            "List-Id", "List-Archive", "List-Help", "List-Owner", "List-Post", "List-Subscribe", "Keywords", "Comments",
            "Organization", "Expires", "Reply-By", "Archived-At", "In-Reply-To", "References", "Thread-Index", "Thread-Topic",
            "Auto-Submitted", "Content-Language", "Require-Recipient-Valid-Since", "OTP-Token",
        })
        {
            listed[n] = "v";
        }
        listed["Precedence"] = "bulk";
        var large = Enumerable.Range(0, 9).ToDictionary(i => $"X-H{i.ToString(CultureInfo.InvariantCulture)}", _ => new string('v', 2000));
        var ok = AttachmentOf("aGk=");
        var big = Convert.ToBase64String(new byte[26 << 20]);
        (Dictionary<string, object?> Body, string Code)[] cases =
        [
            (Builder(("to", many)), "E_TOO_MANY_RECIPIENTS"),
            (Builder(("to", many[..20]), ("cc", many[20..40]), ("bcc", many[40..51])), "E_TOO_MANY_RECIPIENTS"),
            (Builder(("attachments", Enumerable.Repeat(ok, 33).ToArray())), "E_TOO_MANY_ATTACHMENTS"),
            (Builder(("subject", "")), "E_VALIDATION_ERROR"),
            (Builder(("subject", new string('x', 999))), "E_VALIDATION_ERROR"),
            (Builder(("text", "")), "E_VALIDATION_ERROR"),
            (Builder(("to", "not an address")), "E_VALIDATION_ERROR"),
            (Builder(("attachments", new[] { AttachmentOf("*no*") })), "E_VALIDATION_ERROR"),
            (Builder(("attachments", new[] { AttachmentOf("aGk") })), "E_VALIDATION_ERROR"),
            (Builder(("headers", new Dictionary<string, string> { ["Received"] = "x" })), "E_HEADER_NOT_ALLOWED"),
            (Builder(("headers", new Dictionary<string, string> { ["Message-ID"] = "<x@y>" })), "E_HEADER_NOT_ALLOWED"),
            (Builder(("headers", new Dictionary<string, string> { ["X-Opngw-Tenant"] = "x" })), "E_HEADER_NOT_ALLOWED"),
            (Builder(("headers", new Dictionary<string, string> { ["OTP-Token"] = "1", ["otp-token"] = "2" })), "E_HEADER_NOT_ALLOWED"),
            (Builder(("headers", new Dictionary<string, string> { ["Subject"] = "x" })), "E_HEADER_USE_API_FIELD"),
            (Builder(("headers", new Dictionary<string, string> { ["reply-to"] = "x@y.z" })), "E_HEADER_USE_API_FIELD"),
            (Builder(("headers", new Dictionary<string, string> { ["X-A"] = "a\r\nBcc: x@y.z" })), "E_HEADER_VALUE_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["X-A"] = " " })), "E_HEADER_VALUE_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["Importance"] = "extreme" })), "E_HEADER_VALUE_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["List-Unsubscribe"] = "<http://x.test/u>" })), "E_HEADER_VALUE_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["List-Unsubscribe-Post"] = "List-Unsubscribe=One-Click" })), "E_HEADER_VALUE_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["X-A"] = new string('v', 2049) })), "E_HEADER_VALUE_TOO_LONG"),
            (Builder(("headers", new Dictionary<string, string> { ["X-Ä"] = "v" })), "E_HEADER_NAME_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["X-a.b"] = "v" })), "E_HEADER_NAME_INVALID"),
            (Builder(("headers", new Dictionary<string, string> { ["X-" + new string('n', 99)] = "v" })), "E_HEADER_NAME_INVALID"),
            (Builder(("headers", large)), "E_HEADERS_TOO_LARGE"),
            (Builder(("headers", listed)), "E_HEADERS_TOO_MANY"),
            (Builder(("attachments", new[] { AttachmentOf(big) })), "E_CONTENT_TOO_LARGE"),
            (Builder(("unsubscribe", true), ("to", many[..2])), "E_VALIDATION_ERROR"),
        ];
        await using var r = await DevAsync();
        foreach (var (body, code) in cases)
        {
            Assert.Equal(code, await CodeAsync(r, "send", body));
        }
        var headers = new Dictionary<string, string>
        {
            ["List-Unsubscribe"] = "<https://example.com/u>, <mailto:u@example.com>",
            ["List-Unsubscribe-Post"] = "List-Unsubscribe=One-Click",
            ["Precedence"] = "Bulk",
            ["X-Ok_1"] = "v",
        };
        Assert.Equal("ok", await CodeAsync(r, "send", Builder(("to", many[..50]), ("attachments", Enumerable.Repeat(ok, 32).ToArray()), ("headers", headers))));
        foreach (var (recipients, mime, code) in new (string[], string, string)[]
        {
            (["b@example.org"], "no headers here", "E_VALIDATION_ERROR"),
            (["b@example.org"], "Subject: x\r\n\r\nbody", "E_FIELD_MISSING"),
            (many, "From: a@example.com\r\n\r\nx", "E_TOO_MANY_RECIPIENTS"),
        })
        {
            var body = new Dictionary<string, object> { ["from"] = "a@example.com", ["recipients"] = recipients, ["mime_message"] = mime };
            Assert.Equal(code, await CodeAsync(r, "send_raw", body));
        }
        var notJson = await r.AnswerAsync("POST", "/v1/email/open/send", NoHeaders(), "{"u8.ToArray());
        Assert.Equal("E_VALIDATION_ERROR", notJson.Headers["x-opngw-error"]);
        var key = await r.AnswerAsync("POST", "/v1/email/open/send", new Dictionary<string, string> { ["idempotency-key"] = new string('k', 256) }, JsonBytes(Builder()));
        Assert.Equal("E_VALIDATION_ERROR", key.Headers["x-opngw-error"]);
        Assert.Equal(405, (await r.AnswerAsync("GET", "/v1/email/open/send", NoHeaders(), [])).Status);
        Assert.Equal(404, (await r.AnswerAsync("POST", "/v1/email/open/nope", NoHeaders(), [])).Status);
    }

    [Fact]
    public async Task The_deprecated_messages_call()
    {
        await using var r = await DevAsync(_dir);
        var m = new Dictionary<string, object>
        {
            ["from"] = "noreply@example.com",
            ["to"] = "ada@example.com",
            ["cc"] = new[] { "bob@example.com" },
            ["subject"] = "Old",
            ["text"] = "line\nnext",
            ["attachments"] = new[] { new Dictionary<string, string> { ["filename"] = "a.txt", ["content"] = "aGk=" } },
        };
        var body = JsonBytes(m);
        var k1 = new Dictionary<string, string> { ["idempotency-key"] = "k1" };
        var sent = await r.AnswerAsync("POST", "/v1/email/mail/messages", k1, body);
        Assert.Equal(202, sent.Status);
        using var view = JsonDocument.Parse(sent.Body);
        var id = view.RootElement.GetProperty("id").GetString()!;
        Assert.Equal(new[] { "ada@example.com", "bob@example.com" }, view.RootElement.GetProperty("recipients").EnumerateArray().Select(e => e.GetString()));
        var eml = await File.ReadAllTextAsync(Path.Combine(_dir, "email", "mail", id + ".eml"));
        Assert.Contains($"Message-ID: <{id}@opngw.dev>\r\n", eml, StringComparison.Ordinal);
        Assert.Contains("Cc: bob@example.com\r\n", eml, StringComparison.Ordinal);
        Assert.Contains("line\r\nnext", eml, StringComparison.Ordinal);
        Assert.Contains("Content-Type: application/octet-stream", eml, StringComparison.Ordinal);
        var again = await r.AnswerAsync("POST", "/v1/email/mail/messages", k1, body);
        Assert.Equal(200, again.Status);
        Assert.Equal("true", again.Headers["idempotent-replayed"]);
        var conflict = await r.AnswerAsync("POST", "/v1/email/mail/messages", k1, "{}"u8.ToArray());
        Assert.Equal("idempotency_conflict", conflict.Headers["x-opngw-error"]);
        var status = await r.AnswerAsync("GET", "/v1/email/mail/messages/" + id, NoHeaders(), []);
        using (var s = JsonDocument.Parse(status.Body))
        {
            Assert.Equal(2, s.RootElement.GetProperty("events").GetArrayLength());
        }
        m["from"] = "eve@example.net";
        var refused = await r.AnswerAsync("POST", "/v1/email/mail/messages", NoHeaders(), JsonBytes(m));
        Assert.Equal(403, refused.Status);
        Assert.Equal("from_not_allowed", refused.Headers["x-opngw-error"]);
        var rawMessage = new Dictionary<string, string>
        {
            ["from"] = "noreply@example.com",
            ["to"] = "ops@example.com",
            ["raw"] = Convert.ToBase64String("From: x\r\n\r\nx"u8.ToArray()),
        };
        var ops = await r.AnswerAsync("POST", "/v1/email/ops/messages", NoHeaders(), JsonBytes(rawMessage));
        Assert.Equal(202, ops.Status);
        using var opsView = JsonDocument.Parse(ops.Body);
        var opsId = opsView.RootElement.GetProperty("id").GetString()!;
        Assert.Equal("From: x\r\n\r\nx"u8.ToArray(), await File.ReadAllBytesAsync(Path.Combine(_dir, "email", "ops", opsId + ".eml")));
        rawMessage["to"] = "eve@example.com";
        var notOps = await r.AnswerAsync("POST", "/v1/email/ops/messages", NoHeaders(), JsonBytes(rawMessage));
        Assert.Equal("destination_not_allowed", notOps.Headers["x-opngw-error"]);
        Assert.Equal(400, (await r.AnswerAsync("POST", "/v1/email/ops/messages", NoHeaders(), """{"from":"a@b.c"}"""u8.ToArray())).Status);
    }

    [Fact]
    public async Task Destination_fields_exclude_each_other()
    {
        var e = await Assert.ThrowsAsync<ArgumentException>(() => DevRuntime.StartAsync(new DevRuntimeOptions
        {
            Bindings = new Dictionary<string, DevBinding>
            {
                ["mail"] = new(BindingKind.Email) { DestinationAddress = "a@example.com", AllowedDestinationAddresses = ["a@example.com"] },
            },
        }));
        Assert.Contains("exclude each other", e.Message, StringComparison.Ordinal);
    }
}
