using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;
using SQLitePCL;

namespace Opngw.Sdk.Objects;

// An object's storage (opngw ADR-0121 §5): one SQLite file per object in workerd's layout,
// <dir>/<uniqueKey>/<id>.sqlite in WAL mode, the key-value API in _cf_KV (values as the tagged
// JSON of §4), the object's own tables next to it, and the alarms in
// <dir>/<uniqueKey>/metadata.sqlite's _cf_ALARM (scheduled_time in nanoseconds). Every call is
// synchronous and committed when it returns (the output gate).

/// <summary>A SQLite file opened for an object or a namespace's metadata: statements with
/// positional <c>?</c> parameters on SQLite's own API, one at a time.</summary>
internal sealed class SqliteFile : IDisposable
{
    private readonly SqliteConnection _connection;
    private bool _closed;

    public SqliteFile(string path)
    {
        var builder = new SqliteConnectionStringBuilder { DataSource = path, Pooling = false, Mode = SqliteOpenMode.ReadWriteCreate };
        var connection = new SqliteConnection(builder.ToString());
        try
        {
            connection.Open();
            _connection = connection;
            Execute("PRAGMA busy_timeout = 5000");
            Execute("PRAGMA journal_mode = WAL");
            Execute("PRAGMA synchronous = NORMAL");
        }
        catch
        {
            connection.Dispose();
            throw;
        }
    }

    /// <summary>Guards the connection: one statement at a time.</summary>
    public object Lock { get; } = new();

    private sqlite3 Handle
    {
        get
        {
            ObjectDisposedException.ThrowIf(_closed, this);
            return _connection.Handle!;
        }
    }

    /// <summary>Runs one statement and returns its columns, rows and changed rows.</summary>
    public (string[] Columns, List<object?[]> Rows, long Changes) Query(string sql, IReadOnlyList<object?>? args = null)
    {
        lock (Lock)
        {
            var handle = Handle;
            var before = raw.sqlite3_total_changes(handle);
            var rc = raw.sqlite3_prepare_v2(handle, sql, out var stmt, out _);
            if (rc != raw.SQLITE_OK)
            {
                stmt?.Dispose();
                SqliteException.ThrowExceptionForRC(rc, handle);
            }
            var rows = new List<object?[]>();
            using (stmt)
            {
                if (stmt is null || stmt.IsInvalid)
                {
                    // Only comments: nothing to run.
                    return ([], rows, 0);
                }
                var count = raw.sqlite3_bind_parameter_count(stmt);
                for (var i = 0; i < (args?.Count ?? 0); i++)
                {
                    if (i >= count)
                    {
                        throw new ArgumentException($"the statement has {count} parameters, {args!.Count} were given", nameof(args));
                    }
                    rc = Bind(stmt, i + 1, args![i]);
                    if (rc != raw.SQLITE_OK)
                    {
                        SqliteException.ThrowExceptionForRC(rc, handle);
                    }
                }
                var n = raw.sqlite3_column_count(stmt);
                var columns = new string[n];
                for (var c = 0; c < n; c++)
                {
                    columns[c] = raw.sqlite3_column_name(stmt, c).utf8_to_string();
                }
                while (true)
                {
                    rc = raw.sqlite3_step(stmt);
                    if (rc == raw.SQLITE_DONE)
                    {
                        break;
                    }
                    if (rc != raw.SQLITE_ROW)
                    {
                        SqliteException.ThrowExceptionForRC(rc, handle);
                    }
                    var row = new object?[n];
                    for (var c = 0; c < n; c++)
                    {
                        row[c] = Column(stmt, c);
                    }
                    rows.Add(row);
                }
                return (columns, rows, raw.sqlite3_total_changes(handle) - before);
            }
        }
    }

    /// <summary>Runs one statement and returns how many rows it changed.</summary>
    public long Execute(string sql, params object?[] args) => Query(sql, args).Changes;

