using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace Opngw.Sdk.Dev;

/// <summary>The dev runtime's email binding (opngw ADR-0117 §4, ADR-0108 §8): the calls
/// <c>send</c> and <c>send_raw</c> with the email service's checks and <c>E_*</c> codes, the
/// deprecated call <c>messages</c> (ADR-0108, removed in 0.3.0), the binding's policy as opngw
/// applies it, and every message kept instead of sent: its view, an <c>.eml</c> file under
/// <c>&lt;dir&gt;/email/&lt;binding&gt;/</c> and one log line on standard error.</summary>
internal sealed partial class DevMail
{
    /// <summary>The largest request body the dev runtime takes for a message.</summary>
    public const int MaxEmailBody = 52 << 20;

    // Limits of the email service (opngw ADR-0117 §5).
    public const int MaxMessageBytes = 25 << 20;
    public const int MaxRecipients = 50;
    public const int MaxAttachments = 32;
    public const int MaxHeaderValue = 2048;
    public const int MaxHeadersBytes = 16 * 1024;
    public const int MaxListedHeaders = 20;
    public const int MaxXHeaderName = 100;

    /// <summary>Headers a message may carry besides <c>X-…</c> ones (Cloudflare's allowlist).</summary>
    private static readonly HashSet<string> AllowedHeaders = new(StringComparer.Ordinal)
    {
        "in-reply-to", "references", "thread-index", "thread-topic", "list-unsubscribe", "list-unsubscribe-post",
        "list-id", "list-archive", "list-help", "list-owner", "list-post", "list-subscribe", "precedence",
        "auto-submitted", "content-language", "keywords", "comments", "importance", "priority", "sensitivity",
        "organization", "require-recipient-valid-since", "expires", "reply-by", "archived-at", "otp-token",
    };

    /// <summary>Headers the builder's own fields set.</summary>
    private static readonly HashSet<string> ApiFieldHeaders = new(StringComparer.Ordinal) { "from", "to", "cc", "bcc", "subject", "reply-to" };

    /// <summary>The words some headers take (compared without case).</summary>
    private static readonly Dictionary<string, string[]> HeaderValues = new(StringComparer.Ordinal)
    {
        ["precedence"] = ["bulk", "list", "junk"],
        ["importance"] = ["high", "normal", "low"],
        ["priority"] = ["normal", "non-urgent", "urgent"],
        ["sensitivity"] = ["personal", "private", "company-confidential"],
    };

    [GeneratedRegex("^[\\x21-\\x39\\x3b-\\x7e]+\\z")]
    private static partial Regex HeaderName();

    [GeneratedRegex("^x-[a-z0-9_-]+\\z")]
    private static partial Regex XHeaderName();

    [GeneratedRegex("^<(https://|mailto:)[^<>\\s]+>\\z", RegexOptions.IgnoreCase)]
    private static partial Regex UnsubscribeUri();

    [GeneratedRegex("^[^\\s@<>(),;:\"]+@[^\\s@<>(),;:\"]+\\z")]
    private static partial Regex Address();

    [GeneratedRegex("^\\s*(.*?)\\s*<([^<>]+)>\\s*\\z")]
    private static partial Regex NamedAddress();

    [GeneratedRegex("^[\\x21-\\x39\\x3b-\\x7e]+:")]
    private static partial Regex HeaderLine();

    [GeneratedRegex("^[A-Za-z0-9+/\\s]*={0,2}\\s*\\z")]
    private static partial Regex Base64Text();

    [GeneratedRegex("[^A-Za-z0-9]")]
    private static partial Regex NotAlnum();

    [GeneratedRegex("\\s")]
    private static partial Regex Space();

    [GeneratedRegex("\\r?\\n\\r?\\n")]
    private static partial Regex BlankLine();

    [GeneratedRegex("\\r?\\n")]
    private static partial Regex LineBreak();

    private sealed record Seen(byte[] Body, string Id);

    private sealed record Sent(byte[] Body, JsonObject Answer);

    private readonly string _name;
    private readonly DevBinding _config;
    private readonly string? _dir;
    private readonly DevClock _clock;
    private readonly object _lock = new();
    private readonly Dictionary<string, JsonObject> _views = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Seen> _idempotency = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Sent> _sent = new(StringComparer.Ordinal);
    private readonly Dictionary<string, string> _aliases = new(StringComparer.Ordinal);

    public DevMail(string name, DevBinding config, string? dir, DevClock clock)
    {
        _name = name;
        _config = config;
        _dir = dir;
        _clock = clock;
    }

    /// <summary>Checks an email binding's fields when the runtime starts.</summary>
    public static void CheckBinding(string name, DevBinding b)
    {
        if (!string.IsNullOrEmpty(b.DestinationAddress) && b.AllowedDestinationAddresses is { Count: > 0 })
        {
            throw new ArgumentException($"dev: binding {name}: destination_address and allowed_destination_addresses exclude each other");
        }
    }

    private static DevFailure Refuse(string code, string message, int status = 400) => new(status, code, message);

