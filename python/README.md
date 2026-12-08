# opngw-sdk

Python client for applications on [opngw](https://opngw.com): bindings to the data services of
an application's environment, the same bindings the TypeScript (`@opngw/sdk`) and Go SDKs use.

```sh
pip install opngw-sdk        # or: uv add opngw-sdk
```

```python
import opngw

env = opngw.from_env()  # OPNGW_BINDINGS_URL and OPNGW_BINDINGS, injected by the runner

cache = env.sqlite("cache")  # like D1
carts = cache.prepare("select * from carts where id = ?").bind(7).all().results
cache.batch([cache.prepare("insert …").bind(1), cache.prepare("update …")])  # one transaction

# Sessions and read replicas (opngw ADR-0125, D1's withSession): reads may come from a replica,
# never older than what the session has seen. None/"first-unconstrained", "first-primary" or a
# bookmark of an earlier session.
session = cache.with_session()
carts = session.prepare("select * from carts where id = ?").bind(7).all()  # .meta.served_by_primary
bookmark = session.bookmark  # continue elsewhere with cache.with_session(bookmark)

files = env.bucket("files")  # like R2
files.put("receipts/7.pdf", pdf, http_metadata=opngw.HTTPMetadata(content_type="application/pdf"))
with files.get("receipts/7.pdf", range=opngw.Range(offset=0, length=1024)) as obj:
    head = obj.read()

# Like Hyperdrive: psycopg.connect(dsn, prepare_threshold=None)
dsn = env.postgres("db").connection_string()

config = env.kv("config")  # like Workers KV
config.put("flags", '{"beta": true}', expiration_ttl=3600, metadata={"by": "ops"})
flags = config.get("flags", cache_ttl=60).json()  # KeyNotFoundError when missing
both = config.get_many(["flags", "limits"])  # up to 100 keys; None when missing

env.queue("jobs").send({"order": 7})  # like Cloudflare Queues

checkout = env.workflow("checkout")  # like a Cloudflare Workflows binding
instance = checkout.create(id="order-7", params={"order": 7})
instance.status().status  # queued, running, waiting, paused, complete, errored, terminated, …

mail = env.email("mail")  # like Cloudflare's send_email binding
sent = mail.send(
    opngw.EmailMessageBuilder(
        from_=opngw.EmailAddress("noreply@example.com", "Shop"),
        to="ada@example.com",
        subject="Receipt",
        text="Thanks!",
        attachments=[opngw.Attachment(pdf_bytes, "receipt.pdf", "application/pdf")],
        idempotency_key="order-7",  # opngw's
    )
)  # sent.message_id; refusals raise opngw.EmailSendError with Cloudflare's E_* code in .code
mail.send_raw("noreply@example.com", ["ada@example.com"], mime_bytes)  # a whole MIME message
mail.status(sent.message_id).events  # opngw's: queued, sent, delivered, bounced, …

docs = env.vectorize("docs")  # a vector index like Cloudflare Vectorize (ADR-0126)
docs.upsert([opngw.Vector("a", embedding, namespace="guides", metadata={"genre": "doc"})])
found = docs.query(embedding, top_k=3, filter={"genre": "doc"}, return_metadata="all")
[(m.id, m.score) for m in found.matches]  # best first; query_by_id, get_by_ids, delete_by_ids

images = env.images("IMAGES")  # like Cloudflare's images binding (ADR-0131)
images.info(data)  # ImageInfo(format="image/png", file_size=…, width=…, height=…)
thumb = images.input(data).transform({"width": 200, "fit": "cover"}).output("webp", quality=80)
thumb.content_type(), thumb.image()  # opngw.ImagesError carries Cloudflare's code (9401, …)

stream = env.stream("STREAM")  # like Cloudflare's stream binding (ADR-0131 §7)
video = stream.upload("https://example.com/talk.mp4", meta={"name": "Talk"})
direct = stream.create_direct_upload(max_duration_seconds=600)  # direct["uploadURL"] for a client
token = stream.video(video["id"]).generate_token()  # details, update, downloads, captions
stream.watermarks.generate(logo_png, name="logo")  # errors: opngw.StreamError subclasses
frame = env.media("MEDIA").input(data).transform(width=640).output(mode="frame", format="jpg")
frame.content_type(), frame.media()  # opngw.MediaError carries Cloudflare's code (9401, 9402, …)
docs.describe().vector_count

web = env.browser("browser")  # headless Chromium like Cloudflare Browser Rendering (ADR-0130)
session = web.acquire(60_000)  # pyppeteer.connect(browserWSEndpoint=web.websocket_url(session))
html = web.content({"url": "https://example.com"})  # Cloudflare's quick action bodies
live = web.live_view_url(session)  # a signed Live View URL (live.live_view_url)
png = web.screenshot({"url": "https://example.com"})  # pdf, markdown, links, scrape, snapshot, …

res = env.service("payments").fetch("http://payments/charges", method="POST", json={"amount": 7})
```

Python 3.10 or newer, typed (`py.typed`), no dependencies: HTTP goes through the standard
library's `http.client` to the bindings proxy on the environment's network.

## Async

Every binding has an `async` twin with the same methods:

```python
env = opngw.aio.from_env()  # or opngw.from_env().aio
row = await env.sqlite("cache").prepare("select 1 as one").first()
async with await env.bucket("files").get("a.txt") as obj:
    async for chunk in obj.body:
        ...
await env.bucket("files").put("big.bin", async_chunks())  # an async iterable streams
```

The async API runs the synchronous client in worker threads (`asyncio.to_thread`): the event
loop never blocks, behaviour is identical, and the package stays free of dependencies. Up to
`min(32, CPUs + 4)` calls run at once (the loop's default executor; raise it with
`loop.set_default_executor`).

## Cron, queue consumers, received mail and workflows

opngw calls a component on `POST /.opngw/v1/scheduled`, `/.opngw/v1/queue`, `/.opngw/v1/email`
and `/.opngw/v1/workflow` with `authorization: Bearer $OPNGW_INVOCATION_TOKEN`.
`opngw.Invocations` answers them, as ASGI or WSGI middleware in front of your application or
framework-neutrally (`handle(method, path, headers, body)` / `handle_async`). Handlers may be
`def` or `async def`.

```python
import opngw
from opngw import AsyncStep, EmailMessage, MessageBatch, ScheduledController, WorkflowEvent


async def clean_up(controller: ScheduledController) -> None: ...


async def ship(batch: MessageBatch) -> None:
    for message in batch.messages:
        await deliver(message.body)
        message.ack()  # undecided messages: acknowledged on return, retried on an exception


def on_mail(message: EmailMessage) -> None:  # triggers.email: true (ADR-0111)
    if message.auth.dmarc == "fail":
        message.set_reject("DMARC failed")  # 550 5.7.1 to the sender
        return
    message.forward("support@example.net", {"X-Ticket": "42"})  # a verified destination
    message.reply(subject=f"Re: {message.subject}", text="Thanks, got it.")  # at most once


async def checkout(event: WorkflowEvent, step: AsyncStep) -> object:
    reservation = await step.do("reserve", lambda: reserve(event.payload))  # runs once
    await step.sleep("cool-off", "10 minutes")
    approval = await step.wait_for_event("approval", type="approved", timeout="1 day")
    return await step.do(
        "pay", lambda: pay(reservation), config={"retries": {"limit": 5, "delay": "30 seconds"}}
    )


invocations = opngw.Invocations(scheduled=clean_up, queue=ship, email=on_mail, workflow=checkout)
app = invocations.asgi(fastapi_app)  # FastAPI, Starlette, any ASGI app
flask_app.wsgi_app = invocations.wsgi(flask_app.wsgi_app)  # Flask, any WSGI app
```

A received message (`EmailMessage`, like Workers' `ForwardableEmailMessage`) has `from_` (the
envelope sender, `""` for a bounce), `to`, `headers` (pairs; `header(name)`), `raw` (bytes),
`raw_size` and the parsed `subject`, `message_id`, `text`, `html`, `attachments`, `truncated`
and `auth` (SPF, DKIM, DMARC). `forward()` takes `X-` headers only, `reply()` takes `subject`,
`text`, `html`, `headers` or a whole MIME message as `raw=`. The calls are carried out after the
handler returns; an exception is a temporary failure and the sender delivers again.

Workflows follow Cloudflare Workflows: `step.do` runs a step once (retries by the engine;
`config={"retries": {"limit", "delay", "backoff"}, "timeout": …}`, `NonRetryableError` for no
retries), and also works as a decorator (`@step.do("name")`); a step out of retries raises
`WorkflowStepError` at its place in every later call, an exception from the workflow fails the
instance. Durations are seconds, a `timedelta` or a text like `"10 minutes"`. Code outside
steps runs on every call: keep side effects inside steps. A suspended call ends the workflow
function with an internal `BaseException` (like `asyncio.CancelledError`), so don't swallow
`BaseException`. Full examples: [`examples/fastapi_app.py`](https://github.com/benouarets-dev/opngw-sdk/blob/main/python/examples/fastapi_app.py),
[`examples/flask_app.py`](https://github.com/benouarets-dev/opngw-sdk/blob/main/python/examples/flask_app.py).

## Database changes and row-level security

A database resource with `changes.webhooks` (opngw ADR-0128) delivers every change of its
captured tables to a queue (one message each) or a workflow (its `params`), with Supabase's
Database Webhooks fields. `parse_database_change` takes the decoded body (or its JSON as `str` or
`bytes`) and raises `InvalidRequestError` when it is not an event:

```python
def ship(batch: opngw.MessageBatch) -> None:
    for message in batch.messages:
        change = opngw.parse_database_change(message.body)  # or event.payload in a workflow
        if change.table == "orders" and change.type == "INSERT":
            notify(change.record)  # None for DELETE; change.id drops duplicates
```

PostgreSQL policies name the end user with Supabase's helpers (`auth.uid()`, `auth.role()`,
`auth.jwt()`, ADR-0129). Set the claims of the verified identity first in each transaction:

```python
claims = opngw.identity_claims(identity)  # from opngw.verify_identity

with psycopg.connect(dsn, prepare_threshold=None) as conn, conn.transaction():
    conn.execute(*opngw.claims_statement(claims, paramstyle="format"))  # %s
    rows = conn.execute("select * from orders").fetchall()  # USING (owner_id = auth.uid())

async with pool.acquire() as conn, conn.transaction():  # asyncpg
    sql, params = opngw.claims_statement(claims)  # $1
    await conn.execute(sql, *params)
    rows = await conn.fetch("select * from orders")
```

The setting (`opngw.CLAIMS_SETTING`, `request.jwt.claims`) is local to the transaction, so the
pool stays safe; other sign-ins pass any mapping (only `sub`, `role` and `scopes` matter).

## Components

The runner gives each container `OPNGW_COMPONENTS` (opngw ADR-0162 §1): the environment's other
components by name, with host, port, protocol (`http`, `http2`, `grpc` or `tcp`) and, except for
`tcp`, a base URL. A missing or empty variable means no components; a newer version of the
format or malformed JSON is a configuration error. The names resolve only inside the
environment's private network, from one component to another, never from browsers.

```python
import opngw

api = opngw.component("api")  # ConfigurationError if unknown
httpx.get(f"{api.url}/health")  # http://api:8080/health
channel = grpc.insecure_channel(opngw.component("rpc").address)  # rpc:9090
names = list(opngw.components())
```

## Caller identity

Every container component has an identity in `OPNGW_IDENTITY_DIR` (opngw ADR-0162): a
certificate for `spiffe://opngw/component/<application>/<environment>/<component>`, its key and
the installation root. A component signs a token for one sibling (valid 300 seconds) and the
sibling verifies the chain, the signature, its own name as `aud`, the lifetime, replays and
`OPNGW_CALLERS`; a refused token raises `RejectedError` (code `unauthorized`). The files are
read again when they change. ECDSA uses `cryptography` when installed, else pure Python.

```python
import opngw

token = opngw.caller_token("pay")  # a sibling's name or a full SPIFFE ID
httpx.post("http://pay:8080/charge", headers={"Authorization": opngw.caller_authorization(token)})
# gRPC: metadata=[(opngw.CALLER_METADATA_KEY, token)]

# in pay
token = opngw.parse_caller_authorization(request.headers.get("authorization", ""))
caller = opngw.verify_caller(token or "")  # Caller(id, application, environment, component)
```

### mTLS

A component with `components.<c>.mtls` gets `OPNGW_MTLS=optional|required` (opngw ADR-0162 §3);
its siblings see `"tls": true` and an `https://` URL (`Component.tls`). `mtls_server_context()`
is an `ssl.SSLContext` that presents the identity and accepts a client certificate only with a
chain to `ca.pem` through the workload CA (a component) or through the tenant mTLS CA with
`spiffe://opngw/gateway|edge/<node>` (the tenant's gateways), and only with `clientAuth` in its
extended key usage; other peers are disconnected right after the handshake, before any data
(Python's `ssl` has no verification hook, OpenSSL's purpose check usually refuses them in the
handshake already). `mtls_client_context("pay")` presents the caller's certificate and accepts
only the component `pay` with `serverAuth` in its extended key usage (component certificates
carry both, gateway certificates only `clientAuth`, those of the internal ACME server only
`serverAuth`). Both re-read the files for new connections when they change, so a
renewal keeps established connections.

```python
context = opngw.mtls_server_context()  # e.g. uvicorn.run(app, ssl=...) or asyncio servers
caller = opngw.peer_caller(ssl_object)  # None without a certificate; caller.is_gateway

httpx.get(f"{opngw.component('pay').url}/charge", verify=opngw.mtls_client_context("pay"))
```

gRPC (grpcio) takes PEM bytes: `grpc.ssl_channel_credentials(ca, key, chain)` with the channel
option `("grpc.ssl_target_name_override", "pay")`.

## Errors

Every error is an `opngw.OpngwError` with `code`, `message`, `status` and `binding`; its class
is the category, as Go's `errors.Is` sentinels: `BindingNotFoundError`, `ObjectNotFoundError`,
`KeyNotFoundError`, `InstanceNotFoundError`, `WorkflowNotFoundError` (all `NotFoundError`),
`WrongKindError`, `InvalidRequestError` (also a `ValueError`), `PreconditionFailedError`,
`NotModifiedError`, `RangeNotSatisfiableError` (`size`), `TooLargeError`, `FullError`,
`InstanceExistsError`, `InstanceFinishedError`, `BusyError`, `UnavailableError`,
`TimeoutError` (also the built-in `TimeoutError`), `SQLiteError`, `UnknownCallError`,
`MethodNotAllowedError`, `UnsupportedError` (values Durable Object RPC cannot carry),
`ConfigurationError`; `ObjectError` is a Durable Object's remote exception.

- **SQLite values:** integers travel as exact 64-bit JSON numbers, floats as REAL, `bool` as
  1/0, `bytes` as blobs, `datetime` as ISO 8601 in UTC. Integers outside ±(2^53 − 1) come back
  as decimal strings (ADR-0083); `row.get_int("id")` or `opngw.to_int(value)` reads them
  exactly. `first()` returns `None` without rows.
- **Buckets:** `get` streams (close it or use `with`) and takes R2's conditions (`if_match`,
  `if_none_match`, `uploaded_before`, `uploaded_after`); `put` streams files and iterables
  (with `size` in one request, otherwise chunked; the proxy stores long bodies in 8 MiB parts);
  `list_all` iterates over every page.
- **PostgreSQL:** for an application's own instance the connection string is built from
  `OPNGW_BINDINGS` and `OPNGW_BINDING_<NAME>_PASSWORD` without a call. The proxy pools by
  transaction: with psycopg 3, pass `prepare_threshold=None`.
- **Durable Objects** (opngw ADR-0121): `env.durable_object(name)` reaches a namespace whose
  class runs in an isolate or a class host: `stub = ns.get_by_name("lobby")`,
  `stub.call("increment", 1)` or `stub.increment(1)`, `stub.fetch(url, …)`; a remote exception
  raises `opngw.ObjectError` (`name`, `message`). Values travel as ADR-0121 §4's tagged JSON
  (`bytes`, `datetime`, big `int`, `set`, `opngw.UNDEFINED`, …). Classes of your own extend
  `opngw.objects.DurableObject` and are registered with `Invocations(objects=[Counter])`; the
  class host (the program run with `OPNGW_OBJECT_HOST=1`) serves them. Their storage
  (`self.ctx.storage`: `get`/`put`/`delete`/`list`, `sql.exec`, `transaction()`, alarms) is
  synchronous SQLite in workerd's layout; WebSockets use hibernation
  (`self.ctx.accept_web_socket(request, tags=[…])`), and `opngw.forward_websocket(stub, scope,
  receive, send)` hands an ASGI WebSocket to an object.
- **Locally:** `opngw.Env(bindings={…})` or `OPNGW_BINDINGS` entries with `"connectionString"`
  (PostgreSQL), `"queryUrl"` and `"token"` (SQLite through a database node's query API) or
  `"target"` (a service binding to a local server).

The bindings RPC as the SDKs read it:
[docs/contract.md](https://github.com/benouarets-dev/opngw-sdk/blob/main/docs/contract.md).
Guide: [developers.opngw.com/sdk](https://developers.opngw.com/sdk).

## License

AGPL-3.0-only, like opngw.