    private static int Bind(sqlite3_stmt stmt, int index, object? value) => value switch
    {
        null or DBNull => raw.sqlite3_bind_null(stmt, index),
        bool b => raw.sqlite3_bind_int64(stmt, index, b ? 1 : 0),
        sbyte or byte or short or ushort or int or uint or long => raw.sqlite3_bind_int64(stmt, index, Convert.ToInt64(value, CultureInfo.InvariantCulture)),
        ulong u when u <= long.MaxValue => raw.sqlite3_bind_int64(stmt, index, (long)u),
        BigInteger big when big >= long.MinValue && big <= long.MaxValue => raw.sqlite3_bind_int64(stmt, index, (long)big),
        float or double or decimal => raw.sqlite3_bind_double(stmt, index, Convert.ToDouble(value, CultureInfo.InvariantCulture)),
        string text => raw.sqlite3_bind_text(stmt, index, text),
        char c => raw.sqlite3_bind_text(stmt, index, new string(c, 1)),
        byte[] bytes => raw.sqlite3_bind_blob(stmt, index, bytes),
        ReadOnlyMemory<byte> memory => raw.sqlite3_bind_blob(stmt, index, memory.Span),
        Memory<byte> memory => raw.sqlite3_bind_blob(stmt, index, memory.Span),
        _ => throw new ArgumentException($"sql.exec cannot bind a value of type {value.GetType().Name}"),
    };

    private static object? Column(sqlite3_stmt stmt, int c) => raw.sqlite3_column_type(stmt, c) switch
    {
        raw.SQLITE_INTEGER => raw.sqlite3_column_int64(stmt, c),
        raw.SQLITE_FLOAT => raw.sqlite3_column_double(stmt, c),
        raw.SQLITE_TEXT => raw.sqlite3_column_text(stmt, c).utf8_to_string(),
        raw.SQLITE_BLOB => raw.sqlite3_column_blob(stmt, c).ToArray(),
        _ => null,
    };

    public void Dispose()
    {
        lock (Lock)
        {
            if (_closed)
            {
                return;
            }
            _closed = true;
            _connection.Dispose();
        }
    }
}

/// <summary>A namespace's <c>metadata.sqlite</c> with workerd's <c>_cf_ALARM</c>.</summary>
internal sealed class MetadataFile : IDisposable
{
    private readonly SqliteFile _db;

    public MetadataFile(string path)
    {
        _db = new SqliteFile(path);
        try
        {
            _db.Execute("CREATE TABLE IF NOT EXISTS _cf_ALARM (actor_id TEXT PRIMARY KEY, scheduled_time INTEGER, actor_name TEXT) WITHOUT ROWID");
        }
        catch
        {
            _db.Dispose();
            throw;
        }
    }

    /// <summary>The alarm of an object in nanoseconds, or <see langword="null"/>.</summary>
    public long? AlarmNanos(string id)
    {
        var (_, rows, _) = _db.Query("SELECT scheduled_time FROM _cf_ALARM WHERE actor_id = ?", [id]);
        return rows.Count == 0 || rows[0][0] is not long ns ? null : ns;
    }

    public void SetAlarm(string id, long nanos, string? name) =>
        _db.Execute("INSERT OR REPLACE INTO _cf_ALARM (actor_id, scheduled_time, actor_name) VALUES (?, ?, ?)", id, nanos, name);

    public void DeleteAlarm(string id) => _db.Execute("DELETE FROM _cf_ALARM WHERE actor_id = ?", id);

    /// <summary>Every alarm of the namespace: id, nanoseconds and name, by id.</summary>
    public List<object?[]> Alarms() => _db.Query("SELECT actor_id, scheduled_time, actor_name FROM _cf_ALARM ORDER BY actor_id").Rows;

    public void Dispose() => _db.Dispose();
}

/// <summary>Which entries <see cref="Storage.List"/> returns: keys from <see cref="Start"/>
/// (inclusive) or after <see cref="StartAfter"/>, before <see cref="End"/>, with
/// <see cref="Prefix"/>; <see cref="Reverse"/> orders them descending and <see cref="Limit"/>
/// bounds them.</summary>
public sealed record ListOptions
{
    /// <summary>The first key (inclusive).</summary>
    public string? Start { get; init; }

    /// <summary>The key after which the list starts (exclusive).</summary>
    public string? StartAfter { get; init; }

    /// <summary>The key before which the list ends (exclusive).</summary>
    public string? End { get; init; }

    /// <summary>The keys' prefix.</summary>
    public string? Prefix { get; init; }

    /// <summary>Descending key order.</summary>
    public bool Reverse { get; init; }

    /// <summary>At most this many entries (when positive).</summary>
    public int? Limit { get; init; }
}

/// <summary>An object's storage (<c>ctx.storage</c>, opngw ADR-0121 §5): key-value pairs in
/// <c>_cf_KV</c> whose values are the tagged JSON of <see cref="RpcValue"/>, the object's own
/// tables through <see cref="Sql"/>, transactions and the alarm. Every call is synchronous and
/// committed when it returns. Keys have at most 2 KiB, values at most 2 MiB, and the calls on
/// several keys take at most 128.</summary>
public sealed class Storage
{
    private const int MaxKey = 2048;
    private const int MaxValue = 2 << 20;
    private const int MaxKeys = 128;

