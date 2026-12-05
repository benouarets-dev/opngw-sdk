using System.Data.Common;
using System.Globalization;
using System.Text;
using System.Text.Json;

namespace Opngw.Sdk;

/// <summary>The roles of a PostgreSQL binding.</summary>
public enum PostgresRole
{
    /// <summary>The application role: row-level security applies.</summary>
    App,

    /// <summary>The owner role, for migrations.</summary>
    Owner,
}

/// <summary>The statement that sets the claims of a transaction (opngw ADR-0129), from
/// <see cref="Postgres.ClaimsStatement(IReadOnlyDictionary{string, object?})"/>.</summary>
/// <param name="Sql"><c>SELECT set_config('request.jwt.claims', $1, true)</c>.</param>
/// <param name="Claims">Its one parameter: the claims as JSON text.</param>
public sealed record ClaimsStatement(string Sql, string Claims);

/// <summary>Everything a PostgreSQL driver needs. <see cref="ToString"/> leaves the password out.</summary>
public sealed record PostgresConnectionInfo
{
    /// <summary>A <c>postgres://</c> URL.</summary>
    public required string ConnectionString { get; init; }

    /// <summary>The host.</summary>
    public required string Host { get; init; }

    /// <summary>The port.</summary>
    public int Port { get; init; } = 5432;

    /// <summary>The database.</summary>
    public required string Database { get; init; }

    /// <summary>The role.</summary>
    public required string User { get; init; }

    /// <summary>The role's password.</summary>
    public required string Password { get; init; }

    /// <summary>The values in libpq's key/value form (<c>host=… port=… dbname=… user=…
    /// password=… sslmode=disable</c>), quoted where needed.</summary>
    public string KeyValue()
    {
        static string Q(string v) =>
            v.Length > 0 && v.IndexOfAny([' ', '\'', '\\']) < 0 ? v : "'" + v.Replace("\\", "\\\\", StringComparison.Ordinal).Replace("'", "\\'", StringComparison.Ordinal) + "'";
        return $"host={Q(Host)} port={Port.ToString(CultureInfo.InvariantCulture)} dbname={Q(Database)} user={Q(User)} password={Q(Password)} sslmode=disable";
    }

    /// <summary>The values as an ADO.NET connection string in Npgsql's keywords
    /// (<c>Host=…;Port=…;Database=…;Username=…;Password=…;SSL Mode=Disable</c>), quoted where
    /// needed: <c>new NpgsqlDataSourceBuilder(info.NpgsqlConnectionString())</c>.</summary>
    public string NpgsqlConnectionString()
    {
        var builder = new DbConnectionStringBuilder
        {
            ["Host"] = Host,
            ["Port"] = Port.ToString(CultureInfo.InvariantCulture),
            ["Database"] = Database,
            ["Username"] = User,
            ["Password"] = Password,
            ["SSL Mode"] = "Disable",
        };
        return builder.ConnectionString;
    }

