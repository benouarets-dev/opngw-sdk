using System.Buffers;
using System.Collections.ObjectModel;
using System.Globalization;
using System.Numerics;
using System.Runtime.CompilerServices;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace Opngw.Sdk;

/// <summary>A SQLite binding (kind <c>sqlite</c>), shaped like Cloudflare D1 (opngw ADR-0083,
/// ADR-0064). Statements are prepared, bound and run; a batch runs in one transaction. Safe for
/// concurrent use.
/// <code>
/// var cache = env.Sqlite("cache");
/// var rows = (await cache.Prepare("select * from carts where id = ?").Bind(7).AllAsync()).Rows;
/// await cache.BatchAsync([cache.Prepare("insert …").Bind(1), cache.Prepare("update …")]);
/// </code></summary>
public sealed class Sqlite
{
    private readonly Env _env;
    private readonly BindingConfig _config;

    internal Sqlite(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>A statement for <paramref name="sql"/>; bind its parameters with
    /// <see cref="SqliteStatement.Bind"/>.</summary>
    public SqliteStatement Prepare(string sql)
    {
        ArgumentNullException.ThrowIfNull(sql);
        return new SqliteStatement(this, null, sql, []);
    }

    /// <summary>Runs the statements in one transaction: all of them or none. No statements, no call.</summary>
    public Task<IReadOnlyList<SqliteResult>> BatchAsync(IEnumerable<SqliteStatement> statements, CancellationToken cancellationToken = default) =>
        BatchAsync(statements, null, cancellationToken);

    /// <summary>Runs SQL text without parameters, split at top-level semicolons, as one
    /// transaction. Trigger bodies with inner semicolons are not split correctly: send those with
    /// <see cref="Prepare"/>.</summary>
    public async Task<SqliteExecResult> ExecAsync(string sql, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(sql);
        var parts = SqlSplitter.Split(sql);
        if (parts.Count == 0)
        {
            return new SqliteExecResult(0, TimeSpan.Zero);
        }
        var statements = parts.Select(p => new SqliteStatement(this, null, p, [])).ToList();
        var results = await QueryAsync(statements, null, cancellationToken).ConfigureAwait(false);
        var duration = TimeSpan.Zero;
        foreach (var r in results)
        {
            duration += r.Meta.Duration;
        }
        return new SqliteExecResult(results.Count, duration);
    }

    /// <summary>Starts a session (D1's <c>withSession</c>, opngw ADR-0125). Its queries see at
    /// least the state of the session's earlier queries, while reads may be answered by a read
    /// replica. <paramref name="constraintOrBookmark"/> is
    /// <see cref="SqliteSession.FirstUnconstrained"/> (any copy; also for <see langword="null"/>),
    /// <see cref="SqliteSession.FirstPrimary"/>, or an earlier session's
    /// <see cref="SqliteSession.Bookmark"/> to continue at least from there. Queries outside a
    /// session always reach the primary.</summary>
    public SqliteSession WithSession(string? constraintOrBookmark = null) =>
        new(this, string.IsNullOrEmpty(constraintOrBookmark) ? SqliteSession.FirstUnconstrained : constraintOrBookmark);

    /// <inheritdoc/>
    public override string ToString() => $"Sqlite({Name})";

    internal async Task<IReadOnlyList<SqliteResult>> BatchAsync(IEnumerable<SqliteStatement> statements, SqliteSession? session, CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(statements);
        var list = statements.ToList();
        if (list.Count == 0)
        {
            return [];
        }
        for (var i = 0; i < list.Count; i++)
        {
            if (!ReferenceEquals(list[i].Db, this))
            {
                throw ErrorMap.Invalid(Name, $"statement {i} belongs to binding {list[i].Db.Name}");
            }
        }
        return await QueryAsync(list, session, cancellationToken).ConfigureAwait(false);
    }

    internal async Task<IReadOnlyList<SqliteResult>> QueryAsync(IReadOnlyList<SqliteStatement> statements, SqliteSession? session, CancellationToken cancellationToken)
    {
        var body = Encode(statements);
        string url;
        var token = (string?)null;
        if (!string.IsNullOrEmpty(_config.QueryUrl))
        {
            url = _config.QueryUrl;
            token = _config.Token;
        }
        else
        {
            url = $"{_env.BaseUrl(Name, _config.Url)}/v1/sqlite/{Uri.EscapeDataString(Name)}/query";
        }
        var call = new RpcCall(HttpMethod.Post, url, Name) { Content = Transport.JsonContent(body), Sqlite = true };
        if (!string.IsNullOrEmpty(token))
        {
            call.Headers.Add(new("Authorization", "Bearer " + token));
        }
        if (session is not null)
        {
            call.Headers.Add(new(SqliteSession.Header, session.HeaderValue()));
        }
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if (response.StatusCode != System.Net.HttpStatusCode.OK)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        using var answer = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
        var root = answer.RootElement;
        var count = Json.TryGet(root, "results", out var raw) && raw.ValueKind == JsonValueKind.Array ? raw.GetArrayLength() : -1;
        if (count != statements.Count)
        {
            throw new UnavailableException(
                $"the SQLite query API returned {Math.Max(count, 0)} results for {statements.Count} statements", "unavailable", 0, Name);
        }
        var results = new List<SqliteResult>(count);
        foreach (var r in raw.EnumerateArray())
        {
            results.Add(SqliteResult.FromWire(Name, r));
        }
        if (session is not null && Json.Text(root, "bookmark") is { } bookmark)
        {
            session.Saw(bookmark);
        }
        return results;
    }

    private static byte[] Encode(IReadOnlyList<SqliteStatement> statements)
    {
        var buffer = new ArrayBufferWriter<byte>();
        using (var writer = new Utf8JsonWriter(buffer))
        {
            if (statements.Count == 1)
            {
                statements[0].Write(writer);
            }
            else
            {
                writer.WriteStartObject();
                writer.WriteStartArray("batch");
                foreach (var s in statements)
                {
                    s.Write(writer);
                }
                writer.WriteEndArray();
                writer.WriteEndObject();
            }
        }
        return buffer.WrittenSpan.ToArray();
    }
}

/// <summary>A prepared statement. Statements are immutable: <see cref="Bind"/> returns a new one.</summary>
public sealed class SqliteStatement
{
    private readonly object?[] _params;

