using System.Buffers;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>The content types of queue messages.</summary>
public static class QueueContentType
{
    /// <summary>A JSON value (the default for everything but bytes).</summary>
    public const string Json = "json";

    /// <summary>A string.</summary>
    public const string Text = "text";

    /// <summary>Bytes (base64 on the wire).</summary>
    public const string Bytes = "bytes";

    /// <summary>Workers' structured clone: no wire type of its own; sent as <see cref="Bytes"/>
    /// for binary bodies and <see cref="Json"/> otherwise.</summary>
    public const string V8 = "v8";
}

/// <summary>A message to send: bytes (<c>byte[]</c>, <see cref="ReadOnlyMemory{T}"/>; content
/// type <c>bytes</c>), a <see langword="string"/> with <see cref="QueueContentType.Text"/>, or
/// any value <see cref="JsonSerializer"/> writes (<c>json</c>, the default).</summary>
public sealed record QueueMessage
{
    /// <summary>A message with that body.</summary>
    public QueueMessage(object? body) => Body = body;

    /// <summary>The body.</summary>
    public object? Body { get; init; }

    /// <summary><see cref="QueueContentType"/>; <see langword="null"/> picks <c>bytes</c> or
    /// <c>json</c> by the body.</summary>
    public string? ContentType { get; init; }

    /// <summary>How long before the message can be delivered (whole seconds, at most 12 hours).</summary>
    public TimeSpan? Delay { get; init; }
}

/// <summary>Options of <see cref="QueueBinding.SendAsync"/>.</summary>
public sealed record QueueSendOptions
{
    /// <summary><see cref="QueueContentType"/>; <see langword="null"/> picks <c>bytes</c> or
    /// <c>json</c> by the body.</summary>
    public string? ContentType { get; init; }

    /// <summary>How long before the message can be delivered (at most 12 hours).</summary>
    public TimeSpan? Delay { get; init; }
}

/// <summary>Options of <see cref="QueueBinding.PullAsync"/>.</summary>
public sealed record QueuePullOptions
{
    /// <summary>How many messages at most, 1 to 100 (default 10).</summary>
    public int? BatchSize { get; init; }

    /// <summary>How long the messages stay leased before they are delivered again (default 30 s,
    /// at most 12 hours).</summary>
    public TimeSpan? VisibilityTimeout { get; init; }
}

/// <summary>A pulled message to return to the queue after <see cref="Delay"/>.</summary>
/// <param name="LeaseId">The message's <see cref="Message.LeaseId"/>.</param>
/// <param name="Delay">How long before it is delivered again (whole seconds, at most 12 hours).</param>
public sealed record QueueRetry(string LeaseId, TimeSpan? Delay = null);

/// <summary>What <see cref="QueueBinding.AckAsync"/> settled; leases that ran out settle nothing.</summary>
/// <param name="Acked">How many messages it acknowledged.</param>
/// <param name="Retried">How many it returned to the queue.</param>
public sealed record QueueAckResult(int Acked, int Retried);

/// <summary>A delivered message: pulled (<see cref="LeaseId"/> set) or part of a pushed
/// <see cref="MessageBatch"/> (Cloudflare's <c>Message</c>).</summary>
public sealed class Message
{
    private readonly Action<bool, long?>? _decide;

    internal Message(JsonElement wire, Action<bool, long?>? decide)
    {
        _decide = decide;
        Id = global::Opngw.Sdk.Json.TryGet(wire, "id", out var id) ? QueueWire.Scalar(id) : "";
        LeaseId = global::Opngw.Sdk.Json.TryGet(wire, "lease_id", out var lease) && lease.ValueKind == JsonValueKind.String ? lease.GetString() : null;
        var ms = global::Opngw.Sdk.Json.TryGet(wire, "timestamp", out var t) && t.ValueKind == JsonValueKind.Number && t.TryGetDouble(out var d) ? d : 0;
        Timestamp = DateTimeOffset.UnixEpoch.AddMilliseconds(Math.Clamp(ms, -62135596800000d, 253402300799999d));
        Attempts = global::Opngw.Sdk.Json.TryGet(wire, "attempts", out var a) && a.ValueKind == JsonValueKind.Number && a.TryGetInt32(out var n) ? n : 0;
        ContentType = global::Opngw.Sdk.Json.Text(wire, "content_type") ?? QueueContentType.Json;
        Raw = global::Opngw.Sdk.Json.TryGet(wire, "body", out var body) ? body.Clone() : default;
    }