    private readonly SqliteFile _db;
    private readonly MetadataFile _meta;
    private readonly string _id;
    private readonly string? _name;
    private int _depth;

    internal Storage(SqliteFile db, MetadataFile meta, string id, string? name)
    {
        _db = db;
        _meta = meta;
        _id = id;
        _name = name;
        _db.Execute("CREATE TABLE IF NOT EXISTS _cf_KV (key TEXT PRIMARY KEY, value BLOB) WITHOUT ROWID");
        Sql = new SqlStorage(db);
    }

    /// <summary>The object's own SQLite database (<c>ctx.storage.sql</c>).</summary>
    public SqlStorage Sql { get; }

    internal void Close() => _db.Dispose();

    private static void CheckKey(string key)
    {
        ArgumentNullException.ThrowIfNull(key);
        if (Encoding.UTF8.GetByteCount(key) > MaxKey)
        {
            throw new TooLargeException("a key has at most 2048 bytes");
        }
    }

    private bool TryRead(string key, out JsonDocument? document)
    {
        CheckKey(key);
        var rows = _db.Query("SELECT value FROM _cf_KV WHERE key = ?", [key]).Rows;
        if (rows.Count == 0)
        {
            document = null;
            return false;
        }
        document = rows[0][0] switch
        {
            byte[] bytes => JsonDocument.Parse(bytes),
            string text => JsonDocument.Parse(text),
            _ => JsonDocument.Parse("null"),
        };
        return true;
    }

    /// <summary>Reads a key's generic value (<see cref="RpcValue.Decode(JsonElement)"/>) and
    /// reports whether it exists.</summary>
    public bool TryGet(string key, out object? value)
    {
        if (!TryRead(key, out var document))
        {
            value = null;
            return false;
        }
        using (document)
        {
            value = RpcValue.Decode(document!.RootElement);
            return true;
        }
    }

    /// <summary>A key's generic value, or <see langword="null"/> when it does not exist.</summary>
    public object? Get(string key) => TryGet(key, out var value) ? value : null;

    /// <summary>A key's value read into <typeparamref name="T"/>
    /// (<see cref="RpcValue.Decode{T}"/>), or <c>default</c> when it does not exist.</summary>
    public T? Get<T>(string key, JsonSerializerOptions? options = null)
    {
        if (!TryRead(key, out var document))
        {
            return default;
        }
        using (document)
        {
            return RpcValue.Decode<T>(document!.RootElement, options);
        }
    }

    /// <summary>The generic values of the keys that exist (at most 128 keys).</summary>
    public IReadOnlyDictionary<string, object?> Get(IEnumerable<string> keys)
    {
        var list = Keys(keys);
        var found = new Dictionary<string, object?>(StringComparer.Ordinal);
        foreach (var key in list)
        {
            if (TryGet(key, out var value))
            {
                found[key] = value;
            }
        }
        return found;
    }

    private static List<string> Keys(IEnumerable<string> keys)
    {
        ArgumentNullException.ThrowIfNull(keys);
        var list = keys.ToList();
        if (list.Count > MaxKeys)
        {
            throw new InvalidRequestException("at most 128 keys");
        }
        return list;
    }

    /// <summary>Stores a value (<see cref="RpcValue.Encode"/>, at most 2 MiB) under a key.</summary>
    public void Put(string key, object? value)
    {
        CheckKey(key);
        var data = RpcValue.Encode(value);
        if (data.Length > MaxValue)
        {
            throw new TooLargeException("a value has at most 2 MiB");
        }
        _db.Execute("INSERT OR REPLACE INTO _cf_KV (key, value) VALUES (?, ?)", key, data);
    }

    /// <summary>Stores every entry, all or none (at most 128).</summary>
    public void Put(IReadOnlyDictionary<string, object?> entries)
    {
        ArgumentNullException.ThrowIfNull(entries);
        if (entries.Count > MaxKeys)
        {
            throw new InvalidRequestException("at most 128 entries");
        }
        Transaction(() =>
        {
            foreach (var (key, value) in entries)
            {
                Put(key, value);
            }
        });
    }

    /// <summary>Removes a key and reports whether it existed.</summary>
    public bool Delete(string key)
    {
        CheckKey(key);
        return _db.Execute("DELETE FROM _cf_KV WHERE key = ?", key) > 0;
    }

