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

## Buckets, KV, queues, PostgreSQL, services

```csharp
var files = env.Bucket("files"); // like R2
await files.PutAsync("receipts/1.pdf", stream, new BucketPutOptions
{
    HttpMetadata = new() { ContentType = "application/pdf" },
    CustomMetadata = new Dictionary<string, string> { ["owner"] = "ada" },
    IfNoneMatch = "*",                                   // R2's onlyIf: PreconditionFailedException
});
await using (var obj = await files.GetAsync("receipts/1.pdf", new BucketGetOptions { Range = new() { Offset = 0, Length = 1024 } }))
{
    await obj.Body.CopyToAsync(output);                  // streamed; obj.Size, obj.Etag, obj.Range, obj.VersionId
}
await foreach (var o in files.ListAllAsync(new BucketListOptions { Prefix = "receipts/" })) { /* page by page */ }
await files.DeleteAsync(["a", "b"]);
var versions = await files.ListVersionsAsync(new BucketListVersionsOptions { Prefix = "receipts/" }); // ADR-0107

var config = env.Kv("config"); // like Workers KV
await config.PutAsync("flags", """{"beta": true}""", new KvPutOptions { ExpirationTtl = TimeSpan.FromHours(1), Metadata = new { plan = "pro" } });
var flags = (await config.GetAsync("flags")).Json<Flags>(); // .Text(), .Value (bytes), .OpenRead(); OpngwKeyNotFoundException when missing
var several = await config.GetManyAsync(["a", "b"]);        // null for missing keys
var keys = await config.ListAsync(new KvListOptions { Prefix = "user/" });

var jobs = env.Queue("jobs"); // like Cloudflare Queues
await jobs.SendAsync(new { order = 7 }, new QueueSendOptions { Delay = TimeSpan.FromSeconds(30) });
await jobs.SendBatchAsync([new QueueMessage("zwei") { ContentType = QueueContentType.Text }, new QueueMessage(new byte[] { 0, 1 })]);
var pulled = await jobs.PullAsync(new QueuePullOptions { BatchSize = 10 }); // pull consumers
await jobs.AckAsync(pulled.Select(m => m.LeaseId!), [new QueueRetry(lease, TimeSpan.FromMinutes(1))]);
var batch = MessageBatch.FromJson(body);  // push consumers: POST /.opngw/v1/queue
batch.Messages[0].Retry(TimeSpan.FromSeconds(30)); batch.AckAll();
byte[] answer = batch.Answer(error).ToJson();

var db = env.Postgres("db"); // like Hyperdrive; no driver bundled
await using var source = NpgsqlDataSource.Create((await db.InfoAsync()).NpgsqlConnectionString()); // PostgresRole.Owner for migrations

var payments = env.Service("payments"); // like a Workers service binding
using var response = await payments.SendAsync(new HttpRequestMessage(HttpMethod.Post, "http://payments/charges") { Content = JsonContent.Create(new { amount = 7 }) });
using var client = payments.CreateClient(); // an HttpClient whose requests go through the binding
```

Limits are checked before a call, as in the other SDKs: bucket keys 1–1024 bytes of UTF-8,
custom metadata 2 KiB, objects 5 GiB; KV keys 1–512 bytes without NUL, values 2 MiB, metadata
1024 bytes of JSON, `CacheTtl` at least 30 s; queue messages 128 KiB, batches 100 messages and
256 KiB, delays up to 12 hours. A bucket upload streams: with `Size` or a seekable stream in one
request, otherwise chunked (the proxy stores a long body in parts of 8 MiB); a conditional upload
sends its body only after `100 Continue`. Bodies stream (`BucketObjectBody.Body`, the service's
`HttpResponseMessage`): dispose them. The PostgreSQL proxy pools by transaction, so leave Npgsql's
automatic preparation off and keep session state inside transactions. A service binding's target
answers come back as they are, error statuses included; only failures of the binding itself
(`binding_not_found`, `wrong_kind`, `unavailable`, …) throw.

## Workflows, email, vector indexes, images, browsers

