# opngw-sdk for Rust

Bindings to the data services of an application's environment on [opngw](https://opngw.com):
SQLite (like D1), buckets (like R2), PostgreSQL (like Hyperdrive), KV (like Workers KV), queues
(like Cloudflare Queues), workflows (like Cloudflare Workflows), email sending (like Cloudflare's
`send_email`), vector indexes (like Cloudflare Vectorize), image transformations (like
Cloudflare's images binding), videos and media transformations (like Cloudflare's stream and
media bindings), headless browsers (like Browser Rendering), service bindings, and
the
invocations opngw sends to a component (cron fires, queue batches, received mail, workflow calls).

The crate is `opngw-sdk`, the library `opngw`. Async on tokio, typed rows through serde, the
same feature set, error codes and version as the TypeScript, Go and Python SDKs of
[opngw-sdk](https://github.com/benouarets-dev/opngw-sdk).

```toml
[dependencies]
opngw-sdk = "0.1"
tokio = { version = "1", features = ["macros", "rt-multi-thread"] }
```

## Usage

```rust
use std::time::Duration;
use opngw::{Env, OptionalExt};

#[derive(serde::Deserialize)]
struct Cart { id: i64, owner: String }

async fn demo() -> opngw::Result<()> {
    let env = Env::from_env()?; // OPNGW_BINDINGS_URL, OPNGW_BINDINGS

    // SQLite, like D1: prepare/bind/all/first/run/batch/exec; rows into your types.
    let cache = env.sqlite("cache")?;
    let carts: Vec<Cart> = cache.prepare("select id, owner from carts where owner = ?").bind("ada").all_as().await?;
    let first: Option<Cart> = cache.prepare("select id, owner from carts limit 1").first_as().await?;
    cache.batch([
        cache.prepare("insert into carts (owner) values (?)").bind("ada"),
        cache.prepare("update stats set carts = carts + 1"),
    ]).await?; // one transaction

    // Sessions and read replicas (opngw ADR-0125, D1's withSession): reads may come from a
    // replica, never older than what the session has seen. SessionConstraint::FirstPrimary,
    // FirstUnconstrained (or ""), or a bookmark of an earlier session.
    let session = cache.with_session(opngw::sqlite::SessionConstraint::FirstUnconstrained);
    let read = session.prepare("select id, owner from carts").all().await?; // read.meta.served_by_primary
    let bookmark = session.bookmark(); // continue elsewhere with cache.with_session(bookmark)

    // Buckets, like R2: get (ranges, conditions), head, put (bytes or streams), delete, list.
    let files = env.bucket("files")?;
    files.put("receipts/7.pdf", b"%PDF-1.7".to_vec(), Default::default()).await?;
    let object = files.get("receipts/7.pdf", Default::default()).await?; // ErrorKind::ObjectNotFound
    let bytes = object.body.bytes().await?;

    // PostgreSQL, like Hyperdrive: the connection for your driver (none is bundled).
    let dsn = env.postgres("db")?.connection_string(opngw::postgres::Role::App).await?;

    // KV, like Workers KV.
    let config = env.kv("config")?;
    config.put("flags", r#"{"beta":true}"#, opngw::kv::PutOptions {
        expiration_ttl: Some(Duration::from_secs(3600)),
        ..Default::default()
    }).await?;
    let flags = config.get("flags", Default::default()).await.optional()?; // None when missing
    let some = config.get_many(&["a", "b"], Default::default()).await?;  // up to 100 keys

    // Queues, like Cloudflare Queues.
    env.queue("jobs")?.send_json(&serde_json::json!({ "order": 7 })).await?;

    // Workflows, like a Cloudflare Workflows binding.
    let checkout = env.workflow("checkout")?;
    let instance = checkout.create(opngw::workflow_binding::CreateOptions::id("order-7")).await?;
    let status = instance.status().await?; // pause/resume/terminate/restart/send_event

    // Email, Cloudflare's send_email binding: the message builder, or a whole MIME message;
    // refusals are ErrorKind::Email with Cloudflare's E_* code in e.code().
    let mail = env.email("mail")?;
    let sent = mail
        .send(opngw::EmailMessageBuilder::new("noreply@example.com", "Receipt").to("ada@example.org").text("Thanks"))
        .await?;
    let status = mail.status(&sent.message_id).await?; // events: queued, sent, delivered, …

    // Vector indexes, like Cloudflare Vectorize (ADR-0126).
    let docs = env.vectorize("docs")?;
    docs.upsert(&[opngw::Vector::new("a", vec![0.1, 0.2, 0.3]).namespace("guides")]).await?;
    let query = opngw::VectorQuery { top_k: Some(3), return_metadata: opngw::ReturnMetadata::All, ..Default::default() };
    let found = docs.query(&[0.1, 0.2, 0.3], &query).await?; // best first; query_by_id, get_by_ids, …

    // Images, like Cloudflare's images binding (ADR-0131); refusals are ErrorKind::Images
    // with Cloudflare's number in err.images_code().
    let images = env.images("IMAGES")?;
    let mut resize = opngw::ImageTransform::new();
    resize.insert("width".into(), 200.into());
    let thumb = images.input(bytes.clone()).transform(resize).output(&opngw::ImageOutput::new("webp")).await?;

    // Videos and media, like Cloudflare's stream and media bindings (ADR-0131 §7); stream
    // failures are ErrorKind::Stream with err.stream_error_name() (BadRequestError, …) and
    // err.stream_code(), media refusals ErrorKind::Media with err.media_code().
    let stream = env.stream("STREAM")?;
    let video = stream.upload("https://example.com/talk.mp4", &Default::default()).await?;
    let token = stream.video(&video.id).generate_token(&Default::default()).await?;
    let frame = env.media("MEDIA")?
        .input(bytes.clone())
        .output(&opngw::MediaOutput::mode("frame").time("5s").format("jpg"))
        .await?;

    // Headless Chromium, like Cloudflare Browser Rendering (ADR-0130).
    let web = env.browser("browser")?;
    let session = web.acquire(None).await?; // a CDP client connects to web.websocket_url(&session)?
    let live = web.live_view_url(&session, &Default::default()).await?; // a signed Live View URL
    let png = web.screenshot(&serde_json::json!({ "url": "https://example.com" })).await?;

    // Service bindings, like a Workers service binding.
    let response = env.service("payments")?
        .fetch(http::Request::post("http://payments/charges").body(r#"{"amount":7}"#).unwrap())
        .await?;
    Ok(())
}
```

### Cron, queue consumers, received mail and workflows

`Invocations` answers `POST /.opngw/v1/scheduled`, `/.opngw/v1/queue`, `/.opngw/v1/email` and
`/.opngw/v1/workflow`
(token-checked against `OPNGW_INVOCATION_TOKEN` in constant time). Use `handle` from any server,
or the tower layer (feature `tower`) in axum, hyper or tonic:

```rust
use std::time::Duration;
use opngw::workflows::{Step, StepConfig, Workflow, WorkflowEvent};
use opngw::{BoxError, EmailMessage, EmailReply, Invocations, ScheduledController, queue::MessageBatch};

let checkout = Workflow::new(|event: WorkflowEvent, step: Step| async move {
    let order: u64 = event.params()?;
    let id: String = step.run_with("reserve", StepConfig::retries(5), move || reserve(order)).await?;
    step.sleep("cool-off", Duration::from_secs(600)).await?;
    let ok = step.wait_for_event::<serde_json::Value>("approval", "approved", None).await?;
    Ok::<_, BoxError>(serde_json::json!({ "reservation": id, "approval": ok.payload }))
});
let invocations = Invocations::new()
    .scheduled(|fire: ScheduledController| async move { clean_up(&fire.cron).await })
    .queue(|batch: MessageBatch| async move { ship(&batch).await }) // undecided: ack on Ok, retry on Err
    .email(|message: EmailMessage| async move { // triggers.email: true (ADR-0111)
        if message.auth.dmarc == "fail" {
            message.set_reject("DMARC failed"); // 550 5.7.1 to the sender
            return Ok::<_, BoxError>(());
        }
        message.forward("support@example.net", [("X-Ticket", "42")])?; // a verified destination
        message.reply(EmailReply::text("Re: your order", "Thanks, got it."))?; // at most once
        Ok(())
    })
    .workflow(checkout);
let app = axum::Router::new().route("/", get(home)).layer(invocations.layer());
```

A received message (`EmailMessage`, like Workers' `ForwardableEmailMessage`) has `from` (the
envelope sender, empty for a bounce), `to`, `headers` (pairs; `header(name)`), `raw`, `raw_size`
and the parsed `subject`, `message_id`, `text`, `html`, `attachments`, `truncated` and `auth`.
`forward` takes `X-` headers only, `reply` an `EmailReply` (structured, or `EmailReply::raw` with
a whole MIME message). They are carried out after the handler returns; an `Err` is a temporary
failure and the sender delivers again.

`step.run` is `step.do` of the other SDKs (`do` is a keyword in Rust). A step's function runs once
in a task of its own and is replayed from its recorded output afterwards; `sleep`,
`sleep_until` and `wait_for_event` suspend the call. When a call suspends, the workflow future is
no longer polled (the `.await` of the suspending step never returns), steps already running
finish first, and the answer goes back to the engine. Keep side effects inside steps. A step out
of retries returns `StepError` at its place (`is_timeout()` for a wait that ran out); return
`NonRetryableError` from a step to fail it without retries. A workflow can also be a type of its
own (`impl WorkflowEntrypoint for Checkout`, served by `Workflow::from_entrypoint`). See
[`examples/axum.rs`](examples/axum.rs).

### Database changes and row-level security

A database resource with `changes.webhooks` (opngw ADR-0128) delivers every change of its
captured tables to a queue (one message each) or a workflow (its `params`), with Supabase's
Database Webhooks fields:

```rust
use opngw::{DatabaseChange, DatabaseChangeType};

for message in &batch.messages {
    let change = DatabaseChange::parse(&message.json::<serde_json::Value>()?)?; // or text.parse()
    if change.table == "orders" && change.change_type == DatabaseChangeType::Insert {
        notify(change.record.as_ref()).await?; // None for DELETE; change.id drops duplicates
    }
}
let change = DatabaseChange::parse(&event.payload)?; // in a workflow
```

PostgreSQL policies name the end user with Supabase's helpers (`auth.uid()`, `auth.role()`,
`auth.jwt()`, ADR-0129). Set the claims of the verified identity (feature `identity`) first in
each transaction; the setting (`CLAIMS_SETTING`) ends with it, so the pool stays safe:

```rust
let (sql, params) = opngw::claims_statement(&opngw::identity_claims(&identity));
let mut tx = pool.begin().await?; // sqlx
sqlx::query(&sql).bind(&params[0]).persistent(false).execute(&mut *tx).await?;
let orders = sqlx::query("select * from orders").persistent(false).fetch_all(&mut *tx).await?;
tx.commit().await?;
```

## Components

The runner gives each container `OPNGW_COMPONENTS` (opngw ADR-0162 §1): the environment's other
components by name, with host, port, protocol (`http`, `http2`, `grpc` or `tcp`) and, except for
`tcp`, a base URL. A missing or empty variable means no components; a newer version of the
format or malformed JSON is a configuration error. The names resolve only inside the
environment's private network, from one component to another, never from browsers.

```rust
let api = opngw::component("api")?; // ErrorKind::Configuration if unknown
let health = format!("{}/health", api.url.as_deref().unwrap_or_default());
let target = opngw::component("rpc")?.address(); // "rpc:9090", for tonic
let names: Vec<String> = opngw::components()?.into_keys().collect();
```

## Caller identity

With the feature `caller-identity`, a component proves who it is to a sibling (opngw ADR-0162):
it signs a token valid for 300 seconds with the key of its identity (`OPNGW_IDENTITY_DIR`,
default `/etc/opngw-identity`), and the target checks the chain to the installation root, that
the token is meant for it, that it was not used before and that `OPNGW_CALLERS` admits the
caller. The files are read again when they change.