    private static Reply Json(int status, JsonNode value, IReadOnlyDictionary<string, string>? extra = null)
    {
        var h = new Dictionary<string, string>(StringComparer.Ordinal) { ["content-type"] = "application/json" };
        foreach (var (k, v) in extra ?? new Dictionary<string, string>())
        {
            h[k] = v;
        }
        return new Reply(status, h, DevUtil.WriteBytes(value));
    }

    // --- the RPC ---------------------------------------------------------------------------------

    /// <summary>A call of <c>/v1/email/{name}/…</c>.</summary>
    public Reply Serve(string method, string? tail, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        var call = tail ?? "";
        if (call is "send" or "send_raw")
        {
            DevRuntime.Allow(method, "POST");
            return Send(call == "send_raw", headers, body);
        }
        var parts = call.Split('/');
        if (parts[0] != "messages" || parts.Length > 2)
        {
            throw DevFailure.UnknownCall();
        }
        if (parts.Length == 2)
        {
            DevRuntime.Allow(method, "GET");
            var id = DevUtil.PathUnescape(parts[1]) ?? throw DevFailure.Invalid("the message id is not valid");
            JsonObject? view;
            lock (_lock)
            {
                id = _aliases.GetValueOrDefault(id.ToLowerInvariant(), id);
                view = _views.GetValueOrDefault(id)?.DeepClone().AsObject();
            }
            if (view is null)
            {
                throw new DevFailure(404, "message_not_found", "no message " + id);
            }
            var created = view["created_at"]?.DeepClone();
            view["events"] = new JsonArray(
                new JsonObject { ["id"] = id + "-1", ["type"] = "queued", ["created_at"] = created },
                new JsonObject { ["id"] = id + "-2", ["type"] = "sent", ["created_at"] = created?.DeepClone() });
            return Json(200, view);
        }
        DevRuntime.Allow(method, "POST");
        return Deprecated(headers, body);
    }

    /// <summary><c>POST …/messages</c> (ADR-0108's shape, removed in 0.3.0).</summary>
    private Reply Deprecated(IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (body.Length > MaxEmailBody)
        {
            throw new DevFailure(413, "too_large", "the message is too large");
        }
        var key = headers.GetValueOrDefault("idempotency-key");
        if (key is not null && (key.Length == 0 || key.Length > 255))
        {
            throw DevFailure.Invalid("Idempotency-Key has 1 to 255 characters");
        }
        if (key is not null)
        {
            Seen? seen;
            JsonObject? view = null;
            lock (_lock)
            {
                seen = _idempotency.GetValueOrDefault(key);
                if (seen is not null)
                {
                    view = _views.GetValueOrDefault(seen.Id)?.DeepClone().AsObject();
                }
            }
            if (seen is not null)
            {
                if (!seen.Body.AsSpan().SequenceEqual(body))
                {
                    throw new DevFailure(409, "idempotency_conflict", "the key was used with another message");
                }
                return Json(200, view!, new Dictionary<string, string> { ["idempotent-replayed"] = "true" });
            }
        }
        JsonElement data;
        if (body.Length == 0)
        {
            data = JsonDocument.Parse("{}").RootElement.Clone();
        }
        else
        {
            try
            {
                using var doc = JsonDocument.Parse(body);
                data = doc.RootElement.Clone();
            }
            catch (JsonException)
            {
                throw DevFailure.Invalid("the body is not valid JSON");
            }
        }
        if (data.ValueKind != JsonValueKind.Object)
        {
            throw DevFailure.Invalid("the body is a JSON object");
        }
        if (Prop(data, "from") is not { ValueKind: JsonValueKind.String } from || from.GetString()!.Length == 0)
        {
            throw DevFailure.Invalid("from is required");
        }
        var sender = from.GetString()!;
        var to = AddressList(Prop(data, "to"), "to");
        if (to.Count == 0)
        {
            throw DevFailure.Invalid("to names at least one recipient");
        }
        IReadOnlyList<string> cc = [];
        IReadOnlyList<string> bcc = [];
        var hasRaw = data.TryGetProperty("raw", out var rawValue);
        if (!hasRaw)
        {
            if (Prop(data, "subject") is not { ValueKind: JsonValueKind.String } s || s.GetString()!.Length == 0)
            {
                throw DevFailure.Invalid("subject is required");
            }
            if (Prop(data, "text") is not { ValueKind: JsonValueKind.String } && Prop(data, "html") is not { ValueKind: JsonValueKind.String })
            {
                throw DevFailure.Invalid("a message has text, html or both");
            }
            cc = AddressList(Prop(data, "cc"), "cc");
            bcc = AddressList(Prop(data, "bcc"), "bcc");
        }
        List<string> all = [.. to, .. cc, .. bcc];
        Policy(sender, all, cloudflare: false);
        var id = DevUtil.Uuid4();
        var raw = hasRaw ? B64Decode(rawValue, "raw") : LegacyMime(data, id, sender, to, cc, _clock.Now);
        var kept = Keep(id, sender, all, raw, key, null);
        if (key is not null)
        {
            lock (_lock)
            {
                _idempotency[key] = new Seen((byte[])body.Clone(), id);
            }
        }
        return Json(202, kept);
    }