    internal SqliteStatement(Sqlite db, SqliteSession? session, string sql, object?[] parameters)
    {
        Db = db;
        Session = session;
        Sql = sql;
        _params = parameters;
    }

    internal Sqlite Db { get; }

    internal SqliteSession? Session { get; }

    /// <summary>The statement's SQL text.</summary>
    public string Sql { get; }

    /// <summary>The bound parameters.</summary>
    public IReadOnlyList<object?> Parameters => Array.AsReadOnly(_params);

    /// <summary>A statement with these parameters (replacing earlier ones). Supported:
    /// <see langword="null"/>, <see cref="bool"/> (as 1/0), the integer types and
    /// <see cref="BigInteger"/> within 64 bits, <see cref="double"/>, <see cref="float"/>,
    /// <see cref="Half"/> and <see cref="decimal"/> (stored as REAL), <see cref="string"/>,
    /// <see cref="char"/>, <see cref="Guid"/>, enums (their number), <c>byte[]</c>,
    /// <see cref="ReadOnlyMemory{T}"/>, <see cref="Memory{T}"/> and <see cref="ArraySegment{T}"/>
    /// of bytes (a blob), <see cref="DateTime"/> and <see cref="DateTimeOffset"/> (ISO 8601 in UTC;
    /// unspecified times count as UTC) and <see cref="DateOnly"/> (ISO 8601). Other values fail
    /// when the statement runs, with <see cref="InvalidRequestException"/>.</summary>
    public SqliteStatement Bind(params object?[] values)
    {
        ArgumentNullException.ThrowIfNull(values);
        return new SqliteStatement(Db, Session, Sql, (object?[])values.Clone());
    }

    /// <summary>Runs the statement and returns all rows.</summary>
    public async Task<SqliteResult> AllAsync(CancellationToken cancellationToken = default) =>
        (await Db.QueryAsync([this], Session, cancellationToken).ConfigureAwait(false))[0];

    /// <summary>Runs the statement and maps every row to <typeparamref name="T"/> with
    /// <see cref="SqliteRow.Deserialize{T}"/>.</summary>
    public async Task<IReadOnlyList<T>> AllAsAsync<T>(JsonSerializerOptions? options = null, CancellationToken cancellationToken = default)
    {
        var result = await AllAsync(cancellationToken).ConfigureAwait(false);
        return result.Rows.Select(row => row.Deserialize<T>(options)).ToList();
    }

    /// <summary>The first row; <see langword="null"/> without rows.</summary>
    public async Task<SqliteRow?> FirstAsync(CancellationToken cancellationToken = default)
    {
        var result = await AllAsync(cancellationToken).ConfigureAwait(false);
        return result.Rows.Count == 0 ? null : result.Rows[0];
    }