    /// <summary>The message's id.</summary>
    public string Id { get; }

    /// <summary>The lease of a pulled message (for <see cref="QueueBinding.AckAsync"/>); <see langword="null"/> in a pushed batch.</summary>
    public string? LeaseId { get; }

    /// <summary>When it was sent.</summary>
    public DateTimeOffset Timestamp { get; }

    /// <summary>How often it has been delivered, this time included.</summary>
    public int Attempts { get; }

    /// <summary><see cref="QueueContentType"/> of the body.</summary>
    public string ContentType { get; }

    /// <summary>The body as it travelled: the JSON value for <c>json</c>, a JSON string for
    /// <c>text</c> and for <c>bytes</c> (base64).</summary>
    public JsonElement Raw { get; }

    /// <summary>The body: a <see cref="JsonElement"/> for <c>json</c>, a
    /// <see langword="string"/> for <c>text</c>, a <c>byte[]</c> for <c>bytes</c>.</summary>
    public object? Body => ContentType switch
    {
        QueueContentType.Bytes => Bytes(),
        QueueContentType.Text => Text(),
        _ => Raw.ValueKind == JsonValueKind.Undefined ? null : Raw,
    };

    /// <summary>A <c>json</c> message's body mapped to <typeparamref name="T"/> by
    /// <see cref="JsonSerializer"/>.</summary>
    public T? Json<T>(JsonSerializerOptions? options = null) => Raw.Deserialize<T>(options);

    /// <summary>A <c>text</c> message's body (the raw JSON text of other messages).</summary>
    public string Text() => Raw.ValueKind == JsonValueKind.String ? Raw.GetString()! : Raw.ValueKind == JsonValueKind.Undefined ? "" : Raw.GetRawText();

    /// <summary>A <c>bytes</c> message's body (UTF-8 of <see cref="Text"/> for other messages).</summary>
    public byte[] Bytes()
    {
        if (ContentType == QueueContentType.Bytes && Raw.ValueKind == JsonValueKind.String && Raw.TryGetBytesFromBase64(out var bytes))
        {
            return bytes;
        }
        return Encoding.UTF8.GetBytes(Text());
    }

    /// <summary>Acknowledges a message of a pushed batch (the first decision wins).</summary>
    public void Ack() => _decide?.Invoke(true, null);

    /// <summary>Returns a message of a pushed batch to the queue after <paramref name="delay"/>
    /// (<see langword="null"/> or zero: the consumer's <c>retry_delay</c>; at most 12 hours); the
    /// first decision wins.</summary>
    public void Retry(TimeSpan? delay = null)
    {
        if (_decide is null)
        {
            return;
        }
        long? seconds = null;
        if (delay is { } d && d != TimeSpan.Zero)
        {
            seconds = QueueWire.DelaySeconds(null, d);
        }
        _decide(false, seconds);
    }
}

/// <summary>One retried message of a <see cref="QueueAnswer"/>.</summary>
/// <param name="Id">The message's id.</param>
/// <param name="DelaySeconds">The delay before it is delivered again; <see langword="null"/>: the consumer's <c>retry_delay</c>.</param>
public sealed record QueueAnswerRetry(string Id, long? DelaySeconds = null);

/// <summary>A push consumer's answer to <c>POST /.opngw/v1/queue</c> (opngw ADR-0090).</summary>
public sealed record QueueAnswer
{
    /// <summary>The acknowledged messages' ids.</summary>
    public required IReadOnlyList<string> Ack { get; init; }

    /// <summary>The retried messages.</summary>
    public required IReadOnlyList<QueueAnswerRetry> Retry { get; init; }

    /// <summary>The handler's failure (at most 4096 characters); <see langword="null"/> after success.</summary>
    public string? Error { get; init; }

