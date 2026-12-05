using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Opngw.Sdk;

/// <summary>An address, like Cloudflare's <c>EmailAddress</c>. Without a
/// <see cref="Name"/> it is sent as <see cref="Email"/> alone, which may then also be
/// <c>"Shop &lt;noreply@example.com&gt;"</c>; a string converts to one.</summary>
public sealed record EmailAddress(string Email, string? Name = null)
{
    /// <summary>An address without a display name.</summary>
    public static implicit operator EmailAddress(string email) => new(email);

    /// <summary>An address without a display name.</summary>
    public static EmailAddress FromString(string email) => new(email);
}

/// <summary>The dispositions of an <see cref="Attachment"/>.</summary>
public static class EmailDisposition
{
    /// <summary>A file to download (the default).</summary>
    public const string Attachment = "attachment";

    /// <summary>A part the HTML references as <c>cid:</c> (needs a content id).</summary>
    public const string Inline = "inline";
}

/// <summary>A file attached to an <see cref="EmailMessageBuilder"/>, like Cloudflare's; the SDK
/// base64-encodes <see cref="Content"/>.</summary>
public sealed record Attachment(byte[] Content, string Filename, string Type)
{
    /// <summary><see cref="EmailDisposition.Attachment"/> (the default) or
    /// <see cref="EmailDisposition.Inline"/> (with <see cref="ContentId"/>).</summary>
    public string Disposition { get; init; } = EmailDisposition.Attachment;

    /// <summary>The id the HTML references as <c>cid:</c>; required for inline parts.</summary>
    public string? ContentId { get; init; }
}

/// <summary>Cloudflare's message builder: opngw builds, signs and sends the MIME message. At
/// least one recipient in <see cref="To"/>, <see cref="Cc"/> or <see cref="Bcc"/> (together at
/// most 50), <see cref="Text"/>, <see cref="Html"/> or both, at most 32 attachments, custom
/// headers by Cloudflare's rules (opngw ADR-0117 §5).</summary>
public sealed record EmailMessageBuilder
{
    /// <summary>The sender.</summary>
    public required EmailAddress From { get; init; }

    /// <summary>The recipients.</summary>
    public IReadOnlyList<EmailAddress>? To { get; init; }

    /// <summary>The copy recipients.</summary>
    public IReadOnlyList<EmailAddress>? Cc { get; init; }

    /// <summary>The blind copy recipients.</summary>
    public IReadOnlyList<EmailAddress>? Bcc { get; init; }

    /// <summary>Where replies go.</summary>
    public EmailAddress? ReplyTo { get; init; }

    /// <summary>The subject (1–998 characters).</summary>
    public required string Subject { get; init; }

    /// <summary>The plain-text body.</summary>
    public string? Text { get; init; }

    /// <summary>The HTML body.</summary>
    public string? Html { get; init; }

    /// <summary>Custom headers (<c>X-…</c>, <c>In-Reply-To</c>, <c>References</c>, …).</summary>
    public IReadOnlyDictionary<string, string>? Headers { get; init; }

    /// <summary>Attached files (at most 32).</summary>
    public IReadOnlyList<Attachment>? Attachments { get; init; }

    /// <summary>opngw: one-click unsubscribe (RFC 8058) for a message with exactly one recipient.</summary>
    public bool Unsubscribe { get; init; }

    /// <summary>opngw: sends the message at most once per key (1–255 characters) within 24 hours.</summary>
    public string? IdempotencyKey { get; init; }
}

/// <summary>A raw MIME message (Cloudflare's <c>EmailMessage(from, to, raw)</c>):
/// <see cref="From"/> is the envelope sender and must equal the address of the <c>From</c>
/// header, <see cref="To"/> the envelope recipients.</summary>
public sealed record RawEmail(string From, IReadOnlyList<string> To, byte[] Raw)
{
    /// <summary>opngw: sends the message at most once per key (1–255 characters) within 24 hours.</summary>
    public string? IdempotencyKey { get; init; }
}

/// <summary>What a send returns, as Cloudflare's <c>EmailSendResult</c>: the message's
/// <c>Message-ID</c> header (<c>&lt;…@domain&gt;</c>), which <see cref="EmailBinding.StatusAsync"/>
/// takes.</summary>
public sealed record EmailSendResult(string MessageId);

/// <summary>A delivery event of a message (<c>queued</c>, <c>sent</c>, <c>deferred</c>,
/// <c>failed</c>, <c>delivered</c>, <c>bounced</c>, …).</summary>
public sealed record EmailEvent(string Id, string Type, string CreatedAt, string? Recipient = null, string? Detail = null);

