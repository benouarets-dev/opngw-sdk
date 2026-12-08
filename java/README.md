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

## Buckets (R2)

```java
Bucket files = env.bucket("files");
BucketObject stored = files.put("receipts/1.pdf", RequestBody.of(Path.of("1.pdf")),
    BucketPutOptions.defaults()
        .withHttpMetadata(HttpMetadata.none().withContentType("application/pdf"))
        .withCustomMetadata(Map.of("owner", "ada"))
        .withIfNoneMatch("*")); // R2's onlyIf: PreconditionFailedException when it does not hold
try (BucketObjectBody obj = files.get("receipts/1.pdf",
    BucketGetOptions.defaults().withRange(BucketRange.of(0, 1024)).withIfMatch(stored.etag()))) {
  obj.body().transferTo(out); // streamed; close it (try-with-resources) when done
}
BucketObject head = files.head("receipts/1.pdf"); // ObjectNotFoundException when missing
files.listAll(BucketListOptions.defaults().withPrefix("receipts/")).forEach(o -> ...); // lazy Stream
files.delete("a", "b");
```

- **Reads:** `get` streams the body (`body()`, `bytes()`, `text()`, `json()`); `BucketRange.of`,
  `from` and `suffix` read part of it (`range()`; `RangeNotSatisfiableException` with the
  object's `size()`). Conditions: `withIfMatch` / `withUploadedBefore` →
  `PreconditionFailedException`, `withIfNoneMatch` / `withUploadedAfter` → `NotModifiedException`.
- **Uploads:** `RequestBody.of(byte[] | String | Path | InputStream[, length])` (or a JDK
  `BodyPublisher`); a stream without a length goes chunked and the proxy stores a long body in
  parts of 8 MiB (a multipart upload). A conditional upload sends `Expect: 100-continue`, so a
  failed condition is answered before the body is sent. Keys (1–1024 bytes of UTF-8) and custom
  metadata (HTTP token names, printable ASCII values, 2 KiB together) are checked before a call.
- **Pages:** `list` returns a `BucketListing` (`objects`, `delimitedPrefixes`, `truncated`,
  `cursor`); `listAll` fetches page after page as the stream is read.
- **Versions** (opngw ADR-0107): `versionId()` on get, head and put;
  `BucketGetOptions.withVersionId`, `headVersion`, `deleteVersion`, `listVersions` (by key,
  newest first, `BucketObjectVersion` with `latest` and `deleteMarker`).

## KV (Workers KV)

```java
Kv config = env.kv("config");
config.put("flags", "{\"beta\": true}", KvPutOptions.defaults()
    .withExpirationTtl(Duration.ofHours(1)).withMetadata(Map.of("v", 2)));
KvValue flags = config.get("flags"); // KeyNotFoundException when missing or expired
JsonValue tree = flags.json(); // also text(), bytes(), stream(), json(Type.class), metadata()
Map<String, KvValue> many = config.getMany(List.of("a", "b")); // up to 100, missing → null
KvList page = config.list(KvListOptions.defaults().withPrefix("user/").withLimit(100));
```

`KvGetOptions.withCacheTtl` (at least 30 s) lets the runner's proxy cache a read; without it
reads are strongly consistent. Keys (1–512 bytes, no NUL), values (2 MiB) and metadata (1024
bytes of JSON) are checked before a call; expirations must lie at least 60 s ahead.

## Queues (Cloudflare Queues)

```java
Queue jobs = env.queue("jobs");
String id = jobs.send(Map.of("order", 7)); // json; byte[] is sent as bytes
jobs.sendBatch(List.of(QueueMessage.text("zwei"), QueueMessage.bytes(data),
    QueueMessage.json(4).withDelay(Duration.ofHours(1))));

// Pull consumers: leases, acknowledged or retried.
List<Message> pulled = jobs.pull(QueuePullOptions.defaults().withBatchSize(10));
jobs.ack(List.of(pulled.get(0).leaseId()), List.of(Retry.of(pulled.get(1).leaseId(), Duration.ofMinutes(1))));

// Push consumers: the body of POST /.opngw/v1/queue.
MessageBatch batch = MessageBatch.fromJson(body);
batch.messages().forEach(m -> { if (handle(m.body())) m.ack(); else m.retry(Duration.ofSeconds(30)); });
JsonObject answer = batch.answer(null).toJson(); // batch.answer(error) after a failure
```

A message has at most 128 KiB, a batch 100 messages and 256 KiB, a delay 12 hours; the SDK
checks them before a call. In a batch the first decision per message wins; undecided messages
are acknowledged after the handler returned and retried after it failed.

## Service bindings

```java
Service payments = env.service("payments");
try (ServiceResponse res = payments.fetch(HttpRequest.newBuilder(URI.create("http://payments/charges"))
    .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":7}"))
    .header("content-type", "application/json").build())) {
  int status = res.status(); // the target's answer as it is, error statuses included
  JsonValue body = res.json();
}
ServiceResponse page = payments.fetch("http://payments/status");
```

Only the path and query of the URL count. Failures of the binding itself throw
(`BindingNotFoundException`, `WrongKindException`, `UnavailableException` when no instance of the
target became ready within 30 s); `BindingConfig.builder(Kind.SERVICE).target(url)` sends to a
local server instead.

## PostgreSQL (Hyperdrive)

```java
Postgres db = env.postgres("db");
try (Connection conn = db.connect()) { // org.postgresql:postgresql on the class path
  ...
}
ConnInfo owner = db.info(Postgres.Role.OWNER); // for migrations
String url = owner.jdbcUrl(); // jdbc:postgresql://…?sslmode=disable&prepareThreshold=0
Properties credentials = owner.jdbcProperties();
String libpq = owner.connectionString(); // postgres://user:password@host:port/database
```

No driver is bundled. The application role's values come from `OPNGW_BINDINGS` and
`OPNGW_BINDING_<NAME>_PASSWORD` without a call (always so for an own instance); the owner role and
standalone databases ask the proxy once per role. The proxy pools by transaction, so `jdbcUrl()`
turns off named server-side prepared statements (`prepareThreshold=0`). `ConnInfo.parse` reads a
`postgres://` URL; a `connectionString` in `OPNGW_BINDINGS` reaches a server directly.

## Database changes and row-level security

A database resource with `changes.webhooks` (opngw ADR-0128) delivers every change of its
captured tables to a queue (one message each) or a workflow (its params), with Supabase's
Database Webhooks fields. `DatabaseChange.parse` takes the body (a `JsonValue`, `Message.body()`'s
map, or its JSON as `String` or `byte[]`) and throws `InvalidRequestException` when it is not an
event:

```java
Invocations.builder().queue(batch -> {
  for (Message message : batch.messages()) {
    DatabaseChange change = DatabaseChange.parse(message.body()); // or event.payload() in a workflow
    if (change.table().equals("orders") && change.type() == DatabaseChangeType.INSERT) {
      notify(change.record()); // a JsonObject; null for DELETE; change.id() drops duplicates
    }
  }
});
```

PostgreSQL policies name the end user with Supabase's helpers (`auth.uid()`, `auth.role()`,
`auth.jwt()`, ADR-0129). Set the claims of the verified identity first in each transaction:

