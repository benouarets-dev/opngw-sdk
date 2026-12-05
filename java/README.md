# com.opngw:sdk — the opngw SDK for Java

An application's bindings on [opngw](https://opngw.com) from Java 21 and later: SQLite (D1),
buckets (R2), KV, queues, workflows, email, Vectorize, images, browsers and Durable Objects
through opngw's bindings proxy, plus workflows, invocations (cron, queues, workflows, email) and
the identity verifier. The same features as the TypeScript, Go, Python, Rust and .NET SDKs (opngw
ADR-0132).

Calls block and are built for virtual threads: run them on
`Executors.newVirtualThreadPerTaskExecutor()` (or wrap one in `CompletableFuture.supplyAsync`)
when you want concurrency.

| Artifact | Contents |
| --- | --- |
| `com.opngw:sdk` | Bindings, workflows, invocations, email, Durable Object clients, identity; no dependencies |
| `com.opngw:sdk-servlet` | Invocations as a Jakarta Servlet filter |
| `com.opngw:sdk-objects` | Durable Object classes in a class host (SQLite storage) |
| `com.opngw:sdk-dev` | A local opngw for development and tests |

## Bindings

```java
import com.opngw.sdk.*;

try (Env env = Env.fromEnv()) { // OPNGW_BINDINGS_URL and OPNGW_BINDINGS, injected by the runner
  SQLite cache = env.sqlite("cache"); // like D1
  List<Row> carts = cache.prepare("select * from carts where id = ?").bind(7).all().rows();
  cache.batch(cache.prepare("insert …").bind(1), cache.prepare("update …")); // one transaction
  ExecResult ran = cache.exec("create table a (x); insert into a values (1)");

  // Rows map to records by their components' names.
  record Cart(long id, String owner, Optional<String> note) {}
  List<Cart> list = cache.prepare("select id, owner from carts").allAs(Cart.class);

  // Sessions and read replicas (opngw ADR-0125, D1's withSession): reads may come from a
  // replica, never older than what the session has seen. SQLite.FIRST_UNCONSTRAINED (default),
  // SQLite.FIRST_PRIMARY or a bookmark of an earlier session.
  SQLiteSession session = cache.withSession();
  Result result = session.prepare("select * from carts where id = ?").bind(7).all();
  Boolean primary = result.meta().servedByPrimary();
  Optional<String> bookmark = session.bookmark(); // continue with cache.withSession(bookmark)
}
```

- **Environment:** `Env.fromEnv()` makes no call; a binding that is not there fails when it is
  asked for (`BindingNotFoundException`, `WrongKindException` for another kind).
  `Env.builder()` takes the endpoint (`url`), bindings of one's own (`binding(name,
  BindingConfig)`), the variables to read (`environment`), a `timeout` and an `HttpClient`.
  `env.discover()` asks the proxy for its bindings (`GET /v1/bindings`) and adds those not
  configured; `names()`, `kind(name)` and `config(name)` describe them.
  `BindingConfig.parseBindings(text)` reads `OPNGW_BINDINGS` (all kinds of `Kind.ALL`, with
  PostgreSQL's `host`/`port`/`database`/`user`, a Durable Object's `className`, `component`,
  `runtime` and `uniqueKey`, a vector index's `dimensions` and `metric`);
  `BindingConfig.passwordVariable(name)` names a PostgreSQL entry's password variable.
- **Locally:** `BindingConfig.builder(Kind.SQLITE).queryUrl(url).token(token)` reaches a
  database node's SQLite query API directly; `connectionString` (PostgreSQL) and `target` (a
  service binding to a local server) are the other local targets, with the JSON names of the
  other SDKs (`"queryUrl"`, `"connectionString"`, `"target"`).
- **SQLite values:** `bind` takes `null`, `Boolean` (1/0), integers within 64 bits (also
  `BigInteger`), finite `Double`/`Float` (REAL), `BigDecimal`, `String`, `byte[]`/`ByteBuffer`
  (blobs), `Instant`/`OffsetDateTime`/`ZonedDateTime`/`LocalDateTime` (ISO 8601 in UTC) and
  `LocalDate`. Results hold `null`, `Long`, `Double`, `String` and `byte[]`; integers outside
  ±(2^53 − 1) come back as decimal strings (ADR-0083), and `row.getLong("id")`,
  `row.getBigInteger`, `row.get(column, type)` and record mapping read them exactly.
  `first()` returns an empty `Optional` without rows, `first(column)` `null`.

## Errors

Every error of a call is an unchecked `OpngwException` with `code()`, `message()`, `status()`
(0 before or without an answer) and `binding()`; its class is the category, as in the other
SDKs: `BindingNotFoundException`, `ObjectNotFoundException`, `KeyNotFoundException`,
`InstanceNotFoundException`, `WorkflowNotFoundException`, `MessageNotFoundException` (all
`NotFoundException`), `WrongKindException`, `InvalidRequestException`,
`PreconditionFailedException`, `NotModifiedException`, `RangeNotSatisfiableException`
(`size()`), `TooLargeException`, `FullException`, `InstanceExistsException`,
`InstanceFinishedException`, `BusyException`, `RejectedException`, `RateLimitedException` and
`EmailSendException` (`retryAfter()`), `UnavailableException`, `TimeoutException`,
`SQLiteException` (every other code of a SQLite call), `UnknownCallException`,
`MethodNotAllowedException` (`allow()`), `UnsupportedException`, `ConfigurationException`;
`ObjectException` is a Durable Object's remote exception. An interrupted call fails with code
`canceled` and keeps the thread's interrupt flag.

## Identity

```java
IdentityKeys keys = new RemoteIdentityKeys("https://shop.example/.well-known/opngw/jwks.json");
VerifyIdentityOptions options = VerifyIdentityOptions.of(keys, System.getenv("IDENTITY_AUDIENCE"));
Identity caller = Identity.of(request::getHeader, options); // X-Opngw-Identity, or IdentityException
```

`Identity.verify(token, options)` checks EdDSA (the JDK's Ed25519) and the token type, the
signature with the key named by `kid` (a `RemoteIdentityKeys` fetches its set again for an
unknown `kid`, at most every 30 seconds, and keeps it 5 minutes), issuer `opngw`, the audience,
and `exp`, `nbf` and `iat` with a leeway (`Identity.LEEWAY`, 5 seconds). `IdentityKeys.of(…)`
is a fixed key set.

## JSON

`com.opngw.sdk.json` is the SDK's own small JSON reader and writer, so the SDK clashes with no
JSON library of the application: `Json.parse` builds a tree of `JsonValue`s whose numbers keep
their exact text (`asLong()`, `asBigInteger()`, `asBigDecimal()`, `asDouble()`), `Json.write`
writes compact JSON, `Json.from(value)` and `Json.to(tree, Type)` convert Java values, lists,
maps and records (by their components' names).

The bindings RPC as the SDKs read it:
[docs/contract.md](https://github.com/benouarets-dev/opngw-sdk/blob/main/docs/contract.md).

License: AGPL-3.0-only.