    /// <summary>That column's value in the first row; <see langword="null"/> without rows. Throws
    /// <see cref="InvalidRequestException"/> when the statement has no such column.</summary>
    public async Task<object?> FirstAsync(string column, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(column);
        var row = await FirstAsync(cancellationToken).ConfigureAwait(false);
        if (row is null)
        {
            return null;
        }
        if (!row.TryGetValue(column, out var value))
        {
            throw ErrorMap.Invalid(Db.Name, $"the statement has no column {column}");
        }
        return value;
    }

    /// <summary>That column's value in the first row converted with
    /// <see cref="SqliteRow.Get{T}(string)"/>; <c>default</c> without rows.</summary>
    public async Task<T?> FirstAsync<T>(string column, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(column);
        var row = await FirstAsync(cancellationToken).ConfigureAwait(false);
        if (row is null)
        {
            return default;
        }
        if (!row.TryGetValue(column, out _))
        {
            throw ErrorMap.Invalid(Db.Name, $"the statement has no column {column}");
        }
        return row.Get<T>(column);
    }

    /// <summary>The first row mapped to <typeparamref name="T"/>; <c>default</c> without rows.</summary>
    public async Task<T?> FirstAsAsync<T>(JsonSerializerOptions? options = null, CancellationToken cancellationToken = default)
    {
        var row = await FirstAsync(cancellationToken).ConfigureAwait(false);
        return row is null ? default : row.Deserialize<T>(options);
    }

    /// <summary>Runs the statement for its effect; its <see cref="SqliteResult.Meta"/> has the
    /// changes and the last rowid.</summary>
    public Task<SqliteResult> RunAsync(CancellationToken cancellationToken = default) => AllAsync(cancellationToken);

    /// <summary>Runs the statement and returns the rows as lists of values, in the order of the columns.</summary>
    public async Task<IReadOnlyList<IReadOnlyList<object?>>> RawAsync(CancellationToken cancellationToken = default)
    {
        var result = await AllAsync(cancellationToken).ConfigureAwait(false);
        return result.Rows.Select(row => row.Values).ToList();
    }

    /// <inheritdoc/>
    public override string ToString() => $"SqliteStatement({Sql}, {_params.Length} parameters)";

    internal void Write(Utf8JsonWriter writer)
    {
        writer.WriteStartObject();
        writer.WriteString("sql", Sql);
        writer.WriteStartArray("params");
        for (var i = 0; i < _params.Length; i++)
        {
            try
            {
                SqliteValue.Write(writer, _params[i]);
            }
            catch (ArgumentException error)
            {
                throw ErrorMap.Invalid(Db.Name, $"parameter {i + 1}: {error.Message}");
            }
        }
        writer.WriteEndArray();
        writer.WriteEndObject();
    }
}

/// <summary>A session of a SQLite binding (D1's <c>D1DatabaseSession</c>, opngw ADR-0125): a
/// sequence of queries with sequential consistency over read replicas. The session sends the
/// constraint (or the bookmark it started from) until it has seen a bookmark, then always the
/// largest bookmark it has seen, so its position only moves forward. Safe for concurrent use.</summary>
public sealed class SqliteSession
{
    /// <summary>A session whose first query goes to the primary.</summary>
    public const string FirstPrimary = "first-primary";

    /// <summary>A session whose first query may read from any copy (the default).</summary>
    public const string FirstUnconstrained = "first-unconstrained";

    internal const string Header = "x-opngw-session";

    private readonly Sqlite _db;
    private readonly string _initial;
    private readonly object _lock = new();
    private string? _bookmark;

    internal SqliteSession(Sqlite db, string initial)
    {
        _db = db;
        _initial = initial;
    }

    /// <summary>The latest state the session has seen, for <see cref="Sqlite.WithSession"/>;
    /// <see langword="null"/> before the first query (and from servers before read replicas).</summary>
    public string? Bookmark
    {
        get
        {
            lock (_lock)
            {
                return _bookmark;
            }
        }
    }

    /// <summary>A statement that runs in this session.</summary>
    public SqliteStatement Prepare(string sql)
    {
        ArgumentNullException.ThrowIfNull(sql);
        return new SqliteStatement(_db, this, sql, []);
    }

    /// <summary>Runs the statements in one transaction in this session.</summary>
    public Task<IReadOnlyList<SqliteResult>> BatchAsync(IEnumerable<SqliteStatement> statements, CancellationToken cancellationToken = default) =>
        _db.BatchAsync(statements, this, cancellationToken);