```java
JsonObject claims = Postgres.identityClaims(identity); // from Identity.verify
try (Connection conn = env.postgres("db").connect()) {
  conn.setAutoCommit(false);
  Postgres.claimsStatement(claims).execute(conn); // SELECT set_config('request.jwt.claims', ?, true)
  // queries here see auth.uid(): USING (owner_id = auth.uid())
  conn.commit();
}
```

The setting (`Postgres.CLAIMS_SETTING`, `request.jwt.claims`) is local to the transaction, so the
pool stays safe; `ClaimsStatement` has the `sql()` and its `parameter()` for other drivers
(`claimsStatementNumbered` writes `$1` for R2DBC and Vert.x). Other sign-ins pass any JSON object
(only `sub`, `role` and `scopes` matter).

## Workflows (Cloudflare Workflows)

```java
WorkflowBinding checkout = env.workflow("checkout");
WorkflowInstance instance = checkout.create("order-7", Map.of("order", 7)); // or create()
InstanceStatus status = instance.status(); // status(), output() (JsonValue), error()
instance.sendEvent("approved", Map.of("by", "ops"));
instance.pause(); instance.resume(); instance.restart(); instance.terminate();
List<WorkflowInstance> batch = checkout.createBatch(List.of(
    WorkflowCreateOptions.defaults().withId("a").withParams(1),
    WorkflowCreateOptions.defaults().withId("b")));
WorkflowInstance again = checkout.get("order-7"); // InstanceNotFoundException when missing
```

