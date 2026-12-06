using System.Diagnostics;
using System.Globalization;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Microsoft.Data.Sqlite;
using SQLitePCL;

namespace Opngw.Sdk.Dev;

/// <summary>A SQLite binding's database with the query API's semantics (D1-like): one call is one
/// transaction, integers beyond ±(2^53 − 1) come back as decimal strings, blobs as
/// <c>{"blob": base64}</c>. A dev runtime is always the primary (opngw ADR-0125): every result is
/// served by the primary and the bookmark is <c>0000000000000000-&lt;commits&gt;</c> of a local
/// commit counter. Statements run on SQLite itself (positional <c>?</c> parameters, as D1).</summary>
internal sealed partial class SqliteDb : IDisposable
{
    private readonly object _lock = new();
    private readonly SqliteConnection _db;
    private long _commits;

    public SqliteDb(string? file) => _db = DevUtil.Open(file);

    /// <summary>What <c>x-opngw-session</c> takes: a constraint or a bookmark.</summary>
    [GeneratedRegex("^(?:first-primary|first-unconstrained|[0-9a-f]{16}-[0-9a-f]{16})$")]
    private static partial Regex Session();

    /// <summary>Whether <c>x-opngw-session</c> is a constraint or a bookmark.</summary>
    public static bool ValidSession(string value) => Session().IsMatch(value);

    /// <summary>The bookmark after the last committed call.</summary>
    public string Bookmark()
    {
        lock (_lock)
        {
            return BookmarkOf(_commits);
        }
    }

    private static string BookmarkOf(long commits) => "0000000000000000-" + commits.ToString("x16", CultureInfo.InvariantCulture);

    /// <summary>Runs the statements (<c>{"sql": …, "params": […]}</c>) in one transaction and
    /// returns <c>{"results": […], "bookmark": …}</c>.</summary>
    public JsonObject Query(IReadOnlyList<JsonElement> statements)
    {
        lock (_lock)
        {
            var results = new JsonArray();
            DevUtil.Execute(_db, "BEGIN");
            var done = false;
            try
            {
                foreach (var s in statements)
                {
                    results.Add(Statement(s));
                }
                try
                {
                    DevUtil.Execute(_db, "COMMIT");
                }
                catch (SqliteException error)
                {
                    throw new DevFailure(400, "sql", error.Message);
                }
                done = true;
            }
            finally
            {
                if (!done)
                {
                    try
                    {
                        DevUtil.Execute(_db, "ROLLBACK");
                    }
                    catch (SqliteException)
                    {
                        // SQLite rolled back already
                    }
                }
            }
            _commits++;
            return new JsonObject
            {
                ["results"] = results,
                ["bookmark"] = BookmarkOf(_commits),
            };
        }
    }

    private DevFailure Error(string? prefix = null) =>
        new(400, "sql", prefix + raw.sqlite3_errmsg(_db.Handle).utf8_to_string());

