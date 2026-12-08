# opngw SDKs

Client libraries for applications that run on [opngw](https://opngw.com): bindings to the data
services of their environment. **Strata**, the opngw ORM, has its own repository and package:
[opngw-strata](https://github.com/benouarets-dev/opngw-strata) (`@opngw/strata`).

| Language | Package | Folder | Status |
| --- | --- | --- | --- |
| TypeScript / JavaScript | `@opngw/sdk` | [`js/sdk`](js/sdk) | 0.1 |
| Go | `github.com/benouarets-dev/opngw-sdk` (package `opngw`) | repository root | 0.1 |
| Python | `opngw-sdk` on PyPI (import `opngw`) | [`python`](python) | 0.1 |
| Rust | `opngw-sdk` on crates.io (library `opngw`) | [`rust`](rust) | 0.1 |

.NET and Java follow, organized like the other SDKs.

The runner injects `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` into every component; the SDKs speak
the bindings RPC (version 1) of opngw's ADR-0083 ([as the SDKs read it](docs/contract.md)) to
the shared bindings proxy of the host. Outside opngw the same binding names point at local
resources (a PostgreSQL URL, a database node's query API, a SQLite file, an in-memory bucket, KV
namespace or queue).

Every SDK also has:

- **A dev runtime** for development and tests: SQLite bindings on files or in memory (D1's
  semantics), buckets with conditions, ranges, metadata and versions, KV with expiration, queues
  with consumers, retries and a dead-letter queue, a workflow engine, cron, service,
  PostgreSQL and email bindings (messages kept as `.eml` files), vector indexes like Vectorize
  (exhaustive search with the proxy's scores and filters), images bindings (low fidelity like
  `wrangler dev`: headers read, images passed through; stream and media bindings answer
  `501 unsupported_in_dev`), behind a bindings RPC server that
  other SDKs and containers use too
  (`@opngw/sdk/dev`, the Go module `github.com/benouarets-dev/opngw-sdk/dev`, `opngw.dev`,
  Rust feature `dev`).
- **Bucket versions** (opngw ADR-0107): get, head and delete by version id, the version listing.
- **The identity verifier** for `X-Opngw-Identity` (opngw ADR-0011): `verifyIdentity`,
  `opngw.VerifyIdentity`, `opngw.verify_identity`, `opngw::identity::verify_identity` (feature
  `identity`), tested with `testdata/identity.json` (vectors in the gateway's format).

## TypeScript

```ts
import { env } from "@opngw/sdk"

const carts = await env.cache.prepare("select * from carts where id = ?").bind(id).all() // SQLite, like D1
await env.files.put(`receipts/${id}.pdf`, body) // bucket, like R2
const pool = new pg.Pool({ connectionString: (await env.db.info()).connectionString }) // PostgreSQL, like Hyperdrive
await env.mail.send({ from: "noreply@example.com", to: "a@example.org", subject: "Hi", text: "Hello" }) // email, Cloudflare's send_email (ADR-0117)
const { matches } = await env.docs.query(embedding, { topK: 3, filter: { genre: "doc" } }) // vector index, like Vectorize (ADR-0126)
const thumb = await env.IMAGES.input(upload.body).transform({ width: 200 }).output({ format: "image/webp" }) // like Cloudflare's images binding (ADR-0131)
const html = await env.browser.content({ url: "https://example.com" }) // headless Chromium, like Browser Rendering (ADR-0130)
```

Durable Objects (opngw ADR-0091, ADR-0121): isolates keep workerd's namespace binding
(`DurableObjectNamespace<ChatRoom>`, `@opngw/sdk/workers` re-exports `DurableObject`); every
other runtime gets a client over the bindings proxy, and classes in containers extend
`DurableObject` of `@opngw/sdk/objects` (Node). See [`js/sdk`](js/sdk/README.md).

## Go

```sh
go get github.com/benouarets-dev/opngw-sdk@vX.Y.Z   # or @latest
```

```go
import opngw "github.com/benouarets-dev/opngw-sdk"

env, err := opngw.FromEnv() // OPNGW_BINDINGS_URL, OPNGW_BINDINGS

cache, err := env.SQLite("cache") // like D1
res, err := cache.Prepare("select * from carts where id = ?").Bind(id).All(ctx)
for _, row := range res.Rows {
	var id int64
	var name string
	err = row.Scan(&id, &name)
}
_, err = cache.Batch(ctx, cache.Prepare("insert …").Bind(1), cache.Prepare("update …")) // one transaction

// Sessions and read replicas (opngw ADR-0125, D1's withSession): reads may come from a replica,
// never older than what the session has seen. "" or opngw.FirstUnconstrained, opngw.FirstPrimary,
// or a bookmark of an earlier session.
session := cache.WithSession(opngw.FirstUnconstrained)
res, err = session.Prepare("select * from carts where id = ?").Bind(id).All(ctx) // res.Rows[0]…, Meta.ServedByPrimary
bookmark := session.Bookmark() // continue elsewhere with cache.WithSession(bookmark)

files, err := env.Bucket("files") // like R2
_, err = files.Put(ctx, "receipts/1.pdf", body, &opngw.PutOptions{
	HTTPMetadata: opngw.HTTPMetadata{ContentType: "application/pdf"},
})
obj, err := files.Get(ctx, "receipts/1.pdf", &opngw.GetOptions{Range: &opngw.Range{Offset: 0, Length: 1024}})
if errors.Is(err, opngw.ErrObjectNotFound) { /* 404 */ }
defer obj.Body.Close()

db, err := env.Postgres("db") // like Hyperdrive: hands your driver the pooled connection
conn, err := db.Open(ctx, "pgx", opngw.RoleApp) // any registered database/sql driver
dsn, err := db.ConnectionString(ctx)             // or the string, e.g. for pgxpool

config, err := env.KV("config") // like Workers KV (ADR-0090)
err = config.Put(ctx, "flags", []byte(`{"beta":true}`), &opngw.KVPutOptions{ExpirationTTL: time.Hour})
v, err := config.Get(ctx, "flags", nil) // errors.Is(err, opngw.ErrKeyNotFound) when missing
many, err := config.GetMany(ctx, []string{"flags", "limits"}, nil) // up to 100 keys; nil when missing

jobs, err := env.Queue("jobs") // like Cloudflare Queues
id, err := jobs.Send(ctx, map[string]int{"order": 7}, nil)

checkout, err := env.Workflow("checkout") // like a Cloudflare Workflows binding (ADR-0091)
instance, err := checkout.Create(ctx, &opngw.WorkflowCreateOptions{ID: "order-7", Params: order})
status, err := instance.Status(ctx) // status.Status, status.Output; Pause/Resume/Terminate/Restart/SendEvent

mail, err := env.Email("mail") // Cloudflare's send_email (ADR-0117); refusals: errors.Is(err, opngw.ErrEmail), Code "E_…"
sent, err := mail.Send(ctx, &opngw.EmailMessageBuilder{From: opngw.EmailAddress{Email: "noreply@example.com"}, To: opngw.Addresses("a@example.org"), Subject: "Hi", Text: "Hello"}) // sent.MessageID
delivery, err := mail.Status(ctx, sent.ID) // SendRaw for a MIME message; ErrRejected, ErrRateLimited

docs, err := env.Vectorize("docs") // a vector index like Cloudflare Vectorize (ADR-0126)
_, err = docs.Upsert(ctx, []opngw.Vector{{ID: "a", Values: embedding, Metadata: map[string]any{"genre": "doc"}}})
found, err := docs.Query(ctx, embedding, opngw.VectorQuery{TopK: 3, Filter: map[string]any{"genre": "doc"}, ReturnMetadata: "all"})

images, err := env.Images("IMAGES") // like Cloudflare's images binding (ADR-0131); *ImagesError carries Cloudflare's code
thumb, err := images.Input(upload).Transform(opngw.ImageTransform{"width": 200}).Output(ctx, opngw.ImageOutput{Format: "webp"})
videos, err := env.Stream("STREAM") // like Cloudflare's stream binding (ADR-0131 §7); *StreamError has Cloudflare's Name and Code
video, err := videos.Upload(ctx, "https://example.com/talk.mp4", opngw.StreamUploadParams{Creator: "me"})
token, err := videos.Video(video.ID).GenerateToken(ctx, opngw.StreamTokenOptions{}) // Details, Update, Downloads(), Captions(), Watermarks()
media, err := env.Media("MEDIA") // like Cloudflare's media binding; *MediaError carries Cloudflare's code
frame, err := media.Input(upload).Transform(opngw.MediaTransform{Width: 640}).Output(ctx, opngw.MediaOutput{Mode: "frame", Time: "5s", Format: "jpg"})
web, err := env.Browser("browser") // headless Chromium like Cloudflare Browser Rendering (ADR-0130)
id, err := web.Acquire(ctx, 0)    // then chromedp.NewRemoteAllocator(ctx, must(web.WebSocketURL(id)))
html, err := web.Content(ctx, map[string]any{"url": "https://example.com"}) // Screenshot, PDF, Markdown, Links, Scrape, …
live, err := web.LiveViewURL(ctx, id, opngw.LiveViewOptions{}) // a signed Live View URL of the session

counters, err := env.DurableObject("counters") // Durable Objects in isolates or class hosts (ADR-0121)
res, err := counters.GetByName("lobby").Call(ctx, "increment", 1) // *opngw.ObjectError when it threw
var n int
err = res.Decode(&n)

payments, err := env.Service("payments") // like a Workers service binding
req, _ := http.NewRequestWithContext(ctx, "POST", "http://payments/charges", body)
res, err := payments.Do(req)               // or payments.Client(), or as an http.RoundTripper

// Cron fires, queue batches, received mail and durable workflows (POST /.opngw/v1/…,
// token-checked), the rest to the app:
http.ListenAndServe(":8080", &opngw.Invocations{
	Scheduled: func(ctx context.Context, c opngw.ScheduledController) error { return cleanUp(ctx) },
	Queue: func(ctx context.Context, b *opngw.MessageBatch) error { return ship(ctx, b) }, // triggers.queues
	Email: func(ctx context.Context, m *opngw.EmailMessage) error { // triggers.email (ADR-0111)
		if m.Auth.DMARC == "fail" {
			m.SetReject("DMARC failed")
			return nil
		}
		if err := m.Forward("support@example.net", map[string]string{"X-Ticket": "42"}); err != nil {
			return err
		}
		return m.Reply(opngw.EmailReply{Subject: "Re: " + m.Subject, Text: "Thanks, got it."})
	},
	Workflow: opngw.WorkflowFunc(func(ctx context.Context, ev opngw.WorkflowEvent, step *opngw.Step) (any, error) {
		id, err := opngw.Do(step, "reserve", reserve) // runs once, replayed afterwards
		if err != nil {
			return nil, err
		}
		if err := step.Sleep("cool-off", 10*time.Minute); err != nil {
			return nil, err
		}
		return opngw.WaitForEvent[Approval](step, "approval", "approved", 24*time.Hour)
	}),
	Next: app,
})
```

Durable Object classes in Go (ADR-0121) live in the module `github.com/benouarets-dev/opngw-sdk/objects`
(pure-Go SQLite, so the main module stays without dependencies). The class host (the component
run once more with `OPNGW_OBJECT_HOST=1`) serves them under `/.opngw/v1/objects`:

```go
type Counter struct{ state *objects.State }

func NewCounter(state *objects.State, env *opngw.Env) objects.DurableObject { return &Counter{state: state} }

// RPC method "increment"; Fetch, Alarm and WebSocketMessage/Close/Error are the handlers.
func (c *Counter) Increment(ctx context.Context, by int) (int, error) {
	var n int
	if _, err := c.state.Storage().Get("count", &n); err != nil { // KV in _cf_KV; SQL via Storage().SQL().Exec
		return 0, err
	}
	n += by
	return n, c.state.Storage().Put("count", n)
}

classes := objects.New(env).Register("Counter", NewCounter) // chains
http.ListenAndServe(":8080", &opngw.Invocations{Objects: classes, Next: app})
```

- **Go-only, stdlib-only.** The module has no dependencies; no PostgreSQL driver is bundled.
  Every call takes a `context.Context`; errors are `*opngw.Error` (code, status, binding) and match
  their category with `errors.Is`: `ErrBindingNotFound`, `ErrObjectNotFound`, `ErrWrongKind`,
  `ErrInvalid`, `ErrPreconditionFailed`, `ErrNotModified`, `ErrRangeNotSatisfiable`,
  `ErrTooLarge`, `ErrUnavailable`, `ErrTimeout`, `ErrSQLite`, `ErrNoRows`, `ErrConfiguration`.
- **SQLite values:** integers travel as exact 64-bit JSON numbers, floats keep their fraction,
  booleans become 1/0, `[]byte` is a blob, `driver.Valuer` (e.g. `sql.NullString`) works.
  Integers outside ±(2^53 − 1) come back as decimal strings (ADR-0083); `Row.Scan` into an integer
  reads them exactly.
- **Buckets:** `Put` streams any `io.Reader` (with a known length in one request, otherwise
  chunked: the proxy stores long bodies in 8 MiB parts); `Get` and `Put` take R2's conditions
  (`IfMatch`, `IfNoneMatch`, `UploadedBefore`, `UploadedAfter`; a failed one is
  `ErrPreconditionFailed` or, for reads, `ErrNotModified`); `Get` supports ranges; `All` iterates
  over every page of a listing.
- **PostgreSQL:** for an application's own instance the connection string is built from
  `OPNGW_BINDINGS` and `OPNGW_BINDING_<NAME>_PASSWORD` without a call; standalone databases and
  the owner role ask the proxy. The proxy pools by transaction: with pgx, add
  `default_query_exec_mode=exec` to the connection string to stay pooled.
- **Service bindings** (opngw ADR-0087): `Do` passes method, header and streamed body to
  another application's component of the tenant and returns its answer unchanged (redirects not
  followed); only failures of the binding are errors (`ErrBindingNotFound`, `ErrWrongKind`,
  `ErrUnavailable` when no instance of the target became ready within 30 s).
- **Cron and workflows** (opngw ADR-0087): `Invocations` checks `OPNGW_INVOCATION_TOKEN` in
  constant time and answers like the TypeScript SDK. Workflows follow Cloudflare Workflows:
  `Do` runs a step once (retries by the engine; `WithRetries`, `WithTimeout`, `NonRetryable`),
  a step out of retries returns `*StepError` at its place, an error from `Run` fails the
  instance. A suspended step ends its goroutine with `runtime.Goexit` (deferred calls run), so
  steps in goroutines need `defer wg.Done()`. Keep side effects inside steps.
- **Received mail** (opngw ADR-0111 §6): `Invocations.Email` gets an `*EmailMessage` like
  Workers' `ForwardableEmailMessage` (`From`, `To`, `Headers`, `Raw`, `RawSize`, and opngw's
  parsed `Subject`, `MessageID`, `Text`, `HTML`, `Attachments`, `Truncated`, `Auth`).
  `SetReject(reason)` answers `550 5.7.1`, `Forward(rcptTo, headers)` goes to a verified
  destination with `X-` headers only, `Reply(EmailReply{…})` (once; structured or `Raw` MIME)
  goes to the envelope sender through the send queue. They are carried out after the handler
  returns; an error is a temporary failure and the sender delivers again.
- **Locally:** `opngw.New(opngw.Options{Bindings: …})`, or `OPNGW_BINDINGS` entries with
  `"connectionString"` (PostgreSQL), `"queryUrl"` and `"token"` (SQLite through a database
  node's query API) or `"target"` (a service binding to a local server).
- Go code runs in containers; isolates (opngw ADR-0086) run JavaScript, TypeScript and Wasm with
  the TypeScript SDK.

## Python

```sh
pip install opngw-sdk   # or: uv add opngw-sdk
```

```python
import opngw

env = opngw.from_env()  # OPNGW_BINDINGS_URL, OPNGW_BINDINGS; opngw.aio.from_env() for asyncio
rows = env.sqlite("cache").prepare("select * from carts where id = ?").bind(7).all().results
env.bucket("files").put("receipts/7.pdf", pdf)          # get/head/list with R2's conditions
dsn = env.postgres("db").connection_string()            # for psycopg (prepare_threshold=None)
env.kv("config").put("flags", "{}", expiration_ttl=3600)
env.queue("jobs").send({"order": 7})
env.workflow("checkout").create(id="order-7", params={"order": 7})
env.email("mail").send(opngw.EmailMessageBuilder(from_="noreply@example.com", to="a@example.org", subject="Hi", text="Hello"))
env.vectorize("docs").query(embedding, top_k=3, filter={"genre": "doc"})  # like Vectorize (ADR-0126)
env.images("IMAGES").input(data).transform({"width": 200}).output("webp").image()  # like Cloudflare's images (ADR-0131)
env.stream("STREAM").upload("https://example.com/talk.mp4")  # like Cloudflare's stream binding (ADR-0131)
env.media("MEDIA").input(data).output(mode="frame", time="5s", format="jpg").media()  # Cloudflare's media
env.browser("browser").screenshot({"url": "https://example.com"})  # Browser Rendering (ADR-0130)
env.service("payments").fetch("http://payments/charges", method="POST", json={"amount": 7})

app = opngw.Invocations(scheduled=clean_up, queue=ship, workflow=checkout).asgi(fastapi_app)
```

Python 3.10+, typed, no dependencies (the standard library's `http.client`); the same feature
set and error categories as Go (one exception class per code), an `async` twin of every binding
(`opngw.aio`, worker threads), and `Invocations` for cron fires, queue consumers and durable
workflows as ASGI or WSGI middleware. See [`python/README.md`](python/README.md) and the
FastAPI and Flask examples in [`python/examples`](python/examples).

## Rust

```sh
cargo add opngw-sdk   # the library is `opngw`
```

```rust
let env = opngw::Env::from_env()?; // OPNGW_BINDINGS_URL, OPNGW_BINDINGS
let carts: Vec<Cart> = env.sqlite("cache")?.prepare("select * from carts where id = ?").bind(7).all_as().await?;
env.bucket("files")?.put("receipts/7.pdf", pdf, Default::default()).await?; // get/head/list with R2's conditions
let dsn = env.postgres("db")?.connection_string(opngw::postgres::Role::App).await?; // tokio-postgres, sqlx
env.kv("config")?.put("flags", "{}", Default::default()).await?;
env.queue("jobs")?.send_json(&json!({"order": 7})).await?;
env.workflow("checkout")?.create(CreateOptions::id("order-7")).await?;
env.email("mail")?.send(EmailMessageBuilder::new("noreply@example.com", "Hi").to("a@example.org").text("Hello")).await?; // Cloudflare's send_email
let found = env.vectorize("docs")?.query(&embedding, &VectorQuery { top_k: Some(3), ..Default::default() }).await?; // like Vectorize
let thumb = env.images("IMAGES")?.input(data).transform(resize).output(&ImageOutput::new("webp")).await?; // like Cloudflare's images
let pdf = env.browser("browser")?.pdf(&serde_json::json!({ "url": "https://example.com" })).await?; // Browser Rendering (ADR-0130)
let res = env.service("payments")?.fetch(http::Request::post("http://payments/charges").body(body)?).await?;

let app = axum::Router::new().route("/", get(home)).layer(invocations.layer()); // feature "tower"
```

Async on tokio with hyper's HTTP/1.1 client (no OpenSSL; https only for local development,
behind the feature `rustls`), MSRV 1.85. The same feature set and error categories as Go
(`opngw::Error` with `kind()`), rows into serde types with big integers read exactly, `first()`
returning `Ok(None)` like D1, and `Invocations` for cron fires, queue consumers and durable
workflows (`step.run` is `step.do`), framework-neutral and as a tower layer. See
[`rust/README.md`](rust/README.md) and the axum example in [`rust/examples`](rust/examples).

### Strata in Go

[Strata](https://github.com/benouarets-dev/opngw-strata), the opngw ORM, keeps its schema in
TypeScript; `strata generate go --out ./db --package db` turns it into typed Go code for the
package `github.com/benouarets-dev/opngw-sdk/strata` of this module (standard library only):

```go
import "github.com/benouarets-dev/opngw-sdk/strata"

q := db.New(strata.NewSQLite(cache))                 // the SQLite binding
q = db.New(strata.NewSQL(sqlDB, strata.Postgres))    // database/sql: pgx (pg.Open(ctx, "pgx", …)) or SQLite

c, err := q.Customers.Insert(ctx, db.CustomerInsert{Name: "Ada"})
c, err = q.Customers.Get(ctx, c.ID)                  // strata.ErrNotFound
rows, err := q.Customers.List(ctx, strata.Where(db.Customers.Tier.Eq(db.CustomerTierPro)),
	strata.OrderBy(db.Customers.CreatedAt.Desc()), strata.Limit(20))
page, err := q.Customers.Page(ctx, page.Next, 20)   // keyset pagination with an opaque cursor
c, err = q.Customers.Update(ctx, c.ID, db.CustomerUpdate{Name: strata.Some("Grace")})
err = q.Customers.Delete(ctx, c.ID)
rows, err = q.Customers.List(ctx, db.CustomersRel.Orders.With(strata.Limit(3))) // relations, no N+1
t, err := q.Tags.Upsert(ctx, db.TagInsert{Name: "red"}, db.TagsOnOrgIDName.DoUpdate()) // ON CONFLICT
b := q.Batch()                                       // atomic: one request on the SQLite binding
ada := b.Customers.Insert(db.CustomerInsert{Name: "Ada"})
err = b.Run(ctx)
err = q.WithTenant(ctx, orgID, func(q *db.Queries) error { … }) // RLS on PostgreSQL
hits, err := q.Articles.List(ctx, strata.Where(db.Articles.Search.Match(`cat -dog`)), // full-text search
	strata.OrderBy(db.Articles.Search.Rank(`cat -dog`).Desc()))                    // tsvector or FTS5
```

Joins map columns into your own structs (`strata.Select(ctx, strata.From(q.Customers).LeftJoinRel(…), …)`),
JSON columns can have Go types of their own, portable default generators (uuidv7, ulid,
nanoid, …) run here as in TypeScript, and search columns (`Match`, `Rank`, `Headline`) search
text on PostgreSQL (a generated tsvector column) and SQLite (FTS5) alike.

Values are stored as Strata's TypeScript runtime stores them (booleans 0/1 and ISO 8601
timestamps on SQLite), so both read the same tables; tenancy works like `db.withTenant`
(filters, filled-in tenant column, `set_config('app.tenant_id', …, true)` for the row-level
security of Strata's migrations). Documentation: [strata.opngw.com](https://strata.opngw.com)
(every example in TypeScript and Go; Go-specific pages: [docs/go in opngw-strata](https://github.com/benouarets-dev/opngw-strata/tree/main/docs/go)).
`integration/testschema` holds code Strata generated, run against SQLite (modernc.org/sqlite),
the SQLite binding (contract tests) and PostgreSQL.

## Database changes and row-level security

Every SDK parses the change events of a database (opngw ADR-0128) that a webhook delivers as a
queue message body or a workflow's params, and builds the claims for PostgreSQL's row-level
security (ADR-0129) from a verified identity: TypeScript `parseDatabaseChange`,
`identityClaims`, `claimsStatement`; Python `parse_database_change`, `identity_claims`,
`claims_statement`; Rust `DatabaseChange::parse`, `identity_claims`, `claims_statement`. In Go:

```go
Queue: func(ctx context.Context, b *opngw.MessageBatch) error {
	for _, m := range b.Messages {
		change, err := opngw.ParseDatabaseChange(m.Body) // or ev.Payload in a workflow
		if err != nil {
			return err // errors.Is(err, opngw.ErrInvalid)
		}
		if change.Table == "orders" && change.Type == "INSERT" {
			notify(change.Record) // nil for DELETE; change.ID drops duplicates
		}
	}
	return nil
},

// Policies with auth.uid(), auth.role(), auth.jwt(): set the claims first in each transaction.
tx, err := pool.Begin(ctx) // pgx
sql, args, err := opngw.ClaimsStatement(opngw.IdentityClaims(identity))
_, err = tx.Exec(ctx, sql, args...) // SELECT set_config('request.jwt.claims', $1, true)
rows, err := tx.Query(ctx, "select * from orders") // USING (owner_id = auth.uid())
err = tx.Commit(ctx)
```

The claims are local to the transaction, so the bindings proxy's pool stays safe.

## Components

The runner gives each container `OPNGW_COMPONENTS` (opngw ADR-0162 §1): the environment's other
components by name, with host, port, protocol (`http`, `http2`, `grpc` or `tcp`) and, except for
`tcp`, a base URL. A missing or empty variable means no components; a newer version of the
format or malformed JSON is a configuration error. The names resolve only inside the
environment's private network, from one component to another, never from browsers.

TypeScript `component("api").url`, Python `opngw.component("api").url`, Rust
`opngw::component("api")?.url`, C# `Components.Get("api").Url`, Java `Components.get("api").url()`.
In Go:

```go
api, err := opngw.LookupComponent("api") // errors.Is(err, opngw.ErrConfiguration) if unknown
res, err := http.Get(api.URL + "/health") // http://api:8080/health
rpc, err := opngw.LookupComponent("rpc")
conn, err := grpc.NewClient(rpc.Address(), opts...) // host:port, e.g. rpc:9090
all, err := opngw.Components() // map[string]opngw.Component
```

## Caller identity

Every container component has an identity (opngw ADR-0162): `tls.crt`, `tls.key` and `ca.pem`
in `OPNGW_IDENTITY_DIR` (default `/etc/opngw-identity`), named
`spiffe://opngw/component/<application>/<environment>/<component>`. A component signs a caller
token for one target with its own key (ES256, the certificate chain in `x5c`, valid 300
seconds) and sends it as `Authorization: Opngw-Identity <token>` or in the gRPC metadata
`opngw-identity`. The target verifies the chain to the installation root through the workload
CA, the signature, that the token names it as `aud`, the lifetime (±60 s of skew), that the
`jti` was not used before, and that the caller matches `OPNGW_CALLERS` (without it every token
is refused). A refused token is the SDK's rejected error with the code `unauthorized`. The
files are re-read when they change.

TypeScript `callerToken("pay")` / `verifyCaller(token)`, Python `opngw.caller_token("pay")` /
`opngw.verify_caller(token)`, Rust `opngw::caller_token("pay")?` (feature `caller-identity`),
C# `CallerIdentity.CallerToken("pay")`, Java `CallerIdentity.callerToken("pay")`. In Go:

```go
token, err := opngw.CallerToken("pay") // a sibling's name or a full SPIFFE ID
req.Header.Set("Authorization", opngw.CallerAuthorization(token))

// in pay:
token, ok := opngw.ParseCallerAuthorization(r.Header.Get("Authorization"))
caller, err := opngw.VerifyCaller(token) // errors.Is(err, opngw.ErrRejected) if refused
log.Println(caller.Component)            // api
```

`opngw.NewCallerIdentity(opngw.CallerIdentityOptions{Dir: …, Now: …, LookupEnv: …})` takes
another directory, clock or environment, e.g. in tests.

### mTLS

A component with `components.<c>.mtls` gets `OPNGW_MTLS=optional|required` (opngw ADR-0162 §3);
its siblings see `"tls": true` and an `https://` URL in `OPNGW_COMPONENTS` (`Component.TLS`).
The server presents its identity and accepts a client certificate only with a chain to `ca.pem`
through the workload CA (a component) or through the tenant mTLS CA with
`spiffe://opngw/gateway|edge/<node>` (the tenant's gateways), and only with `clientAuth` in its
extended key usage; `required` refuses a handshake without one. The client checks the server's
chain through the workload CA, its name and `serverAuth` in its extended key usage (component
certificates carry both, gateway certificates only `clientAuth`, certificates of the internal
ACME server only `serverAuth`). Both
re-read the files for every new handshake when they change, so a renewal keeps established
connections.

```go
cfg, err := opngw.MTLSServerConfig() // *tls.Config from OPNGW_IDENTITY_DIR and OPNGW_MTLS
srv := &http.Server{Addr: ":8443", TLSConfig: cfg, Handler: h}
go srv.ListenAndServeTLS("", "")

// in the handler:
peer, err := opngw.PeerCaller(r.TLS) // nil without a certificate; peer.IsGateway(); else OPNGW_CALLERS applies

// in api:
pay, _ := opngw.LookupComponent("pay")
client, err := opngw.MTLSHTTPClient("pay") // or opngw.MTLSClientConfig("pay") for a *tls.Config
res, err := client.Get(pay.URL + "/charge")
```

gRPC: `grpc.Creds(credentials.NewTLS(cfg))` on the server and
`grpc.WithTransportCredentials(credentials.NewTLS(clientCfg))` on the client.

## Layout

```
*.go, go.mod   Go SDK: the module github.com/benouarets-dev/opngw-sdk (package opngw)
strata/        Go runtime of the code Strata generates (package strata, same module)
docs/          the bindings RPC contract as the SDKs use it
parity.toml    every feature per language (checked by scripts/parity.py)
js/            pnpm workspace: sdk (@opngw/sdk)
python/        the Python package opngw-sdk (uv project: src/opngw, tests, examples)
rust/          the Rust crate opngw-sdk (library opngw: src, tests, examples)
objects/       Go Durable Object classes (own module, modernc SQLite; opngw ADR-0121)
dev/           Go dev runtime (own module, modernc SQLite)
testdata/      vectors shared by every SDK's tests (identity headers)
integration/   Go integration tests against real services (own module, pgx, modernc SQLite)
scripts/       check.sh (the gate before every commit), publish.sh (release fallback),
               modzip (own Go module: builds the Go module zip like the Go proxy)
```

The Go module is the repository root. Its zip (what `go get` downloads) holds only Go sources,
`go.mod`, `README.md`, `LICENSE` and `testdata/`: `js/`, `python/`, `rust/`, `docs/`, `objects/`, `dev/`, `integration/` and `scripts/`
carry a `go.mod` of their own, which leaves them out of the module; dotfiles are `export-ignore`
in `.gitattributes`. `scripts/check.sh` builds the zip like the Go proxy, fails on anything else
and checks that those directories keep their stub `go.mod`.

## Parity

Every feature of one SDK exists in every language, in the same piece of work. `parity.toml`
lists each feature with the symbols that implement it per language (TypeScript, Go, Python,
Rust); `scripts/parity.py` (part of the gate) checks that they exist and that every public name
of each SDK belongs to a feature. The gate is strict: a tracked gap fails it (only a gap with a
reason under `[known]` passes; `OPNGW_PARITY_LENIENT=1` lists gaps without failing, for work in
progress).

## Development

```sh
scripts/check.sh            # Go: gofmt, vet, tests, staticcheck, integration, module zip;
                            # JS: install, prettier, eslint, typecheck, tests, build;
                            # Python: ruff, mypy --strict, pytest (3.10 and newest), build;
                            # Rust: fmt, clippy, tests, rustdoc, MSRV, package contents; gitleaks
go test ./...               # Go tests only
cd js && pnpm test          # JS tests only
cd python && uv run pytest  # Python tests only
cd rust && cargo test --all-features  # Rust tests only (build output in rust/target)
scripts/contract-tests.sh <url>  # Go, TypeScript, Python and Rust against opngw-agent's RPC test server
```

The PostgreSQL integration tests run when `OPNGW_SDK_TEST_PG_URL` is set or
`~/.config/opngw-dev-pg-url` holds a URL; `OPNGW_SKIP_PG=1` skips them.

## Release

One tag `vX.Y.Z` releases all SDKs with the same version: `@opngw/sdk` on npm, `opngw-sdk` on
PyPI, `opngw-sdk` on crates.io and the Go module (whose version is the tag itself). `@opngw/strata` is released on its own.

1. Raise `version` in `js/sdk/package.json` (`X.Y.Z`, or `X.Y.Z-beta.N` for a beta) and, in PEP
   440 form (`X.Y.Z`, `X.Y.ZbN`), `version` in `python/pyproject.toml` and `__version__` in
   `python/src/opngw/__init__.py`, and as it is `version` in `rust/Cargo.toml` (then
   `cargo update -w` in `rust/` for its `Cargo.lock`); the gate refuses a mismatch. Commit.
2. Run `scripts/check.sh`, then tag and push: `git tag -a vX.Y.Z -m "opngw SDK X.Y.Z"`,
   `git push origin vX.Y.Z`.
3. The workflow `.github/workflows/release.yml` checks the tag against `js/sdk/package.json`, runs
   `go vet` and `go test`, the gate, and `npm publish --access public --provenance` for `js/sdk`
   under the dist-tag `latest`, or `beta` for a prerelease. It authenticates with npm trusted
   publishing (OIDC, no stored token); the secret `NPM_TOKEN` is only a fallback. Then it builds
   `python/` with `uv build` and uploads the sdist and wheel to PyPI with
   `pypa/gh-action-pypi-publish` (trusted publishing, OIDC, with attestations), and runs
   `cargo publish` in `rust/` (trusted publishing through `rust-lang/crates-io-auth-action`, or
   the secret `CARGO_REGISTRY_TOKEN` while it exists). Last, it asks
   proxy.golang.org for the tag, so `go get …@vX.Y.Z` and pkg.go.dev see it right away (a
   prerelease tag `vX.Y.Z-beta.N` is a Go prerelease too: `@latest` skips it).

Go major versions: up to v1 the import path stays `github.com/benouarets-dev/opngw-sdk`. From
v2 on, Go requires the major version in the module path: the release that raises the major
version changes `go.mod` to `module github.com/benouarets-dev/opngw-sdk/v2` (and every import of
the module inside this repository) in the same commit, and Go users import
`github.com/benouarets-dev/opngw-sdk/v2` and `go get github.com/benouarets-dev/opngw-sdk/v2@v2.Y.Z`.

One-time setup on npm (needs the `opngw` npm organization, 2FA and npm >= 11.15): publish the first
version from a machine with `scripts/publish.sh` (trusted publishing needs an existing package),
then trust this workflow:

```sh
npm trust github @opngw/sdk --repo benouarets-dev/opngw-sdk --file release.yml --allow-publish
```

One-time setup on PyPI (no token is ever stored; the name `opngw-sdk` was free on 2026-12-04):

1. Sign in on [pypi.org](https://pypi.org) (account with 2FA), open *Your account → Publishing*
   and add a **pending publisher** for GitHub: PyPI project name `opngw-sdk`, owner
   `benouarets-dev`, repository `opngw-sdk`, workflow `release.yml`, environment left empty.
   A pending publisher does not reserve the name: until the first upload, someone else could
   still take it, so push the first tag soon after.
2. Push the first tag: the workflow's upload creates the project and turns the pending publisher
   into a normal one. Optionally add co-maintainers on the project page afterwards.

One-time setup on crates.io (the name `opngw-sdk` was free on 2026-12-04; crates.io has no
pending publishers, so the first version needs a token):

1. Sign in on [crates.io](https://crates.io) with the GitHub account, verify an e-mail address
   (*Account Settings*), and create an API token (*Account Settings → API Tokens*) with the
   scopes `publish-new` and `publish-update`, limited to the crate `opngw-sdk`, with a short
   expiry.
2. Add it to the repository as the Actions secret `CARGO_REGISTRY_TOKEN`
   (`gh secret set CARGO_REGISTRY_TOKEN -R benouarets-dev/opngw-sdk`) and push the first tag:
   the workflow publishes the crate with it. (Alternatively publish the first version from a
   machine: `cd rust && cargo login && cargo publish`.)
3. On the crate's page, *Settings → Trusted Publishing → Add*: GitHub, owner `benouarets-dev`,
   repository `opngw-sdk`, workflow `release.yml`, environment left empty. Then delete the secret
   (`gh secret delete CARGO_REGISTRY_TOKEN -R benouarets-dev/opngw-sdk`) and revoke the token;
   later releases authenticate by OIDC only. Optionally switch on *Trusted Publishing only*.

Fallback from a machine: `scripts/publish.sh` (gate, `npm publish`, local tag; no provenance).
`OPNGW_PUBLISH_DRY_RUN=1 scripts/publish.sh` shows what would be published. Pushing the tag
publishes the Go module. It does not upload to PyPI: if the workflow cannot, `cd python && uv build && uv publish` with
a project-scoped PyPI API token (`UV_PUBLISH_TOKEN`) is the manual way.

## License

AGPL-3.0-only, like opngw.