    /// <inheritdoc/>
    public override string ToString() => $"SqliteSession({_db.Name}, bookmark {Bookmark ?? "none"})";

    internal string HeaderValue()
    {
        lock (_lock)
        {
            if (_bookmark is null)
            {
                return _initial;
            }
            if (_initial is not FirstPrimary and not FirstUnconstrained && string.CompareOrdinal(_initial, _bookmark) > 0)
            {
                return _initial;
            }
            return _bookmark;
        }
    }

    internal void Saw(string bookmark)
    {
        lock (_lock)
        {
            if (_bookmark is null || string.CompareOrdinal(bookmark, _bookmark) > 0)
            {
                _bookmark = bookmark;
            }
        }
    }
}

/// <summary>What a statement reports besides its rows (D1's meta).</summary>
/// <param name="Changes">Rows the statement inserted, updated or deleted.</param>
/// <param name="LastRowId">The rowid of the last inserted row, exact over all 64 bits.</param>
/// <param name="Duration">How long the database took.</param>
/// <param name="ServedByPrimary">Whether the primary answered (<see langword="false"/>: a read
/// replica); <see langword="null"/> from servers before read replicas (opngw ADR-0125).</param>
public sealed record SqliteMeta(long Changes, long LastRowId, TimeSpan Duration, bool? ServedByPrimary = null);

/// <summary>What <see cref="Sqlite.ExecAsync"/> reports: the statements run and their time.</summary>
public sealed record SqliteExecResult(int Count, TimeSpan Duration);

/// <summary>The result of one statement.</summary>
public sealed class SqliteResult
{
    internal SqliteResult(IReadOnlyList<string> columns, IReadOnlyList<SqliteRow> rows, SqliteMeta meta)
    {
        Columns = columns;
        Rows = rows;
        Meta = meta;
    }

    /// <summary>The result's columns.</summary>
    public IReadOnlyList<string> Columns { get; }

    /// <summary>The rows (D1's <c>results</c>).</summary>
    public IReadOnlyList<SqliteRow> Rows { get; }

    /// <summary>Changes, the last rowid, the duration and who answered.</summary>
    public SqliteMeta Meta { get; }

    internal static SqliteResult FromWire(string binding, JsonElement raw)
    {
        try
        {
            if (raw.ValueKind != JsonValueKind.Object)
            {
                throw new FormatException("a result is not an object");
            }
            var columns = new List<string>();
            if (Json.TryGet(raw, "columns", out var cols) && cols.ValueKind == JsonValueKind.Array)
            {
                foreach (var c in cols.EnumerateArray())
                {
                    columns.Add(c.ValueKind == JsonValueKind.String ? c.GetString()! : c.GetRawText());
                }
            }
            var names = new ReadOnlyCollection<string>(columns);
            var rows = new List<SqliteRow>();
            if (Json.TryGet(raw, "rows", out var rawRows) && rawRows.ValueKind == JsonValueKind.Array)
            {
                foreach (var row in rawRows.EnumerateArray())
                {
                    if (row.ValueKind != JsonValueKind.Array)
                    {
                        throw new FormatException("a row is not an array");
                    }
                    var values = new List<object?>(row.GetArrayLength());
                    foreach (var v in row.EnumerateArray())
                    {
                        values.Add(SqliteValue.Read(v));
                    }
                    rows.Add(new SqliteRow(names, values));
                }
            }
            long changes = 0, lastRowId = 0;
            double duration = 0;
            bool? primary = null;
            if (Json.TryGet(raw, "meta", out var meta) && meta.ValueKind == JsonValueKind.Object)
            {
                if (Json.TryGet(meta, "changes", out var ch) && !Json.TryGetInt64(ch, out changes) && ch.ValueKind != JsonValueKind.Null)
                {
                    throw new FormatException($"changes is not an integer: {ch.GetRawText()}");
                }
                if (Json.TryGet(meta, "last_row_id", out var id) && !Json.TryGetInt64(id, out lastRowId) && id.ValueKind != JsonValueKind.Null)
                {
                    throw new FormatException($"last_row_id is not an integer: {id.GetRawText()}");
                }
                if (Json.TryGet(meta, "duration_ms", out var ms) && ms.ValueKind == JsonValueKind.Number)
                {
                    duration = ms.GetDouble();
                }
                if (Json.TryGet(meta, "served_by_primary", out var sp) && sp.ValueKind is JsonValueKind.True or JsonValueKind.False)
                {
                    primary = sp.GetBoolean();
                }
            }
            return new SqliteResult(names, rows.AsReadOnly(), new SqliteMeta(changes, lastRowId, TimeSpan.FromTicks((long)(duration * TimeSpan.TicksPerMillisecond)), primary));
        }
        catch (FormatException error)
        {
            throw new UnavailableException($"the SQLite result is not valid: {error.Message}", "unavailable", 0, binding);
        }
    }
}

/// <summary>One row of a result: values by column name or position. A value is
/// <see langword="null"/>, <see cref="long"/>, <see cref="double"/>, <see cref="string"/> or
/// <c>byte[]</c> (a blob); integers outside ±(2^53 − 1) arrive as decimal strings (ADR-0083):
/// <see cref="GetInt64(string)"/> and <see cref="Get{T}(string)"/> read them exactly.</summary>
public sealed class SqliteRow
{
    private readonly ReadOnlyCollection<object?> _values;