    /// <summary>The answer's JSON body: <c>{"ack": [id], "retry": [{"id", "delay_seconds"?}], "error"?}</c>.</summary>
    public byte[] ToJson()
    {
        var buffer = new ArrayBufferWriter<byte>();
        using (var writer = new Utf8JsonWriter(buffer, new JsonWriterOptions { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping }))
        {
            writer.WriteStartObject();
            writer.WriteStartArray("ack");
            foreach (var id in Ack)
            {
                writer.WriteStringValue(id);
            }
            writer.WriteEndArray();
            writer.WriteStartArray("retry");
            foreach (var r in Retry)
            {
                writer.WriteStartObject();
                writer.WriteString("id", r.Id);
                if (r.DelaySeconds is { } delay)
                {
                    writer.WriteNumber("delay_seconds", delay);
                }
                writer.WriteEndObject();
            }
            writer.WriteEndArray();
            if (Error is not null)
            {
                writer.WriteString("error", Error);
            }
            writer.WriteEndObject();
        }
        return buffer.WrittenSpan.ToArray();
    }
}

/// <summary>Wire helpers of queues.</summary>
internal static class QueueWire
{
    internal const long MaxDelaySeconds = 12 * 3600;

    /// <summary>An id as text: a string, or a number's JSON text.</summary>
    internal static string Scalar(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.String => value.GetString()!,
        JsonValueKind.Number => value.GetRawText(),
        _ => "",
    };

    /// <summary>Whole seconds of a delay of 0 to 12 hours; <c>invalid</c> otherwise.</summary>
    internal static long DelaySeconds(string? binding, TimeSpan delay)
    {
        var seconds = (long)delay.TotalSeconds;
        if (delay < TimeSpan.Zero || seconds > MaxDelaySeconds)
        {
            throw ErrorMap.Invalid(binding, "a delay is 0 to 12 hours");
        }
        return seconds;
    }
}

/// <summary>A batch pushed to a consumer, like Cloudflare's <c>MessageBatch</c>. Each message is
/// acknowledged or retried once (the first decision wins); <see cref="AckAll"/> and
/// <see cref="RetryAll"/> decide the rest. Undecided messages are acknowledged when the handler
/// returns and retried when it throws (<see cref="Answer"/>). Thread-safe.</summary>
public sealed class MessageBatch
{
    private readonly object _lock = new();
    private readonly Dictionary<string, (bool Ack, long? Delay)> _decided = new(StringComparer.Ordinal);
    private readonly List<string> _order = [];

    private MessageBatch(string queue, JsonElement messages)
    {
        Queue = queue;
        var list = new List<Message>();
        if (messages.ValueKind == JsonValueKind.Array)
        {
            foreach (var m in messages.EnumerateArray())
            {
                if (m.ValueKind != JsonValueKind.Object)
                {
                    continue;
                }
                var id = Json.TryGet(m, "id", out var value) ? QueueWire.Scalar(value) : "";
                _order.Add(id);
                list.Add(new Message(m, (ack, delay) => Decide(id, ack, delay)));
            }
        }
        Messages = list;
    }

    /// <summary>The queue's name.</summary>
    public string Queue { get; }

    /// <summary>The messages, in the order they were sent.</summary>
    public IReadOnlyList<Message> Messages { get; }

    private void Decide(string id, bool ack, long? delay)
    {
        lock (_lock)
        {
            _decided.TryAdd(id, (ack, delay));
        }
    }

    /// <summary>Reads the body of <c>POST /.opngw/v1/queue</c>; throws
    /// <see cref="FormatException"/> for a body that is not a queue batch.</summary>
    public static MessageBatch FromJson(JsonElement body)
    {
        if (body.ValueKind != JsonValueKind.Object)
        {
            throw new FormatException("the body is not a queue batch");
        }
        var messages = Json.TryGet(body, "messages", out var m) ? m : default;
        if (messages.ValueKind is not (JsonValueKind.Array or JsonValueKind.Undefined))
        {
            throw new FormatException("the body is not a queue batch");
        }
        return new MessageBatch(Json.Text(body, "queue") ?? "", messages);
    }

