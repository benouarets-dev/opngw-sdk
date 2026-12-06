using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.Data.Sqlite;

namespace Opngw.Sdk.Dev;

/// <summary>One version of an object (or a delete marker).</summary>
internal sealed record StoredObject(
    long Seq,
    string Key,
    string? Version,
    bool Latest,
    bool Marker,
    byte[] Body,
    long Size,
    string Etag,
    long Uploaded,
    IReadOnlyDictionary<string, string> Http,
    IReadOnlyDictionary<string, string> Custom)
{
    /// <summary>The version id ("null" for an unversioned write).</summary>
    public string VersionId => Version ?? "null";
}

/// <summary>What a GET or HEAD of an object answers.</summary>
internal sealed record ObjectRead(StoredObject Object, byte[] Body, long Start, long End, bool Ranged, bool Versioned);

/// <summary>A stored KV value with its metadata (JSON text) and expiration (seconds), both optional.</summary>
internal sealed record KvEntry(byte[] Value, string? Metadata, long? Expiration);

/// <summary>A queue's consumer settings that apply to every delivery, pushed or pulled.</summary>
internal sealed record QueueSettings(int Retries, long RetryDelayMs, string? DeadLetter, long DeliveryDelayMs);

/// <summary>How many leases a settlement acknowledged and retried.</summary>
internal readonly record struct Settled(int Acked, int Retried);

/// <summary>A retry of a lease, with its own delay (seconds) or <see langword="null"/>.</summary>
internal sealed record LeaseRetry(string LeaseId, long? DelaySeconds);