    private JsonObject Statement(JsonElement s)
    {
        var sql = DevUtil.Text(s, "sql") ?? "";
        var started = Stopwatch.GetTimestamp();
        var handle = _db.Handle!;
        var before = raw.sqlite3_total_changes(handle);
        var columns = new JsonArray();
        var rows = new JsonArray();
        if (raw.sqlite3_prepare_v2(handle, sql, out var stmt, out var tail) != raw.SQLITE_OK)
        {
            throw Error();
        }
        using (stmt)
        {
            if (!string.IsNullOrWhiteSpace(tail))
            {
                if (raw.sqlite3_prepare_v2(handle, tail, out var next, out _) != raw.SQLITE_OK)
                {
                    throw Error();
                }
                using (next)
                {
                    if (next is not null && !next.IsInvalid)
                    {
                        throw new DevFailure(400, "sql", "one statement per query (D1's exec runs several)");
                    }
                }
            }
            if (stmt is not null && !stmt.IsInvalid)
            {
                if (DevUtil.Get(s, "params") is { ValueKind: JsonValueKind.Array } parameters)
                {
                    var i = 0;
                    foreach (var p in parameters.EnumerateArray())
                    {
                        i++;
                        Bind(stmt, i, p);
                    }
                }
                var n = raw.sqlite3_column_count(stmt);
                for (var c = 0; c < n; c++)
                {
                    columns.Add(raw.sqlite3_column_name(stmt, c).utf8_to_string());
                }
                while (true)
                {
                    var rc = raw.sqlite3_step(stmt);
                    if (rc == raw.SQLITE_DONE)
                    {
                        break;
                    }
                    if (rc != raw.SQLITE_ROW)
                    {
                        throw Error();
                    }
                    var row = new JsonArray();
                    for (var c = 0; c < n; c++)
                    {
                        row.Add(Wire(stmt, c));
                    }
                    rows.Add(row);
                }
            }
        }
        var after = raw.sqlite3_total_changes(handle);
        var last = raw.sqlite3_last_insert_rowid(handle);
        return new JsonObject
        {
            ["columns"] = columns,
            ["rows"] = rows,
            ["meta"] = new JsonObject
            {
                ["changes"] = (long)(after - before),
                ["last_row_id"] = DevUtil.Exact(last),
                ["duration_ms"] = DevUtil.Float(Stopwatch.GetElapsedTime(started).TotalMilliseconds),
                ["served_by_primary"] = true,
            },
        };
    }

    private static void Bind(sqlite3_stmt stmt, int i, JsonElement p)
    {
        int rc;
        switch (p.ValueKind)
        {
            case JsonValueKind.Null:
                rc = raw.sqlite3_bind_null(stmt, i);
                break;
            case JsonValueKind.True or JsonValueKind.False:
                rc = raw.sqlite3_bind_int64(stmt, i, p.ValueKind == JsonValueKind.True ? 1 : 0);
                break;
            case JsonValueKind.String:
                rc = raw.sqlite3_bind_text(stmt, i, p.GetString()!);
                break;
            case JsonValueKind.Number:
                rc = p.TryGetInt64(out var integer)
                    ? raw.sqlite3_bind_int64(stmt, i, integer)
                    : raw.sqlite3_bind_double(stmt, i, p.GetDouble());
                break;
            case JsonValueKind.Object when DevUtil.Text(p, "blob") is { } blob:
                byte[] bytes;
                try
                {
                    bytes = Convert.FromBase64String(blob);
                }
                catch (FormatException)
                {
                    throw new DevFailure(400, "sql", $"parameter {i}: the blob is not base64");
                }
                rc = raw.sqlite3_bind_blob(stmt, i, bytes);
                break;
            default:
                throw new DevFailure(400, "sql", $"parameter {i}: a parameter is null, a number, a string, a boolean or {{\"blob\": base64}}");
        }
        if (rc == raw.SQLITE_RANGE)
        {
            throw new DevFailure(400, "sql", $"parameter {i}: the statement has fewer parameters");
        }
    }

    private static JsonNode? Wire(sqlite3_stmt stmt, int c)
    {
        switch (raw.sqlite3_column_type(stmt, c))
        {
            case raw.SQLITE_INTEGER:
                return DevUtil.Exact(raw.sqlite3_column_int64(stmt, c));
            case raw.SQLITE_FLOAT:
                var d = raw.sqlite3_column_double(stmt, c);
                return double.IsFinite(d) ? DevUtil.Float(d) : null;
            case raw.SQLITE_BLOB:
                return new JsonObject { ["blob"] = Convert.ToBase64String(raw.sqlite3_column_blob(stmt, c)) };
            case raw.SQLITE_TEXT:
                return JsonValue.Create(raw.sqlite3_column_text(stmt, c).utf8_to_string());
            default:
                return null;
        }
    }

    public void Dispose()
    {
        lock (_lock)
        {
            _db.Dispose();
        }
    }
}