    /// <summary>Removes the keys and returns how many existed (at most 128).</summary>
    public int Delete(IEnumerable<string> keys)
    {
        var list = Keys(keys);
        return Transaction(() => list.Count(key => Delete(key)));
    }

    /// <summary>Removes the object's whole storage: every key and every table, view and trigger
    /// of its own. The alarm stays (<see cref="DeleteAlarm"/> removes it), as on
    /// Cloudflare.</summary>
    public void DeleteAll() => Transaction(() =>
    {
        var rows = _db.Query(
            "SELECT type, name FROM sqlite_master WHERE name NOT LIKE '\\_cf\\_%' ESCAPE '\\' "
            + "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' AND type IN ('table', 'view', 'trigger')").Rows;
        foreach (var row in rows)
        {
            var kind = ((string)row[0]!).ToUpperInvariant();
            var name = ((string)row[1]!).Replace("\"", "\"\"", StringComparison.Ordinal);
            _db.Execute($"DROP {kind} IF EXISTS \"{name}\"");
        }
        _db.Execute("DELETE FROM _cf_KV");
    });

    /// <summary>The entries in key order (bytes of UTF-8, as workerd) with their generic
    /// values.</summary>
    public IReadOnlyList<KeyValuePair<string, object?>> List(ListOptions? options = null)
    {
        options ??= new ListOptions();
        var where = new List<string>();
        var args = new List<object?>();
        if (options.Start is not null)
        {
            where.Add("key >= ?");
            args.Add(options.Start);
        }
        if (options.StartAfter is not null)
        {
            where.Add("key > ?");
            args.Add(options.StartAfter);
        }
        if (options.End is not null)
        {
            where.Add("key < ?");
            args.Add(options.End);
        }
        if (!string.IsNullOrEmpty(options.Prefix))
        {
            where.Add("substr(key, 1, length(?)) = ?");
            args.Add(options.Prefix);
            args.Add(options.Prefix);
        }
        var query = new StringBuilder("SELECT key, value FROM _cf_KV");
        if (where.Count > 0)
        {
            query.Append(" WHERE ").AppendJoin(" AND ", where);
        }
        query.Append(options.Reverse ? " ORDER BY key DESC" : " ORDER BY key");
        if (options.Limit is int limit && limit > 0)
        {
            query.Append(" LIMIT ").Append(limit.ToString(CultureInfo.InvariantCulture));
        }
        var entries = new List<KeyValuePair<string, object?>>();
        foreach (var row in _db.Query(query.ToString(), args).Rows)
        {
            using var document = row[1] is byte[] bytes ? JsonDocument.Parse(bytes) : JsonDocument.Parse((string?)row[1] ?? "null");
            entries.Add(new((string)row[0]!, RpcValue.Decode(document.RootElement)));
        }
        return entries;
    }

    private string Begin()
    {
        var name = "opngw_tx_" + Interlocked.Increment(ref _depth).ToString(CultureInfo.InvariantCulture);
        try
        {
            _db.Execute("SAVEPOINT " + name);
        }
        catch
        {
            Interlocked.Decrement(ref _depth);
            throw;
        }
        return name;
    }

    private void End(string name, bool commit)
    {
        try
        {
            if (!commit)
            {
                _db.Execute("ROLLBACK TO " + name);
            }
            _db.Execute("RELEASE " + name);
        }
        finally
        {
            Interlocked.Decrement(ref _depth);
        }
    }

    /// <summary>Runs <paramref name="action"/> in a transaction (workerd's
    /// <c>transactionSync</c>): committed when it returns, rolled back when it throws.
    /// Transactions nest (savepoints).</summary>
    public void Transaction(Action action)
    {
        ArgumentNullException.ThrowIfNull(action);
        Transaction<object?>(() =>
        {
            action();
            return null;
        });
    }

    /// <summary>Runs <paramref name="function"/> in a transaction and returns its result; see
    /// <see cref="Transaction(Action)"/>.</summary>
    public T Transaction<T>(Func<T> function)
    {
        ArgumentNullException.ThrowIfNull(function);
        var name = Begin();
        T result;
        try
        {
            result = function();
        }
        catch
        {
            End(name, commit: false);
            throw;
        }
        End(name, commit: true);
        return result;
    }