    internal SqliteRow(IReadOnlyList<string> columns, List<object?> values)
    {
        Columns = columns;
        _values = values.AsReadOnly();
    }

    /// <summary>The columns, in order.</summary>
    public IReadOnlyList<string> Columns { get; }

    /// <summary>The values, in the order of <see cref="Columns"/>.</summary>
    public IReadOnlyList<object?> Values => _values;

    /// <summary>The value of a column (a later column of the same name wins). Throws
    /// <see cref="KeyNotFoundException"/> for a column the row does not have.</summary>
    public object? this[string column] =>
        TryGetValue(column, out var value) ? value : throw new KeyNotFoundException($"the row has no column {column}");

    /// <summary>The value at a position.</summary>
    public object? this[int index] => _values[index];

    /// <summary>The value of a column, when the row has that column.</summary>
    public bool TryGetValue(string column, out object? value)
    {
        for (var i = Math.Min(Columns.Count, _values.Count) - 1; i >= 0; i--)
        {
            if (Columns[i] == column)
            {
                value = _values[i];
                return true;
            }
        }
        value = null;
        return false;
    }

    /// <summary>The column as an exact 64-bit integer, also when it arrived as a decimal string;
    /// <see langword="null"/> for NULL.</summary>
    public long? GetInt64(string column) => SqliteValue.ToInt64(this[column]);

    /// <summary>The column converted to <typeparamref name="T"/>: the integer types (exact, also
    /// from decimal strings), <see cref="BigInteger"/>, <see cref="double"/>, <see cref="float"/>,
    /// <see cref="decimal"/>, <see cref="bool"/> (an integer), <see cref="string"/>,
    /// <c>byte[]</c>, <see cref="DateTime"/>, <see cref="DateTimeOffset"/> and
    /// <see cref="DateOnly"/> (ISO 8601 text or Unix seconds), <see cref="Guid"/>, enums, or
    /// <see cref="object"/> as it is. NULL is <c>default</c> for reference and nullable types and
    /// an <see cref="InvalidCastException"/> otherwise.</summary>
    public T? Get<T>(string column) => SqliteValue.Convert<T>(this[column], column);

    /// <summary>The value at a position, converted like <see cref="Get{T}(string)"/>.</summary>
    public T? Get<T>(int index) => SqliteValue.Convert<T>(_values[index], index < Columns.Count ? Columns[index] : index.ToString(CultureInfo.InvariantCulture));

    /// <summary>The row as a dictionary from column name to value (a later column of the same name wins).</summary>
    public IReadOnlyDictionary<string, object?> ToDictionary()
    {
        var map = new Dictionary<string, object?>(StringComparer.Ordinal);
        for (var i = 0; i < Math.Min(Columns.Count, _values.Count); i++)
        {
            map[Columns[i]] = _values[i];
        }
        return map;
    }

    /// <summary>The row mapped to <typeparamref name="T"/> by <see cref="JsonSerializer"/>: the row
    /// as a JSON object (blobs as base64, which <c>byte[]</c> properties read), with
    /// <see cref="JsonNumberHandling.AllowReadingFromString"/> so that integer properties read the
    /// decimal strings of large integers exactly. Default options: case-insensitive property
    /// names; for snake_case columns pass
    /// <c>new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.SnakeCaseLower }</c>.</summary>
    public T Deserialize<T>(JsonSerializerOptions? options = null)
    {
        var buffer = new ArrayBufferWriter<byte>();
        using (var writer = new Utf8JsonWriter(buffer))
        {
            writer.WriteStartObject();
            foreach (var (column, value) in ToDictionary())
            {
                writer.WritePropertyName(column);
                switch (value)
                {
                    case null: writer.WriteNullValue(); break;
                    case long l: writer.WriteNumberValue(l); break;
                    case double d when double.IsFinite(d): writer.WriteNumberValue(d); break;
                    case double d: writer.WriteStringValue(d.ToString(CultureInfo.InvariantCulture)); break;
                    case string s: writer.WriteStringValue(s); break;
                    case byte[] b: writer.WriteBase64StringValue(b); break;
                    default: writer.WriteStringValue(value.ToString()); break;
                }
            }
            writer.WriteEndObject();
        }
        return JsonSerializer.Deserialize<T>(buffer.WrittenSpan, RowOptions(options))!;
    }