Instance ids are 1–100 characters of `[A-Za-z0-9_-]`, not starting with `-`
(`WorkflowBinding.validInstanceId`); params and event payloads are JSON of at most 1 MiB. The SDK
checks both before a call. `createBatch` (at most 100) is idempotent like Cloudflare's: a taken
id gives the existing instance. `checkout.instance(id)` names an instance without a call.

## Email (Cloudflare's send_email)

```java
EmailBinding mail = env.email("mail");
EmailSendResult sent = mail.send(new EmailMessageBuilder()
    .from(new EmailAddress("noreply@example.com", "Shop"))
    .to("ada@example.com")
    .subject("Receipt")
    .text("Thanks")
    .html("<p>Thanks</p>")
    .attachment(Attachment.of(pdf, "receipt.pdf", "application/pdf"))
    .idempotencyKey("order-7"));
mail.sendRaw("noreply@example.com", List.of("ada@example.com"), mime); // or send(RawEmail.of(…))
EmailStatus status = mail.status(sent.messageId()); // status(), events(), view()
```

Cloudflare's builder in Java: addresses are strings (`"Shop <a@example.com>"`) or
`EmailAddress(email, name)`, attachments carry base64 content (`Attachment.of(bytes, …)`,
`Attachment.base64(text, …)`, `Attachment.inline(bytes, …, contentId)`). The email service's
refusals throw `EmailSendException` with Cloudflare's `E_*` code (`retryAfter()` on
`E_RATE_LIMIT_EXCEEDED`; the proxy's own size limit is `E_CONTENT_TOO_LARGE`); a message that does
not match the interface throws `IllegalArgumentException` before any request. ADR-0108's
deprecated message shape is not offered.

## Vector indexes (Cloudflare Vectorize)

```java
VectorizeIndex index = env.vectorize("docs");
index.upsert(List.of(Vector.of("a", embedding).withNamespace("n").withMetadata(Map.of("genre", "doc"))));
VectorMatches found = index.query(embedding, VectorQuery.defaults()
    .withTopK(3)
    .withFilter(Map.of("genre", "doc", "year", Map.of("$gte", 2000)))
    .withReturnMetadata(VectorQuery.ReturnMetadata.ALL));
found.matches().get(0).score();
index.queryById("a"); index.getByIds(List.of("a")); index.deleteByIds(List.of("a"));
VectorIndexInfo info = index.describe(); // dimensions, metric, vectorCount, …
```

Values are `float[]` (the index keeps 32-bit floats). Vectorize's limits are checked before a
call: ids 1–64 bytes, namespaces at most 64 bytes, 1–1536 finite values, metadata an object of at
most 10 KiB, `topK` 1–100 (50 with values or all metadata) as `InvalidRequestException`, more than
1000 vectors or ids as `TooLargeException`. A match's score is NaN where the index has none.

## Images (Cloudflare's images binding)

```java
ImagesBinding images = env.images("media");
ImageInfo info = images.info(data); // format, fileSize, width, height (SVG: the format only)
ImageResult result = images.input(data)
    .transform(Map.of("width", 200, "fit", "cover"))
    .draw(images.input(logo).transform(Map.of("width", 32)),
        ImageDrawOptions.defaults().withOpacity(0.5).withBottom(10).withRight(10))
    .output(ImageOutput.of("webp").withQuality(80));
result.contentType(); result.bytes(); result.image(); // image/webp
```

Inputs are `byte[]` or an `InputStream`. Refusals of the engine throw `ImagesException` with
Cloudflare's number (`imagesCode()`: 9401, 9412, 9413, 9432, 9520, …) and the message
`IMAGES_TRANSFORM_ERROR <code>: <message>`; `text(…)`, `rgb`/`rgba` output, a composite other
than `over` and a drawn chain with draws of its own are refused with 9432 before a call.

## Videos and media (Cloudflare's stream and media bindings)

```java
StreamBinding stream = env.stream("STREAM"); // videos on opngw's control plane (ADR-0131 §7)
StreamVideo video = stream.upload("https://example.com/talk.mp4",
    StreamVideoParams.defaults().withMeta(Map.of("name", "Talk")));
StreamDirectUpload direct = stream.createDirectUpload(
    StreamVideoParams.defaults().withMaxDurationSeconds(600)); // direct.uploadURL()
String token = stream.video(video.id()).generateToken();
stream.video(video.id()).captions().upload("en", vtt);
List<StreamVideo> recent = stream.videos().list(StreamListParams.defaults().withLimit(10));

MediaResult frame = env.media("MEDIA").input(data)
    .transform(MediaTransform.defaults().withWidth(640).withFit("cover"))
    .output(MediaOutput.of("frame").withTime("5s").withFormat("jpg"));
frame.contentType(); frame.bytes(); // image/jpeg
```