    /// <summary>Records a message: its view, the <c>.eml</c> file and the log line; returns a copy
    /// of the view.</summary>
    private JsonObject Keep(string id, string sender, List<string> recipients, byte[] raw, string? key, IReadOnlyDictionary<string, string>? extra)
    {
        var now = DevUtil.Iso(_clock.Now.ToUnixTimeMilliseconds());
        var listed = new JsonArray();
        foreach (var r in recipients)
        {
            listed.Add(r);
        }
        var view = new JsonObject
        {
            ["id"] = id,
            ["status"] = "sent",
            ["from"] = sender,
            ["recipients"] = listed,
            ["size"] = raw.Length,
            ["attempts"] = 1,
            ["last_error"] = null,
            ["idempotency_key"] = key,
            ["created_at"] = now,
            ["updated_at"] = now,
            ["sent_at"] = now,
        };
        foreach (var (k, v) in extra ?? new Dictionary<string, string>())
        {
            view[k] = v;
        }
        string? path = null;
        if (_dir is not null)
        {
            var folder = Path.Combine(_dir, "email", _name);
            path = Path.Combine(folder, id + ".eml");
            Directory.CreateDirectory(folder);
            File.WriteAllBytes(path, raw);
        }
        lock (_lock)
        {
            _views[id] = view;
        }
        Console.Error.WriteLine(
            $"opngw dev: email {_name}: {id} from {sender} to {string.Join(", ", recipients)} ({raw.Length.ToString(CultureInfo.InvariantCulture)} bytes){(path is null ? "" : " -> " + path)}");
        return view.DeepClone().AsObject();
    }

    /// <summary><c>send</c> and <c>send_raw</c> (opngw ADR-0117 §1, §2, §5): the email service's
    /// checks and <c>E_*</c> codes, answered <c>{message_id, queued, suppressed_recipients}</c>.</summary>
    private Reply Send(bool raw, IReadOnlyDictionary<string, string> headers, byte[] body)
    {
        if (body.Length > MaxEmailBody)
        {
            throw Refuse("E_CONTENT_TOO_LARGE", "the request is too large", 413);
        }
        var key = headers.GetValueOrDefault("idempotency-key");
        if (key is not null && (key.Length == 0 || key.Length > 255))
        {
            throw Refuse("E_VALIDATION_ERROR", "Idempotency-Key has 1 to 255 characters");
        }
        if (key is not null)
        {
            Sent? seen;
            lock (_lock)
            {
                seen = _sent.GetValueOrDefault(key);
            }
            if (seen is not null)
            {
                if (!seen.Body.AsSpan().SequenceEqual(body))
                {
                    throw Refuse("E_VALIDATION_ERROR", "the key was used for another message", 409);
                }
                return Json(200, seen.Answer.DeepClone(), new Dictionary<string, string> { ["idempotent-replayed"] = "true" });
            }
        }
        JsonElement data;
        try
        {
            using var doc = JsonDocument.Parse(body);
            data = doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            throw Refuse("E_VALIDATION_ERROR", "the body is not valid JSON");
        }
        if (data.ValueKind != JsonValueKind.Object)
        {
            throw Refuse("E_VALIDATION_ERROR", "the body is a JSON object");
        }
        var parsed = raw ? ParseRaw(data) : ParseBuilder(data, _clock.Now);
        var id = DevUtil.Uuid4();
        var simple = id.Replace("-", "", StringComparison.Ordinal);
        var sender = parsed.Sender;
        var headerId = parsed.MessageId ?? $"<{simple}@{sender[(sender.LastIndexOf('@') + 1)..]}>";
        var mime = parsed.Mime(headerId);
        if (mime.Length > MaxMessageBytes)
        {
            throw Refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB");
        }
        Policy(sender, parsed.Recipients, cloudflare: true);
        Keep(id, sender, parsed.Recipients, mime, key, new Dictionary<string, string> { ["message_id"] = headerId });
        var queued = new JsonArray();
        foreach (var r in parsed.Recipients)
        {
            queued.Add(r);
        }
        var answer = new JsonObject
        {
            ["message_id"] = headerId,
            ["queued"] = queued,
            ["suppressed_recipients"] = new JsonArray(),
        };
        lock (_lock)
        {
            _aliases[simple] = id;
            _aliases[headerId.ToLowerInvariant()] = id;
            if (key is not null)
            {
                _sent[key] = new Sent((byte[])body.Clone(), answer.DeepClone().AsObject());
            }
        }
        return Json(200, answer);
    }

    // --- the policy ------------------------------------------------------------------------------