```csharp
var checkout = env.Workflow("checkout"); // like a Cloudflare Workflows binding
var instance = await checkout.CreateAsync(new WorkflowCreateOptions { Id = "order-7", Params = new { order = 7 } });
await checkout.CreateBatchAsync([new() { Id = "a" }, new() { Id = "b" }]); // idempotent: a taken id gives that instance
var status = await instance.StatusAsync();                               // Status, Output (JsonElement), Error
await instance.SendEventAsync("approved", new { by = "ops" });           // PauseAsync, ResumeAsync, TerminateAsync, RestartAsync
var again = await checkout.GetAsync("order-7");                          // InstanceNotFoundException when missing

var mail = env.Email("mail"); // Cloudflare's send_email
var sent = await mail.SendAsync(new EmailMessageBuilder
{
    From = new EmailAddress("noreply@example.com", "Shop"), To = ["ada@example.com"], Subject = "Receipt",
    Text = "Thanks", Html = "<p>Thanks</p>",
    Attachments = [new Attachment(pdf, "receipt.pdf", "application/pdf")],
}, idempotencyKey: "order-7");
await mail.SendRawAsync("noreply@example.com", ["ada@example.com"], mime);
var delivery = await mail.StatusAsync(sent.MessageId);                   // Status, Events

var index = env.Vectorize("docs"); // like Cloudflare Vectorize
await index.UpsertAsync([new Vector("a", embedding) { Namespace = "en" }.WithMetadata(new { genre = "doc" })]);
var found = await index.QueryAsync(embedding, new VectorQuery { TopK = 3, Filter = new { genre = "doc" }, ReturnMetadata = ReturnMetadata.All });
// QueryByIdAsync, GetByIdsAsync, DeleteByIdsAsync, DescribeAsync

var images = env.Images("media"); // like Cloudflare's images binding
var info = await images.InfoAsync(bytes);                                // Format, FileSize, Width, Height
var result = await images.Input(bytes).Transform(new { width = 200, fit = "cover" })
    .Draw(logo, new ImageDrawOptions { Bottom = 8, Right = 8, Opacity = 0.8 })
    .OutputAsync(new ImageOutput { Format = "webp", Quality = 80 }); // result.ContentType, result.Bytes, result.Image()

var browser = env.Browser("browser"); // like Cloudflare Browser Rendering
var session = await browser.AcquireAsync(TimeSpan.FromMinutes(1));
var ws = browser.WebSocketUrl(session); // PuppeteerSharp's BrowserWSEndpoint, Playwright's ConnectOverCDPAsync
var html = await browser.ContentAsync(new { url = "https://example.com" });
var png = await browser.ScreenshotAsync(new { url = "https://example.com" });
// SessionsAsync, HistoryAsync, LimitsAsync, GetSessionAsync, CloseSessionAsync, QuickActionAsync, MarkdownAsync,
// LinksAsync, ScrapeAsync, SnapshotAsync, JsonAsync, AccessibilityTreeAsync, PdfAsync
```

Instance ids are 1–100 characters of `[A-Za-z0-9_-]` not starting with `-`
(`WorkflowBinding.ValidInstanceId`); params and event payloads at most 1 MiB of JSON. The email
service's refusals throw `EmailSendException` with Cloudflare's `E_*` code (`RetryAfter` on
`E_RATE_LIMIT_EXCEEDED`); a message that does not match the interface throws `ArgumentException`
before any request. Vectorize's limits are checked before a call: ids 1–64 bytes, 1–1536 finite
values, metadata a JSON object of at most 10 KiB, 1000 vectors or ids per call, `TopK` 1–100 (50
with values or all metadata). The image engine's refusals throw `ImagesException` with Cloudflare's
number (`ImagesCode`, `Message` reads `IMAGES_TRANSFORM_ERROR <code>: <message>`); text overlays,
`rgb`/`rgba`, composites other than `over` and nested draws are refused with 9432 before a call. A
quick action's failure envelope throws with Cloudflare's code as a string (`"2001"`) and the HTTP
status; `too_many_sessions` is a `RateLimitedException`.

## Videos and media (Cloudflare's stream and media bindings)

