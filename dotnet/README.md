# Opngw.Sdk — the opngw SDK for .NET

An application's bindings on [opngw](https://opngw.com) from C# and every other .NET language:
SQLite (D1), buckets (R2), KV, queues, workflows, email, Vectorize, images, browsers and Durable
Objects through opngw's bindings proxy, plus workflows, invocations (cron, queues, workflows,
email) and the identity verifier. The same features as the TypeScript, Go, Python, Rust and Java
SDKs (opngw ADR-0132), with a Task-based async API.

Requires .NET 8 or later.

| Package | Contents |
| --- | --- |
| `Opngw.Sdk` | Bindings, workflows, invocations, email, Durable Object clients, identity |
| `Opngw.Sdk.AspNetCore` | Invocations as ASP.NET Core middleware |
| `Opngw.Sdk.Objects` | Durable Object classes in a class host (SQLite storage) |
| `Opngw.Sdk.Dev` | A local opngw for development and tests |

## Bindings

```csharp
using Opngw.Sdk;

using var env = Env.FromEnvironment(); // OPNGW_BINDINGS_URL and OPNGW_BINDINGS, injected by the runner
// await env.DiscoverAsync();          // where OPNGW_BINDINGS is missing: GET /v1/bindings

var cache = env.Sqlite("cache"); // like D1
var carts = (await cache.Prepare("select * from carts where id = ?").Bind(7).AllAsync()).Rows;
long? total = carts[0].GetInt64("total");          // exact, also beyond 2^53 (a decimal string on the wire)
var cart = await cache.Prepare("select * from carts where id = ?").Bind(7).FirstAsAsync<Cart>();
await cache.BatchAsync([cache.Prepare("insert …").Bind(1), cache.Prepare("update …")]); // one transaction
await cache.ExecAsync("create table a (x); create index a_x on a (x)");                 // split at semicolons

// Sessions and read replicas (opngw ADR-0125, D1's withSession): reads may come from a replica,
// never older than what the session has seen. null/"first-unconstrained", "first-primary" or a
// bookmark of an earlier session.
var session = cache.WithSession();
var result = await session.Prepare("select * from carts where id = ?").Bind(7).AllAsync(); // result.Meta.ServedByPrimary
var bookmark = session.Bookmark; // continue elsewhere with cache.WithSession(bookmark)
```

Every call is `async` with an optional `CancellationToken`; bindings are thread-safe and cheap to
keep, so keep one `Env` for the process's lifetime (it owns its HTTP connections).
`Env.Create(new EnvOptions { … })` configures an environment without the process's variables:
`Url`, `Bindings` (entries like `OPNGW_BINDINGS`'), `Variables`, a `Handler` (tests, proxies) and a
`Timeout`. Outside opngw a binding can point at a target of its own: `QueryUrl` and `Token` (a
database node's SQLite query API), `ConnectionString` (PostgreSQL), `Target` (a service).

Values bind as D1's do: `null`, `bool` (1/0), integers within 64 bits, floats (stored as REAL),
strings, `byte[]` (a blob), `DateTime`/`DateTimeOffset` (ISO 8601 in UTC) and `DateOnly`. Rows
hold `null`, `long`, `double`, `string` or `byte[]`; `row.Get<T>(column)` converts, and
`Deserialize<T>()`/`AllAsAsync<T>()`/`FirstAsAsync<T>()` map rows to your types with
`System.Text.Json` (integer properties read large integers exactly; pass
`JsonNamingPolicy.SnakeCaseLower` options for snake_case columns).

## Errors

Every error of a call is an `OpngwException` with `Code`, `Status` (0 without an answer),
`Binding` and `Detail`; its class is the category, as in the other SDKs:
`BindingNotFoundException`, `WrongKindException`, `InvalidRequestException`,
`OpngwSqliteException` (a SQLite error, `400 sql`, …), `UnavailableException`,
`OpngwTimeoutException`, `RateLimitedException` (`RetryAfter`), `RangeNotSatisfiableException`
(`Size`), `MethodNotAllowedException` (`Allow`), `ConfigurationException`, … Names that would clash
with .NET's own (`TimeoutException`, `KeyNotFoundException`, Microsoft.Data.Sqlite's
`SqliteException`) carry the prefix `Opngw`. A canceled `CancellationToken` surfaces as
`OperationCanceledException`, not as an opngw error.

## Identity

```csharp
using var keys = new RemoteIdentityKeys("https://shop.example/.well-known/opngw/jwks.json");
var identity = await Identity.VerifyAsync(request.Headers[Identity.Header],
    new VerifyIdentityOptions { Keys = keys, Audience = audience }); // IdentityException.Reason on failure
```

The signed `X-Opngw-Identity` header (opngw ADR-0011): EdDSA with a managed RFC 8032 verifier
(.NET has no Ed25519 API), the key by `kid` (fetched again for an unknown one, at most every
`RefreshGap`), issuer, audience, and `exp`/`nbf`/`iat` with a 5-second leeway.

License: AGPL-3.0-only.