    /// <summary>Runs <paramref name="function"/> in a transaction (workerd's
    /// <c>transaction(async fn)</c>): committed when its task completes, rolled back when it
    /// fails.</summary>
    public async Task TransactionAsync(Func<Task> function)
    {
        ArgumentNullException.ThrowIfNull(function);
        await TransactionAsync<object?>(async () =>
        {
            await function().ConfigureAwait(false);
            return null;
        }).ConfigureAwait(false);
    }

    /// <summary>Runs <paramref name="function"/> in a transaction and returns its result; see
    /// <see cref="TransactionAsync(Func{Task})"/>.</summary>
    public async Task<T> TransactionAsync<T>(Func<Task<T>> function)
    {
        ArgumentNullException.ThrowIfNull(function);
        var name = Begin();
        T result;
        try
        {
            result = await function().ConfigureAwait(false);
        }
        catch
        {
            End(name, commit: false);
            throw;
        }
        End(name, commit: true);
        return result;
    }

    /// <summary>Returns once every write is durable: writes are committed when they return, so
    /// at once.</summary>
    public void Sync() => _db.Query("SELECT 1");

    /// <summary>The alarm in nanoseconds (as stored), or <see langword="null"/>.</summary>
    internal long? AlarmNanos() => _meta.AlarmNanos(_id);

    /// <summary>The <c>x-opngw-alarm</c> header: the alarm in unix milliseconds, or
    /// <c>none</c>.</summary>
    internal string AlarmHeader() => AlarmNanos() is { } ns ? (ns / 1_000_000).ToString(CultureInfo.InvariantCulture) : "none";

    /// <summary>The object's alarm, or <see langword="null"/>.</summary>
    public DateTimeOffset? GetAlarm() => AlarmNanos() is { } ns ? DateTimeOffset.FromUnixTimeMilliseconds(ns / 1_000_000) : null;

    /// <summary>Sets the object's alarm (one per object, millisecond precision); the proxy
    /// delivers the alarm event when it is due.</summary>
    public void SetAlarm(DateTimeOffset scheduledTime) => SetAlarm(scheduledTime.ToUnixTimeMilliseconds());

    /// <summary>Sets the object's alarm to unix milliseconds.</summary>
    public void SetAlarm(long unixMilliseconds) => _meta.SetAlarm(_id, checked(unixMilliseconds * 1_000_000), _name);

    /// <summary>Removes the object's alarm.</summary>
    public void DeleteAlarm() => _meta.DeleteAlarm(_id);
}

/// <summary>The object's own SQLite database (workerd's <c>ctx.storage.sql</c>).</summary>
public sealed class SqlStorage
{
    private readonly SqliteFile _db;

    internal SqlStorage(SqliteFile db) => _db = db;

    /// <summary>Runs one statement with its positional <c>?</c> bindings (<see langword="null"/>,
    /// booleans as 0/1, integers, floating point numbers, strings and bytes) and returns its
    /// cursor; the rows are read at once. A second statement and the SDK's own tables
    /// (<c>_cf_…</c>) are refused (<see cref="ObjectException"/>, <c>SQLITE_AUTH</c> as
    /// workerd); SQLite's errors are <see cref="SqliteException"/>s.</summary>
    public Cursor Exec(string query, params object?[] bindings)
    {
        ArgumentNullException.ThrowIfNull(query);
        StatementGuard.Check(query);
        var (columns, rows, changes) = _db.Query(query, bindings);
        return new Cursor(columns, rows, changes);
    }

    /// <summary>The database's size in bytes.</summary>
    public long DatabaseSize
    {
        get
        {
            var pages = (long)_db.Query("PRAGMA page_count").Rows[0][0]!;
            var size = (long)_db.Query("PRAGMA page_size").Rows[0][0]!;
            return pages * size;
        }
    }
}

/// <summary>The rows of one statement, read at once: <see cref="long"/>, <see cref="double"/>,
/// <see cref="string"/>, <c>byte[]</c> or <see langword="null"/> per column.
/// <see cref="Next"/>, <see cref="ToArray"/>, <see cref="One"/> and <see cref="Raw"/> consume the
/// rows not read yet.</summary>
public sealed class Cursor
{
    private readonly List<object?[]> _rows;
    private int _position;

    internal Cursor(string[] columns, List<object?[]> rows, long written)
    {
        ColumnNames = columns;
        _rows = rows;
        RowsRead = rows.Count;
        RowsWritten = written;
    }

    /// <summary>The statement's column names.</summary>
    public IReadOnlyList<string> ColumnNames { get; }

    /// <summary>How many rows the statement returned.</summary>
    public long RowsRead { get; }