```csharp
var stream = env.Stream("STREAM"); // videos on opngw's control plane (ADR-0131 §7)
var video = await stream.UploadAsync("https://example.com/talk.mp4", new StreamVideoParams { Creator = "me" });
var direct = await stream.CreateDirectUploadAsync(new StreamVideoParams { MaxDurationSeconds = 600 });
var token = await stream.Video(video.Id).GenerateTokenAsync();
await stream.Video(video.Id).Captions.UploadAsync("en", vtt);
var recent = await stream.Videos.ListAsync(new StreamListParams { Limit = 10 });

var frame = await env.Media("MEDIA").Input(bytes)
    .Transform(new MediaTransform { Width = 640, Fit = "cover" })
    .OutputAsync(new MediaOutput { Mode = "frame", Time = "5s", Format = "jpg" });
frame.ContentType; frame.Bytes; // image/jpeg
```

Stream failures throw Cloudflare's classes as `StreamBadRequestException`,
`StreamNotFoundException`, `StreamForbiddenException`, … (all `StreamException` with `StreamCode`,
Cloudflare's number, `StatusCode` and `ErrorName`, Cloudflare's class name); a direct upload
without `MaxDurationSeconds`, a watermark from a URL and a download type other than `default` are
refused before a call. Media refusals throw `MediaException` with Cloudflare's number
(`MediaCode`: 9401 options, checked before a call, 9402 an input over 100 MB, 9523 a failed job);
an input is used once.

## Invocations, workflows and received mail

opngw calls a component on its own port, never through a route, with
`authorization: Bearer $OPNGW_INVOCATION_TOKEN`: cron fires (`POST /.opngw/v1/scheduled`), queue
batches (`/queue`), received mail (`/email`) and workflow calls (`/workflow`). `Invocations`
answers them; `Opngw.Sdk.AspNetCore` puts it in front of an ASP.NET Core application:

```csharp
using Opngw.Sdk;
using Opngw.Sdk.AspNetCore;

var app = WebApplication.CreateBuilder(args).Build();
app.UseOpngwInvocations(new Invocations
{
    Scheduled = (controller, ct) => CleanUpAsync(controller.Cron, ct),   // 200 {"ok": true}, 500 when it throws
    Queue = async (batch, ct) =>                                           // undecided messages: acked when it
    {                                                                      // returns, retried when it throws
        foreach (var message in batch.Messages) { await ShipAsync(message.Json<Order>(), ct); }
    },
    Email = (message, ct) =>
    {
        if (message.Auth.Dmarc == "fail") { message.SetReject("DMARC failed"); return Task.CompletedTask; }
        message.Forward("support@example.net", new Dictionary<string, string> { ["X-Ticket"] = "42" });
        message.Reply(new EmailReply { Subject = $"Re: {message.Subject}", Text = "Thanks, got it." });
        return Task.CompletedTask;
    },
    Workflow = new Checkout(env),                                          // or Workflows by name
});
app.MapGet("/", () => "hello");
app.Run();
// Elsewhere: await invocations.HandleAsync(new InvocationRequest(method, path, headers, body)) (null: not one)
```

A workflow (opngw ADR-0087) is replayed from the start on every call: recorded steps return their
output without running again, new steps run until the first one that sleeps, waits or fails.
Keep side effects and anything non-deterministic inside steps.

```csharp
sealed class Checkout(Env env) : WorkflowEntrypoint(env)
{
    public override async Task<object?> RunAsync(WorkflowEvent workflowEvent, WorkflowStep workflowStep)
    {
        var order = workflowEvent.Decode<Order>()!;
        var reservation = await workflowStep.DoAsync("reserve", ct => ReserveAsync(order, ct));
        await workflowStep.SleepAsync("cool-off", TimeSpan.FromMinutes(10));
        try
        {
            var approval = await workflowStep.WaitForEventAsync("approval", "approved", TimeSpan.FromDays(1));
        }
        catch (WorkflowStepException error) when (error.IsTimeout) { return "expired"; }
        return await workflowStep.DoAsync("pay", () => PayAsync(reservation), new StepConfig
        {
            Retries = new RetryConfig { Limit = 5, Delay = TimeSpan.FromSeconds(30), Backoff = WorkflowBackoff.Linear },
            Timeout = TimeSpan.FromMinutes(1),
        });
    }
}
```

`NonRetryableException` fails a step without retries; a step out of retries throws
`WorkflowStepException` at its place in every later call. Outputs go through `System.Text.Json`
(`WorkflowRunOptions.JsonOptions`), at most 1 MiB each; a call answers with at most 256 KiB of new
output and 1 MiB in all, the rest runs in the next call. `WorkflowRunner.RunAsync(workflow, body,
new WorkflowRunOptions { Clock = … })` answers one call directly. A suspended call never
completes the awaited step; once the answer is fixed that task is canceled, so `finally` blocks run.