/// <summary>What <see cref="EmailBinding.StatusAsync"/> returns (opngw's): the message's view
/// with its events.</summary>
public sealed record EmailStatus
{
    /// <summary>The message's states.</summary>
    public const string Queued = "queued";

    /// <summary>A delivery attempt failed; it is retried.</summary>
    public const string Deferred = "deferred";

    /// <summary>Sent.</summary>
    public const string Sent = "sent";

    /// <summary>Delivery failed for good.</summary>
    public const string Failed = "failed";

    /// <summary>opngw's id of the message.</summary>
    public required string Id { get; init; }

    /// <summary><see cref="Queued"/>, <see cref="Deferred"/>, <see cref="Sent"/> or <see cref="Failed"/>.</summary>
    public required string Status { get; init; }

    /// <summary>The envelope sender.</summary>
    public string From { get; init; } = "";

    /// <summary>The envelope recipients.</summary>
    public IReadOnlyList<string> Recipients { get; init; } = [];

    /// <summary>The MIME message's size in bytes.</summary>
    public long Size { get; init; }

    /// <summary>Delivery attempts so far.</summary>
    public long Attempts { get; init; }

    /// <summary>The last attempt's error.</summary>
    public string? LastError { get; init; }

    /// <summary>When it was queued (RFC 3339).</summary>
    public string CreatedAt { get; init; } = "";

    /// <summary>When it was sent (RFC 3339).</summary>
    public string? SentAt { get; init; }

    /// <summary>The delivery events, oldest first.</summary>
    public IReadOnlyList<EmailEvent> Events { get; init; } = [];

    /// <summary>The whole view without its events (newer fields included).</summary>
    public JsonElement View { get; init; }
}

/// <summary>An email binding (kind <c>email</c>), Cloudflare's <c>send_email</c> (opngw ADR-0117
/// §4). The email service's refusals throw <see cref="EmailSendException"/> with Cloudflare's
/// <c>E_*</c> code; a message that does not match the interface throws
/// <see cref="ArgumentException"/> before any request. Thread-safe.
/// <code>
/// var mail = env.Email("mail");
/// var sent = await mail.SendAsync(new EmailMessageBuilder
/// {
///     From = new EmailAddress("noreply@example.com", "Shop"), To = ["a@example.com"], Subject = "Hi", Text = "Hello",
/// });
/// (await mail.StatusAsync(sent.MessageId)).Events;
/// </code></summary>
public sealed partial class EmailBinding
{
    /// <summary>The longest idempotency key.</summary>
    public const int MaxIdempotencyKey = 255;

    private const string IdempotencyHeader = "Idempotency-Key";

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal EmailBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>A <c>Message-ID</c> of opngw's form, <c>&lt;{uuid without dashes}@domain&gt;</c>.</summary>
    [GeneratedRegex(@"^<?([0-9a-fA-F]{32})@[^<>@\s]+>?\z")]
    private static partial Regex OpngwMessageId();

    private string Url(string rest) => $"{_env.BaseUrl(Name, _config.Url)}/v1/email/{Uri.EscapeDataString(Name)}/{rest}";

    private static void WriteAddress(Utf8JsonWriter w, EmailAddress? address, string what)
    {
        if (address is null || string.IsNullOrWhiteSpace(address.Email))
        {
            throw new ArgumentException($"{what} needs an address", nameof(address));
        }
        if (address.Name is null)
        {
            w.WriteStringValue(address.Email);
            return;
        }
        w.WriteStartObject();
        w.WriteString("address", address.Email);
        w.WriteString("name", address.Name);
        w.WriteEndObject();
    }

    private static void WriteAttachment(Utf8JsonWriter w, Attachment? a, int i)
    {
        var what = $"Attachments[{i}]";
        if (a is null)
        {
            throw new ArgumentException($"{what} is null", nameof(a));
        }
        if (a.Content is null)
        {
            throw new ArgumentException($"{what} needs content", nameof(a));
        }
        if (string.IsNullOrEmpty(a.Filename))
        {
            throw new ArgumentException($"{what} needs a filename", nameof(a));
        }
        if (string.IsNullOrEmpty(a.Type))
        {
            throw new ArgumentException($"{what} needs a type", nameof(a));
        }
        if (a.Disposition is not (EmailDisposition.Attachment or EmailDisposition.Inline))
        {
            throw new ArgumentException($"{what}: the disposition is attachment or inline", nameof(a));
        }
        if (a.Disposition == EmailDisposition.Inline && string.IsNullOrEmpty(a.ContentId))
        {
            throw new ArgumentException($"{what}: an inline attachment needs a content id", nameof(a));
        }
        w.WriteStartObject();
        w.WriteString("content", Convert.ToBase64String(a.Content));
        w.WriteString("filename", a.Filename);
        w.WriteString("type", a.Type);
        w.WriteString("disposition", a.Disposition);
        if (a.ContentId is not null)
        {
            w.WriteString("content_id", a.ContentId);
        }
        w.WriteEndObject();
    }