    /// <summary>Reads a <c>postgres://</c> (or <c>postgresql://</c>) URL into its parts; throws
    /// <see cref="InvalidRequestException"/> for anything else.</summary>
    public static PostgresConnectionInfo Parse(string connectionString)
    {
        ArgumentNullException.ThrowIfNull(connectionString);
        const string Bad = "not a PostgreSQL connection string (postgres://user:password@host:port/database)";
        string rest;
        if (connectionString.StartsWith("postgres://", StringComparison.OrdinalIgnoreCase))
        {
            rest = connectionString["postgres://".Length..];
        }
        else if (connectionString.StartsWith("postgresql://", StringComparison.OrdinalIgnoreCase))
        {
            rest = connectionString["postgresql://".Length..];
        }
        else
        {
            throw ErrorMap.Invalid(null, Bad);
        }
        var end = rest.IndexOfAny(['/', '?', '#']);
        if (end < 0)
        {
            end = rest.Length;
        }
        var authority = rest[..end];
        var tail = rest[end..];
        var at = authority.LastIndexOf('@');
        var userinfo = at >= 0 ? authority[..at] : "";
        var hostport = at >= 0 ? authority[(at + 1)..] : authority;
        var colon = userinfo.IndexOf(':', StringComparison.Ordinal);
        var user = colon >= 0 ? userinfo[..colon] : userinfo;
        var password = colon >= 0 ? userinfo[(colon + 1)..] : "";
        string host;
        string? port;
        if (hostport.StartsWith('['))
        {
            var close = hostport.IndexOf(']', StringComparison.Ordinal);
            if (close < 0)
            {
                throw ErrorMap.Invalid(null, Bad);
            }
            host = hostport[1..close];
            var after = hostport[(close + 1)..];
            port = after.StartsWith(':') ? after[1..] : null;
        }
        else
        {
            var c = hostport.LastIndexOf(':');
            host = c >= 0 ? hostport[..c] : hostport;
            port = c >= 0 ? hostport[(c + 1)..] : null;
        }
        if (host.Length == 0)
        {
            throw ErrorMap.Invalid(null, Bad);
        }
        var portNumber = 5432;
        if (!string.IsNullOrEmpty(port)
            && (!int.TryParse(port, NumberStyles.None, CultureInfo.InvariantCulture, out portNumber) || portNumber > 65535))
        {
            throw ErrorMap.Invalid(null, "the port of the connection string is not a number");
        }
        var path = tail.StartsWith('/') ? tail[1..] : "";
        var stop = path.IndexOfAny(['?', '#']);
        var database = stop >= 0 ? path[..stop] : path;
        return new PostgresConnectionInfo
        {
            ConnectionString = connectionString,
            Host = Uri.UnescapeDataString(host),
            Port = portNumber,
            Database = Uri.UnescapeDataString(database),
            User = Uri.UnescapeDataString(user),
            Password = Uri.UnescapeDataString(password),
        };
    }

    /// <summary>The proxy's connection string when it reads back to the same values (it may carry
    /// parameters of its own); a correctly escaped one otherwise.</summary>
    internal static PostgresConnectionInfo Build(string host, int port, string database, string user, string password, string? given)
    {
        if (!string.IsNullOrEmpty(given))
        {
            try
            {
                var parsed = Parse(given);
                if (parsed.Host == host && parsed.Database == database && parsed.User == user && parsed.Password == password)
                {
                    return new PostgresConnectionInfo { ConnectionString = given, Host = host, Port = port, Database = database, User = user, Password = password };
                }
            }
            catch (InvalidRequestException)
            {
                // Built below.
            }
        }
        var netloc = host.Contains(':', StringComparison.Ordinal) ? $"[{host}]" : host;
        // The environment's network is private; the proxy answers SSLRequest with N.
        var url = $"postgres://{Uri.EscapeDataString(user)}:{Uri.EscapeDataString(password)}@{netloc}:{port.ToString(CultureInfo.InvariantCulture)}/{Uri.EscapeDataString(database)}?sslmode=disable";
        return new PostgresConnectionInfo { ConnectionString = url, Host = host, Port = port, Database = database, User = user, Password = password };
    }

    // The password and the connection string stay out of ToString().
    private bool PrintMembers(StringBuilder builder)
    {
        builder.Append("Host = ").Append(Host)
            .Append(", Port = ").Append(Port.ToString(CultureInfo.InvariantCulture))
            .Append(", Database = ").Append(Database)
            .Append(", User = ").Append(User);
        return true;
    }
}

/// <summary>A PostgreSQL binding (kind <c>postgres</c>), like Hyperdrive (opngw ADR-0083): it
/// hands your driver the connection through the pooling bindings proxy; no driver is bundled.
/// Thread-safe; answers are kept per role.
/// <code>
/// var db = env.Postgres("db");
/// await using var source = NpgsqlDataSource.Create((await db.InfoAsync()).NpgsqlConnectionString());
/// </code>
/// The proxy pools by transaction: session state (<c>SET</c> without <c>LOCAL</c>,
/// <c>LISTEN</c>, advisory locks across transactions, temporary tables) does not survive between
/// transactions, and a client that prepares statements keeps its server connection for the rest
/// of its session (Npgsql: leave automatic preparation off).</summary>
public sealed class Postgres
{
    private readonly Env _env;
    private readonly BindingConfig _config;
    private readonly string? _password;
    private readonly object _lock = new();
    private readonly Dictionary<PostgresRole, PostgresConnectionInfo> _cache = [];