    /// <summary>Reads the UTF-8 JSON body of <c>POST /.opngw/v1/queue</c>; throws
    /// <see cref="FormatException"/> for a body that is not a queue batch.</summary>
    public static MessageBatch FromJson(ReadOnlySpan<byte> utf8)
    {
        try
        {
            var reader = new Utf8JsonReader(utf8);
            using var doc = JsonDocument.ParseValue(ref reader);
            return FromJson(doc.RootElement);
        }
        catch (JsonException error)
        {
            throw new FormatException("the body is not a queue batch: " + error.Message, error);
        }
    }

    /// <summary>Acknowledges every message not decided yet.</summary>
    public void AckAll()
    {
        foreach (var m in Messages)
        {
            m.Ack();
        }
    }

    /// <summary>Retries every message not decided yet after <paramref name="delay"/>.</summary>
    public void RetryAll(TimeSpan? delay = null)
    {
        foreach (var m in Messages)
        {
            m.Retry(delay);
        }
    }

    /// <summary>The consumer's answer after the handler returned (<paramref name="error"/>
    /// <see langword="null"/>) or threw.</summary>
    public QueueAnswer Answer(Exception? error = null)
    {
        var ack = new List<string>();
        var retry = new List<QueueAnswerRetry>();
        lock (_lock)
        {
            foreach (var id in _order)
            {
                var (acked, delay) = _decided.TryGetValue(id, out var d) ? d : (error is null, null);
                if (acked)
                {
                    ack.Add(id);
                }
                else
                {
                    retry.Add(new QueueAnswerRetry(id, delay));
                }
            }
        }
        string? text = null;
        if (error is not null)
        {
            text = string.IsNullOrEmpty(error.Message) ? error.GetType().Name : error.Message;
            if (text.Length > 4096)
            {
                text = text[..4096];
            }
        }
        return new QueueAnswer { Ack = ack, Retry = retry, Error = text };
    }
}

/// <summary>A queue binding (kind <c>queue</c>), like Cloudflare Queues (opngw ADR-0090): a
/// producer (<see cref="SendAsync"/>, <see cref="SendBatchAsync"/>) and pull consumers
/// (<see cref="PullAsync"/>, <see cref="AckAsync"/>); push consumers get a
/// <see cref="MessageBatch"/>. Thread-safe.
/// <code>
/// var jobs = env.Queue("jobs");
/// await jobs.SendAsync(new { order = 7 });
/// await jobs.SendBatchAsync([new QueueMessage("zwei") { ContentType = QueueContentType.Text }, new QueueMessage(new byte[] { 0, 1 })]);
/// </code></summary>
public sealed class QueueBinding
{
    /// <summary>A message's maximum size (128 KiB).</summary>
    public const int MaxMessageBytes = 128 << 10;

    /// <summary>The most messages of one batch.</summary>
    public const int MaxBatchMessages = 100;

    /// <summary>A batch's maximum size (256 KiB).</summary>
    public const int MaxBatchBytes = 256 << 10;

    private static readonly JsonSerializerOptions BodyJson = new() { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping };

    private readonly Env _env;
    private readonly BindingConfig _config;

