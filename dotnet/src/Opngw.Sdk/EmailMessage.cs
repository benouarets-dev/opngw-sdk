using System.Globalization;
using System.Text.Json;

namespace Opngw.Sdk;

// Received mail for a component's email handler (opngw ADR-0111 §6), like Cloudflare Email
// Workers: a routing rule with action: worker sends a message to a component that declares
// triggers.email: true, and the control plane calls POST /.opngw/v1/email with it. The handler
// rejects it, forwards it to verified destinations or replies to its sender; the calls are
// collected and carried out by the control plane after the handler returns.

/// <summary>SPF, DKIM and DMARC of a received message, as the edge checked them.</summary>
public sealed record EmailAuth
{
    /// <summary>The SPF result (<c>pass</c>, <c>fail</c>, …; <c>none</c> without).</summary>
    public string Spf { get; init; } = "none";

    /// <summary>The DKIM result.</summary>
    public string Dkim { get; init; } = "none";

    /// <summary>The DMARC result.</summary>
    public string Dmarc { get; init; } = "none";

    /// <summary>The From domain's DMARC policy (<c>none</c>, <c>quarantine</c>, <c>reject</c>),
    /// when it has one.</summary>
    public string? DmarcPolicy { get; init; }
}

/// <summary>An attachment of a received message (its content is in
/// <see cref="EmailMessage.Raw"/>).</summary>
/// <param name="ContentType">Its MIME type.</param>
/// <param name="Size">Its size in bytes.</param>
/// <param name="Filename">Its file name, when it has one.</param>
public sealed record EmailAttachment(string ContentType, long Size, string? Filename = null);

/// <summary>A reply to a received message's envelope sender: either <see cref="Raw"/> (a whole
/// MIME message whose From is the original recipient) or the structured fields, from which opngw
/// writes the message.</summary>
public sealed record EmailReply
{
    /// <summary>The subject.</summary>
    public string? Subject { get; init; }

    /// <summary>The plain text body.</summary>
    public string? Text { get; init; }

    /// <summary>The HTML body.</summary>
    public string? Html { get; init; }

    /// <summary>Extra header fields.</summary>
    public IReadOnlyDictionary<string, string>? Headers { get; init; }

    /// <summary>A whole MIME message (sent base64-encoded); the other fields are ignored.</summary>
    public ReadOnlyMemory<byte>? Raw { get; init; }
}

/// <summary>One forward of an <see cref="EmailAnswer"/>.</summary>
/// <param name="To">The destination, a verified one of the tenant.</param>
/// <param name="Headers">Extra <c>X-</c> header fields.</param>
public sealed record EmailForward(string To, IReadOnlyDictionary<string, string> Headers);

/// <summary>The answer to <c>POST /.opngw/v1/email</c>; empty means handled with nothing else to
/// do.</summary>
public sealed record EmailAnswer
{
    /// <summary>The reason of a reject (the sender gets <c>550 5.7.1 &lt;reason&gt;</c>).</summary>
    public string? Reject { get; init; }

    /// <summary>The forwards.</summary>
    public IReadOnlyList<EmailForward> Forward { get; init; } = [];

    /// <summary>The reply (at most one).</summary>
    public IReadOnlyList<EmailReply> Reply { get; init; } = [];

    /// <summary>The answer's JSON body: <c>{"reject"?, "forward"?, "reply"?}</c>, <c>{}</c> for
    /// nothing; a reject leaves out the rest.</summary>
    public byte[] ToJson() => Transport.WriteJson(writer =>
    {
        writer.WriteStartObject();
        if (Reject is not null)
        {
            writer.WriteString("reject", Reject);
            writer.WriteEndObject();
            return;
        }
        if (Forward.Count > 0)
        {
            writer.WriteStartArray("forward");
            foreach (var f in Forward)
            {
                writer.WriteStartObject();
                writer.WriteString("to", f.To);
                writer.WriteStartObject("headers");
                foreach (var (name, value) in f.Headers)
                {
                    writer.WriteString(name, value);
                }
                writer.WriteEndObject();
                writer.WriteEndObject();
            }
            writer.WriteEndArray();
        }
        if (Reply.Count > 0)
        {
            writer.WriteStartArray("reply");
            foreach (var r in Reply)
            {
                writer.WriteStartObject();
                if (r.Raw is { } raw)
                {
                    writer.WriteBase64String("raw", raw.Span);
                }
                else
                {
                    if (r.Subject is not null)
                    {
                        writer.WriteString("subject", r.Subject);
                    }
                    if (r.Text is not null)
                    {
                        writer.WriteString("text", r.Text);
                    }
                    if (r.Html is not null)
                    {
                        writer.WriteString("html", r.Html);
                    }
                    if (r.Headers is { Count: > 0 } headers)
                    {
                        writer.WriteStartObject("headers");
                        foreach (var (name, value) in headers)
                        {
                            writer.WriteString(name, value);
                        }
                        writer.WriteEndObject();
                    }
                }
                writer.WriteEndObject();
            }
            writer.WriteEndArray();
        }
        writer.WriteEndObject();
    });
}