    internal Postgres(Env env, string name, BindingConfig config)
    {
        _env = env;
        Name = name;
        _config = config;
        _password = !string.IsNullOrEmpty(config.Password) ? config.Password : env.Variable(PasswordVariable(name)) is { Length: > 0 } p ? p : null;
        if (config.ConnectionString is { } connectionString)
        {
            PostgresConnectionInfo info;
            try
            {
                info = PostgresConnectionInfo.Parse(connectionString);
            }
            catch (InvalidRequestException error)
            {
                throw new ConfigurationException(error.Detail, "invalid", 0, name);
            }
            _cache[PostgresRole.App] = info;
            _cache[PostgresRole.Owner] = info;
        }
    }

    /// <summary>The binding's name.</summary>
    public string Name { get; }

    /// <summary>The setting that carries the claims of a request for row-level security
    /// (opngw ADR-0129): <c>auth.jwt()</c>, <c>auth.uid()</c>, <c>auth.role()</c> and
    /// <c>auth.has_scope()</c> read it.</summary>
    public const string ClaimsSetting = "request.jwt.claims";

    /// <summary>The claims of an identity <see cref="Identity.VerifyAsync"/> returned:
    /// <c>sub</c>, <c>role: "authenticated"</c>, <c>auth_method</c>, <c>scopes</c>,
    /// <c>permissions</c>, and <c>iss</c>, <c>tenant</c>, <c>organization</c>, <c>key_id</c> and
    /// <c>client_id</c> when the identity has them. Never build claims from the unverified
    /// header.</summary>
    public static IReadOnlyDictionary<string, object?> IdentityClaims(Identity identity)
    {
        ArgumentNullException.ThrowIfNull(identity);
        var claims = new Dictionary<string, object?>(StringComparer.Ordinal)
        {
            ["sub"] = identity.Subject,
            ["role"] = "authenticated",
        };
        if (!string.IsNullOrEmpty(identity.Issuer))
        {
            claims["iss"] = identity.Issuer;
        }
        claims["auth_method"] = identity.AuthMethod;
        if (!string.IsNullOrEmpty(identity.Tenant))
        {
            claims["tenant"] = identity.Tenant;
        }
        if (!string.IsNullOrEmpty(identity.Organization))
        {
            claims["organization"] = identity.Organization;
        }
        claims["scopes"] = identity.Scopes.ToArray();
        claims["permissions"] = identity.Permissions.ToArray();
        if (!string.IsNullOrEmpty(identity.KeyId))
        {
            claims["key_id"] = identity.KeyId;
        }
        if (!string.IsNullOrEmpty(identity.ClientId))
        {
            claims["client_id"] = identity.ClientId;
        }
        return claims;
    }

    /// <summary><c>SELECT set_config('request.jwt.claims', $1, true)</c> and its parameter, the
    /// claims as JSON text: run it first in a transaction, then its queries see the claims (local
    /// to the transaction, safe with the proxy's pool).
    /// <code>
    /// await using var tx = await conn.BeginTransactionAsync();
    /// var (sql, claims) = Postgres.ClaimsStatement(Postgres.IdentityClaims(identity));
    /// await using (var set = new NpgsqlCommand(sql, conn, tx) { Parameters = { new() { Value = claims } } })
    /// {
    ///     await set.ExecuteNonQueryAsync();
    /// }
    /// </code></summary>
    public static ClaimsStatement ClaimsStatement(IReadOnlyDictionary<string, object?> claims)
    {
        if (claims is null)
        {
            throw ErrorMap.Invalid(null, "claims are a JSON object");
        }
        var text = Encoding.UTF8.GetString(JsonSerializer.SerializeToUtf8Bytes(claims, WorkflowRunner.DefaultJson));
        return new ClaimsStatement(ClaimsSql, text);
    }

    /// <summary><see cref="ClaimsStatement(IReadOnlyDictionary{string, object?})"/> of claims
    /// given as JSON; anything but an object throws <see cref="InvalidRequestException"/>.</summary>
    public static ClaimsStatement ClaimsStatement(JsonElement claims)
    {
        if (claims.ValueKind != JsonValueKind.Object)
        {
            throw ErrorMap.Invalid(null, "claims are a JSON object");
        }
        return new ClaimsStatement(ClaimsSql, Encoding.UTF8.GetString(Transport.WriteJson(claims.WriteTo)));
    }