Database change events (opngw ADR-0128) arrive as queue messages or workflow params:
`DatabaseChange.Parse(message.Raw)` (also JSON text or bytes) checks the fields and throws
`InvalidRequestException` otherwise. Claims for row-level security (opngw ADR-0129) go into a
transaction before its queries:

```csharp
var identity = await request.IdentityOfAsync(new VerifyIdentityOptions { Keys = keys, Audience = audience });
await using var tx = await conn.BeginTransactionAsync();
var (sql, claims) = Postgres.ClaimsStatement(Postgres.IdentityClaims(identity)); // SELECT set_config('request.jwt.claims', $1, true)
await using (var set = new NpgsqlCommand(sql, conn, tx) { Parameters = { new() { Value = claims } } })
{
    await set.ExecuteNonQueryAsync();
}
```

## Durable Objects

Ids are computed locally as workerd computes them; stubs call the object through the bindings
proxy (`/v1/objects/{binding}/{id}/…`, opngw ADR-0121 §6), wherever its class runs:

```csharp
var counters = env.DurableObject("counters");
var stub = counters.GetByName("lobby");                    // or Get(counters.IdFromString(text)), NewUniqueId()
long n = await stub.CallAsync<long>("increment", [1]);     // ObjectException with the remote Name on a throw
var raw = await stub.CallAsync("snapshot");                // RpcResult: Raw tagged JSON, Value(), Decode<T>()
using var answer = await stub.FetchAsync("http://counters/state"); // or SendAsync(request), CreateHandler()
```

Arguments and results travel as tagged JSON (`RpcValue`): integers beyond 2^53 as `BigInteger`,
`byte[]`, `DateTimeOffset`, `Undefined.Value`, `RpcMap`/`RpcSet` (dictionaries with other than
string keys and sets, too), exceptions as `ObjectException`; delegates throw
`UnsupportedException` (`unsupported_value`). Calls made while `ObjectChain.Current` is set carry
the event's chain.
## The dev runtime (Opngw.Sdk.Dev)

```csharp
using Opngw.Sdk.Dev;

await using var dev = await DevRuntime.StartAsync(new DevRuntimeOptions
{
    Dir = ".opngw/dev",                          // state.sqlite + <name>.sqlite; default in memory
    Bindings = new Dictionary<string, DevBinding>
    {
        ["db"] = new(BindingKind.Sqlite),
        ["files"] = new(BindingKind.Bucket) { Versioning = true },
        ["cache"] = new(BindingKind.Kv),
        ["jobs"] = new(BindingKind.Queue) { Consumer = new DevConsumer { Retries = 1, DeadLetter = "jobs-dlq" } },
        ["jobs-dlq"] = new(BindingKind.Queue),
        ["payments"] = new(BindingKind.Service) { Target = "http://localhost:8081" },
        ["pg"] = new(BindingKind.Postgres) { ConnectionString = "postgres://app:pw@localhost/shop" },
        ["checkout"] = new(BindingKind.Workflow) { Retries = 3 },
        ["mail"] = new(BindingKind.Email) { AllowedSenderAddresses = ["noreply@example.com"] },
        ["docs"] = new(BindingKind.Vectorize) { Dimensions = 768, Metric = "cosine" },
        ["media"] = new(BindingKind.Images),
    },
    Crons = ["*/5 * * * *"],
    Invocations = InvocationHandlers.From(invocations), // the app's Invocations; or Target = "http://localhost:8080"
    Clock = DevClock.Virtual(DateTimeOffset.Parse("2026-12-04T10:00:00Z")), // tests; default the real clock
});
using var env = dev.Env();                       // the SDK against the runtime
await env.Queue("jobs").SendAsync(new { id = 1 });
await dev.DrainAsync();                          // deliver everything due, moving a virtual clock
var vars = dev.Environ();                        // OPNGW_BINDINGS_URL, OPNGW_BINDINGS, OPNGW_INVOCATION_TOKEN for a container
```