/// <summary>The runtime's store of buckets (every version of every object), KV namespaces and
/// queues: one SQLite database, in memory or in <c>&lt;dir&gt;/state.sqlite</c>, with the same
/// tables as every other SDK's dev runtime, so one state file serves them all. Calls are
/// serialized.</summary>
internal sealed partial class State : IDisposable
{
    public const string Schema = """
        CREATE TABLE IF NOT EXISTS objects (
          seq INTEGER PRIMARY KEY AUTOINCREMENT,
          bucket TEXT NOT NULL, key TEXT NOT NULL, version_id TEXT,
          latest INTEGER NOT NULL, delete_marker INTEGER NOT NULL,
          body BLOB, size INTEGER NOT NULL, etag TEXT NOT NULL, uploaded INTEGER NOT NULL,
          http_metadata TEXT NOT NULL, custom_metadata TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS objects_key ON objects (bucket, key, seq);
        CREATE TABLE IF NOT EXISTS kv (
          namespace TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, metadata TEXT,
          expiration INTEGER, PRIMARY KEY (namespace, key));
        CREATE TABLE IF NOT EXISTS messages (
          seq INTEGER PRIMARY KEY AUTOINCREMENT, queue TEXT NOT NULL, id TEXT NOT NULL UNIQUE,
          body BLOB NOT NULL, content_type TEXT NOT NULL, attempts INTEGER NOT NULL,
          enqueued_at INTEGER NOT NULL, visible_at INTEGER NOT NULL, lease TEXT, lease_until INTEGER);
        CREATE INDEX IF NOT EXISTS messages_queue ON messages (queue, visible_at, seq);
        CREATE TABLE IF NOT EXISTS vector_indexes (
          name TEXT PRIMARY KEY, dimensions INTEGER, mutation INTEGER NOT NULL DEFAULT 0,
          processed_at INTEGER);
        CREATE TABLE IF NOT EXISTS vectors (
          vector_index TEXT NOT NULL, id TEXT NOT NULL, namespace TEXT, vector BLOB NOT NULL,
          metadata TEXT, PRIMARY KEY (vector_index, id));
        CREATE TABLE IF NOT EXISTS data_points (dataset TEXT NOT NULL, timestamp INTEGER NOT NULL, index1 TEXT NOT NULL DEFAULT '', blob1 TEXT NOT NULL DEFAULT '', blob2 TEXT NOT NULL DEFAULT '', blob3 TEXT NOT NULL DEFAULT '', blob4 TEXT NOT NULL DEFAULT '', blob5 TEXT NOT NULL DEFAULT '', blob6 TEXT NOT NULL DEFAULT '', blob7 TEXT NOT NULL DEFAULT '', blob8 TEXT NOT NULL DEFAULT '', blob9 TEXT NOT NULL DEFAULT '', blob10 TEXT NOT NULL DEFAULT '', blob11 TEXT NOT NULL DEFAULT '', blob12 TEXT NOT NULL DEFAULT '', blob13 TEXT NOT NULL DEFAULT '', blob14 TEXT NOT NULL DEFAULT '', blob15 TEXT NOT NULL DEFAULT '', blob16 TEXT NOT NULL DEFAULT '', blob17 TEXT NOT NULL DEFAULT '', blob18 TEXT NOT NULL DEFAULT '', blob19 TEXT NOT NULL DEFAULT '', blob20 TEXT NOT NULL DEFAULT '', double1 REAL NOT NULL DEFAULT 0, double2 REAL NOT NULL DEFAULT 0, double3 REAL NOT NULL DEFAULT 0, double4 REAL NOT NULL DEFAULT 0, double5 REAL NOT NULL DEFAULT 0, double6 REAL NOT NULL DEFAULT 0, double7 REAL NOT NULL DEFAULT 0, double8 REAL NOT NULL DEFAULT 0, double9 REAL NOT NULL DEFAULT 0, double10 REAL NOT NULL DEFAULT 0, double11 REAL NOT NULL DEFAULT 0, double12 REAL NOT NULL DEFAULT 0, double13 REAL NOT NULL DEFAULT 0, double14 REAL NOT NULL DEFAULT 0, double15 REAL NOT NULL DEFAULT 0, double16 REAL NOT NULL DEFAULT 0, double17 REAL NOT NULL DEFAULT 0, double18 REAL NOT NULL DEFAULT 0, double19 REAL NOT NULL DEFAULT 0, double20 REAL NOT NULL DEFAULT 0);
        CREATE INDEX IF NOT EXISTS data_points_time ON data_points (dataset, timestamp);
        CREATE INDEX IF NOT EXISTS data_points_index ON data_points (dataset, index1, timestamp);
        """;

    /// <summary>The object headers stored with an object and returned as they were.</summary>
    public static readonly string[] HttpMetadata = ["content-type", "content-language", "content-disposition", "content-encoding", "cache-control"];

    public const int KvMaxValue = 2 << 20;
    public const int KvMaxMetadata = 1024;
    public const int QueueMaxMessage = 128 << 10;
    public const int QueueMaxBatch = 100;
    public const int QueueMaxBytes = 256 << 10;
    public const long QueueMaxDelay = 43200;

    private const string Columns = "seq, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata";

    private readonly object _lock = new();
    private readonly SqliteConnection _db;
    private readonly DevClock _clock;

    public State(string? dir, DevClock clock)
    {
        _db = DevUtil.Open(dir is null ? null : Path.Combine(dir, "state.sqlite"));
        _clock = clock;
        try
        {
            DevUtil.Execute(_db, Schema);
        }
        catch (SqliteException error)
        {
            _db.Dispose();
            throw new InvalidOperationException("dev: state: " + error.Message, error);
        }
    }

    public void Dispose()
    {
        lock (_lock)
        {
            _db.Dispose();
        }
    }

    internal long Ms() => _clock.Now.ToUnixTimeMilliseconds();

    private long Seconds() => _clock.Now.ToUnixTimeSeconds();

    /// <summary>Work in one transaction.</summary>
    internal T Tx<T>(Func<SqliteTransaction, T> work)
    {
        lock (_lock)
        {
            using var tx = _db.BeginTransaction();
            var output = work(tx);
            tx.Commit();
            return output;
        }
    }