    internal QueueBinding(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    private static bool IsBytes(object? body, out ReadOnlyMemory<byte> bytes)
    {
        switch (body)
        {
            case byte[] array:
                bytes = array;
                return true;
            case ReadOnlyMemory<byte> memory:
                bytes = memory;
                return true;
            case Memory<byte> memory:
                bytes = memory;
                return true;
            case ArraySegment<byte> segment:
                bytes = segment;
                return true;
            default:
                bytes = default;
                return false;
        }
    }

    private (string ContentType, byte[] Json, int Size) Wire(QueueMessage message)
    {
        var ct = message.ContentType;
        var isBytes = IsBytes(message.Body, out var bytes);
        if (ct is null or QueueContentType.V8)
        {
            ct = isBytes ? QueueContentType.Bytes : QueueContentType.Json;
        }
        byte[] json;
        int size;
        switch (ct)
        {
            case QueueContentType.Bytes:
                if (!isBytes)
                {
                    throw ErrorMap.Invalid(Name, "a bytes message's body is a byte[] or ReadOnlyMemory<byte>");
                }
                json = JsonSerializer.SerializeToUtf8Bytes(Convert.ToBase64String(bytes.Span), BodyJson);
                size = bytes.Length;
                break;
            case QueueContentType.Text:
                if (message.Body is not string text)
                {
                    throw ErrorMap.Invalid(Name, "a text message's body is a string");
                }
                json = JsonSerializer.SerializeToUtf8Bytes(text, BodyJson);
                size = Encoding.UTF8.GetByteCount(text);
                break;
            case QueueContentType.Json:
                try
                {
                    json = message.Body is null
                        ? "null"u8.ToArray()
                        : JsonSerializer.SerializeToUtf8Bytes(message.Body, message.Body.GetType(), BodyJson);
                }
                catch (Exception error) when (error is JsonException or NotSupportedException or ArgumentException or InvalidOperationException)
                {
                    throw ErrorMap.Invalid(Name, "the body is not JSON: " + error.Message);
                }
                size = json.Length;
                break;
            default:
                throw ErrorMap.Invalid(Name, $"content type {ct} is not json, text or bytes");
        }
        if (size > MaxMessageBytes)
        {
            throw ErrorMap.TooLarge(Name, "a message has at most 128 KiB");
        }
        return (ct, json, size);
    }

    private async Task<JsonDocument> PostAsync(string path, Action<Utf8JsonWriter> write, CancellationToken cancellationToken)
    {
        var buffer = new ArrayBufferWriter<byte>();
        using (var writer = new Utf8JsonWriter(buffer, new JsonWriterOptions { Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping }))
        {
            write(writer);
        }
        var url = $"{_env.BaseUrl(Name, _config.Url)}/v1/queue/{Uri.EscapeDataString(Name)}/{path}";
        var call = new RpcCall(HttpMethod.Post, url, Name) { Content = Transport.JsonContent(buffer.WrittenSpan.ToArray()) };
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if ((int)response.StatusCode >= 300)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        return await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>Sends one message and returns its id; it is stored durably when the call returns.</summary>
    public async Task<string> SendAsync(object? body, QueueSendOptions? options = null, CancellationToken cancellationToken = default)
    {
        var ids = await SendBatchAsync([new QueueMessage(body) { ContentType = options?.ContentType, Delay = options?.Delay }], null, cancellationToken).ConfigureAwait(false);
        return ids.Count > 0 ? ids[0] : throw new UnavailableException("the proxy returned no id", "unavailable", 0, Name);
    }

    /// <summary>Sends up to 100 messages (256 KiB together), all or none, and returns their ids.
    /// <paramref name="delay"/> applies to the messages without one of their own. No messages,
    /// no call.</summary>
    public async Task<IReadOnlyList<string>> SendBatchAsync(IEnumerable<QueueMessage> messages, TimeSpan? delay = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(messages);
        var list = messages.ToList();
        if (list.Count == 0)
        {
            return [];
        }
        if (list.Count > MaxBatchMessages)
        {
            throw ErrorMap.TooLarge(Name, "a batch has at most 100 messages");
        }
        var wire = new List<(string ContentType, byte[] Json, long? Delay)>(list.Count);
        var total = 0;
        foreach (var message in list)
        {
            ArgumentNullException.ThrowIfNull(message);
            var (ct, json, size) = Wire(message);
            var d = message.Delay ?? delay;
            wire.Add((ct, json, d is { } value ? QueueWire.DelaySeconds(Name, value) : null));
            total += size;
        }
        if (total > MaxBatchBytes)
        {
            throw ErrorMap.TooLarge(Name, "a batch has at most 256 KiB");
        }
        using var doc = await PostAsync("messages", writer =>
        {
            writer.WriteStartObject();
            writer.WriteStartArray("messages");
            foreach (var (ct, json, d) in wire)
            {
                writer.WriteStartObject();
                writer.WritePropertyName("body");
                writer.WriteRawValue(json, skipInputValidation: true);
                writer.WriteString("content_type", ct);
                if (d is { } seconds)
                {
                    writer.WriteNumber("delay_seconds", seconds);
                }
                writer.WriteEndObject();
            }
            writer.WriteEndArray();
            writer.WriteEndObject();
        }, cancellationToken).ConfigureAwait(false);
        var ids = new List<string>();
        if (Json.TryGet(doc.RootElement, "ids", out var found) && found.ValueKind == JsonValueKind.Array)
        {
            ids.AddRange(found.EnumerateArray().Select(QueueWire.Scalar));
        }
        return ids;
    }

    /// <summary>Leases up to <see cref="QueuePullOptions.BatchSize"/> messages (default 10) for a
    /// pull consumer. Messages not acknowledged within the visibility timeout (default 30 s) are
    /// delivered again; settle them with <see cref="AckAsync"/>.</summary>
    public async Task<IReadOnlyList<Message>> PullAsync(QueuePullOptions? options = null, CancellationToken cancellationToken = default)
    {
        if (options?.BatchSize is < 1 or > MaxBatchMessages)
        {
            throw ErrorMap.Invalid(Name, "BatchSize is 1 to 100");
        }
        long? visibility = null;
        if (options?.VisibilityTimeout is { } timeout)
        {
            if (timeout < TimeSpan.Zero || timeout > TimeSpan.FromHours(12))
            {
                throw ErrorMap.Invalid(Name, "VisibilityTimeout is 0 to 12 hours");
            }
            visibility = (long)Math.Round(timeout.TotalMilliseconds);
        }
        using var doc = await PostAsync("pull", writer =>
        {
            writer.WriteStartObject();
            if (options?.BatchSize is { } size)
            {
                writer.WriteNumber("batch_size", size);
            }
            if (visibility is { } ms)
            {
                writer.WriteNumber("visibility_timeout_ms", ms);
            }
            writer.WriteEndObject();
        }, cancellationToken).ConfigureAwait(false);
        var messages = new List<Message>();
        if (Json.TryGet(doc.RootElement, "messages", out var found) && found.ValueKind == JsonValueKind.Array)
        {
            messages.AddRange(found.EnumerateArray().Where(m => m.ValueKind == JsonValueKind.Object).Select(m => new Message(m, null)));
        }
        return messages;
    }

    /// <summary>Deletes acknowledged pulled messages (by <see cref="Message.LeaseId"/>) and
    /// returns retried ones to the queue; leases that ran out are skipped.</summary>
    public async Task<QueueAckResult> AckAsync(IEnumerable<string> acks, IEnumerable<QueueRetry>? retries = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(acks);
        var ackList = acks.ToList();
        var retryList = new List<(string LeaseId, long? Delay)>();
        foreach (var r in retries ?? [])
        {
            ArgumentNullException.ThrowIfNull(r);
            long? d = r.Delay is { } delay ? QueueWire.DelaySeconds(Name, delay) : null;
            retryList.Add((r.LeaseId, d is 0 ? null : d));
        }
        using var doc = await PostAsync("ack", writer =>
        {
            writer.WriteStartObject();
            writer.WriteStartArray("acks");
            foreach (var lease in ackList)
            {
                writer.WriteStringValue(lease);
            }
            writer.WriteEndArray();
            writer.WriteStartArray("retries");
            foreach (var (lease, delay) in retryList)
            {
                writer.WriteStartObject();
                writer.WriteString("lease_id", lease);
                if (delay is { } seconds)
                {
                    writer.WriteNumber("delay_seconds", seconds);
                }
                writer.WriteEndObject();
            }
            writer.WriteEndArray();
            writer.WriteEndObject();
        }, cancellationToken).ConfigureAwait(false);
        static int Count(JsonElement root, string name) =>
            Json.TryGet(root, name, out var n) && n.ValueKind == JsonValueKind.Number && n.TryGetInt32(out var v) ? v : 0;
        return new QueueAckResult(Count(doc.RootElement, "acked"), Count(doc.RootElement, "retried"));
    }

    /// <inheritdoc/>
    public override string ToString() => $"QueueBinding({Name})";
}