    /// <summary>The binding's policy; <paramref name="cloudflare"/> picks ADR-0117's codes over ADR-0108's.</summary>
    private void Policy(string sender, List<string> recipients, bool cloudflare)
    {
        var senderCode = cloudflare ? "E_SENDER_NOT_VERIFIED" : "from_not_allowed";
        var recipientCode = cloudflare ? "E_RECIPIENT_NOT_ALLOWED" : "destination_not_allowed";
        if (_config.AllowedSenderAddresses is { Count: > 0 } allowed)
        {
            var low = sender.ToLowerInvariant();
            var domain = low[(low.LastIndexOf('@') + 1)..];
            var ok = allowed.Any(a =>
            {
                var al = a.ToLowerInvariant();
                return al == low || (!a.Contains('@', StringComparison.Ordinal) && al == domain);
            });
            if (!ok)
            {
                throw new DevFailure(403, senderCode, sender + " is not an allowed sender");
            }
        }
        if (!string.IsNullOrEmpty(_config.DestinationAddress))
        {
            var fixedAddress = _config.DestinationAddress;
            if (recipients.Any(r => !string.Equals(r, fixedAddress, StringComparison.OrdinalIgnoreCase)))
            {
                throw new DevFailure(403, recipientCode, "every recipient must be " + fixedAddress);
            }
        }
        if (_config.AllowedDestinationAddresses is { Count: > 0 } listed)
        {
            var lows = listed.Select(a => a.ToLowerInvariant()).ToHashSet(StringComparer.Ordinal);
            var refused = recipients.Where(r => !lows.Contains(r.ToLowerInvariant())).ToList();
            if (refused.Count > 0)
            {
                throw new DevFailure(403, recipientCode, "not allowed recipients: " + string.Join(", ", refused));
            }
        }
    }

    // --- Cloudflare's checks ---------------------------------------------------------------------

    private static int Utf8(string s) => Encoding.UTF8.GetByteCount(s);

    private static JsonElement? Prop(JsonElement value, string name) =>
        value.ValueKind == JsonValueKind.Object && value.TryGetProperty(name, out var p) ? p : null;

    private static bool IsNull(JsonElement? value) => value is null || value.Value.ValueKind == JsonValueKind.Null;

    /// <summary>Cloudflare's header rules (opngw ADR-0117 §5).</summary>
    public static void CheckHeaders(JsonElement headers)
    {
        var total = 0;
        var listed = 0;
        var otp = 0;
        var unsubscribe = "";
        var unsubscribePost = false;
        foreach (var e in headers.EnumerateObject())
        {
            var name = e.Name;
            if (!HeaderName().IsMatch(name))
            {
                throw Refuse("E_HEADER_NAME_INVALID", $"invalid header name '{name}'");
            }
            var lower = name.ToLowerInvariant();
            if (ApiFieldHeaders.Contains(lower))
            {
                throw Refuse("E_HEADER_USE_API_FIELD", $"set {name} with the message's own field");
            }
            if (lower.StartsWith("x-", StringComparison.Ordinal))
            {
                if (lower.StartsWith("x-opngw-", StringComparison.Ordinal))
                {
                    throw Refuse("E_HEADER_NOT_ALLOWED", name + ": X-Opngw-* headers are reserved");
                }
                if (!XHeaderName().IsMatch(lower) || Utf8(name) > MaxXHeaderName)
                {
                    throw Refuse("E_HEADER_NAME_INVALID", "invalid header name " + name);
                }
            }
            else if (AllowedHeaders.Contains(lower))
            {
                listed++;
                if (lower == "otp-token")
                {
                    otp++;
                    if (otp > 1)
                    {
                        throw Refuse("E_HEADER_NOT_ALLOWED", "at most one OTP-Token header");
                    }
                }
            }
            else
            {
                throw Refuse("E_HEADER_NOT_ALLOWED", $"header {name} is not allowed");
            }
            if (e.Value.ValueKind != JsonValueKind.String
                || string.IsNullOrWhiteSpace(e.Value.GetString())
                || e.Value.GetString()!.Contains('\r', StringComparison.Ordinal)
                || e.Value.GetString()!.Contains('\n', StringComparison.Ordinal))
            {
                throw Refuse("E_HEADER_VALUE_INVALID", name + ": a value is one non-empty line");
            }
            var value = e.Value.GetString()!;
            var size = Utf8(value);
            if (size > MaxHeaderValue)
            {
                throw Refuse("E_HEADER_VALUE_TOO_LONG", name + ": a value has at most 2048 bytes");
            }
            if (HeaderValues.TryGetValue(lower, out var words) && !words.Contains(value.Trim().ToLowerInvariant()))
            {
                throw Refuse("E_HEADER_VALUE_INVALID", $"{name} is one of {string.Join(", ", words)}");
            }
            if (lower == "list-unsubscribe")
            {
                foreach (var u in value.Split(','))
                {
                    if (!UnsubscribeUri().IsMatch(u.Trim()))
                    {
                        throw Refuse("E_HEADER_VALUE_INVALID", name + " lists <https://…> or <mailto:…> URIs");
                    }
                }
                unsubscribe = value;
            }
            if (lower == "list-unsubscribe-post")
            {
                if (value.Trim() != "List-Unsubscribe=One-Click")
                {
                    throw Refuse("E_HEADER_VALUE_INVALID", name + " is List-Unsubscribe=One-Click");
                }
                unsubscribePost = true;
            }
            total += Utf8(name) + size;
        }
        if (unsubscribePost && !unsubscribe.Contains("<https://", StringComparison.OrdinalIgnoreCase))
        {
            throw Refuse("E_HEADER_VALUE_INVALID", "List-Unsubscribe-Post needs an https List-Unsubscribe");
        }
        if (total > MaxHeadersBytes)
        {
            throw Refuse("E_HEADERS_TOO_LARGE", "custom headers have at most 16 KB together");
        }
        if (listed > MaxListedHeaders)
        {
            throw Refuse("E_HEADERS_TOO_MANY", "at most 20 headers besides X-… ones");
        }
    }