```rust
use opngw::caller_identity::{caller_authorization, caller_token, parse_caller_authorization, verify_caller};

// Caller: a token for the sibling "pay" (or a full spiffe://opngw/component/… ID).
let value = caller_authorization(&caller_token("pay")?); // Authorization: Opngw-Identity <token>
// gRPC: metadata opngw::caller_identity::CALLER_METADATA_KEY ("opngw-identity").

// Target: the caller, or ErrorKind::Rejected with the code unauthorized.
let caller = verify_caller(parse_caller_authorization(&value).unwrap_or_default())?;
println!("{} of {} in {}", caller.component, caller.application, caller.environment);
```

`CallerIdentity::builder()` takes another directory, clock or environment (tests).

### mTLS

With the feature `mtls` (rustls with ring), a component with `components.<c>.mtls` serves TLS
with its identity and checks client certificates (opngw ADR-0162 §3). `OPNGW_MTLS` is `optional`
or `required`; its siblings see `"tls": true` and an `https://` URL in `OPNGW_COMPONENTS`
(`Component::tls`). A client certificate is accepted only with a chain to `ca.pem` through the
workload CA (a component) or the tenant mTLS CA (the tenant's gateways), and only with
`clientAuth` in its extended key usage; the client accepts a server only with `serverAuth`
(component certificates carry both, gateway certificates only `clientAuth`, those of the internal
ACME server only `serverAuth`). The SDK's verifier checks this in the handshake (it does not use
webpki, so nothing else would). The files are read again
for every new handshake when they change, so renewals keep established connections.