Stream failures throw Cloudflare's classes as `StreamBadRequestException`,
`StreamNotFoundException`, `StreamForbiddenException`, … (all `StreamException` with
`streamCode()`, Cloudflare's number, `statusCode()` and `errorName()`, Cloudflare's class name); a
direct upload without `maxDurationSeconds`, a watermark from a URL and a download type other than
`default` are refused before a call. Media refusals throw `MediaException` with Cloudflare's
number (`mediaCode()`: 9401 options, checked before a call, 9402 an input over 100 MB, 9523 a
failed job); an input is used once.

## Browsers (Cloudflare Browser Rendering)

```java
Browser browser = env.browser("browser");
String session = browser.acquire(60_000); // keep-alive in ms, 10 000–1 200 000
String ws = browser.webSocketUrl(session); // ws:// or wss://, for connectOverCDP
browser.sessions(); browser.history(); browser.limits(); browser.getSession(session); // null when gone
browser.closeSession(session); // "closing" or "closed"
LiveView live = browser.liveViewUrl(session, LiveViewOptions.defaults().withMode(LiveViewOptions.INTERACTIVE));

String html = browser.content(Map.of("url", "https://example.com"));
byte[] png = browser.screenshot(Map.of("url", "https://example.com"));
List<ScrapeResult> found = browser.scrape(Map.of("url", "…", "elements", List.of(Map.of("selector", "h1"))));
QuickActionResponse raw = browser.quickAction("pdf", Map.of("url", "…")); // status, headers, body
```

Quick actions take Cloudflare's bodies (maps, records or JSON trees): `content`, `markdown`,
`links`, `scrape`, `snapshot`, `json`, `accessibilityTree`, `screenshot` and `pdf`. A failure
envelope throws with the first error's code (`"2001"`, …) and the HTTP status (429 a
`RateLimitedException` with `retryAfter()`); `too_many_sessions` is a `RateLimitedException` too. `liveViewUrl`
(ADR-0130 L2) returns a signed Live View URL (`liveViewUrl`, `devtoolsFrontendUrl`, `expiresAt`);
treat it as a credential; mode and lifetime (at most an hour) are checked before the call.

## Durable Objects (clients)

```java
DurableObjectNamespace counters = env.durableObject("counters");
DurableObjectStub stub = counters.getByName("lobby"); // get(idFromName("lobby")); no call
Object n = stub.call("increment", 1); // decoded result; Undefined.INSTANCE without one
long m = stub.callAs(Long.class, "increment", 1);
try (ServiceResponse res = stub.fetch("http://counters/state")) { res.status(); res.text(); }
DurableObjectId id = counters.newUniqueId(); // or idFromString(hex), checked against the namespace
```

Ids are computed locally from the namespace's `uniqueKey` as workerd computes them (64 hex
digits, `name()` for ids made by name). Calls go through the bindings proxy
(`/v1/objects/{binding}/{id}/rpc/{method}` and `/fetch/{path}`) with the object's name and the
current event's chain (`DurableObjectNamespace.withObjectChain`). Arguments and results are
opngw's tagged JSON (ADR-0121 §4, `RpcValues.encode`/`decode`): `BigInteger` and longs beyond
2^53 as bigints, `byte[]`, `Instant`, `Undefined.INSTANCE`, maps with other keys than strings,
sets, exceptions, records; other values throw `UnsupportedException`. A method that threw
throws `ObjectException` with the remote name and message; the object's `fetch` answers come back
as they are, failures of the call (`UnavailableException` when the host is down, …) throw.

A client's WebSocket goes to an object with `stub.forwardWebSocket(url, headers, peer)`: the
application accepts the client's socket on its own server stack (Jakarta WebSocket, Spring, …)
and hands its end over as a `WebSocketPeer` (`sendText`, `sendBinary`, `close`); the call returns
the object's end, a `java.net.http.WebSocket`, for the client's messages. When the object does not
accept, the client is closed with `1011` and the call throws.

## Durable Object classes (com.opngw:sdk-objects)