    /// <summary>An address and how a header shows it.</summary>
    private sealed record Addr(string Address, string Shown);

    /// <summary>One address (<c>a@x</c>, <c>Name &lt;a@x&gt;</c> or <c>{address|email, name?}</c>).</summary>
    private static Addr ParseAddress(JsonElement? value, string what)
    {
        string? name = null;
        string address;
        if (value is { ValueKind: JsonValueKind.String } s)
        {
            var text = s.GetString()!;
            var m = NamedAddress().Match(text);
            address = (m.Success ? m.Groups[2].Value : text).Trim();
            if (m.Success && m.Groups[1].Value.Length > 0)
            {
                name = m.Groups[1].Value.Trim('"');
            }
        }
        else if (value is { ValueKind: JsonValueKind.Object } o)
        {
            var a = o.TryGetProperty("address", out var x) ? x : Prop(o, "email");
            if (a is not { ValueKind: JsonValueKind.String } text)
            {
                throw Refuse("E_VALIDATION_ERROR", what + " needs an address");
            }
            address = text.GetString()!.Trim();
            var rawName = Prop(o, "name");
            if (!IsNull(rawName) && rawName!.Value.ValueKind != JsonValueKind.String)
            {
                throw Refuse("E_VALIDATION_ERROR", what + ": name is a string");
            }
            if (rawName is { ValueKind: JsonValueKind.String } n && n.GetString()!.Length > 0)
            {
                name = n.GetString();
            }
        }
        else
        {
            throw Refuse("E_VALIDATION_ERROR", what + " is an address");
        }
        if (!Address().IsMatch(address))
        {
            throw Refuse("E_VALIDATION_ERROR", $"{what}: '{address}' is not an address");
        }
        if (!string.IsNullOrEmpty(name))
        {
            var quoted = name.Replace("\\", "\\\\", StringComparison.Ordinal).Replace("\"", "\\\"", StringComparison.Ordinal);
            return new Addr(address, $"\"{quoted}\" <{address}>");
        }
        return new Addr(address, address);
    }

    private static List<Addr> ParseAddresses(JsonElement? value, string what)
    {
        if (IsNull(value))
        {
            return [];
        }
        List<JsonElement> items = value!.Value.ValueKind == JsonValueKind.Array ? [.. value.Value.EnumerateArray()] : [value.Value];
        return [.. items.Select(v => ParseAddress(v, what))];
    }