    internal static SqliteCommand Command(SqliteTransaction tx, string sql, params object?[] args)
    {
        var command = tx.Connection!.CreateCommand();
        command.Transaction = tx;
        var text = new StringBuilder(sql.Length + 16);
        var n = 0;
        foreach (var c in sql)
        {
            if (c == '?')
            {
                text.Append("@p").Append(n.ToString(CultureInfo.InvariantCulture));
                n++;
            }
            else
            {
                text.Append(c);
            }
        }
        command.CommandText = text.ToString();
        for (var i = 0; i < args.Length; i++)
        {
            command.Parameters.AddWithValue("@p" + i.ToString(CultureInfo.InvariantCulture), args[i] ?? DBNull.Value);
        }
        return command;
    }

    internal static int Update(SqliteTransaction tx, string sql, params object?[] args)
    {
        using var command = Command(tx, sql, args);
        return command.ExecuteNonQuery();
    }

    // --- buckets ---------------------------------------------------------------------------------

    private static Dictionary<string, string> StringMap(string text)
    {
        var output = new Dictionary<string, string>(StringComparer.Ordinal);
        try
        {
            using var doc = JsonDocument.Parse(text);
            if (doc.RootElement.ValueKind == JsonValueKind.Object)
            {
                foreach (var p in doc.RootElement.EnumerateObject())
                {
                    output[p.Name] = p.Value.ValueKind == JsonValueKind.String ? p.Value.GetString()! : "";
                }
            }
        }
        catch (JsonException)
        {
            // no metadata
        }
        return output;
    }

    private static string MapJson(IReadOnlyDictionary<string, string> map)
    {
        var o = new JsonObject();
        foreach (var (k, v) in map.OrderBy(e => e.Key, StringComparer.Ordinal))
        {
            o[k] = v;
        }
        return DevUtil.Write(o);
    }

    private static StoredObject Scan(SqliteDataReader r) => new(
        r.GetInt64(0),
        r.GetString(1),
        r.IsDBNull(2) ? null : r.GetString(2),
        r.GetInt64(3) == 1,
        r.GetInt64(4) == 1,
        r.IsDBNull(5) ? [] : (byte[])r.GetValue(5),
        r.GetInt64(6),
        r.GetString(7),
        r.GetInt64(8),
        StringMap(r.GetString(9)),
        StringMap(r.GetString(10)));

    private static StoredObject? One(SqliteTransaction tx, string sql, params object?[] args)
    {
        using var command = Command(tx, sql, args);
        using var r = command.ExecuteReader();
        return r.Read() ? Scan(r) : null;
    }

    /// <summary>The object's latest version; <see langword="null"/> when there is none or it is a delete marker.</summary>
    private static StoredObject? Current(SqliteTransaction tx, string bucket, string key)
    {
        var o = One(tx, $"SELECT {Columns} FROM objects WHERE bucket = ? AND key = ? AND latest = 1", bucket, key);
        return o is null || o.Marker ? null : o;
    }