```java
public class Counter extends DurableObject {
  public Counter(State ctx, Env env) {
    super(ctx, env);
  }

  public long increment(long by) { // RPC method "increment"
    Long n = ctx.storage().get("count", Long.class);
    long next = (n == null ? 0 : n) + by;
    ctx.storage().put("count", next);
    return next;
  }

  @Override
  public Response fetch(Request request) {
    if ("websocket".equals(request.header("upgrade"))) {
      ctx.acceptWebSocket(request, "room"); // hibernating: the socket lives in the proxy
      return Response.empty();
    }
    var rows = ctx.storage().sql().exec("SELECT count(*) AS n FROM t").one();
    return Response.json(rows);
  }

  @Override
  public void webSocketMessage(WebSocket ws, String message) {
    for (WebSocket other : ctx.getWebSockets("room")) other.send(message);
  }

  @Override
  public void alarm(AlarmInfo info) { ... } // ctx.storage().setAlarm(Instant)
}

ObjectHost objects = ObjectHost.builder(env).register(Counter.class, Counter::new).build();
Invocations invocations = Invocations.builder().objectHost(objects).build(); // with the others
```

The runner runs the component once more as its class host (`OPNGW_OBJECT_HOST=1`,
`ObjectHost.isObjectHost()`); the invocation handler (`InvocationsHttpHandler`,
`InvocationsFilter`) serves the object protocol under `/.opngw/v1/objects` there. Public instance
methods are RPC methods, named as written; arguments are converted to the parameter types (missing
ones are `null` or zero, a `void` method returns `undefined`, a `CompletionStage` is awaited).
Classes in a named module must open or export their package to `com.opngw.sdk.objects`. One
instance per object lives in the process, evicted 10 s after its last event; the proxy delivers
one event at a time (re-entrant calls of the object's own chain excepted), so methods need no
locks. `ctx.blockConcurrencyWhile` holds other events (30 s at most, then the object is reset),
`ctx.waitUntil` keeps it in memory.

Storage is one SQLite file per object in workerd's layout (org.xerial:sqlite-jdbc) under
`OPNGW_OBJECTS_DIR` or `/var/lib/opngw-objects`: `get`/`put`/`delete` of keys and lists of keys,
`deleteAll`, `list(ListOptions)`, `transaction`, `sync`, `getAlarm`/`setAlarm`/`deleteAlarm`
(alarms in the namespace's `metadata.sqlite`), and `sql().exec(query, bindings…)` with its
`Cursor` (`toArray`, `one`, `raw`, `columnNames`, `rowsRead`, `rowsWritten`) and `databaseSize()`.
Every call is synchronous and committed when it returns; `_cf_` tables and a second statement
throw `ObjectException`. WebSockets: `acceptWebSocket(request, tags…)` in `fetch`,
`getWebSockets(tag)`, `getTags`, `setWebSocketAutoResponse(new WebSocketRequestResponsePair(…))`,
`getWebSocketAutoResponseTimestamp`, and the handle's `send`, `close`,
`serializeAttachment`/`deserializeAttachment` (2 KiB).

## Workflows in Java (the application side)

```java
Workflow checkout = (event, step) -> {
  long order = event.payloadAs(Long.class);
  JsonValue reservation = step.run("reserve", () -> reserve(order)); // Cloudflare's step.do
  step.sleep("cool-off", "10 minutes"); // or a Duration; sleepUntil(name, Instant)
  StepEvent approval = step.waitForEvent("approval", "approved", Duration.ofDays(1));
  return step.run("pay", String.class,
      StepConfig.defaults().withRetries(5, Duration.ofSeconds(10), RetryConfig.Backoff.EXPONENTIAL)
          .withTimeout(Duration.ofMinutes(1)),
      () -> pay(reservation));
};
```

A workflow is a `Workflow` lambda or a `WorkflowEntrypoint<E>` subclass (with `env()`); its
steps' outputs go through JSON, so the first run returns what a replay does. Each engine call
replays the recorded steps without running them again and runs new ones until the first that
sleeps, waits or fails (`WorkflowRunner.run(workflow, body)` answers one call; `Invocations`
does it for you). Throw `NonRetryableException` (also as a cause) to fail a step without
retries; a step out of retries, or a wait that timed out (`isTimeout()`), throws
`WorkflowStepException` at its place in every later call. Steps may run in parallel threads.
Keep side effects and anything non-deterministic inside steps, and catch `Exception`, not
`Throwable`: a suspended call ends the code with an internal `Error`.

## Invocations (cron, queues, mail, workflows)

```java
Invocations invocations = Invocations.builder()
    .scheduled(c -> cleanUp(c.cron(), c.scheduledTime()))
    .queue(batch -> batch.messages().forEach(m -> ship(m.json())))
    .email(message -> {
      if ("fail".equals(message.auth().dmarc())) { message.setReject("DMARC failed"); return; }
      message.forward("support@example.net", Map.of("X-Ticket", "42"));
      message.reply(EmailReply.of("Re: " + message.subject(), "Thanks, got it."));
    })
    .workflow(checkout) // or workflow("name", wf) for several
    .build();

// The JDK's server:
server.createContext("/", new InvocationsHttpHandler(invocations, app));
// A servlet container (com.opngw:sdk-servlet): Tomcat, Jetty, Spring Boot, …
context.addFilter("opngw", new InvocationsFilter(invocations)).addMappingForUrlPatterns(null, false, "/*");
// Anything else:
InvocationResponse answer = invocations.handle(method, path, headers, body); // null: not ours
```

opngw calls `POST /.opngw/v1/scheduled`, `/queue`, `/email` and `/workflow` on the component's
own port with `authorization: Bearer $OPNGW_INVOCATION_TOKEN`, compared in constant time (a
missing or wrong token, or none configured, is 401; `token(…)` sets it explicitly). A fire
answers `{"ok": true}` or 500 with the error; a missing handler is 501; bodies over 1 MiB are
413. Queue messages the handler neither acknowledged nor retried are acknowledged when it
returns and retried when it throws. A received `EmailMessage` (`from()`, `to()`, `headers()`,
`header(name)`, `raw()`, `subject()`, `text()`, `html()`, `attachments()`, `auth()` with SPF,
DKIM and DMARC) records `setReject`, `forward` (only `X-` headers) and one `reply` (structured or
`EmailReply.raw(mime)`); a throw is a temporary failure. `objectHost(…)` plugs in a Durable
Object class host (`/.opngw/v1/objects/…`, ADR-0121).

## Dev runtime (`com.opngw:sdk-dev`)

A local opngw for development and tests: SQLite bindings on files or in memory (D1's semantics;
sessions on the one file: always the primary, bookmarks `0000000000000000-<commits>`), buckets
with R2's conditions, ranges, metadata and versions, KV with expiration, queues with consumers,
retries and dead-letter queues, cron, workflows on a local engine, email kept as `.eml` files,
vector indexes, low-fidelity images, service and PostgreSQL bindings, all behind a bindings RPC
server, so this process (`dev.env()`), any other SDK or a container (`dev.environ()`) uses it
unchanged. State lives in memory, or in `<dir>/state.sqlite` (the same schema as the other SDKs'
dev runtimes) and `<dir>/<name>.sqlite`.

```java
import com.opngw.sdk.*;
import com.opngw.sdk.dev.*;

InvocationTarget component = (path, headers, body) -> {
  if (path.equals(InvocationTarget.QUEUE_PATH)) { // a queue batch
    MessageBatch batch = MessageBatch.fromJson(body);
    batch.messages().forEach(m -> { if (!handle(m)) m.retry(); });
    return new InvocationTarget.Answer(200, Json.writeBytes(batch.answer().toJson()));
  }
  return new InvocationTarget.Answer(200, new byte[0]); // a cron fire
};
try (DevRuntime dev = DevRuntime.builder()
        .clock(DevClock.virtual(Instant.parse("2026-12-04T10:00:00Z"))) // default the real clock
        .dir(".opngw/dev") // default in memory
        .binding("db", DevBinding.of(Kind.SQLITE))
        .binding("files", DevBinding.builder(Kind.BUCKET).versioning(true).build())
        .binding("jobs", DevBinding.builder(Kind.QUEUE)
            .consumer(DevConsumer.defaults().withRetries(1).withDeadLetter("jobs-dlq")).build())
        .binding("jobs-dlq", DevBinding.of(Kind.QUEUE))
        .cron("*/15 * * * *")
        .invocations(component) // or .target("http://localhost:8080"), a container's URL
        .start();
    Env env = dev.env()) {
  env.queue("jobs").send(Map.of("id", 1));
  dev.drain(); // ticks; on a virtual clock it jumps to the next delayed message or retry
  Delivery d = dev.deliverQueue("jobs"); // one batch by hand
  dev.scheduled("0 3 * * *"); // a cron fire now
  Map<String, String> vars = dev.environ(); // OPNGW_BINDINGS_URL, OPNGW_BINDINGS, token
}
```

- **Time:** `tick()` does what is due once (cron fires of the current minute, catching up the
  last five; one batch per queue with a consumer), `drain()` until nothing is left, `run()`
  every 250 ms until closed (`spawn()` on a virtual thread). `Cron.parse(expr)` with
  `matches(Instant)` and `next(Instant)` evaluates cron like opngw (five fields, UTC, either day
  field).
- **Invocations:** `invocations(Invocations)` delivers to the SDK's `Invocations` in this
  process (its scheduled and queue handlers; give both the same `token`), `invocations(
  InvocationTarget)` to any function of (path, headers, body), `target(url)` to a component's
  HTTP server (`POST /.opngw/v1/scheduled` and `/.opngw/v1/queue` with the bearer token).
- **Queues:** ids neither acknowledged nor retried are acknowledged; an answer other than 200
  (or a throwing target) retries the whole batch; a message retried after its last attempt
  moves to the dead-letter queue (or is deleted). `retries`, `retryDelay` and `deadLetter`
  apply to pulled messages too; `DevBinding.deliveryDelay` delays every message.
- **Local bindings:** with `com.opngw:sdk-dev` on the class or module path,
  `BindingConfig.builder(Kind.SQLITE).file("app.sqlite")` (or `":memory:"`) and
  `.memory(true)` for buckets, KV and queues work in `Env` as they do in the other SDKs
  (`{"kind": "kv", "memory": true}` in `OPNGW_BINDINGS`): each is served by a runtime of its
  own for the life of the process.
- **Workflows:** each workflow binding has a `WorkflowEngine` (`dev.workflow("checkout")`) that
  mirrors opngw's engine on the runtime's clock: replay, retries with backoff, sleeps, waits for
  events, pause, resume, terminate and restart. A workflow of the `Invocations` given to
  `invocations(Invocations)` (`workflow(...)` or `workflow(name, ...)`) runs in this process;
  otherwise each call goes to the invocations target (`POST /.opngw/v1/workflow`).
  `DevBinding.builder(Kind.WORKFLOW).workflow("name").retries(3)` sets the name in each call and
  the component's `workflow.retries`. `tick()` calls every due instance, `drain()` jumps the
  virtual clock to the next sleep or retry.
- **Email:** `send` and `sendRaw` run the email service's checks with its `E_*` codes (50
  recipients, 32 attachments, 25 MiB, Cloudflare's header rules, idempotency keys) and the
  manifest's policy: `allowedSenderAddresses` (addresses or bare domains, else
  `E_SENDER_NOT_VERIFIED`), `destinationAddress` or `allowedDestinationAddresses` (else
  `E_RECIPIENT_NOT_ALLOWED`). Every message is kept instead of sent: `status(messageId)`
  answers it, `<dir>/email/<binding>/<id>.eml` holds it, and one line on standard error logs it.
- **Vector indexes:** `DevBinding.builder(Kind.VECTORIZE).dimensions(768).metric("euclidean")
  .metadataIndexes(Map.of("genre", "string"))` (no dimensions: the first write fixes them);
  exhaustive search with the proxy's scores (cosine similarity, Euclidean distance, negative dot
  product), metadata filters (`$eq`, `$ne`, `$in`, `$nin`, `$lt`, `$lte`, `$gt`, `$gte`, dot
  paths) and Vectorize's limits; vectors live in the state database.