    /// <inheritdoc/>
    public override string ToString() =>
        "{" + string.Join(", ", ToDictionary().Select(kv => $"{kv.Key}: {Show(kv.Value)}")) + "}";

    private static string Show(object? value) => value switch
    {
        null => "null",
        string s => $"\"{s}\"",
        byte[] b => $"blob({b.Length})",
        IFormattable f => f.ToString(null, CultureInfo.InvariantCulture),
        _ => value.ToString() ?? "",
    };

    private static readonly JsonSerializerOptions DefaultRowOptions = new()
    {
        PropertyNameCaseInsensitive = true,
        NumberHandling = JsonNumberHandling.AllowReadingFromString,
        Converters = { new IntegerBooleanConverter() },
    };

    private static readonly ConditionalWeakTable<JsonSerializerOptions, JsonSerializerOptions> RowOptionsCache = new();

    private static JsonSerializerOptions RowOptions(JsonSerializerOptions? options)
    {
        if (options is null)
        {
            return DefaultRowOptions;
        }
        return RowOptionsCache.GetValue(options, o =>
        {
            var copy = new JsonSerializerOptions(o) { NumberHandling = o.NumberHandling | JsonNumberHandling.AllowReadingFromString };
            copy.Converters.Add(new IntegerBooleanConverter());
            return copy;
        });
    }

