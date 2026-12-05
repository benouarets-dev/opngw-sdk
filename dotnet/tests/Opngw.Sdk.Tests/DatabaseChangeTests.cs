using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Opngw.Sdk.Tests;

/// <summary>Database change events (opngw ADR-0128 §2) and claims for row-level security (ADR-0129).</summary>
public class DatabaseChangeTests
{
    // ADR-0128 §2's example.
    private const string SqliteChange = """
        {"id": "db:0000000000000042", "cursor": "0000000000000042", "database": "db", "engine": "sqlite",
         "type": "UPDATE", "schema": "main", "table": "orders", "commit_timestamp": "2026-12-05T10:00:00.123Z",
         "primary_key": {"id": 42}, "record": {"id": 42, "status": "paid", "total": 1200}, "old_record": {"id": 42}}
        """;

    private const string PostgresChange = """
        {"id": "shop:00000000016B3748-00000002", "cursor": "00000000016B3748-00000002", "database": "shop",
         "engine": "postgres", "type": "DELETE", "schema": "public", "table": "orders",
         "commit_timestamp": "2026-12-05T10:00:01.5Z", "primary_key": {"id": "9007199254740993"}, "record": null,
         "old_record": {"id": "9007199254740993"}, "too_large": true, "webhook": "orders-to-queue"}
        """;

    [Fact]
    public void Parse_sqlite()
    {
        using var doc = JsonDocument.Parse(SqliteChange);
        foreach (var change in new[] { DatabaseChange.Parse(doc.RootElement), DatabaseChange.Parse(SqliteChange), DatabaseChange.Parse(Encoding.UTF8.GetBytes(SqliteChange)) })
        {
            Assert.Equal(
                ("db:0000000000000042", "0000000000000042", "db", DatabaseEngine.Sqlite, DatabaseChangeType.Update, "main", "orders", "2026-12-05T10:00:00.123Z"),
                (change.Id, change.Cursor, change.Database, change.Engine, change.Type, change.Schema, change.Table, change.CommitTimestamp));
            Assert.Equal(42, change.PrimaryKey!["id"].GetInt32());
            Assert.Equal("paid", change.Record!["status"].GetString());
            Assert.Equal(1200, change.Record["total"].GetInt32());
            Assert.Equal(["id"], change.OldRecord!.Keys);
            Assert.False(change.TooLarge);
            Assert.Null(change.Webhook);
        }
    }

    [Fact]
    public void Parse_postgres()
    {
        var change = DatabaseChange.Parse(PostgresChange);
        Assert.Equal((DatabaseEngine.Postgres, DatabaseChangeType.Delete), (change.Engine, change.Type));
        Assert.Null(change.Record);
        Assert.Equal("9007199254740993", change.OldRecord!["id"].GetString());
        Assert.True(change.TooLarge);
        Assert.Equal("orders-to-queue", change.Webhook);
    }

    private static string With(string field, JsonNode? value)
    {
        var node = JsonNode.Parse(SqliteChange)!.AsObject();
        node[field] = value;
        return node.ToJsonString();
    }

    public static TheoryData<string> Rejected()
    {
        var without = JsonNode.Parse(SqliteChange)!.AsObject();
        without.Remove("table");
        return new TheoryData<string>
        {
            "not json",
            "[1]",
            With("id", 42),
            without.ToJsonString(),
            With("engine", "mysql"),
            With("type", "UPSERT"),
            With("record", new JsonArray(1)),
            With("too_large", "yes"),
            With("webhook", true),
        };
    }

    [Theory]
    [MemberData(nameof(Rejected))]
    public void Parse_rejects(string body)
    {
        var error = Assert.Throws<InvalidRequestException>(() => DatabaseChange.Parse(body));
        Assert.StartsWith("database change: ", error.Detail, StringComparison.Ordinal);
    }

    [Fact]
    public void Identity_claims()
    {
        var identity = new Identity
        {
            Subject = "u-1",
            AuthMethod = "oauth",
            Issuer = "https://login.example",
            Tenant = "acme",
            Organization = "org-1",
            ClientId = "web",
            Scopes = ["orders:read"],
            Permissions = ["admin"],
            TokenId = "jti-1",
        };
        Assert.Equal(
            """{"sub":"u-1","role":"authenticated","iss":"https://login.example","auth_method":"oauth","tenant":"acme","organization":"org-1","scopes":["orders:read"],"permissions":["admin"],"client_id":"web"}""",
            Postgres.ClaimsStatement(Postgres.IdentityClaims(identity)).Claims);
        var key = new Identity { Subject = "key:k1", AuthMethod = "api_key", KeyId = "k1" };
        Assert.Equal(
            """{"sub":"key:k1","role":"authenticated","auth_method":"api_key","scopes":[],"permissions":[],"key_id":"k1"}""",
            Postgres.ClaimsStatement(Postgres.IdentityClaims(key)).Claims);
    }

    [Fact]
    public void Claims_statement()
    {
        Assert.Equal("request.jwt.claims", Postgres.ClaimsSetting);
        var (sql, claims) = Postgres.ClaimsStatement(new Dictionary<string, object?> { ["sub"] = "u-1", ["role"] = "authenticated" });
        Assert.Equal("SELECT set_config('request.jwt.claims', $1, true)", sql);
        Assert.Equal("""{"sub":"u-1","role":"authenticated"}""", claims);
        using var doc = JsonDocument.Parse("""{"sub": "ü"}""");
        Assert.Equal("""{"sub":"ü"}""", Postgres.ClaimsStatement(doc.RootElement).Claims);
        using var list = JsonDocument.Parse("""["a"]""");
        Assert.Throws<InvalidRequestException>(() => Postgres.ClaimsStatement(list.RootElement));
        Assert.Throws<InvalidRequestException>(() => Postgres.ClaimsStatement((IReadOnlyDictionary<string, object?>)null!));
    }
}