- **Images (low fidelity, like wrangler dev):** `info` reads format and size from PNG, JPEG,
  GIF and WebP headers (SVG: the format only); a transform passes the input through in its own
  format and refuses a format conversion with 9432.
- **Browsers, stream and media bindings** are listed for discovery and answer 501
  `unsupported_in_dev`: browsers run on opngw runners only (ADR-0130), videos and media jobs on
  opngw's control plane (ADR-0131 §7).

```java
WorkflowEngine engine = WorkflowEngine.of((event, step) -> step.run("charge", () -> 42));
DevWorkflowInstance i = engine.create("order-1", Map.of("id", 1)).run(); // virtual clock
assert i.status().equals("complete") && i.outputAs(Integer.class) == 42;
```

## Components

The runner gives each container `OPNGW_COMPONENTS` (opngw ADR-0162 §1): the environment's other
components by name, with host, port, protocol (`http`, `http2`, `grpc` or `tcp`) and, except for
`tcp`, a base URL; `tls()` is true when the component serves mTLS (its URL is then `https://`,
see below). A missing or empty variable means no components; a newer version of the
format or malformed JSON is a configuration error. The names resolve only inside the
environment's private network, from one component to another, never from browsers.

```java
Component api = Components.get("api"); // ConfigurationException if unknown
HttpRequest health = HttpRequest.newBuilder(URI.create(api.url() + "/health")).build();
ManagedChannel rpc = ManagedChannelBuilder.forTarget(Components.get("rpc").address()).build();
Set<String> names = Components.fromEnv().keySet();
```