    /// <summary>One version by its id ("null" is the version of an unversioned write).</summary>
    private static StoredObject? Version(SqliteTransaction tx, string bucket, string key, string id) => id == "null"
        ? One(tx, $"SELECT {Columns} FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key)
        : One(tx, $"SELECT {Columns} FROM objects WHERE bucket = ? AND key = ? AND version_id = ?", bucket, key, id);

    public ObjectRead BucketGet(string bucket, string key, string? versionId, string? range, Conditions conditions, bool versioned) => Tx(tx =>
    {
        StoredObject? o;
        if (versionId is not null)
        {
            o = Version(tx, bucket, key, versionId);
            if (o is { Marker: true })
            {
                throw new DevFailure(404, "object_not_found", $"version {versionId} of {key} is a delete marker")
                    .With("x-opngw-delete-marker", "true")
                    .With("x-opngw-version-id", versionId);
            }
        }
        else
        {
            o = Current(tx, bucket, key);
        }
        if (o is null)
        {
            throw new DevFailure(404, "object_not_found", "no object " + key);
        }
        var verdict = conditions.Evaluate(o, false);
        if (verdict == 412)
        {
            throw new DevFailure(412, "precondition_failed", key + ": a condition does not hold");
        }
        if (verdict == 304)
        {
            throw new DevFailure(304, "not_modified", "")
                .With("etag", "\"" + o.Etag + "\"")
                .With("last-modified", DevUtil.HttpDate(o.Uploaded));
        }
        var isVersioned = versioned || o.Version is not null;
        if (!string.IsNullOrEmpty(range))
        {
            var part = Conditions.ParseRange(range, o.Size);
            if (part is null)
            {
                throw new DevFailure(416, "range_not_satisfiable", $"{key}: range {range} is not satisfiable")
                    .With("content-range", "bytes */" + o.Size.ToString(CultureInfo.InvariantCulture));
            }
            var (start, end) = part.Value;
            return new ObjectRead(o, o.Body[(int)start..((int)end + 1)], start, end, true, isVersioned);
        }
        return new ObjectRead(o, o.Body, 0, 0, false, isVersioned);
    });

    public JsonObject BucketPut(string bucket, string key, byte[] body, IReadOnlyDictionary<string, string> http, IReadOnlyDictionary<string, string> custom, Conditions conditions, bool versioned) => Tx(tx =>
    {
        var current = Current(tx, bucket, key);
        if (!conditions.Empty && conditions.Evaluate(current, true) != 0)
        {
            throw new DevFailure(412, "precondition_failed", key + ": a condition of the upload does not hold");
        }
        var etag = DevUtil.Etag(body);
        string? version = null;
        if (versioned)
        {
            version = DevUtil.RandomId();
        }
        else
        {
            Update(tx, "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key);
        }
        Update(tx, "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", bucket, key);
        Update(
            tx,
            "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?)",
            bucket, key, version, body, (long)body.Length, etag, Ms(), MapJson(http), MapJson(custom));
        return new JsonObject
        {
            ["key"] = key,
            ["size"] = (long)body.Length,
            ["etag"] = etag,
            ["version_id"] = version,
        };
    });

    private static void Relink(SqliteTransaction tx, string bucket, string key) =>
        Update(tx, "UPDATE objects SET latest = (seq = (SELECT max(seq) FROM objects WHERE bucket = ? AND key = ?)) WHERE bucket = ? AND key = ?", bucket, key, bucket, key);

    /// <summary>Removes an object: for good with a version id; with versioning, a plain delete adds
    /// a delete marker. Returns the version id removed or added (<see langword="null"/> for none)
    /// and whether that is a marker.</summary>
    public (string? VersionId, bool Marker) BucketDelete(string bucket, string key, string? versionId, bool versioned) => Tx<(string?, bool)>(tx =>
    {
        if (versionId is not null)
        {
            int n;
            var marker = false;
            if (versionId == "null")
            {
                n = Update(tx, "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key);
            }
            else
            {
                marker = Version(tx, bucket, key, versionId) is { Marker: true };
                n = Update(tx, "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id = ?", bucket, key, versionId);
            }
            Relink(tx, bucket, key);
            return (versionId, n > 0 && marker);
        }
        if (versioned)
        {
            var id = DevUtil.RandomId();
            Update(tx, "UPDATE objects SET latest = 0 WHERE bucket = ? AND key = ?", bucket, key);
            Update(
                tx,
                "INSERT INTO objects (bucket, key, version_id, latest, delete_marker, body, size, etag, uploaded, http_metadata, custom_metadata) VALUES (?, ?, ?, 1, 1, NULL, 0, '', ?, '{}', '{}')",
                bucket, key, id, Ms());
            return (id, true);
        }
        Update(tx, "DELETE FROM objects WHERE bucket = ? AND key = ? AND version_id IS NULL", bucket, key);
        Relink(tx, bucket, key);
        return (null, false);
    });

    public JsonObject BucketList(string bucket, string prefix, string delimiter, string cursor, int limit) => Tx(tx =>
    {
        var objects = new JsonArray();
        var prefixes = new JsonArray();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var last = "";
        var truncated = false;
        using (var command = Command(tx, $"SELECT {Columns} FROM objects WHERE bucket = ? AND latest = 1 AND delete_marker = 0 AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key", bucket, prefix, prefix, cursor))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                var o = Scan(r);
                var entry = o.Key;
                var isPrefix = false;
                if (delimiter.Length > 0)
                {
                    var at = o.Key.IndexOf(delimiter, prefix.Length, StringComparison.Ordinal);
                    if (at >= 0)
                    {
                        entry = o.Key[..(at + delimiter.Length)];
                        isPrefix = true;
                    }
                }
                if (isPrefix && seen.Contains(entry))
                {
                    last = o.Key;
                    continue;
                }
                if (objects.Count + prefixes.Count >= limit)
                {
                    truncated = true;
                    break;
                }
                if (isPrefix)
                {
                    seen.Add(entry);
                    prefixes.Add(entry);
                }
                else
                {
                    objects.Add(new JsonObject
                    {
                        ["key"] = o.Key,
                        ["size"] = o.Size,
                        ["etag"] = o.Etag,
                        ["uploaded"] = DevUtil.Iso(o.Uploaded),
                    });
                }
                last = o.Key;
            }
        }
        return new JsonObject
        {
            ["objects"] = objects,
            ["prefixes"] = prefixes,
            ["truncated"] = truncated,
            ["cursor"] = truncated ? last : null,
        };
    });

    /// <summary>Every version by key, newest first within a key; <paramref name="limit"/> counts
    /// keys and a page ends at a key (the cursor is the last key), as the storage node's
    /// ListObjectVersions.</summary>
    public JsonObject BucketVersions(string bucket, string prefix, string cursor, int limit) => Tx(tx =>
    {
        var versions = new JsonArray();
        var keys = new HashSet<string>(StringComparer.Ordinal);
        var last = "";
        var truncated = false;
        using (var command = Command(tx, $"SELECT {Columns} FROM objects WHERE bucket = ? AND substr(key, 1, length(?)) = ? AND key > ? ORDER BY key, seq DESC", bucket, prefix, prefix, cursor))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                var o = Scan(r);
                if (!keys.Contains(o.Key))
                {
                    if (keys.Count >= limit)
                    {
                        truncated = true;
                        break;
                    }
                    keys.Add(o.Key);
                }
                versions.Add(new JsonObject
                {
                    ["key"] = o.Key,
                    ["version_id"] = o.VersionId,
                    ["latest"] = o.Latest,
                    ["delete_marker"] = o.Marker,
                    ["size"] = o.Size,
                    ["etag"] = o.Marker ? null : o.Etag,
                    ["uploaded"] = DevUtil.Iso(o.Uploaded),
                });
                last = o.Key;
            }
        }
        return new JsonObject
        {
            ["versions"] = versions,
            ["truncated"] = truncated,
            ["cursor"] = truncated ? last : null,
        };
    });

    // --- KV --------------------------------------------------------------------------------------

    public KvEntry KvGet(string ns, string key) => Tx(tx =>
    {
        using var command = Command(tx, "SELECT value, metadata, expiration FROM kv WHERE namespace = ? AND key = ? AND (expiration IS NULL OR expiration > ?)", ns, key, Seconds());
        using var r = command.ExecuteReader();
        if (!r.Read())
        {
            throw new DevFailure(404, "key_not_found", "no key " + key);
        }
        return new KvEntry(
            r.IsDBNull(0) ? [] : (byte[])r.GetValue(0),
            r.IsDBNull(1) ? null : r.GetString(1),
            r.IsDBNull(2) ? null : r.GetInt64(2));
    });

    /// <summary>Stores a value; <paramref name="metadata"/> is JSON text or <see langword="null"/>,
    /// <paramref name="expiration"/> absolute seconds (0 for none), <paramref name="ttl"/> seconds
    /// from now (0 for none).</summary>
    public void KvPut(string ns, string key, byte[] value, string? metadata, long expiration, long ttl)
    {
        if (value.Length > KvMaxValue)
        {
            throw new DevFailure(413, "too_large", "a value has at most 2 MiB");
        }
        if (metadata is not null && Encoding.UTF8.GetByteCount(metadata) > KvMaxMetadata)
        {
            throw new DevFailure(413, "too_large", "metadata has at most 1024 bytes");
        }
        if (metadata is not null)
        {
            try
            {
                using var _ = JsonDocument.Parse(metadata);
            }
            catch (JsonException)
            {
                throw DevFailure.Invalid("metadata is not JSON");
            }
        }
        var now = Seconds();
        var exp = expiration;
        if (ttl != 0)
        {
            if (ttl < 60)
            {
                throw DevFailure.Invalid("expiration_ttl is at least 60 seconds");
            }
            exp = now + ttl;
        }
        else if (exp != 0 && exp < now + 60)
        {
            throw DevFailure.Invalid("expiration is at least 60 seconds ahead");
        }
        long? stored = exp == 0 ? null : exp;
        Tx(tx => Update(tx, "INSERT OR REPLACE INTO kv (namespace, key, value, metadata, expiration) VALUES (?, ?, ?, ?, ?)", ns, key, value, metadata, stored));
    }

    public void KvDelete(string ns, string key) => Tx(tx => Update(tx, "DELETE FROM kv WHERE namespace = ? AND key = ?", ns, key));

    public JsonObject KvList(string ns, string prefix, string cursor, int limit) => Tx(tx =>
    {
        var keys = new JsonArray();
        var complete = true;
        string? next = null;
        using (var command = Command(tx, "SELECT key, metadata, expiration FROM kv WHERE namespace = ? AND substr(key, 1, length(?)) = ? AND key > ? AND (expiration IS NULL OR expiration > ?) ORDER BY key LIMIT ?", ns, prefix, prefix, cursor, Seconds(), limit + 1))
        using (var r = command.ExecuteReader())
        {
            string? lastName = null;
            while (r.Read())
            {
                var name = r.GetString(0);
                if (keys.Count == limit)
                {
                    complete = false;
                    next = lastName;
                    break;
                }
                var k = new JsonObject { ["name"] = name };
                if (!r.IsDBNull(2))
                {
                    k["expiration"] = r.GetInt64(2);
                }
                if (!r.IsDBNull(1))
                {
                    JsonNode? parsed;
                    try
                    {
                        parsed = JsonNode.Parse(r.GetString(1));
                    }
                    catch (JsonException)
                    {
                        parsed = null;
                    }
                    k["metadata"] = parsed;
                }
                keys.Add(k);
                lastName = name;
            }
        }
        return new JsonObject
        {
            ["keys"] = keys,
            ["list_complete"] = complete,
            ["cursor"] = next,
        };
    });

    // --- queues ----------------------------------------------------------------------------------

    private static byte[] EncodeBody(JsonElement m)
    {
        var body = DevUtil.Get(m, "body");
        var type = DevUtil.Text(m, "content_type") ?? "";
        switch (type)
        {
            case "json" or "":
                return body is { } b ? DevUtil.Compact(b) : "null"u8.ToArray();
            case "text":
                if (body is not { ValueKind: JsonValueKind.String } text)
                {
                    throw DevFailure.Invalid("a text message has a string body");
                }
                return Encoding.UTF8.GetBytes(text.GetString()!);
            case "bytes":
                if (body is not { ValueKind: JsonValueKind.String } data)
                {
                    throw DevFailure.Invalid("a bytes message has a base64 body");
                }
                try
                {
                    return Convert.FromBase64String(data.GetString()!);
                }
                catch (FormatException)
                {
                    throw DevFailure.Invalid("a bytes message has a base64 body");
                }
            default:
                throw DevFailure.Invalid("content_type is json, text or bytes");
        }
    }

    private static JsonNode? DecodeBody(string type, byte[] body)
    {
        switch (type)
        {
            case "text":
                return JsonValue.Create(Encoding.UTF8.GetString(body));
            case "bytes":
                return JsonValue.Create(Convert.ToBase64String(body));
            default:
                try
                {
                    return JsonNode.Parse(body);
                }
                catch (JsonException)
                {
                    return null;
                }
        }
    }

    public IReadOnlyList<string> QueueSend(string queue, IReadOnlyList<JsonElement> messages, QueueSettings settings)
    {
        if (messages.Count == 0 || messages.Count > QueueMaxBatch)
        {
            throw DevFailure.Invalid("1 to 100 messages");
        }
        var bodies = new List<byte[]>();
        var delays = new List<long?>();
        long total = 0;
        foreach (var m in messages)
        {
            if (m.ValueKind != JsonValueKind.Object)
            {
                throw DevFailure.Invalid("a message is an object");
            }
            var b = EncodeBody(m);
            if (b.Length > QueueMaxMessage)
            {
                throw new DevFailure(413, "too_large", "a message has at most 128 KiB");
            }
            var delay = DevUtil.OptionalLong(m, "delay_seconds", "delay_seconds is 0 to 43200");
            if (delay is < 0 or > QueueMaxDelay)
            {
                throw DevFailure.Invalid("delay_seconds is 0 to 43200");
            }
            total += b.Length;
            bodies.Add(b);
            delays.Add(delay);
        }
        if (total > QueueMaxBytes)
        {
            throw new DevFailure(413, "too_large", "a batch has at most 256 KiB");
        }
        return Tx(tx =>
        {
            var now = Ms();
            var ids = new List<string>();
            for (var i = 0; i < messages.Count; i++)
            {
                var delay = delays[i] is { } seconds ? seconds * 1000 : settings.DeliveryDelayMs;
                var type = DevUtil.Text(messages[i], "content_type") is { Length: > 0 } t ? t : "json";
                var id = DevUtil.Uuid4();
                Update(
                    tx,
                    "INSERT INTO messages (queue, id, body, content_type, attempts, enqueued_at, visible_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                    queue, id, bodies[i], type, now, now + delay);
                ids.Add(id);
            }
            return ids;
        });
    }

    /// <summary>Moves dead messages (whose lease ran out after their last allowed attempt) to the
    /// dead-letter queue or deletes them, and frees the other expired leases.</summary>
    private static void Settle(SqliteTransaction tx, string queue, QueueSettings settings, long now)
    {
        var dead = new List<string>();
        var free = new List<string>();
        using (var command = Command(tx, "SELECT id, attempts FROM messages WHERE queue = ? AND lease IS NOT NULL AND lease_until <= ?", queue, now))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                (r.GetInt64(1) >= settings.Retries + 1 ? dead : free).Add(r.GetString(0));
            }
        }
        foreach (var id in free)
        {
            Update(tx, "UPDATE messages SET lease = NULL, lease_until = NULL WHERE id = ?", id);
        }
        foreach (var id in dead)
        {
            Bury(tx, id, settings, now);
        }
    }

    /// <summary>Moves a dead message to the dead-letter queue (same id, attempts reset) or deletes it.</summary>
    private static void Bury(SqliteTransaction tx, string id, QueueSettings settings, long now)
    {
        if (string.IsNullOrEmpty(settings.DeadLetter))
        {
            Update(tx, "DELETE FROM messages WHERE id = ?", id);
            return;
        }
        Update(tx, "UPDATE messages SET queue = ?, attempts = 0, visible_at = ?, lease = NULL, lease_until = NULL WHERE id = ?", settings.DeadLetter, now, id);
    }

    /// <summary>Leases up to <paramref name="batchSize"/> visible messages: <c>[{id, lease_id, …}]</c>.</summary>
    public IReadOnlyList<JsonObject> QueuePull(string queue, int batchSize, long visibilityMs, QueueSettings settings) => Tx(tx =>
    {
        var now = Ms();
        Settle(tx, queue, settings, now);
        var output = new List<JsonObject>();
        var leases = new List<(long Attempts, string Lease, string Id)>();
        long bodies = 0;
        using (var command = Command(tx, "SELECT id, body, content_type, attempts, enqueued_at FROM messages WHERE queue = ? AND lease IS NULL AND visible_at <= ? ORDER BY seq LIMIT ?", queue, now, batchSize))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                var body = r.IsDBNull(1) ? [] : (byte[])r.GetValue(1);
                if (output.Count > 0 && bodies + body.Length > 640 << 10)
                {
                    break;
                }
                bodies += body.Length;
                var id = r.GetString(0);
                var type = r.GetString(2);
                var attempts = r.GetInt64(3) + 1;
                var lease = DevUtil.RandomId();
                output.Add(new JsonObject
                {
                    ["id"] = id,
                    ["lease_id"] = lease,
                    ["timestamp"] = r.GetInt64(4),
                    ["attempts"] = attempts,
                    ["content_type"] = type,
                    ["body"] = DecodeBody(type, body),
                });
                leases.Add((attempts, lease, id));
            }
        }
        foreach (var (attempts, lease, id) in leases)
        {
            Update(tx, "UPDATE messages SET attempts = ?, lease = ?, lease_until = ? WHERE id = ?", attempts, lease, now + visibilityMs, id);
        }
        return output;
    });

    /// <summary>Settles leases: acknowledged messages are deleted, retried ones become visible
    /// after their delay, or are dead after their last allowed attempt. A lease that ran out
    /// settles nothing.</summary>
    public Settled QueueAck(string queue, IReadOnlyList<string> acks, IReadOnlyList<LeaseRetry> retries, QueueSettings settings) => Tx(tx =>
    {
        var now = Ms();
        var acked = 0;
        var retried = 0;
        foreach (var lease in acks)
        {
            acked += Update(tx, "DELETE FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?", queue, lease, now);
        }
        foreach (var retry in retries)
        {
            string id;
            long attempts;
            using (var command = Command(tx, "SELECT id, attempts FROM messages WHERE queue = ? AND lease = ? AND lease_until > ?", queue, retry.LeaseId, now))
            using (var r = command.ExecuteReader())
            {
                if (!r.Read())
                {
                    continue;
                }
                id = r.GetString(0);
                attempts = r.GetInt64(1);
            }
            retried++;
            if (attempts >= settings.Retries + 1)
            {
                Bury(tx, id, settings, now);
                continue;
            }
            var delay = retry.DelaySeconds is { } seconds ? seconds * 1000 : settings.RetryDelayMs;
            Update(tx, "UPDATE messages SET lease = NULL, lease_until = NULL, visible_at = ? WHERE id = ?", now + delay, id);
        }
        return new Settled(acked, retried);
    });

    /// <summary>When the next message of a queue becomes visible or its lease runs out (ms);
    /// <see langword="null"/> for none.</summary>
    public long? QueueNext(string queue) => Tx<long?>(tx =>
    {
        using var command = Command(tx, "SELECT min(CASE WHEN lease IS NULL THEN visible_at ELSE lease_until END) FROM messages WHERE queue = ?", queue);
        var value = command.ExecuteScalar();
        return value is null or DBNull ? null : Convert.ToInt64(value, CultureInfo.InvariantCulture);
    });
}