    /// <summary>Recipients without repeats (by address, without case): 1 to 50 of them.</summary>
    private static List<string> Distinct(IEnumerable<string> addresses)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var output = addresses.Where(a => seen.Add(a.ToLowerInvariant())).ToList();
        if (output.Count == 0)
        {
            throw Refuse("E_VALIDATION_ERROR", "a message needs at least one recipient");
        }
        if (output.Count > MaxRecipients)
        {
            throw Refuse("E_TOO_MANY_RECIPIENTS", $"at most {MaxRecipients.ToString(CultureInfo.InvariantCulture)} recipients");
        }
        return output;
    }

    /// <summary>A parsed message: sender, recipients, the MIME bytes for a Message-ID, its own Message-ID.</summary>
    private sealed record Parsed(string Sender, List<string> Recipients, Func<string, byte[]> Mime, string? MessageId);

    /// <summary>One MIME part: its header lines and its text.</summary>
    private sealed record Part(IReadOnlyList<string> Head, string Text);

    private static string Wrap76(string encoded)
    {
        var output = new StringBuilder();
        for (var i = 0; i < encoded.Length; i += 76)
        {
            output.Append(encoded, i, Math.Min(76, encoded.Length - i)).Append("\r\n");
        }
        return output.ToString();
    }

    private static Part AttachmentPart(JsonElement value, int i)
    {
        var what = $"attachments[{i.ToString(CultureInfo.InvariantCulture)}]";
        if (value.ValueKind != JsonValueKind.Object)
        {
            throw Refuse("E_VALIDATION_ERROR", what + " is an object");
        }
        if (Prop(value, "filename") is not { ValueKind: JsonValueKind.String } fn || string.IsNullOrWhiteSpace(fn.GetString()))
        {
            throw Refuse("E_VALIDATION_ERROR", what + " needs a filename");
        }
        if (Prop(value, "type") is not { ValueKind: JsonValueKind.String } kind || string.IsNullOrWhiteSpace(kind.GetString()))
        {
            throw Refuse("E_VALIDATION_ERROR", what + " needs a type");
        }
        var disposition = Prop(value, "disposition") is { ValueKind: JsonValueKind.String } d ? d.GetString() : null;
        if (disposition is not ("attachment" or "inline"))
        {
            throw Refuse("E_VALIDATION_ERROR", what + ": disposition is attachment or inline");
        }
        var cid = Prop(value, "content_id") is { ValueKind: JsonValueKind.String } c && c.GetString()!.Length > 0 ? c.GetString() : null;
        if (disposition == "inline" && cid is null)
        {
            throw Refuse("E_VALIDATION_ERROR", what + ": an inline attachment needs a content_id");
        }
        if (Prop(value, "content") is not { ValueKind: JsonValueKind.String } content || !Base64Text().IsMatch(content.GetString()!))
        {
            throw Refuse("E_VALIDATION_ERROR", what + ": content is base64");
        }
        var compact = Space().Replace(content.GetString()!, "");
        byte[] data;
        try
        {
            if (compact.Length % 4 != 0)
            {
                throw new FormatException("padding");
            }
            data = Convert.FromBase64String(compact);
        }
        catch (FormatException)
        {
            throw Refuse("E_VALIDATION_ERROR", what + ": content is base64");
        }
        var safeName = fn.GetString()!.Replace("\"", "", StringComparison.Ordinal);
        List<string> head =
        [
            "Content-Type: " + kind.GetString(),
            $"Content-Disposition: {disposition}; filename=\"{safeName}\"",
        ];
        if (cid is not null)
        {
            head.Add($"Content-ID: <{cid}>");
        }
        head.Add("Content-Transfer-Encoding: base64");
        return new Part(head, Wrap76(Convert.ToBase64String(data)));
    }

    private static string Crlf(string text) => text.Replace("\r\n", "\n", StringComparison.Ordinal).Replace("\n", "\r\n", StringComparison.Ordinal);

    private static byte[] MimeOf(List<string> head, List<Part> parts, string messageId)
    {
        if (parts.Count == 1)
        {
            var p = parts[0];
            List<string> lines = [.. head, .. p.Head];
            return Encoding.UTF8.GetBytes(string.Join("\r\n", lines) + "\r\n\r\n" + Crlf(p.Text));
        }
        var boundary = "opngw-" + NotAlnum().Replace(messageId, "");
        List<string> top = [.. head, $"Content-Type: multipart/mixed; boundary=\"{boundary}\""];
        var output = new StringBuilder(string.Join("\r\n", top)).Append("\r\n\r\n");
        foreach (var p in parts)
        {
            output.Append("--").Append(boundary).Append("\r\n")
                .Append(string.Join("\r\n", p.Head)).Append("\r\n\r\n")
                .Append(Crlf(p.Text)).Append("\r\n");
        }
        output.Append("--").Append(boundary).Append("--\r\n");
        return Encoding.UTF8.GetBytes(output.ToString());
    }

    private static string Date(DateTimeOffset now) =>
        now.UtcDateTime.ToString("ddd, dd MMM yyyy HH':'mm':'ss '+0000'", CultureInfo.InvariantCulture);

    /// <summary>Cloudflare's builder (opngw ADR-0117 §1).</summary>
    private static Parsed ParseBuilder(JsonElement data, DateTimeOffset now)
    {
        var sender = ParseAddress(Prop(data, "from"), "from");
        var to = ParseAddresses(Prop(data, "to"), "to");
        var cc = ParseAddresses(Prop(data, "cc"), "cc");
        var bcc = ParseAddresses(Prop(data, "bcc"), "bcc");
        var recipients = Distinct(to.Concat(cc).Concat(bcc).Select(a => a.Address));
        var replyTo = Prop(data, "reply_to");
        var replyToShown = IsNull(replyTo) ? null : ParseAddress(replyTo, "reply_to").Shown;
        if (Prop(data, "subject") is not { ValueKind: JsonValueKind.String } subjectValue
            || string.IsNullOrWhiteSpace(subjectValue.GetString())
            || subjectValue.GetString()!.Length > 998
            || subjectValue.GetString()!.Contains('\r', StringComparison.Ordinal)
            || subjectValue.GetString()!.Contains('\n', StringComparison.Ordinal))
        {
            throw Refuse("E_VALIDATION_ERROR", "subject is one line of 1–998 characters");
        }
        var subject = subjectValue.GetString()!;
        var bodies = new List<(string Kind, string Text)>();
        foreach (var kind in new[] { "text", "html" })
        {
            var value = Prop(data, kind);
            if (!IsNull(value) && value!.Value.ValueKind != JsonValueKind.String)
            {
                throw Refuse("E_VALIDATION_ERROR", kind + " is a string");
            }
            if (value is { ValueKind: JsonValueKind.String } s && s.GetString()!.Length > 0)
            {
                bodies.Add((kind, s.GetString()!));
            }
        }
        if (bodies.Count == 0)
        {
            throw Refuse("E_VALIDATION_ERROR", "a message needs text or html");
        }
        var rawHeaders = Prop(data, "headers");
        var headers = new List<(string Name, string Value)>();
        if (!IsNull(rawHeaders))
        {
            if (rawHeaders!.Value.ValueKind != JsonValueKind.Object)
            {
                throw Refuse("E_VALIDATION_ERROR", "headers is an object");
            }
            CheckHeaders(rawHeaders.Value);
            headers.AddRange(rawHeaders.Value.EnumerateObject().Select(p => (p.Name, p.Value.GetString()!)));
        }
        var rawAttachments = Prop(data, "attachments");
        List<JsonElement> attachments = [];
        if (!IsNull(rawAttachments))
        {
            if (rawAttachments!.Value.ValueKind != JsonValueKind.Array)
            {
                throw Refuse("E_VALIDATION_ERROR", "attachments is a list");
            }
            attachments = [.. rawAttachments.Value.EnumerateArray()];
        }
        if (attachments.Count > MaxAttachments)
        {
            throw Refuse("E_TOO_MANY_ATTACHMENTS", $"at most {MaxAttachments.ToString(CultureInfo.InvariantCulture)} attachments");
        }
        var parts = bodies
            .Select(b => new Part(
                [$"Content-Type: text/{(b.Kind == "text" ? "plain" : "html")}; charset=utf-8", "Content-Transfer-Encoding: 8bit"],
                b.Text))
            .ToList();
        for (var i = 0; i < attachments.Count; i++)
        {
            parts.Add(AttachmentPart(attachments[i], i));
        }
        var unsubscribe = Prop(data, "unsubscribe");
        if (!IsNull(unsubscribe) && unsubscribe!.Value.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
        {
            throw Refuse("E_VALIDATION_ERROR", "unsubscribe is a boolean");
        }
        if (unsubscribe is { ValueKind: JsonValueKind.True } && recipients.Count != 1)
        {
            throw Refuse("E_VALIDATION_ERROR", "unsubscribe needs exactly one recipient");
        }
        var date = Date(now);
        byte[] Mime(string messageId)
        {
            List<string> head = ["From: " + sender.Shown];
            if (to.Count > 0)
            {
                head.Add("To: " + string.Join(", ", to.Select(a => a.Shown)));
            }
            if (cc.Count > 0)
            {
                head.Add("Cc: " + string.Join(", ", cc.Select(a => a.Shown)));
            }
            if (replyToShown is not null)
            {
                head.Add("Reply-To: " + replyToShown);
            }
            head.Add("Subject: " + subject);
            head.Add("Date: " + date);
            head.Add("Message-ID: " + messageId);
            head.Add("MIME-Version: 1.0");
            head.AddRange(headers.Select(h => h.Name + ": " + h.Value));
            return MimeOf(head, parts, messageId);
        }
        return new Parsed(sender.Address, recipients, Mime, null);
    }

    /// <summary>A raw message <c>{from, recipients, mime_message}</c> (opngw ADR-0117 §2).</summary>
    private static Parsed ParseRaw(JsonElement data)
    {
        if (Prop(data, "from") is not { ValueKind: JsonValueKind.String } from)
        {
            throw Refuse("E_VALIDATION_ERROR", "from is an address");
        }
        var sender = ParseAddress(from, "from").Address;
        if (Prop(data, "recipients") is not { ValueKind: JsonValueKind.Array } listed
            || listed.EnumerateArray().Any(r => r.ValueKind != JsonValueKind.String))
        {
            throw Refuse("E_VALIDATION_ERROR", "recipients is a list of addresses");
        }
        var recipients = Distinct(listed.EnumerateArray().Select(r => ParseAddress(r, "recipients").Address).ToList());
        if (Prop(data, "mime_message") is not { ValueKind: JsonValueKind.String } t || t.GetString()!.Length == 0)
        {
            throw Refuse("E_VALIDATION_ERROR", "mime_message is the MIME message");
        }
        var text = t.GetString()!;
        var raw = Encoding.UTF8.GetBytes(text);
        if (raw.Length > MaxMessageBytes)
        {
            throw Refuse("E_CONTENT_TOO_LARGE", "the message is larger than 25 MiB");
        }
        var head = BlankLine().Split(text, 2)[0];
        var lines = LineBreak().Split(head);
        var valid = HeaderLine().IsMatch(lines[0])
            && lines.All(line => HeaderLine().IsMatch(line) || line.StartsWith(' ') || line.StartsWith('\t'));
        if (!valid)
        {
            throw Refuse("E_VALIDATION_ERROR", "mime_message is not a MIME message");
        }
        var hasFrom = false;
        string? existing = null;
        foreach (var line in lines)
        {
            var low = line.ToLowerInvariant();
            hasFrom = hasFrom || low.StartsWith("from:", StringComparison.Ordinal);
            if (existing is null && low.StartsWith("message-id:", StringComparison.Ordinal))
            {
                existing = line[(line.IndexOf(':', StringComparison.Ordinal) + 1)..].Trim();
            }
        }
        if (!hasFrom)
        {
            throw Refuse("E_FIELD_MISSING", "the message has no From header");
        }
        var own = existing;
        byte[] Mime(string messageId) => own is not null
            ? (byte[])raw.Clone()
            : [.. Encoding.UTF8.GetBytes($"Message-ID: {messageId}\r\n"), .. raw];
        return new Parsed(sender, recipients, Mime, existing);
    }

    // --- ADR-0108's shape ------------------------------------------------------------------------

    private static byte[] B64Decode(JsonElement value, string what)
    {
        if (value.ValueKind != JsonValueKind.String)
        {
            throw DevFailure.Invalid(what + " is base64 text");
        }
        var text = value.GetString()!;
        try
        {
            if (text.Length % 4 != 0)
            {
                throw new FormatException("padding");
            }
            return Convert.FromBase64String(text);
        }
        catch (FormatException)
        {
            throw DevFailure.Invalid(what + " is not valid base64");
        }
    }

    private static List<string> AddressList(JsonElement? value, string what)
    {
        if (IsNull(value))
        {
            return [];
        }
        List<JsonElement>? items = value!.Value.ValueKind switch
        {
            JsonValueKind.String => [value.Value],
            JsonValueKind.Array => [.. value.Value.EnumerateArray()],
            _ => null,
        };
        if (items is null || items.Any(v => v.ValueKind != JsonValueKind.String || v.GetString()!.Length == 0))
        {
            throw DevFailure.Invalid(what + " is an address or a list of addresses");
        }
        return [.. items.Select(v => v.GetString()!)];
    }

    private static byte[] LegacyMime(JsonElement data, string id, string sender, List<string> to, IReadOnlyList<string> cc, DateTimeOffset now)
    {
        List<string> lines = ["From: " + sender, "To: " + string.Join(", ", to)];
        if (cc.Count > 0)
        {
            lines.Add("Cc: " + string.Join(", ", cc));
        }
        if (Prop(data, "reply_to") is { ValueKind: JsonValueKind.String } r)
        {
            lines.Add("Reply-To: " + r.GetString());
        }
        lines.Add("Subject: " + Prop(data, "subject")!.Value.GetString());
        lines.Add("Date: " + Date(now));
        lines.Add($"Message-ID: <{id}@opngw.dev>");
        lines.Add("MIME-Version: 1.0");
        if (Prop(data, "headers") is { ValueKind: JsonValueKind.Object } extra)
        {
            foreach (var p in extra.EnumerateObject())
            {
                lines.Add(p.Name + ": " + (p.Value.ValueKind == JsonValueKind.String ? p.Value.GetString() : Encoding.UTF8.GetString(DevUtil.Compact(p.Value))));
            }
        }
        var parts = new List<Part>();
        foreach (var kind in new[] { "text", "html" })
        {
            if (Prop(data, kind) is { ValueKind: JsonValueKind.String } s)
            {
                var type = kind == "text" ? "text/plain" : "text/html";
                parts.Add(new Part([$"Content-Type: {type}; charset=utf-8", "Content-Transfer-Encoding: 8bit"], Crlf(s.GetString()!)));
            }
        }
        var rawAttachments = Prop(data, "attachments");
        List<JsonElement> attachments = [];
        if (!IsNull(rawAttachments))
        {
            if (rawAttachments!.Value.ValueKind != JsonValueKind.Array)
            {
                throw DevFailure.Invalid("attachments is a list");
            }
            attachments = [.. rawAttachments.Value.EnumerateArray()];
        }
        foreach (var a in attachments)
        {
            if (a.ValueKind != JsonValueKind.Object || Prop(a, "filename") is not { ValueKind: JsonValueKind.String } fn)
            {
                throw DevFailure.Invalid("an attachment has a filename and content");
            }
            var content = B64Decode(Prop(a, "content") ?? default, "an attachment's content");
            var disposition = Prop(a, "disposition") is { ValueKind: JsonValueKind.String } d && d.GetString()!.Length > 0 ? d.GetString() : "attachment";
            var type = Prop(a, "content_type") is { ValueKind: JsonValueKind.String } t && t.GetString()!.Length > 0 ? t.GetString() : "application/octet-stream";
            List<string> head = ["Content-Type: " + type, $"Content-Disposition: {disposition}; filename=\"{fn.GetString()}\""];
            if (Prop(a, "content_id") is { ValueKind: JsonValueKind.String } c && c.GetString()!.Length > 0)
            {
                head.Add($"Content-ID: <{c.GetString()}>");
            }
            head.Add("Content-Transfer-Encoding: base64");
            var encoded = Convert.ToBase64String(content);
            var chunks = new List<string>();
            for (var i = 0; i < encoded.Length; i += 76)
            {
                chunks.Add(encoded.Substring(i, Math.Min(76, encoded.Length - i)));
            }
            parts.Add(new Part(head, string.Join("\r\n", chunks)));
        }
        if (parts.Count == 1 && attachments.Count == 0)
        {
            List<string> single = [.. lines, .. parts[0].Head, "", parts[0].Text];
            return Encoding.UTF8.GetBytes(string.Join("\r\n", single));
        }
        var boundary = "opngw-" + id;
        List<string> output = [.. lines, $"Content-Type: multipart/mixed; boundary=\"{boundary}\"", ""];
        foreach (var p in parts)
        {
            output.Add("--" + boundary);
            output.AddRange(p.Head);
            output.Add("");
            output.Add(p.Text);
        }
        output.Add("--" + boundary + "--");
        output.Add("");
        return Encoding.UTF8.GetBytes(string.Join("\r\n", output));
    }
}