/// <summary>A received message, like <c>ForwardableEmailMessage</c> on Workers. Its methods
/// record what the handler decides; <see cref="Answer"/> is the answer to the control plane.
/// Thread-safe.
/// <code>
/// var invocations = new Invocations
/// {
///     Email = (message, ct) =&gt;
///     {
///         if (message.Auth.Dmarc == "fail") { message.SetReject("DMARC failed"); return Task.CompletedTask; }
///         message.Forward("support@example.net", new Dictionary&lt;string, string&gt; { ["X-Ticket"] = "42" });
///         message.Reply(new EmailReply { Subject = $"Re: {message.Subject}", Text = "Thanks, got it." });
///         return Task.CompletedTask;
///     },
/// };
/// </code></summary>
public sealed class EmailMessage
{
    private readonly object _lock = new();
    private readonly List<EmailForward> _forward = [];
    private readonly List<EmailReply> _reply = [];
    private string? _reject;

    /// <summary>A message (for tests); <see cref="FromJson(JsonElement)"/> reads a call.</summary>
    public EmailMessage(string from, string to, ReadOnlyMemory<byte> raw)
    {
        From = from;
        To = to;
        Raw = raw;
        RawSize = raw.Length;
    }

    /// <summary>The envelope sender (<c>""</c> for a bounce).</summary>
    public string From { get; }

    /// <summary>The one recipient this call is for.</summary>
    public string To { get; }

    /// <summary>The whole message as received.</summary>
    public ReadOnlyMemory<byte> Raw { get; }

    /// <summary>The size of <see cref="Raw"/> in bytes.</summary>
    public long RawSize { get; init; }

    /// <summary>The header fields in order, as name and value.</summary>
    public IReadOnlyList<KeyValuePair<string, string>> Headers { get; init; } = [];

    /// <summary>The message's id in opngw's activity log.</summary>
    public string Id { get; init; } = "";

    /// <summary>The routing domain the message came in for.</summary>
    public string Domain { get; init; } = "";

    /// <summary>When the edge received it.</summary>
    public DateTimeOffset? ReceivedAt { get; init; }

    /// <summary>The subject.</summary>
    public string? Subject { get; init; }

    /// <summary>The <c>Message-ID</c> header, with its angle brackets.</summary>
    public string? MessageId { get; init; }

    /// <summary>The plain text body; <see langword="null"/> when the message had none or was
    /// <see cref="Truncated"/>.</summary>
    public string? Text { get; init; }

    /// <summary>The HTML body; <see langword="null"/> when the message had none or was
    /// <see cref="Truncated"/>.</summary>
    public string? Html { get; init; }

    /// <summary>The attachments.</summary>
    public IReadOnlyList<EmailAttachment> Attachments { get; init; } = [];

    /// <summary><see cref="Text"/> and <see cref="Html"/> were left out to keep the call within
    /// 1 MiB; <see cref="Raw"/> is complete.</summary>
    public bool Truncated { get; init; }

    /// <summary>SPF, DKIM and DMARC.</summary>
    public EmailAuth Auth { get; init; } = new();