    /// <summary>SQLite has no booleans: <see cref="bool"/> properties read 0/1 (and JSON booleans).</summary>
    private sealed class IntegerBooleanConverter : JsonConverter<bool>
    {
        public override bool Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options) => reader.TokenType switch
        {
            JsonTokenType.True => true,
            JsonTokenType.False => false,
            JsonTokenType.Number => reader.GetDouble() != 0,
            JsonTokenType.String when bool.TryParse(reader.GetString(), out var b) => b,
            JsonTokenType.String when long.TryParse(reader.GetString(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) => n != 0,
            _ => throw new JsonException("not a boolean"),
        };

        public override void Write(Utf8JsonWriter writer, bool value, JsonSerializerOptions options) => writer.WriteBooleanValue(value);
    }
}

/// <summary>The values of SQLite bindings on the wire (docs/contract.md "SQLite"): parameters are
/// <c>null</c>, numbers (integers exact up to 64 bits, floats with a fraction so SQLite stores a
/// REAL), strings and <c>{"blob": "&lt;base64&gt;"}</c>; results are <see langword="null"/>,
/// <see cref="long"/>, <see cref="double"/>, <see cref="string"/> or <c>byte[]</c>, with
/// integers outside ±(2^53 − 1) as decimal strings.</summary>
public static class SqliteValue
{
    /// <summary>An integer result as <see cref="long"/>: <see langword="null"/> stays
    /// <see langword="null"/>, decimal strings are read exactly, integral floats convert; anything
    /// else throws <see cref="FormatException"/>.</summary>
    public static long? ToInt64(object? value) => value switch
    {
        null => null,
        long l => l,
        int i => i,
        bool b => b ? 1 : 0,
        double d when Math.Floor(d) == d && d >= long.MinValue && d < 9.2233720368547758E18 => (long)d,
        string s when long.TryParse(s.Trim(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var parsed) => parsed,
        IConvertible c and not double and not string and not float and not decimal => c.ToInt64(CultureInfo.InvariantCulture),
        _ => throw new FormatException($"not an integer: {value}"),
    };

    /// <summary>Writes a bound value; throws <see cref="ArgumentException"/> for one that cannot be bound.</summary>
    internal static void Write(Utf8JsonWriter writer, object? value)
    {
        switch (value)
        {
            case null: writer.WriteNullValue(); return;
            case string s: writer.WriteStringValue(s); return;
            case char c: writer.WriteStringValue(c.ToString()); return;
            case bool b: writer.WriteNumberValue(b ? 1 : 0); return;
            case long l: writer.WriteNumberValue(l); return;
            case int i: writer.WriteNumberValue(i); return;
            case short sh: writer.WriteNumberValue(sh); return;
            case sbyte sb: writer.WriteNumberValue(sb); return;
            case byte by: writer.WriteNumberValue(by); return;
            case ushort us: writer.WriteNumberValue(us); return;
            case uint ui: writer.WriteNumberValue(ui); return;
            case ulong ul when ul <= long.MaxValue: writer.WriteNumberValue(ul); return;
            case ulong ul: throw new ArgumentException($"integer {ul} does not fit in 64 bits");
            case BigInteger big when big >= long.MinValue && big <= long.MaxValue: writer.WriteNumberValue((long)big); return;
            case BigInteger big: throw new ArgumentException($"integer {big} does not fit in 64 bits");
            case Int128 i128 when i128 >= long.MinValue && i128 <= long.MaxValue: writer.WriteNumberValue((long)i128); return;
            case Int128 i128: throw new ArgumentException($"integer {i128} does not fit in 64 bits");
            case UInt128 u128 when u128 <= long.MaxValue: writer.WriteNumberValue((long)u128); return;
            case UInt128 u128: throw new ArgumentException($"integer {u128} does not fit in 64 bits");
            case double d: Json.WriteFloat(writer, d); return;
            case float f: Json.WriteFloat(writer, f); return;
            case Half h: Json.WriteFloat(writer, (double)h); return;
            case decimal m: Json.WriteFloat(writer, (double)m); return;
            case byte[] bytes: writer.WriteStartObject(); writer.WriteBase64String("blob", bytes); writer.WriteEndObject(); return;
            case ReadOnlyMemory<byte> rom: writer.WriteStartObject(); writer.WriteBase64String("blob", rom.Span); writer.WriteEndObject(); return;
            case Memory<byte> mem: writer.WriteStartObject(); writer.WriteBase64String("blob", mem.Span); writer.WriteEndObject(); return;
            case ArraySegment<byte> seg: writer.WriteStartObject(); writer.WriteBase64String("blob", seg.AsSpan()); writer.WriteEndObject(); return;
            case DateTime dt: writer.WriteStringValue(FormatTime(dt)); return;
            case DateTimeOffset dto: writer.WriteStringValue(FormatTime(dto.UtcDateTime)); return;
            case DateOnly date: writer.WriteStringValue(date.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture)); return;
            case Guid guid: writer.WriteStringValue(guid.ToString("D")); return;
            case Enum e: writer.WriteNumberValue(System.Convert.ToInt64(e, CultureInfo.InvariantCulture)); return;
        }
        throw new ArgumentException($"cannot bind a value of type {value.GetType().Name}");
    }

    /// <summary>RFC 3339 in UTC with the fraction's trailing zeros dropped (what SQLite's date
    /// functions read); unspecified times count as UTC.</summary>
    internal static string FormatTime(DateTime time)
    {
        var utc = time.Kind switch
        {
            DateTimeKind.Local => time.ToUniversalTime(),
            DateTimeKind.Unspecified => DateTime.SpecifyKind(time, DateTimeKind.Utc),
            _ => time,
        };
        return utc.ToString("yyyy-MM-dd'T'HH:mm:ss.FFFFFFF", CultureInfo.InvariantCulture) + "Z";
    }

    /// <summary>A value of a result: JSON booleans become 1/0, <c>{"blob": …}</c> becomes bytes;
    /// throws <see cref="FormatException"/> for anything else.</summary>
    internal static object? Read(JsonElement value)
    {
        switch (value.ValueKind)
        {
            case JsonValueKind.Null: return null;
            case JsonValueKind.String: return value.GetString();
            case JsonValueKind.True: return 1L;
            case JsonValueKind.False: return 0L;
            case JsonValueKind.Number:
                if (Json.IsIntegerText(value.GetRawText()) && value.TryGetInt64(out var l))
                {
                    return l;
                }
                return value.GetDouble();
            case JsonValueKind.Object:
                using (var properties = value.EnumerateObject())
                {
                    if (properties.Count() == 1 && value.TryGetProperty("blob", out var blob) && blob.ValueKind == JsonValueKind.String)
                    {
                        try
                        {
                            return blob.GetBytesFromBase64();
                        }
                        catch (FormatException)
                        {
                            throw new FormatException("blob is not base64");
                        }
                    }
                }
                break;
        }
        throw new FormatException($"unexpected value in a SQLite result: {value.GetRawText()}");
    }