## Caller identity

Each container component has its own identity (opngw ADR-0162, addendum 2026-12-08):
`OPNGW_IDENTITY_DIR` (default `/etc/opngw-identity`) holds `tls.crt`, `tls.key` and `ca.pem`, and
its certificate names it `spiffe://opngw/component/<app>/<env>/<component>`. A component signs a
caller token for one target (valid 300 s, ES256 with the certificate chain in `x5c`); the target
verifies the chain to the installation root, the signature, that the token is for itself, the
lifetime (±60 s), that it was not used before, and that the caller is in `OPNGW_CALLERS`. Without
`OPNGW_CALLERS` every token is refused. A refused token is a `RejectedException` with the code
`unauthorized`. The files are read again when they change. Send the token as
`Authorization: Opngw-Identity <token>` on HTTP or under the gRPC metadata key `opngw-identity`.

```java
String token = CallerIdentity.callerToken("pay"); // a sibling's name or a full SPIFFE ID
builder.header("Authorization", CallerIdentity.authorization(token));

// In pay:
Caller caller = CallerIdentity.verifyCaller(CallerIdentity.parseAuthorization(header));
System.out.println(caller.component() + " of " + caller.application());
```

`CallerIdentity.builder().dir(…).clock(…).env(…).build()` takes another directory, clock or
variables, e.g. in tests.