```rust
use opngw::mtls::{mtls_client_config, mtls_mode, mtls_server_config, peer_caller};

// Server: a rustls::ServerConfig for tokio-rustls, axum-server or hyper (set alpn_protocols for h2).
if mtls_mode()?.is_some() {
    let config = mtls_server_config()?;
    // After the handshake, with the connection's peer_certificates():
    match peer_caller(certs)? {
        None => {}                                  // no client certificate (optional)
        Some(peer) if peer.is_gateway() => {}       // spiffe://opngw/gateway|edge/<node>
        Some(peer) => println!("{}", peer.component), // admitted by OPNGW_CALLERS
    }
}

// Client: a rustls::ClientConfig that accepts only the component "pay" (ALPN h2, http/1.1).
let config = mtls_client_config("pay")?;
```

`CallerIdentity::server_config(mode)`, `client_config(name)` and `peer_caller(certs)` do the same
for an `Arc<CallerIdentity>` of their own. gRPC (tonic): serve on a listener wrapped by
`tokio_rustls::TlsAcceptor` with the server configuration, and connect a channel through a
connector wrapping `tokio_rustls::TlsConnector` with the client configuration.

## Notes

- **Errors** are `opngw::Error` with `kind()` (`ErrorKind::ObjectNotFound`, `KeyNotFound`,
  `PreconditionFailed`, `Sqlite`, …), `code()`, `status()`, `binding()`, `size()` (416) and
  `allow()` (405) — the categories of Go's `errors.Is` sentinels and Python's classes.
  `OptionalExt::optional()` turns "does not exist" into `Ok(None)`.
- **SQLite values:** integers travel as exact 64-bit JSON numbers; integers outside ±(2^53 − 1)
  come back as decimal strings (ADR-0083), so `Value::Text`, and `Row::get::<i64>`, `as_i64()`
  and serde structs read them exactly. Booleans bind as 1/0, `Vec<u8>` as blobs, `SystemTime` as
  ISO 8601 text. `first()` returns `Ok(None)` without rows, like D1, TypeScript and Python (Go
  returns `ErrNoRows`).
- **Buckets:** `get` fails with `ObjectNotFound`, `PreconditionFailed` or `NotModified` like Go and
  Python (R2 returns a body-less object). A conditional upload sends `Expect: 100-continue` and
  `Connection: close` and streams its body only after "100 Continue": the proxy answers a failed
  condition before reading the body and closes the connection. Bodies come back as stored (no
  decompression). Versions (ADR-0107): `Object::version_id`, `GetOptions::version_id`,
  `head_version`, `delete_version` and `list_versions` (one page by key, `"null"` in a bucket
  without versioning).