A local opngw behind a bindings RPC server (version 1), so this process, any other SDK or a
container uses it unchanged, with the same `state.sqlite` schema as the other SDKs' dev runtimes:
SQLite bindings with D1's semantics (one call one transaction, exact integers beyond 2^53, blobs,
one statement per query) and sessions on the one file (`x-opngw-session` checked, always the
primary, bookmarks `0000000000000000-<commits>`), buckets with R2's conditions, ranges, metadata
and versions, KV with expiration on the runtime's clock, queues with delivery delays, consumers
(batch size, retries, retry delay, dead-letter queue, also for pulled messages), service and
PostgreSQL bindings. `ScheduledAsync`, `DeliverQueueAsync` (a `Delivery`), `TickAsync`,
`DrainAsync` and `RunAsync` (until disposed or canceled) send cron fires and queue batches through
opngw's invocation protocol (`POST /.opngw/v1/scheduled` and `/.opngw/v1/queue` with the bearer
token) to an `InvocationHandler` delegate in this process (`InvocationHandlers.From` wraps the
application's `Invocations`, whose `Token` must be the runtime's) or to the component's URL; `Cron.Parse`
with `Matches` and `Next` evaluates expressions as opngw does.

Workflow bindings run on a `WorkflowEngine` per binding (`dev.Workflow("checkout")`) on the
runtime's clock: the workflow in this process when the handler comes from `InvocationHandlers.From`
and its `Invocations` has it (`Invocations.WorkflowFor`), else each call goes to the target's
`POST /.opngw/v1/workflow`; `TickAsync` calls due instances and `DrainAsync` moves a virtual clock
to the next sleep or retry. Email bindings check what the email service checks (`E_*` codes, 50
recipients, 32 attachments, 25 MiB, Cloudflare's header rules, idempotency keys) and the manifest's
policy (`AllowedSenderAddresses`, `DestinationAddress` or `AllowedDestinationAddresses`), and keep
every message as `<dir>/email/<binding>/<id>.eml` (logged instead of sent). Vector indexes keep their
vectors in `state.sqlite` with the binding's `Dimensions` (or the first write's), `Metric` and
`MetadataIndexes`: exhaustive search with the proxy's scores, metadata filters and Vectorize's limits.
Images are low fidelity like wrangler dev: info reads PNG, JPEG, GIF and WebP headers (SVG: the
format only), transform passes the input through and refuses a conversion with 9432. Browser,
stream and media bindings are listed and answer 501 `unsupported_in_dev`.

The workflow test engine runs a workflow without a runtime:

```csharp
var engine = new WorkflowEngine(new Checkout(env));   // a virtual clock at the current time
var instance = await engine.Create("o-1", new { id = 1 }).RunAsync();   // sleeps and retries take no time
instance.SendEvent("approved", true);                 // Pause, Resume, Terminate, Restart as well
await instance.RunAsync();
Assert.Equal("complete", instance.Status);
```

Bindings configured with `BindingConfig.File` (SQLite) or `BindingConfig.Memory` (bucket, KV,
queue) work in any `Env` once the package is referenced: each is served by a dev runtime of its own.
The server is Kestrel (the package references the ASP.NET Core shared framework) rather than
`HttpListener`: it binds port 0 for a free port, hands over the raw request target (escaped keys
stay as sent), handles `Expect: 100-continue` and chunked bodies, and behaves the same on Linux,
macOS and Windows. SQLite comes from `Microsoft.Data.Sqlite`; a binding's statements run on SQLite
itself so D1's positional `?` parameters work.

A client's WebSocket goes to an object with `ForwardWebSocketAsync` (an upgrade through the proxy;
`ConnectWebSocketAsync` opens the object's socket alone, `DurableObjectStub.PipeWebSocketsAsync`
passes messages between two sockets):

```csharp
app.UseWebSockets();
app.Map("/rooms/{name}", async (HttpContext http, string name) =>
{
    using var ws = await http.WebSockets.AcceptWebSocketAsync();
    await rooms.GetByName(name).ForwardWebSocketAsync(ws, http.Request.GetDisplayUrl());
});
```

### Durable Object classes (`Opngw.Sdk.Objects`)

A class host is the component's own program, run once more by the runner with
`OPNGW_OBJECT_HOST=1` (`ObjectHost.IsObjectHost`). Register the classes where invocations are
answered; `ObjectHost` serves the object protocol (opngw ADR-0121 §4) under
`/.opngw/v1/objects` behind the invocation token:

```csharp
using Opngw.Sdk.Objects;

public sealed class Counter(State ctx, Env env) : DurableObject(ctx, env)
{
    // RPC method "increment" (stub.increment(…) in JavaScript, CallAsync("increment", …) here):
    // the first letter lowercased, an Async suffix dropped; parameters read from the arguments.
    public long Increment(long by)
    {
        var n = Ctx.Storage.Get<long>("count") + by;
        Ctx.Storage.Put("count", n);
        return n;
    }

    public override Task<Response> FetchAsync(Request request, CancellationToken cancellationToken)
    {
        if (request.IsWebSocketUpgrade)
        {
            Ctx.AcceptWebSocket(request, "lobby");          // the proxy holds the socket (hibernation)
            return Task.FromResult(Response.Empty(101));
        }
        return Task.FromResult(Response.Json(new { count = Ctx.Storage.Get<long>("count") }));
    }

    public override async Task WebSocketMessageAsync(ObjectWebSocket ws, object message, CancellationToken ct)
    {
        foreach (var peer in await Ctx.GetWebSocketsAsync("lobby", ct))
        {
            await peer.SendAsync((string)message, ct);
        }
    }

    public override Task AlarmAsync(AlarmInfo info, CancellationToken ct) => Task.CompletedTask;
}

using var objects = new ObjectHost(env).Register<Counter>();
app.UseOpngwInvocations(new Invocations { Objects = objects });
```

- RPC methods are public instance methods (an analyzer's CA1822 on one that uses no state is to be
  suppressed, not followed: static methods are no RPC methods).
- One instance per object, constructed on its first event and evicted 10 s after its last one
  (an `IDisposable` object is disposed); one event at a time per object, except calls that come
  back through the object's own chain (A → B → A). `Ctx.BlockConcurrencyWhileAsync(fn)` holds every
  other event (call it without awaiting in a constructor; a failure or 30 s resets the object),
  `Ctx.WaitUntil(task)` keeps the object in memory.
- Storage (synchronous, committed when a call returns): one SQLite file per object in workerd's
  layout under `OPNGW_OBJECTS_DIR` or `/var/lib/opngw-objects`. `Get`/`Get<T>`/`TryGet`,
  `Get(keys)`, `Put(key, value)`, `Put(entries)`, `Delete(key)`, `Delete(keys)`, `DeleteAll()`,
  `List(new ListOptions { Prefix, Start, StartAfter, End, Reverse, Limit })`, `Transaction(fn)`
  and `TransactionAsync(fn)` (savepoints, rolled back on a throw), `Sync()`; values are
  `RpcValue`'s tagged JSON (keys 2 KiB, values 2 MiB, 128 keys per call).
- SQL: `Ctx.Storage.Sql.Exec("SELECT * FROM t WHERE id = ?", id)` returns a `Cursor`
  (`ToArray()`, `One()`, `Raw()`, `Next()`, `ColumnNames`, `RowsRead`, `RowsWritten`);
  `Sql.DatabaseSize`; one statement per call, `_cf_` tables are refused (`SQLITE_AUTH`).
- Alarms: `GetAlarm()`, `SetAlarm(DateTimeOffset or unix ms)`, `DeleteAlarm()`; a successful
  `AlarmAsync` clears the alarm unless it set a new one, a throwing one is retried by the proxy.
- WebSockets (hibernation): `AcceptWebSocket(request, tags)` in a fetch, `GetWebSocketsAsync(tag)`,
  `GetTags(ws)`, `SetWebSocketAutoResponseAsync(new WebSocketRequestResponsePair("ping", "pong"))`,
  `GetWebSocketAutoResponseTimestampAsync(ws)`; the handle `ObjectWebSocket` has `SendAsync`,
  `CloseAsync`, `SerializeAttachmentAsync` and `DeserializeAttachment` (2 KiB).

## Components

The runner gives each container `OPNGW_COMPONENTS` (opngw ADR-0162 §1): the environment's other
components by name, with host, port, protocol (`http`, `http2`, `grpc` or `tcp`) and, except for
`tcp`, a base URL. A missing or empty variable means no components; a newer version of the
format or malformed JSON is a configuration error. The names resolve only inside the
environment's private network, from one component to another, never from browsers.