    /// <summary>Reads the body of <c>POST /.opngw/v1/email</c>; throws
    /// <see cref="FormatException"/> for a body that is not a received message.</summary>
    public static EmailMessage FromJson(JsonElement body)
    {
        if (body.ValueKind != JsonValueKind.Object)
        {
            throw new FormatException("the body is not a received message");
        }
        byte[] raw;
        var rawText = Json.TryGet(body, "raw", out var r) && r.ValueKind == JsonValueKind.String ? r.GetString()! : "";
        try
        {
            raw = Convert.FromBase64String(rawText);
        }
        catch (FormatException error)
        {
            throw new FormatException("raw is not base64", error);
        }
        var headers = new List<KeyValuePair<string, string>>();
        if (Json.TryGet(body, "headers", out var h) && h.ValueKind == JsonValueKind.Array)
        {
            foreach (var pair in h.EnumerateArray())
            {
                if (pair.ValueKind == JsonValueKind.Array && pair.GetArrayLength() == 2)
                {
                    headers.Add(new(Scalar(pair[0]), Scalar(pair[1])));
                }
            }
        }
        var attachments = new List<EmailAttachment>();
        if (Json.TryGet(body, "attachments", out var a) && a.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in a.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.Object)
                {
                    var size = Json.TryGet(item, "size", out var s) && Json.TryGetInt64(s, out var n) ? n : 0;
                    attachments.Add(new EmailAttachment(Json.Text(item, "content_type") ?? "application/octet-stream", size, Json.Text(item, "filename")));
                }
            }
        }
        var auth = Json.TryGet(body, "auth", out var au) && au.ValueKind == JsonValueKind.Object ? au : default;
        DateTimeOffset? received = null;
        if (Json.Text(body, "received_at") is { } at)
        {
            if (!DateTimeOffset.TryParse(at, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var parsed))
            {
                throw new FormatException("received_at is not a time");
            }
            received = parsed.ToUniversalTime();
        }
        var rawSize = Json.TryGet(body, "raw_size", out var rs) && rs.ValueKind == JsonValueKind.Number && rs.TryGetInt64(out var size64) ? size64 : raw.Length;
        return new EmailMessage(Json.Text(body, "from") ?? "", Json.Text(body, "to") ?? "", raw)
        {
            RawSize = rawSize,
            Headers = headers,
            Id = Json.Text(body, "id") ?? "",
            Domain = Json.Text(body, "domain") ?? "",
            ReceivedAt = received,
            Subject = OptionalText(body, "subject"),
            MessageId = OptionalText(body, "message_id"),
            Text = OptionalText(body, "text"),
            Html = OptionalText(body, "html"),
            Attachments = attachments,
            Truncated = Json.TryGet(body, "truncated", out var t) && t.ValueKind == JsonValueKind.True,
            Auth = new EmailAuth
            {
                Spf = Json.Text(auth, "spf") ?? "none",
                Dkim = Json.Text(auth, "dkim") ?? "none",
                Dmarc = Json.Text(auth, "dmarc") ?? "none",
                DmarcPolicy = Json.Text(auth, "dmarc_policy"),
            },
        };
    }

    /// <summary>Reads the UTF-8 JSON body of <c>POST /.opngw/v1/email</c>; throws
    /// <see cref="FormatException"/> for a body that is not a received message.</summary>
    public static EmailMessage FromJson(ReadOnlySpan<byte> utf8)
    {
        try
        {
            var reader = new Utf8JsonReader(utf8);
            using var doc = JsonDocument.ParseValue(ref reader);
            return FromJson(doc.RootElement);
        }
        catch (JsonException error)
        {
            throw new FormatException("the body is not a received message: " + error.Message, error);
        }
    }

    private static string Scalar(JsonElement value) =>
        value.ValueKind == JsonValueKind.String ? value.GetString()! : value.GetRawText();

    /// <summary>A string property, also when empty; <see langword="null"/> otherwise.</summary>
    private static string? OptionalText(JsonElement obj, string name) =>
        Json.TryGet(obj, name, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString() : null;

    /// <summary>The first value of the header field <paramref name="name"/> (case-insensitive).</summary>
    public string? Header(string name)
    {
        foreach (var (key, value) in Headers)
        {
            if (string.Equals(key, name, StringComparison.OrdinalIgnoreCase))
            {
                return value;
            }
        }
        return null;
    }

    /// <summary>Rejects the message: the sender gets <c>550 5.7.1 &lt;reason&gt;</c>; forwards and
    /// the reply are dropped.</summary>
    public void SetReject(string reason)
    {
        ArgumentNullException.ThrowIfNull(reason);
        lock (_lock)
        {
            _reject = reason;
        }
    }

    /// <summary>Forwards the message to <paramref name="rcptTo"/>, a verified destination of the
    /// tenant, with extra <c>X-</c> headers (not <c>X-Opngw-</c>); carried out after the handler
    /// returns. Throws <see cref="ArgumentException"/> for other or invalid headers.</summary>
    public void Forward(string rcptTo, IReadOnlyDictionary<string, string>? headers = null)
    {
        ArgumentNullException.ThrowIfNull(rcptTo);
        var extra = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var (name, value) in headers ?? new Dictionary<string, string>())
        {
            if (!name.StartsWith("x-", StringComparison.OrdinalIgnoreCase) || name.StartsWith("x-opngw-", StringComparison.OrdinalIgnoreCase))
            {
                throw new ArgumentException($"Forward takes only X- headers, not {name}", nameof(headers));
            }
            CheckHeader(name, value);
            extra[name] = value;
        }
        lock (_lock)
        {
            _forward.Add(new EmailForward(rcptTo, extra));
        }
    }

    /// <summary>Replies to the envelope sender, at most once (<see cref="InvalidOperationException"/>
    /// otherwise), through opngw's send queue after the handler returns (never to a bounce, an
    /// automatic message or a sender that failed DMARC).</summary>
    public void Reply(EmailReply reply)
    {
        ArgumentNullException.ThrowIfNull(reply);
        if (reply.Raw is null)
        {
            foreach (var (name, value) in reply.Headers ?? new Dictionary<string, string>())
            {
                CheckHeader(name, value);
            }
        }
        lock (_lock)
        {
            if (_reply.Count > 0)
            {
                throw new InvalidOperationException("Reply can be called once");
            }
            _reply.Add(reply);
        }
    }

    /// <summary>What the calls make; a reject wins over everything else.</summary>
    public EmailAnswer Answer()
    {
        lock (_lock)
        {
            return _reject is not null
                ? new EmailAnswer { Reject = _reject }
                : new EmailAnswer { Forward = [.. _forward], Reply = [.. _reply] };
        }
    }

    private static void CheckHeader(string name, string value)
    {
        if (string.IsNullOrEmpty(name) || name.AsSpan().IndexOfAny(" :\r\n") >= 0 || (value ?? "").AsSpan().IndexOfAny('\r', '\n') >= 0)
        {
            throw new ArgumentException($"header {name} is not valid", nameof(name));
        }
    }
}