    /// <summary>How many rows the statement changed.</summary>
    public long RowsWritten { get; }

    private Dictionary<string, object?> Row(object?[] values)
    {
        var row = new Dictionary<string, object?>(ColumnNames.Count, StringComparer.Ordinal);
        for (var i = 0; i < values.Length; i++)
        {
            row[ColumnNames[i]] = values[i];
        }
        return row;
    }

    /// <summary>The next row as column → value, or <see langword="null"/> at the end.</summary>
    public IReadOnlyDictionary<string, object?>? Next() => _position < _rows.Count ? Row(_rows[_position++]) : null;

    /// <summary>The rows not read yet as column → value.</summary>
    public IReadOnlyList<IReadOnlyDictionary<string, object?>> ToArray()
    {
        var rows = new List<IReadOnlyDictionary<string, object?>>();
        while (Next() is { } row)
        {
            rows.Add(row);
        }
        return rows;
    }

    /// <summary>The only row; throws <see cref="ObjectException"/> unless exactly one is
    /// left.</summary>
    public IReadOnlyDictionary<string, object?> One()
    {
        var rest = ToArray();
        return rest.Count switch
        {
            1 => rest[0],
            0 => throw new ObjectException("Error", "Expected exactly one result from SQL query, but got no results."),
            _ => throw new ObjectException("Error", "Expected exactly one result from SQL query, but got multiple results."),
        };
    }

    /// <summary>The rows not read yet as values in column order.</summary>
    public IReadOnlyList<IReadOnlyList<object?>> Raw()
    {
        var rest = _rows.Skip(_position).Select(r => (IReadOnlyList<object?>)r).ToList();
        _position = _rows.Count;
        return rest;
    }
}

/// <summary>What <see cref="SqlStorage.Exec"/> refuses (opngw ADR-0121 §5): a second statement
/// after the first, and names of the SDK's own tables (<c>_cf_…</c>, <c>SQLITE_AUTH</c> as
/// workerd). Every SDK reads SQL the same way: strings, comments and quoted names are skipped as
/// SQLite reads them.</summary>
internal static class StatementGuard
{
    public static void Check(string query)
    {
        var ended = false;
        var i = 0;
        while (i < query.Length)
        {
            var c = query[i];
            if (c is ' ' or '\t' or '\n' or '\r' or '\f')
            {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < query.Length && query[i + 1] == '-')
            {
                while (i < query.Length && query[i] != '\n')
                {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < query.Length && query[i + 1] == '*')
            {
                var end = query.IndexOf("*/", i + 2, StringComparison.Ordinal);
                i = end < 0 ? query.Length : end + 2;
                continue;
            }
            if (ended)
            {
                if (c == ';')
                {
                    i++;
                    continue;
                }
                throw new ObjectException("Error", "sql.exec runs one statement per call");
            }
            switch (c)
            {
                case ';':
                    ended = true;
                    i++;
                    break;
                case '\'':
                    i = SkipQuoted(query, i, '\'');
                    break;
                case '"' or '`' or '[':
                    var closer = c == '[' ? ']' : c;
                    var after = SkipQuoted(query, i, closer);
                    var inner = query[(i + 1)..Math.Max(i + 1, after - 1)];
                    CheckName(inner.Replace(new string(closer, 2), new string(closer, 1), StringComparison.Ordinal));
                    i = after;
                    break;
                default:
                    if (IsIdentStart(c))
                    {
                        var start = i;
                        while (i < query.Length && IsIdentPart(query[i]))
                        {
                            i++;
                        }
                        CheckName(query[start..i]);
                    }
                    else
                    {
                        i++;
                    }
                    break;
            }
        }
    }

    private static int SkipQuoted(string query, int i, char closer)
    {
        i++;
        while (i < query.Length)
        {
            if (query[i] == closer)
            {
                if (closer != ']' && i + 1 < query.Length && query[i + 1] == closer)
                {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return i;
    }

    private static bool IsIdentStart(char c) => c == '_' || c is >= 'a' and <= 'z' || c is >= 'A' and <= 'Z' || c >= 0x80;

    private static bool IsIdentPart(char c) => IsIdentStart(c) || c is >= '0' and <= '9' || c == '$';

    private static void CheckName(string name)
    {
        if (name.StartsWith("_cf_", StringComparison.OrdinalIgnoreCase))
        {
            throw new ObjectException("Error", $"not authorized: access to {name} is prohibited: SQLITE_AUTH");
        }
    }
}