    /// <summary>Cloudflare's builder as the RPC takes it (ADR-0117 §1).</summary>
    private static byte[] BuilderBody(EmailMessageBuilder message)
    {
        var count = (message.To?.Count ?? 0) + (message.Cc?.Count ?? 0) + (message.Bcc?.Count ?? 0);
        if (count == 0)
        {
            throw new ArgumentException("a message needs at least one recipient in To, Cc or Bcc", nameof(message));
        }
        if (message.Subject is null)
        {
            throw new ArgumentException("a message needs a subject", nameof(message));
        }
        return Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WritePropertyName("from");
            WriteAddress(w, message.From, "From");
            foreach (var (name, list) in new[] { ("to", message.To), ("cc", message.Cc), ("bcc", message.Bcc) })
            {
                if (list is null)
                {
                    continue;
                }
                w.WriteStartArray(name);
                foreach (var address in list)
                {
                    WriteAddress(w, address, name);
                }
                w.WriteEndArray();
            }
            if (message.ReplyTo is not null)
            {
                w.WritePropertyName("reply_to");
                WriteAddress(w, message.ReplyTo, "ReplyTo");
            }
            w.WriteString("subject", message.Subject);
            if (message.Text is not null)
            {
                w.WriteString("text", message.Text);
            }
            if (message.Html is not null)
            {
                w.WriteString("html", message.Html);
            }
            if (message.Headers is { Count: > 0 })
            {
                w.WriteStartObject("headers");
                foreach (var (key, value) in message.Headers)
                {
                    if (string.IsNullOrEmpty(key) || value is null)
                    {
                        throw new ArgumentException("headers map names to values", nameof(message));
                    }
                    w.WriteString(key, value);
                }
                w.WriteEndObject();
            }
            if (message.Attachments is { Count: > 0 })
            {
                w.WriteStartArray("attachments");
                for (var i = 0; i < message.Attachments.Count; i++)
                {
                    WriteAttachment(w, message.Attachments[i], i);
                }
                w.WriteEndArray();
            }
            if (message.Unsubscribe)
            {
                w.WriteBoolean("unsubscribe", true);
            }
            w.WriteEndObject();
        });
    }

    private static string? CheckKey(string? key)
    {
        if (key is not null && key.Length is < 1 or > MaxIdempotencyKey)
        {
            throw new ArgumentException("an idempotency key has 1–255 characters", nameof(key));
        }
        return key;
    }

    private async Task<EmailSendResult> PostAsync(string callName, byte[] body, string? key, CancellationToken cancellationToken)
    {
        var call = new RpcCall(HttpMethod.Post, Url(callName), Name) { Content = Transport.JsonContent(body) };
        if (key is not null)
        {
            call.Headers.Add(new(IdempotencyHeader, key));
        }
        JsonDocument? doc;
        try
        {
            doc = await _env.Transport.CallJsonAsync(call, cancellationToken).ConfigureAwait(false);
        }
        catch (TooLargeException error) when (error.Status != 0)
        {
            // The proxy's own size limit, before the email service saw the message.
            throw new EmailSendException(error.Detail, "E_CONTENT_TOO_LARGE", error.Status, Name);
        }
        using (doc)
        {
            return new EmailSendResult(Json.Text(doc!.RootElement, "message_id")
                ?? throw new UnavailableException("the answer has no message_id", "unavailable", 200, Name));
        }
    }

    /// <summary>Sends Cloudflare's message builder and answers once opngw has queued it.
    /// <paramref name="idempotencyKey"/> overrides the message's. Throws
    /// <see cref="EmailSendException"/> with Cloudflare's <c>E_*</c> code
    /// (<see cref="EmailSendException.RetryAfter"/> on <c>E_RATE_LIMIT_EXCEEDED</c>),
    /// <see cref="ArgumentException"/> for a message that does not match the interface (before
    /// any request).</summary>
    public Task<EmailSendResult> SendAsync(EmailMessageBuilder message, string? idempotencyKey = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(message);
        var key = CheckKey(idempotencyKey ?? message.IdempotencyKey);
        return PostAsync("send", BuilderBody(message), key, cancellationToken);
    }

    /// <summary>Sends a raw message (Cloudflare's <c>EmailMessage</c>) through
    /// <see cref="SendRawAsync(string, IReadOnlyList{string}, byte[], string?, CancellationToken)"/>.</summary>
    public Task<EmailSendResult> SendAsync(RawEmail message, string? idempotencyKey = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(message);
        return SendRawAsync(message.From, message.To, message.Raw, idempotencyKey ?? message.IdempotencyKey, cancellationToken);
    }

    /// <summary>Sends a raw MIME message; <paramref name="from"/> must be the address of its
    /// <c>From</c> header.</summary>
    public Task<EmailSendResult> SendRawAsync(string from, IReadOnlyList<string> to, byte[] raw, string? idempotencyKey = null, CancellationToken cancellationToken = default)
    {
        if (raw is null || raw.Length == 0)
        {
            throw new ArgumentException("a raw message is empty", nameof(raw));
        }
        return SendRawAsync(from, to, Encoding.UTF8.GetString(raw), idempotencyKey, cancellationToken);
    }

    /// <summary>Sends a raw MIME message given as text; <paramref name="from"/> must be the
    /// address of its <c>From</c> header.</summary>
    public Task<EmailSendResult> SendRawAsync(string from, IReadOnlyList<string> to, string raw, string? idempotencyKey = null, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(from))
        {
            throw new ArgumentException("a message needs a from address", nameof(from));
        }
        if (to is null || to.Count == 0 || to.Any(string.IsNullOrWhiteSpace))
        {
            throw new ArgumentException("a message needs at least one recipient", nameof(to));
        }
        if (string.IsNullOrEmpty(raw))
        {
            throw new ArgumentException("a raw message is empty", nameof(raw));
        }
        var key = CheckKey(idempotencyKey);
        var body = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            w.WriteString("from", from);
            w.WriteStartArray("recipients");
            foreach (var r in to)
            {
                w.WriteStringValue(r);
            }
            w.WriteEndArray();
            w.WriteString("mime_message", raw);
            w.WriteEndObject();
        });
        return PostAsync("send_raw", body, key, cancellationToken);
    }

    private static string? OptText(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static long OptLong(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var v) && Json.TryGetInt64(v, out var n) ? n : 0;

    /// <summary>opngw's: the message (by its <c>message_id</c> or opngw's id) with its delivery
    /// events; throws <see cref="MessageNotFoundException"/> for an unknown one.</summary>
    public async Task<EmailStatus> StatusAsync(string id, CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrEmpty(id))
        {
            throw ErrorMap.Invalid(Name, "a message id must not be empty");
        }
        var match = OpngwMessageId().Match(id);
        var wanted = match.Success ? match.Groups[1].Value.ToLowerInvariant() : id;
        var call = new RpcCall(HttpMethod.Get, Url("messages/" + Uri.EscapeDataString(wanted)), Name);
        using var doc = await _env.Transport.CallJsonAsync(call, cancellationToken).ConfigureAwait(false);
        var view = doc!.RootElement;
        var events = new List<EmailEvent>();
        if (Json.TryGet(view, "events", out var list) && list.ValueKind == JsonValueKind.Array)
        {
            foreach (var e in list.EnumerateArray())
            {
                if (e.ValueKind == JsonValueKind.Object)
                {
                    events.Add(new EmailEvent(OptText(e, "id") ?? "", OptText(e, "type") ?? "", OptText(e, "created_at") ?? "", OptText(e, "recipient"), OptText(e, "detail")));
                }
            }
        }
        var recipients = new List<string>();
        if (Json.TryGet(view, "recipients", out var rs) && rs.ValueKind == JsonValueKind.Array)
        {
            recipients.AddRange(rs.EnumerateArray().Select(r => r.ValueKind == JsonValueKind.String ? r.GetString()! : r.GetRawText()));
        }
        var rest = Transport.WriteJson(w =>
        {
            w.WriteStartObject();
            if (view.ValueKind == JsonValueKind.Object)
            {
                foreach (var p in view.EnumerateObject())
                {
                    if (p.Name != "events")
                    {
                        p.WriteTo(w);
                    }
                }
            }
            w.WriteEndObject();
        });
        using var restDoc = JsonDocument.Parse(rest);
        return new EmailStatus
        {
            Id = OptText(view, "id") ?? "",
            Status = OptText(view, "status") ?? "",
            From = OptText(view, "from") ?? "",
            Recipients = recipients,
            Size = OptLong(view, "size"),
            Attempts = OptLong(view, "attempts"),
            LastError = OptText(view, "last_error"),
            CreatedAt = OptText(view, "created_at") ?? "",
            SentAt = OptText(view, "sent_at"),
            Events = events,
            View = restDoc.RootElement.Clone(),
        };
    }

    /// <inheritdoc/>
    public override string ToString() => $"EmailBinding({Name})";
}