- **PostgreSQL:** `ConnInfo::connection_string` works with tokio-postgres
  (`tokio_postgres::connect(&dsn, NoTls)`) and sqlx (`PgPool::connect(&dsn)`). The proxy pools
  by transaction: named prepared statements pin the server connection for the session.
- **Durable Objects** (ADR-0121): `env.durable_object(name)` reaches a namespace whose class runs
  in an isolate or a class host: `ns.get_by_name("lobby").call("increment", (1,))` (a
  `serde_json::Value`; `call_as::<T>`), `stub.fetch(request)`; a remote exception is
  `ErrorKind::Object` with `object_name()` and `object_message()`. Classes of your own implement
  `opngw::objects::DurableObject` (feature `objects`: `new`, `fetch`, `rpc(method, args)`,
  `alarm`, the WebSocket handlers) and are registered with
  `Invocations::new().object::<Counter>("Counter")`; their storage (`ctx.storage()`: key-value,
  `sql().exec`, `transaction`, alarms) is synchronous SQLite in workerd's layout, WebSockets use
  hibernation (`ctx.accept_web_socket(&request, &["room"])`), and
  `durable_object::forward_upgrade` hands a hyper server's upgrade to an object.
- **Locally:** `Env::builder().url(…).binding("db", BindingConfig { connection_string: …, ..BindingConfig::new("postgres") })`,
  or `OPNGW_BINDINGS` entries with `connectionString`, `queryUrl`/`token` or `target`. With the
  feature `dev`, entries with `file` (SQLite) or `memory` (bucket, KV, queue) are served too.
- **Dev runtime** (feature `dev`): `opngw::dev::Runtime::start(Options { bindings, crons,
  invocations, clock, .. })` is a local opngw — SQLite with D1 semantics, buckets with versions,
  KV with expiration, queues with consumers and dead-letter queues, a workflow engine, cron,
  service and PostgreSQL bindings, email bindings with the manifest's sender and recipient
  policy that keep each message as `<dir>/email/<binding>/<id>.eml`, vector indexes like
  Vectorize, images bindings (low fidelity: headers read, images passed through), stream and
  media bindings (low fidelity: listed, every call `501 unsupported_in_dev`) — behind a
  bindings RPC server: `runtime.env()` for this
  process, `runtime.environ()` for another SDK or a container. On a virtual `Clock`,
  `runtime.drain(0)` runs sleeps, retries and delayed messages to their end in milliseconds; the
  state (`state.sqlite`) has the same tables as the other SDKs' dev runtimes.
- **Features:** `tower` (the invocations layer), `rustls` (https endpoints for local
  development; the bindings proxy is plain HTTP inside the environment's network), `objects`
  (Durable Object classes), `dev` (the dev runtime).

## Dependencies

| Crate | Why |
| --- | --- |
| `tokio` (`rt`, `time`, `sync`, `net`, `io-util`) | the runtime the SDK is async on; timeouts, step tasks, WebSocket forwarding |
| `hyper`, `hyper-util` (`client-legacy`, `http1`) | HTTP/1.1 client with a connection pool, "100 Continue" callbacks |
| `http`, `http-body`, `http-body-util` | request/response types shared with axum, tower and hyper |
| `bytes`, `futures-core`, `pin-project-lite` | bodies and streams (already in hyper's tree) |
| `serde`, `serde_json` | the RPC's JSON, typed rows, workflow outputs |
| `tower-layer`, `tower-service` (feature `tower`) | the invocations layer |
| `hyper-rustls` (feature `rustls`) | https with rustls and ring, no OpenSSL |
| `ring` (features `caller-identity`, `mtls`) | ES256 caller tokens and the identity's X.509 chain |
| `rustls` (`ring`, feature `mtls`) | the mTLS server and client configurations |
| `rusqlite` (`bundled`, features `objects`, `dev`) | Durable Object storage; the dev runtime's state |
| `hyper` `server`, `tokio` `macros` (feature `dev`) | the dev runtime's bindings RPC server |

No URL, base64, date, hash or TLS crates by default: the few helpers live in the crate. MSRV: Rust
1.85 (edition 2024).

## License

AGPL-3.0-only, like opngw.