    internal static T? Convert<T>(object? value, string column)
    {
        if (value is null)
        {
            if (default(T) is not null)
            {
                throw new InvalidCastException($"column {column} is NULL, which {typeof(T).Name} cannot hold");
            }
            return default;
        }
        if (value is T same)
        {
            return same;
        }
        var target = Nullable.GetUnderlyingType(typeof(T)) ?? typeof(T);
        try
        {
            return (T?)ConvertTo(value, target);
        }
        catch (Exception error) when (error is FormatException or OverflowException or ArgumentException)
        {
            throw new InvalidCastException($"column {column}: cannot read {Describe(value)} as {target.Name}: {error.Message}", error);
        }
    }

    private static string Describe(object value) => value switch
    {
        string s => $"text \"{s}\"",
        byte[] b => $"a blob of {b.Length} bytes",
        _ => $"{value.GetType().Name} {value}",
    };

    private static object ConvertTo(object value, Type target)
    {
        var inv = CultureInfo.InvariantCulture;
        if (target == typeof(object))
        {
            return value;
        }
        if (target.IsEnum)
        {
            return value is string name
                ? Enum.Parse(target, name, ignoreCase: true)
                : Enum.ToObject(target, ToInt64(value)!.Value);
        }
        if (target == typeof(long))
        {
            return ToInt64(value)!.Value;
        }
        if (target == typeof(int) || target == typeof(short) || target == typeof(sbyte) || target == typeof(byte)
            || target == typeof(ushort) || target == typeof(uint) || target == typeof(ulong))
        {
            if (value is string text && target == typeof(ulong))
            {
                return ulong.Parse(text.Trim(), NumberStyles.None, inv);
            }
            return System.Convert.ChangeType(checked(ToInt64(value)!.Value), target, inv);
        }
        if (target == typeof(BigInteger))
        {
            return value switch
            {
                string s => BigInteger.Parse(s.Trim(), NumberStyles.AllowLeadingSign, inv),
                _ => new BigInteger(ToInt64(value)!.Value),
            };
        }
        if (target == typeof(double) || target == typeof(float) || target == typeof(decimal))
        {
            return value switch
            {
                string s when target == typeof(decimal) => decimal.Parse(s.Trim(), NumberStyles.Float, inv),
                string s => System.Convert.ChangeType(double.Parse(s.Trim(), NumberStyles.Float, inv), target, inv),
                byte[] => throw new FormatException("a blob is not a number"),
                _ => System.Convert.ChangeType(value, target, inv),
            };
        }
        if (target == typeof(bool))
        {
            return value switch
            {
                long l => l != 0,
                double d => d != 0,
                string s when bool.TryParse(s.Trim(), out var b) => b,
                string s => ToInt64(s)!.Value != 0,
                _ => throw new FormatException("not a boolean"),
            };
        }
        if (target == typeof(string))
        {
            return value switch
            {
                byte[] b => System.Text.Encoding.UTF8.GetString(b),
                IFormattable f => f.ToString(null, inv),
                _ => value.ToString() ?? "",
            };
        }
        if (target == typeof(byte[]))
        {
            return value switch
            {
                string s => System.Text.Encoding.UTF8.GetBytes(s),
                _ => throw new FormatException("not a blob"),
            };
        }
        if (target == typeof(DateTimeOffset))
        {
            return value switch
            {
                string s => DateTimeOffset.Parse(s.Trim(), inv, DateTimeStyles.AssumeUniversal),
                _ => DateTimeOffset.FromUnixTimeSeconds(ToInt64(value)!.Value),
            };
        }
        if (target == typeof(DateTime))
        {
            return value switch
            {
                string s => DateTime.Parse(s.Trim(), inv, DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal),
                _ => DateTimeOffset.FromUnixTimeSeconds(ToInt64(value)!.Value).UtcDateTime,
            };
        }
        if (target == typeof(DateOnly))
        {
            return value switch
            {
                string s when s.Trim().Length == 10 => DateOnly.ParseExact(s.Trim(), "yyyy-MM-dd", inv),
                string s => DateOnly.FromDateTime(DateTime.Parse(s.Trim(), inv, DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal)),
                _ => throw new FormatException("not a date"),
            };
        }
        if (target == typeof(Guid))
        {
            return value switch
            {
                string s => Guid.Parse(s.Trim()),
                byte[] { Length: 16 } b => new Guid(b),
                _ => throw new FormatException("not a GUID"),
            };
        }
        throw new ArgumentException($"no conversion to {target.Name}");
    }
}