### mTLS between components

A component with `components.<c>.mtls` gets `OPNGW_MTLS=optional|required`
(`CallerIdentity.mtls()`, empty when unset); its siblings see `tls()` set. The server presents its
`tls.crt` and accepts a client certificate only when the chain leads to `ca.pem` through the
workload CA (a component) or the tenant mTLS CA (a gateway, `spiffe://opngw/gateway|edge/<node>`),
and only with `clientAuth` in its extended key usage. `optional` asks for a certificate, `required` refuses a handshake without one. The files are read
again for each new handshake when they change, so a renewed certificate never drops a connection.
The client presents its own certificate and accepts the server only with a chain through the
workload CA, the component's name among its DNS names and `serverAuth` in its extended key usage
(component certificates carry both, gateway certificates only `clientAuth`, those of the internal
ACME server only `serverAuth`). The SDK's trust manager checks the extended key usage itself, so
the handshake fails.

```java
// In pay (server): SSLContext plus the parameters of the mode, e.g. for the JDK's HttpsServer.
MtlsMode mode = CallerIdentity.mtls().orElseThrow();
SSLContext context = CallerIdentity.mtlsServerContext();
server.setHttpsConfigurator(new HttpsConfigurator(context) {
  @Override public void configure(HttpsParameters p) {
    p.setSSLParameters(CallerIdentity.configureServer(context.getDefaultSSLParameters(), mode));
  }
});
Optional<Caller> peer = CallerIdentity.mtlsPeerCaller(exchange.getSSLSession());
// empty: no certificate; peer.get().isGateway(): a gateway; else a component in OPNGW_CALLERS

// In api (client):
HttpClient client = CallerIdentity.mtlsHttpClient("pay");
client.send(HttpRequest.newBuilder(URI.create(Components.get("pay").url() + "/v1")).build(), …);
```

gRPC (grpc-java): use `mtlsClientContext("pay")` / `mtlsServerContext()` with a transport that
takes an `SSLContext` (OkHttp, or Netty through a `JdkSslContext`); this SDK adds no gRPC
dependency. A component not in `OPNGW_CALLERS` is a `RejectedException` (`unauthorized`) from
`peerCaller`.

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
`ObjectException` is a Durable Object's remote exception; `ImagesException` (`imagesCode()`) is
an error of the image engine. An interrupted call fails with code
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