```csharp
var api = Components.Get("api"); // ConfigurationException if unknown
var res = await http.GetAsync($"{api.Url}/health"); // http://api:8080/health (https:// when api.Tls)
using var channel = GrpcChannel.ForAddress($"http://{Components.Get("rpc").Address}");
var names = Components.FromEnvironment().Keys;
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

```csharp
var token = CallerIdentity.CallerToken("pay"); // a sibling's name or a full SPIFFE ID
request.Headers.TryAddWithoutValidation("Authorization", CallerIdentity.Authorization(token));

// In pay:
var caller = CallerIdentity.VerifyCaller(CallerIdentity.ParseAuthorization(header) ?? "");
Console.WriteLine($"{caller.Component} of {caller.Application} in {caller.Environment}");
```

`new CallerIdentity(new CallerIdentityOptions { Dir, Now, Environment })` takes another directory,
clock or variables, e.g. in tests.

### mTLS

With `components.<c>.mtls: optional | required` the component gets `OPNGW_MTLS` and its siblings
see `Tls == true` and an `https://` URL in `OPNGW_COMPONENTS` (opngw ADR-0162 §3). The server
presents `tls.crt` and accepts a client certificate only when its chain leads to `ca.pem` through
the workload CA (a component) or the tenant mTLS CA (the tenant's gateways,
`spiffe://opngw/gateway|edge/<node>`), and only with `clientAuth` in its extended key usage;
`required` refuses a handshake without one. The client presents its own certificate and accepts
the server only with a chain through the workload CA, the component's name among its DNS names
and `serverAuth` in its extended key usage (component certificates carry both, gateway
certificates only `clientAuth`, those of the internal ACME server only `serverAuth`). The SDK
checks the extended key usage itself in the validation callback, so the handshake fails.

Rotation needs no wiring: the options of `MtlsServerOptions()` and `MtlsClientOptions(component)`
may serve every connection, their certificate context follows the files (checked at each
handshake and every second while the options are alive), so new handshakes present a renewed
certificate and open connections stay. `MtlsServerOptionsCallback()` makes options per handshake,
`MtlsHttpHandler` starts a new connection pool after a renewal and lets requests on the old one
finish. TLS session resumption is off (a resumed session carries no intermediate to check). A
`ServerCertificateSelectionCallback` is not used because SslStream would then send the leaf
without its intermediate.

```csharp
// In pay: one options object for every connection (SslStream), or per handshake with
// MtlsServerOptionsCallback() (in Kestrel, TlsHandshakeCallbackOptions.OnConnection).
var options = CallerIdentity.MtlsServerOptions();
await ssl.AuthenticateAsServerAsync(options, ct);
var peer = CallerIdentity.Peer(ssl.RemoteCertificate); // null, a gateway (IsGateway) or a component
// (OPNGW_CALLERS applied: RejectedException "unauthorized" otherwise)

// In api: HTTP/1.1 or HTTP/2; a gRPC channel takes the same handler.
using var http = new HttpClient(CallerIdentity.MtlsHttpHandler("pay"));
var res = await http.GetAsync($"{Components.Get("pay").Url}/v1/pay");
using var channel = GrpcChannel.ForAddress(Components.Get("rpc").Url!,
    new GrpcChannelOptions { HttpHandler = CallerIdentity.MtlsHttpHandler("rpc") });
```

`CallerIdentity.MtlsFromEnvironment()` reads `OPNGW_MTLS` (null when unset), and an instance offers
`Mtls()`, `ServerOptions(mode)`, `ServerOptionsCallback(mode)`, `ClientOptions(component)` (for a
raw `SslStream`), `HttpHandler(component)` and `PeerCaller(certificate)`.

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
// ASP.NET Core (Opngw.Sdk.AspNetCore): await request.IdentityOfAsync(options)
```

The signed `X-Opngw-Identity` header (opngw ADR-0011): EdDSA with a managed RFC 8032 verifier
(.NET has no Ed25519 API), the key by `kid` (fetched again for an unknown one, at most every
`RefreshGap`), issuer, audience, and `exp`/`nbf`/`iat` with a 5-second leeway.

License: AGPL-3.0-only.