    private const string ClaimsSql = "SELECT set_config('request.jwt.claims', $1, true)";

    /// <summary>The variable that holds a PostgreSQL entry's password:
    /// <c>OPNGW_BINDING_&lt;NAME&gt;_PASSWORD</c> (<c>-</c> and <c>.</c> as <c>_</c>, upper case).</summary>
    public static string PasswordVariable(string name)
    {
        ArgumentNullException.ThrowIfNull(name);
        return "OPNGW_BINDING_" + name.Replace('-', '_').Replace('.', '_').ToUpperInvariant() + "_PASSWORD";
    }

    /// <summary>The role's connection string (a <c>postgres://</c> URL).</summary>
    public async Task<string> ConnectionStringAsync(PostgresRole role = PostgresRole.App, CancellationToken cancellationToken = default) =>
        (await InfoAsync(role, cancellationToken).ConfigureAwait(false)).ConnectionString;

    /// <summary>The connection values of a role. For the application role they come from the
    /// environment without a call when <c>OPNGW_BINDINGS</c> describes the entry and
    /// <c>OPNGW_BINDING_&lt;NAME&gt;_PASSWORD</c> is set (always so for an application's own
    /// instance); otherwise, and for the owner role, from the proxy
    /// (<c>GET /v1/postgres/{name}?role=</c>). Answers are kept; errors are not.</summary>
    public async Task<PostgresConnectionInfo> InfoAsync(PostgresRole role = PostgresRole.App, CancellationToken cancellationToken = default)
    {
        if (role is not (PostgresRole.App or PostgresRole.Owner))
        {
            throw ErrorMap.Invalid(Name, $"role is App or Owner, not {role}");
        }
        lock (_lock)
        {
            if (_cache.TryGetValue(role, out var cached))
            {
                return cached;
            }
        }
        var c = _config;
        PostgresConnectionInfo info;
        if (role == PostgresRole.App && !string.IsNullOrEmpty(c.Host) && !string.IsNullOrEmpty(c.Database) && !string.IsNullOrEmpty(c.User) && _password is not null)
        {
            info = PostgresConnectionInfo.Build(c.Host, c.Port ?? 5432, c.Database, c.User, _password, null);
        }
        else
        {
            info = await FetchAsync(role, cancellationToken).ConfigureAwait(false);
        }
        lock (_lock)
        {
            _cache[role] = info;
        }
        return info;
    }

    private async Task<PostgresConnectionInfo> FetchAsync(PostgresRole role, CancellationToken cancellationToken)
    {
        var wire = role == PostgresRole.Owner ? "owner" : "app";
        var call = new RpcCall(HttpMethod.Get, $"{_env.BaseUrl(Name, _config.Url)}/v1/postgres/{Uri.EscapeDataString(Name)}?role={wire}", Name);
        var response = await _env.Transport.SendAsync(call, cancellationToken).ConfigureAwait(false);
        if (response.StatusCode != System.Net.HttpStatusCode.OK)
        {
            throw await Transport.ErrorAsync(response, call, cancellationToken).ConfigureAwait(false);
        }
        using var doc = await Transport.ReadJsonAsync(response, Name, cancellationToken).ConfigureAwait(false);
        var body = doc.RootElement;
        var host = Json.Text(body, "host");
        var database = Json.Text(body, "database");
        var user = Json.Text(body, "user");
        var given = Json.Text(body, "connection_string");
        if (host is null || database is null || user is null)
        {
            try
            {
                return PostgresConnectionInfo.Parse(given ?? "");
            }
            catch (InvalidRequestException)
            {
                throw new UnavailableException("the proxy's answer has no usable connection values", "unavailable", 0, Name);
            }
        }
        var port = Json.TryGet(body, "port", out var p) && p.ValueKind == JsonValueKind.Number && p.TryGetInt32(out var n) && n > 0 ? n : 5432;
        return PostgresConnectionInfo.Build(host, port, database, user, Json.Text(body, "password") ?? "", given);
    }

    /// <inheritdoc/>
    public override string ToString() => $"Postgres({Name})";
}
