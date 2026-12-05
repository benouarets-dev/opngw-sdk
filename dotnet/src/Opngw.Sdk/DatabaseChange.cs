using System.Text.Json;

namespace Opngw.Sdk;

// Change events of a database (opngw ADR-0128), with Supabase's Database Webhooks names. Every
// change of a captured table is one event; a webhook delivers it as a queue message body or a
// workflow's params. There is no binding: parse what the consumer received.

/// <summary>The engine of a database that changed.</summary>
public enum DatabaseEngine
{
    /// <summary>A SQLite database.</summary>
    Sqlite,

    /// <summary>A PostgreSQL database.</summary>
    Postgres,
}

/// <summary>The kind of a change.</summary>
public enum DatabaseChangeType
{
    /// <summary>A row was inserted.</summary>
    Insert,

    /// <summary>A row was updated.</summary>
    Update,

    /// <summary>A row was deleted.</summary>
    Delete,

    /// <summary>The table was emptied (PostgreSQL only; the row fields are
    /// <see langword="null"/>).</summary>
    Truncate,
}

/// <summary>One change of a captured table (opngw ADR-0128 §2).
/// <code>
/// var invocations = new Invocations
/// {
///     Queue = (batch, ct) =&gt;
///     {
///         foreach (var message in batch.Messages)
///         {
///             var change = DatabaseChange.Parse(message.Raw);
///             if (change.Type == DatabaseChangeType.Insert) { /* … */ }
///         }
///         return Task.CompletedTask;
///     },
/// };
/// </code></summary>
public sealed record DatabaseChange
{
    /// <summary><c>&lt;resource&gt;:&lt;cursor&gt;</c>, unique per environment.</summary>
    public required string Id { get; init; }

    /// <summary>Orders the events of one stream (compared as strings); treat it as opaque.</summary>
    public required string Cursor { get; init; }

    /// <summary>The database resource's name.</summary>
    public required string Database { get; init; }

    /// <summary>The database's engine.</summary>
    public required DatabaseEngine Engine { get; init; }

    /// <summary>The kind of change.</summary>
    public required DatabaseChangeType Type { get; init; }

    /// <summary>The table's schema (<c>main</c> on SQLite).</summary>
    public required string Schema { get; init; }

    /// <summary>The table.</summary>
    public required string Table { get; init; }

    /// <summary>RFC 3339 time of the commit (JSON <c>commit_timestamp</c>).</summary>
    public required string CommitTimestamp { get; init; }

    /// <summary>The row's primary key columns; <see langword="null"/> for a table without one.</summary>
    public IReadOnlyDictionary<string, JsonElement>? PrimaryKey { get; init; }

    /// <summary>The row after the change; <see langword="null"/> for <c>DELETE</c>,
    /// <c>TRUNCATE</c> and a too large event. Values as the bindings RPC gives them (opngw
    /// ADR-0083).</summary>
    public IReadOnlyDictionary<string, JsonElement>? Record { get; init; }

    /// <summary>The primary key (or, with <c>REPLICA IDENTITY FULL</c>, the whole row) before the
    /// change.</summary>
    public IReadOnlyDictionary<string, JsonElement>? OldRecord { get; init; }

    /// <summary>The event exceeded 64 KiB: <see cref="Record"/> and <see cref="OldRecord"/> were
    /// left out (JSON <c>too_large</c>).</summary>
    public bool TooLarge { get; init; }

    /// <summary>The webhook that delivered the event.</summary>
    public string? Webhook { get; init; }

    /// <summary>The change event in a queue message body or a workflow's params. Throws
    /// <see cref="InvalidRequestException"/> when a field is missing or of another type.</summary>
    public static DatabaseChange Parse(JsonElement body)
    {
        if (body.ValueKind != JsonValueKind.Object)
        {
            throw Invalid("not a JSON object");
        }
        var engine = Text(body, "engine") switch
        {
            "sqlite" => DatabaseEngine.Sqlite,
            "postgres" => DatabaseEngine.Postgres,
            var other => throw Invalid($"unknown engine '{other}'"),
        };
        var type = Text(body, "type") switch
        {
            "INSERT" => DatabaseChangeType.Insert,
            "UPDATE" => DatabaseChangeType.Update,
            "DELETE" => DatabaseChangeType.Delete,
            "TRUNCATE" => DatabaseChangeType.Truncate,
            var other => throw Invalid($"unknown type '{other}'"),
        };
        var tooLarge = false;
        if (Json.TryGet(body, "too_large", out var large) && large.ValueKind != JsonValueKind.Null)
        {
            tooLarge = large.ValueKind switch
            {
                JsonValueKind.True => true,
                JsonValueKind.False => false,
                _ => throw Invalid("too_large is not a boolean"),
            };
        }
        string? webhook = null;
        if (Json.TryGet(body, "webhook", out var w) && w.ValueKind != JsonValueKind.Null)
        {
            webhook = Text(body, "webhook");
        }
        return new DatabaseChange
        {
            Id = Text(body, "id"),
            Cursor = Text(body, "cursor"),
            Database = Text(body, "database"),
            Engine = engine,
            Type = type,
            Schema = Text(body, "schema"),
            Table = Text(body, "table"),
            CommitTimestamp = Text(body, "commit_timestamp"),
            PrimaryKey = Row(body, "primary_key"),
            Record = Row(body, "record"),
            OldRecord = Row(body, "old_record"),
            TooLarge = tooLarge,
            Webhook = webhook,
        };
    }

    /// <summary><see cref="Parse(JsonElement)"/> of the event's JSON text.</summary>
    public static DatabaseChange Parse(string json)
    {
        ArgumentNullException.ThrowIfNull(json);
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(json);
        }
        catch (JsonException)
        {
            throw Invalid("not JSON");
        }
        using (doc)
        {
            return Parse(doc.RootElement);
        }
    }

    /// <summary><see cref="Parse(JsonElement)"/> of the event's UTF-8 JSON.</summary>
    public static DatabaseChange Parse(ReadOnlyMemory<byte> utf8)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(utf8);
        }
        catch (JsonException)
        {
            throw Invalid("not JSON");
        }
        using (doc)
        {
            return Parse(doc.RootElement);
        }
    }

    private static InvalidRequestException Invalid(string message) => ErrorMap.Invalid(null, "database change: " + message);

    private static string Text(JsonElement body, string name) =>
        Json.TryGet(body, name, out var value) && value.ValueKind == JsonValueKind.String
            ? value.GetString()!
            : throw Invalid($"{name} is not a string");

    private static Dictionary<string, JsonElement>? Row(JsonElement body, string name)
    {
        if (!Json.TryGet(body, name, out var value) || value.ValueKind == JsonValueKind.Null)
        {
            return null;
        }
        if (value.ValueKind != JsonValueKind.Object)
        {
            throw Invalid($"{name} is neither an object nor null");
        }
        return value.EnumerateObject().ToDictionary(p => p.Name, p => p.Value.Clone(), StringComparer.Ordinal);
    }
}
