# @opngw/sdk

The client for the bindings of an application on [opngw](https://opngw.com), modelled on the
`env` of Cloudflare Workers:

- SQLite like D1
- buckets like R2
- PostgreSQL like Hyperdrive
- KV like Workers KV, queues like Cloudflare Queues
- service bindings, cron triggers and durable workflows like Workers, workflow bindings to start
  them from code
- email bindings like Cloudflare's `send_email` (sending), Email Workers (receiving)
- Durable Objects in isolates, typed like Cloudflare's, and in containers (`@opngw/sdk/objects`)

It is ESM, has no runtime dependencies and runs on Node 22.12+, Bun and workerd.

```sh
pnpm add @opngw/sdk
```

## Quick start

Declare bindings in `opngw.yaml`:

```yaml
resources:
  cache: { kind: sqlite }
  files: { kind: bucket }
  db: { kind: postgres, database: shop }
```

The runner injects `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS`, and `env` is built from them on
first use:

```ts
import { env, type BucketBinding, type PostgresBinding, type SqliteBinding } from "@opngw/sdk"

declare module "@opngw/sdk" {
  interface Bindings {
    cache: SqliteBinding
    files: BucketBinding
    db: PostgresBinding
  }
}

const cart = await env.cache.prepare("select * from carts where id = ?").bind(id).first()
await env.files.put(`receipts/${id}.pdf`, pdfStream, {
  httpMetadata: { contentType: "application/pdf" },
})

import pg from "pg"
const pool = new pg.Pool({ connectionString: (await env.db.info()).connectionString })
```

If you don't augment `Bindings`, use the typed accessors `sqlite("cache")`, `bucket("files")`
and `postgres("db")`. They throw `WrongKindError` when the kind doesn't match. A name the
environment doesn't have throws `BindingNotFoundError`, which lists the names it does have.

## SQLite (D1-like)

```ts
const db = env.cache
await db.prepare("insert into carts (id, name) values (?, ?)").bind(1, "Ada").run() // { meta: { changes, last_row_id, duration } }
const { results } = await db.prepare("select * from carts").all<{ id: number; name: string }>()
const name = await db.prepare("select name from carts where id = ?").bind(1).first<string>("name")
const rows = await db.prepare("select id, name from carts").raw() // [[1, "Ada"]]
await db.batch([db.prepare("insert …").bind(2), db.prepare("update …")]) // one transaction
await db.exec("create table a (x); create table b (y);") // split at top-level semicolons
```

- Every call is one transaction, as in ADR-0064. There are no interactive transactions, so use
  `batch()` for atomic writes.
- You can bind `null`, numbers, bigints, strings, booleans (sent as 0/1), `Uint8Array` and
  `ArrayBuffer`. Blobs come back as `Uint8Array`.
- Integers outside ±(2^53 − 1), in rows and `meta.last_row_id`, come back as decimal strings, so
  no digit is lost (bind them as `bigint`).
- SQL errors throw `SqliteError` with the query API's `code` (`sql`, `denied`, `full`, …).
- `meta.served_by_primary` tells whether the primary answered (`false`: a read replica);
  `undefined` from servers before read replicas.
- For typed queries and migrations, use the binding with Strata (`@opngw/strata`, its own
  package): `createDb(bindingDriver(env.cache), { schema })`.

### Sessions and read replicas

With read replication on (opngw ADR-0125), a session may read from read replicas and still sees
every state it has seen before, exactly like D1's `withSession`:

```ts
const session = env.cache.withSession() // "first-unconstrained"; or "first-primary", or a bookmark
const { results } = await session.prepare("select * from carts where owner = ?").bind("ada").all()
await session.batch([session.prepare("insert into carts (owner) values (?)").bind("ada")])
const bookmark = session.getBookmark() // e.g. return it to the client and continue later:
const next = env.cache.withSession(bookmark ?? "first-primary")
```

Queries outside a session always reach the primary. Writes in a session go to the primary on
their own. The isolates' bindings (`env.DB.withSession(…)` in workerd) work the same way.

## Buckets (R2-like)

```ts
const obj = await env.files.get("a.txt") // null when missing
const text = await obj?.text() // also body (a ReadableStream), bytes(), json(), arrayBuffer(), blob()
await env.files.get("big.bin", { range: { offset: 0, length: 1024 } })
await env.files.head("a.txt")
await env.files.put("a.txt", "hello", {
  httpMetadata: { contentType: "text/plain" },
  customMetadata: { owner: "ada" },
})
await env.files.delete(["a.txt", "b.txt"])
const page = await env.files.list({ prefix: "receipts/", delimiter: "/", limit: 100 }) // { objects, delimitedPrefixes, truncated, cursor }
for await (const object of env.files.listAll({ prefix: "receipts/" })) console.log(object.key) // every page
```

`put` accepts strings, `ArrayBuffer`, typed arrays, `Blob` and `ReadableStream`. Streams are sent
as they're read, up to 5 GiB.

- `get` and `head` return `null` for a missing object. A missing binding throws
  `BindingNotFoundError`, also from `head`.
- Conditions work like R2's `onlyIf` on `get` and `put`: `etagMatches`, `etagDoesNotMatch`,
  `uploadedBefore` and `uploadedAfter` (to the second), or `Headers` with `if-match`,
  `if-none-match`, `if-unmodified-since` and `if-modified-since`. When a condition doesn't
  hold, `get` returns the object's metadata without a body (check `"body" in obj`) and `put`
  returns `null` and stores nothing, also when the object changes during the upload. A date
  condition on `put` doesn't hold without an object.
- A range outside the object throws `RangeNotSatisfiableError`, whose `size` is the object's size.
- `httpMetadata` holds `contentType`, `contentLanguage`, `contentDisposition`, `contentEncoding`
  and `cacheControl` (or pass `Headers`); `obj.writeHttpMetadata(headers)` copies them onto a
  response. Custom metadata names are HTTP tokens and come back in lower case; values are
  printable ASCII. Names and values together have at most 2 KiB (`TooLargeError`).
- Keys are 1–1024 bytes of UTF-8. `.` and `..` can't be keys; keys with such segments
  (`a/../b`) work.
- `fetch` decodes a body stored with `content-encoding: gzip` (or `br`, `deflate`) while reading
  it; `size` is still the stored size.

## PostgreSQL (Hyperdrive-like)

No driver is bundled. The binding hands your driver connection data for the pooling bindings
proxy:

```ts
const info = await env.db.info() // { connectionString, host, port, database, user, password }
const owner = await env.db.info("owner") // the owner role, e.g. for migrations
```

After `info()`, or with `await loadEnv()` at startup, the synchronous getters work:
`env.db.connectionString`, `.host`, `.port`, `.user`, `.password` and `.database`. When
`OPNGW_BINDINGS` describes the database (host, port, database, user) and
`OPNGW_BINDING_<NAME>_PASSWORD` is set, as the runner does, the application role is ready
without a call; that's also the only way to reach an application's own instance.

In an isolate (ADR-0121 §11) `env.db` also has Hyperdrive's `connectionString`, `host`, `port`,
`user`, `password`, `database` and `connect()` for the application role, and `await
env.db.owner()` gives the same values for the owner role: drivers that use `cloudflare:sockets`
(`pg`, `postgres`) connect through the environment's socket and the proxy's pool.

The proxy pools per transaction. Don't use session state: `SET` without `LOCAL`, `LISTEN`, and
advisory locks held across transactions.

### Row-level security: claims of the caller

Policies name the end user with Supabase's helpers (`auth.uid()`, `auth.role()`, `auth.jwt()`,
opngw ADR-0129). Set the claims of the verified identity first in each transaction; they end
with it, so the pool stays safe:

```ts
import { claimsStatement, identityClaims, identityOf } from "@opngw/sdk"

const identity = await identityOf(request, { keys, audience })
const { sql, params } = claimsStatement(identityClaims(identity))
// sql: SELECT set_config('request.jwt.claims', $1, true), params: [<JSON text>]

// pg
const client = await pool.connect()
await client.query("BEGIN")
await client.query(sql, params)
const { rows } = await client.query("select * from orders") // USING (owner_id = auth.uid())
await client.query("COMMIT")
client.release()

// postgres.js
const orders = await db.begin(async (tx) => {
  await tx.unsafe(sql, params)
  return tx`select * from orders`
})
```

Applications that sign users in themselves pass any JSON object to `claimsStatement` (only
`sub`, `role` and `scopes` mean something to the helpers); `CLAIMS_SETTING` is the setting's
name. A transaction without claims sees `auth.uid()` null.

## Service bindings

A `kind: service` resource binds another application's component of the same tenant (opngw
ADR-0087). `env.payments.fetch(request)` works like a Workers service binding: the request goes
through the bindings proxy and the gateways to a ready instance of the target, never through a
public route; the target sees `host: <component>` and `x-opngw-caller: <application
id>/<environment>`.

```ts
import { service } from "@opngw/sdk"

const answer = await env.payments.fetch("http://payments/charges", {
  method: "POST",
  headers: { "content-type": "application/json" },
  body: JSON.stringify({ amount: 7 }),
}) // or service("payments").fetch(request)
```

Only the path and query of the URL count. Bodies stream (pass `duplex: "half"` with a stream),
redirects come back as they are, and the target's answers are returned unchanged, errors
included. Failures of the binding throw: `BindingNotFoundError`, `WrongKindError`,
`UnavailableError` (no ready instance of the target within 30 s). In isolates `env.payments` is
built by the runtime; locally, point the binding at a server: `{ kind: "service", target:
"http://localhost:8081" }`.

## KV (Workers KV-like)

A `kind: kv` resource is a KV namespace (opngw ADR-0090) with Workers KV's API. Reads are
strongly consistent on opngw; `cacheTtl` (≥ 30 s) lets the runner's proxy serve a value from its
cache for that long, as Workers does.

```ts
await env.config.put("flags", JSON.stringify({ beta: true }), {
  expirationTtl: 3600,
  metadata: { by: "deploy" },
})
const flags = await env.config.get<{ beta: boolean }>("flags", "json") // null when missing
const { value, metadata } = await env.config.getWithMetadata("flags")
const page = await env.config.list({ prefix: "user/", limit: 100 }) // keys, list_complete, cursor
await env.config.delete("flags")
```

Keys have at most 512 bytes, values 2 MiB, metadata 1024 bytes of JSON; an expiration lies at
least 60 s ahead. Locally: `{ kind: "kv", memory: true }`.

## Queues (Cloudflare Queues-like)

A `kind: queue` resource is a queue (opngw ADR-0090). Producers send; the component that lists
the queue under `triggers.queues` gets batches pushed to its `queue(batch, env, ctx)` handler
(in isolates as on Workers, in containers through `handleOpngw`/`withOpngw`/`opngwMiddleware`):

```ts
await env.jobs.send({ order: 7 })
await env.jobs.sendBatch([
  { body: "text", contentType: "text" },
  { body: bytes, delaySeconds: 60 },
])

export default {
  async queue(batch: MessageBatch<{ order: number }>, env: Env) {
    for (const message of batch.messages) {
      if (await ship(message.body.order)) message.ack()
      else message.retry({ delaySeconds: 30 })
    }
  },
}
```

Messages not acknowledged or retried are acknowledged when the handler returns and retried when
it throws; after the consumer's `retries` a message goes to its dead-letter queue. Delivery is at
least once. A worker can pull instead: `await env.jobs.pull({ batchSize: 10 })` and
`await env.jobs.ack(messages.map((m) => m.leaseId))`. Messages have at most 128 KiB, a batch 100
messages and 256 KiB. Locally: `{ kind: "queue", memory: true }` (send and pull).

## Database changes (Database Webhooks-like)

A database resource with `changes.webhooks` (opngw ADR-0128) delivers every change of its
captured tables to a queue (one message each) or a workflow (one instance each), with Supabase's
Database Webhooks fields. `parseDatabaseChange` checks the body (an object, or its JSON as a
string or bytes) and throws `InvalidRequestError` when it is not an event:

```ts
import { parseDatabaseChange, type MessageBatch } from "@opngw/sdk"

export default {
  async queue(batch: MessageBatch, env: Env) {
    for (const message of batch.messages) {
      const change = parseDatabaseChange(message.body)
      // change.type: INSERT | UPDATE | DELETE | TRUNCATE; change.engine: sqlite | postgres
      if (change.table === "orders" && change.type === "INSERT") await notify(change.record)
      message.ack()
    }
  },
}

// a workflow: the event is its params
const change = parseDatabaseChange(event.payload)
```

Fields: `id` (`<resource>:<cursor>`, use it to drop duplicates: delivery is at least once),
`cursor`, `database`, `engine`, `type`, `schema`, `table`, `commit_timestamp`, `primary_key`,
`record` (the row after the change, null for `DELETE`), `old_record` (the primary key before an
`UPDATE` or `DELETE`), `too_large` (an event over 64 KiB without its rows) and `webhook`.

## Vector search (Vectorize-like)

A `kind: vectorize` resource (opngw ADR-0126) is a vector index with Cloudflare Vectorize's API,
stored with pgvector in the application's PostgreSQL resource:

```ts
import { vectorize } from "@opngw/sdk"

const index = vectorize("embeddings") // env.embeddings; in isolates env.<binding>
await index.upsert([{ id: "doc-1", values: embedding, metadata: { genre: "drama" } }])
const { matches } = await index.query(queryEmbedding, {
  topK: 5,
  returnMetadata: "all",
  filter: { genre: { $in: ["drama", "comedy"] } },
})
await index.getByIds(["doc-1"])
await index.deleteByIds(["doc-1"])
const { vectorCount, dimensions } = await index.describe()
```

Mutations are synchronous on opngw (`{ mutationId, count, ids }`). The dev runtime keeps vectors
in memory (`{ kind: "vectorize", dimensions?, metric?, metadataIndexes? }`) with the same scores,
filters and limits.

## Images (Cloudflare's images binding)

A `kind: images` resource (opngw ADR-0131) transforms images with the API of Cloudflare's
`images` binding; opngw's control plane runs the image engine:

```ts
import { images, ImagesError } from "@opngw/sdk"

const IMAGES = images("IMAGES") // env.IMAGES; in isolates env.<binding>
const { format, width, height } = await IMAGES.info(file.stream())
const result = await IMAGES.input(file.stream())
  .transform({ width: 400, fit: "cover" })
  .draw(IMAGES.input(logo.stream()).transform({ width: 64 }), { bottom: 8, right: 8, opacity: 0.8 })
  .output({ format: "image/avif", quality: 70 })
return result.response() // or result.image(), result.contentType()
```

Refusals throw `ImagesError` with Cloudflare's numeric `code` (9401 options, 9412 not an image,
9413 too large, 9432 not supported, …). Not supported: `text()` overlays, `hosted`, the outputs
`rgb`/`rgba` and composites other than `over`. The dev runtime (`{ kind: "images" }`) is low
fidelity, like `wrangler dev`: `info` reads the PNG, JPEG, GIF and WebP headers, and `output`
returns the input unchanged in its own format (a format conversion is refused with 9432).

## Videos and media (Cloudflare's stream and media bindings)

A `kind: stream` resource (opngw ADR-0131 §7) manages the environment's videos with the API of
Cloudflare's `stream` binding, and a `kind: media` resource transforms videos like its `media`
binding; opngw's control plane hosts the videos and runs the transcoder:

```ts
import { media, stream, StreamNotFoundError } from "@opngw/sdk"

const STREAM = stream("STREAM") // env.STREAM; in isolates env.<binding>
const video = await STREAM.upload("https://example.com/talk.mp4", { meta: { name: "Talk" } })
const { uploadURL } = await STREAM.createDirectUpload({ maxDurationSeconds: 600 })
const token = await STREAM.video(video.id).generateToken()
await STREAM.video(video.id).captions.upload("en", vttText)
const recent = await STREAM.videos.list({ limit: 10 })

const MEDIA = media("MEDIA")
const thumbnail = await MEDIA.input(file.stream())
  .transform({ width: 640, fit: "cover" })
  .output({ mode: "frame", time: "5s", format: "jpg" })
  .response()
```

Stream failures throw Cloudflare's classes as `StreamBadRequestError`, `StreamNotFoundError`,
`StreamForbiddenError`, … (all `StreamError` with Cloudflare's `name`, numeric `code` and the HTTP
`statusCode`); media refusals throw `MediaError` with Cloudflare's numeric `code` (9401 options,
9402 an input over 100 MB, 9523 a failed job). Generated captions and watermarks from a URL are
not available. The dev runtime accepts both kinds and answers `501 unsupported_in_dev` (low
fidelity); use a deployed environment.

## Headless browsers (Browser Rendering-like)

A `kind: browser` resource (opngw ADR-0130) runs headless Chromium on the environment's runners,
like Cloudflare Browser Rendering:

```ts
import { browser } from "@opngw/sdk"
import puppeteer from "puppeteer-core"

const b = browser("browser")
const sessionId = await b.acquire(60_000) // keep-alive without a client, 10 s to 20 min
const page = await puppeteer.connect({ browserWSEndpoint: b.webSocketUrl(sessionId) })
await b.sessions() // also history(), limits(), getSession(id), closeSession(id)
const { liveViewUrl } = await b.liveViewUrl(sessionId, { mode: "view" }) // watch it in the console

const html = await b.content({ url: "https://example.com" }) // Cloudflare's quick action bodies
const png = await b.screenshot({
  url: "https://example.com",
  screenshotOptions: { fullPage: true },
})
const links = await b.links({ url: "https://example.com" }) // markdown, scrape, snapshot, json, pdf, …
```

In isolates `env.<binding>` is Cloudflare's binding shape, so `@cloudflare/puppeteer` and
`@cloudflare/playwright` work unchanged (`puppeteer.launch(env.BROWSER)`); `getLiveView(sessionId,
{ targetId, mode, liveViewUrlExpiresInMs })` answers a signed Live View URL (treat it as a
credential); `script`, `devtools`, `recording`, `guardrails` and `outboundByHost` throw
`unsupported_in_opngw`. A failed
quick action throws with Cloudflare's code (`"2001"`, …) and the HTTP status. The dev runtime
accepts `{ kind: "browser" }` and answers its calls with `501 unsupported_in_dev`.

## Local development and tests

The same binding names can point at local resources, through `createEnv({ bindings })` or through
`OPNGW_BINDINGS` in `.env`:

```ts
import { createEnv } from "@opngw/sdk"

export const env = createEnv({
  bindings: {
    cache: { kind: "sqlite", file: "./dev.db" }, // node:sqlite, same one-transaction-per-call semantics
    files: { kind: "bucket", memory: true },
    db: { kind: "postgres", connectionString: "postgres://app:app@localhost:5432/app" },
  },
})
```

```sh
OPNGW_BINDINGS='{"cache":{"kind":"sqlite","file":"./dev.db"},"files":{"kind":"bucket","memory":true}}'
```

You can also reach a database node's query API directly with
`{ kind: "sqlite", queryUrl, token }`, or override the RPC endpoint per binding with
`{ kind: "sqlite", url }`.

`@opngw/sdk/testing` (Node only) starts a mock of the bindings proxy, backed by in-memory SQLite
and buckets:

```ts
import { startMockBindingsServer } from "@opngw/sdk/testing"

const server = await startMockBindingsServer({
  cache: { kind: "sqlite" },
  files: { kind: "bucket" },
})
const env = createEnv({
  vars: { OPNGW_BINDINGS_URL: server.url, OPNGW_BINDINGS: server.bindingsJson },
})
```

## Cron triggers

A component with `triggers.cron` in `opngw.yaml` gets `POST /.opngw/v1/scheduled` from its
runner at each fire, with `authorization: Bearer $OPNGW_INVOCATION_TOKEN` (opngw ADR-0087). In
an isolate, the module's `scheduled(controller, env, ctx)` is called as on Workers. In a
container, let the SDK answer the path; it checks the token in constant time (`401` otherwise)
and answers once the handler and everything passed to `ctx.waitUntil` are done:

```ts
import { handleOpngw, withOpngw, opngwMiddleware, type ScheduledController } from "@opngw/sdk"

async function scheduled(controller: ScheduledController) {
  await env.cache
    .prepare("delete from sessions where expires < ?")
    .bind(controller.scheduledTime)
    .run()
}

// Fetch-style servers (Bun, Deno, Hono): null means "not an invocation".
Bun.serve({ fetch: async (req) => (await handleOpngw(req, { scheduled })) ?? app.fetch(req) })

// A Workers-style module ({ fetch, scheduled }) unchanged:
Bun.serve({ fetch: withOpngw(worker) })

// node:http and Express:
app.use(opngwMiddleware({ scheduled }))
```

A failed fire (the handler throws: `500`) is not retried; the next fire is the next attempt.

## Sending mail (Cloudflare's send_email)

A `kind: email` resource is Cloudflare's `send_email` binding (opngw ADR-0117 §4): its policy
(`allowed_sender_addresses`, `destination_address` or `allowed_destination_addresses`) is the
manifest's, and the binding holds no key. `send` takes Cloudflare's message builder, or a raw
MIME message: Cloudflare's `EmailMessage` from `cloudflare:email` (Workers code runs unchanged),
this SDK's `EmailMessage` or any `{ from, to, raw }`. It answers `{ messageId }`.

```ts
import { email, EmailSendError } from "@opngw/sdk"

const mail = email("mail", env)
try {
  const { messageId } = await mail.send({
    from: { email: "noreply@example.com", name: "Shop" },
    to: "a@example.org",
    subject: "Your receipt",
    text: "Thanks!",
    attachments: [
      { content: pdf, filename: "receipt.pdf", type: "application/pdf", disposition: "attachment" },
    ],
  })
  const { status, events } = await mail.status(messageId) // opngw's: queued, sent, failed, …
} catch (e) {
  if (e instanceof EmailSendError && e.code === "E_RECIPIENT_SUPPRESSED") {
    // Cloudflare's E_* codes: E_VALIDATION_ERROR, E_TOO_MANY_RECIPIENTS, E_SENDER_NOT_VERIFIED,
    // E_RATE_LIMIT_EXCEEDED (retryAfter), E_HEADER_NOT_ALLOWED, …
  }
}
await mail.send(new EmailMessage("noreply@example.com", "a@example.org", mime)) // send_raw
```

Addresses are a string or `{ email, name }` (both required); `to`, `cc` and `bcc` take one or
an array (together 1–50); attachments (at most 32) take a base64 string or bytes
(`ArrayBuffer`, `ArrayBufferView`) with `type` and `disposition` (`inline` needs `contentId`);
headers follow Cloudflare's rules. A refusal throws `EmailSendError` (an `Error`) whose `code` is
Cloudflare's `E_*` code; an argument that does not match the interface throws a `TypeError`
without a code before any request. opngw's extras: `idempotencyKey` (in the message or as
`send(message, { idempotencyKey })`), `unsubscribe` and `status(messageId)`. ADR-0108's shape
(`contentType` attachments with text content, `sendRaw`'s old result) is deprecated and goes in
0.3.0. In the dev runtime a `{ kind: "email" }` binding applies the same checks (50 recipients,
32 attachments, 25 MiB, header rules) and policy with the same codes and writes each message to
`<dir>/email/<name>/<id>.eml` instead of sending it.

## Receiving mail (Email Workers-like)

A component with `triggers.email: true` can be the target of an email routing rule with
`action: worker` (opngw ADR-0111). Each received message arrives as `POST /.opngw/v1/email`;
in an isolate the module's `email(message, env, ctx)` is called as on Cloudflare Email Workers,
in a container `handleOpngw`/`withOpngw`/`opngwMiddleware` call `email` the same way:

```ts
import { EmailMessage, type ForwardableEmailMessage } from "@opngw/sdk"

export default {
  async email(message: ForwardableEmailMessage, env: Env) {
    if (message.parsed.auth.dmarc === "fail") return message.setReject("DMARC failed")
    await env.tickets
      .prepare("insert into tickets (sender, subject) values (?, ?)")
      .bind(message.from, message.parsed.subject ?? "")
      .run()
    await message.forward("support@example.net", { "X-Ticket": "42" })
    await message.reply({ subject: `Re: ${message.parsed.subject}`, text: "Thanks, got it." })
  },
}

// A whole MIME reply instead: From must be the original recipient.
await message.reply(new EmailMessage(message.to, message.from, mime))
```

`message` has `from` (the envelope sender, `""` for a bounce), `to` (the one recipient of this
call), `headers` (a `Headers`), `raw` (a `ReadableStream` of the whole message), `rawSize` and
opngw's `parsed` fields: `subject`, `messageId`, `text`, `html`, `attachments` (`filename`,
`contentType`, `size`), `truncated` (text and HTML left out to fit the 1 MiB call), `auth`
(`spf`, `dkim`, `dmarc`, `dmarcPolicy`), `domain`, `receivedAt` and `id`.

- `setReject(reason)` answers the sender `550 5.7.1 <reason>`; forwards and the reply are dropped.
- `forward(rcptTo, headers?)` goes to a **verified destination** of the tenant only, with `X-`
  headers (not `X-Opngw-`).
- `reply(message)` (at most once) goes to the envelope sender through opngw's send queue,
  DKIM-signed, with `In-Reply-To`/`References` set; never to a bounce, an automatic message or a
  sender whose domain failed DMARC.

Unlike Workers, `forward()` and `reply()` resolve once recorded: opngw carries them out after the
handler returns. A throw (or a timeout after 60 s) is a temporary failure: the sender delivers
again, so a handler may see a message more than once. Messages up to about 768 KiB reach the
handler; larger ones are refused with `552`.

## Workflows

A `kind: workflow` component is a durable workflow like Cloudflare Workflows (opngw ADR-0087).
The control plane keeps every step's output, retry, sleep and event, and calls the component
(`POST /.opngw/v1/workflow`) only when there is work; each call runs `run` from the start and
returns recorded outputs without running the step again. Keep side effects and anything
non-deterministic inside `step.do`.

```ts
import {
  WorkflowEntrypoint,
  NonRetryableError,
  type WorkflowEvent,
  type WorkflowStep,
} from "@opngw/sdk"

export class Checkout extends WorkflowEntrypoint<Env, { order: number }> {
  async run(event: WorkflowEvent<{ order: number }>, step: WorkflowStep) {
    const reservation = await step.do("reserve", () => reserve(event.payload.order))
    await step.sleep("cool-off", "10 minutes")
    const approval = await step.waitForEvent<{ by: string }>("approval", {
      type: "approved",
      timeout: "1 day",
    })
    return step.do(
      "pay",
      { retries: { limit: 5, delay: "30 seconds", backoff: "exponential" } },
      async () => {
        if (!reservation.valid) throw new NonRetryableError("reservation expired")
        return pay(reservation, approval.payload.by)
      },
    )
  }
}
```

- In an isolate, `export default Checkout` (or `export default { fetch, workflow: workflowHandler(Checkout) }`)
  is all it takes. In a container: `handleOpngw(request, { workflows: Checkout })`,
  `withOpngw({ fetch, workflow: workflowHandler(Checkout) })` or `opngwMiddleware({ workflows: Checkout })`.
- A step that throws is retried by the engine (its own `retries`, else the component's
  `workflow.retries`, 10 s growing exponentially; at least 1 s between attempts and at most 100
  retries, whatever the step asks for); after the limit the step throws `WorkflowStepError` in
  `run`, which may catch it. `NonRetryableError` skips the retries. An error out of `run` fails
  the instance. `timeout` bounds one attempt. The engine calls one instance at most 10,000 times
  (opngw ADR-0087 addendum); `WorkflowTestEngine` keeps the same limits.
- `step.waitForEvent` returns `{ type, payload }`; after its timeout it throws
  `WorkflowStepError("timeout")`. Events come from `POST …/instances/{id}/events`.
- Step outputs are JSON (a `Date` comes back as a string, also on the first run); at most
  1 MiB each. Steps run in parallel with `Promise.all` keep their outputs.

### Starting instances from code

A `kind: workflow` resource binds a workflow of the same application and environment (opngw
ADR-0091) with the API of a Cloudflare Workflows binding, in containers and isolates:

```ts
const instance = await env.checkout.create({ id: `order-${order}`, params: { order } })
await instance.sendEvent({ type: "approved", payload: { by: "ada" } })
const { status, output, error } = await instance.status() // "queued", "running", "complete", …
await instance.pause() // resume(), terminate(), restart()
const same = await env.checkout.get(`order-${order}`) // InstanceNotFoundError when missing
const started = await env.checkout.createBatch([{ params: { order: 8 } }, { params: { order: 9 } }])
```

Ids have 1–100 characters of `[A-Za-z0-9_-]` and do not start with `-` (default: a UUID); params,
payloads and outputs at most 1 MiB of JSON. `create` throws `InstanceExistsError` for a taken
id, `createBatch` (at most 100) returns the existing instance instead. `pause`, `resume` and
`sendEvent` after the end throw `InstanceFinishedError`, `restart` while the engine calls the
instance `InstanceBusyError`; `WorkflowNotFoundError` means no live deployment has the workflow.

`@opngw/sdk/testing` has a local engine with a virtual clock for tests:

```ts
import { WorkflowTestEngine } from "@opngw/sdk/testing"

const engine = new WorkflowTestEngine({ workflow: new Checkout(ctx, env) })
const instance = engine.create({ order: 7 })
await instance.run() // runs until it waits for "approved"; sleeps pass at once
instance.sendEvent("approved", { by: "ada" })
await instance.run()
expect(instance.status).toBe("complete")
```

## Durable Objects

A `kind: durable_object` resource is a namespace of a class of a component (opngw ADR-0091,
ADR-0121). For a `kind: isolate` component: workerd runs the objects, with SQLite storage per object, alarms, JS
RPC and hibernatable WebSockets, and every isolate of the environment gets workerd's own
namespace binding as `env.<name>`:

```yaml
resources:
  rooms: { kind: durable_object, class_name: ChatRoom, component: chat }
components:
  chat:
    kind: isolate
    isolate: { main: index.js, compatibility_date: 2026-11-01 }
```

```ts
import { createEnv, type DurableObjectNamespace, type DurableObjectState } from "@opngw/sdk"
import { DurableObject } from "@opngw/sdk/workers"

declare module "@opngw/sdk" {
  interface Bindings {
    rooms: DurableObjectNamespace<ChatRoom>
  }
}

const DAY = 86_400_000

export class ChatRoom extends DurableObject {
  constructor(ctx: DurableObjectState, env: unknown) {
    super(ctx, env)
    ctx.storage.sql.exec("CREATE TABLE IF NOT EXISTS messages (at INTEGER, text TEXT)")
  }

  // A JS RPC method: `await stub.post("hi")` in the Worker.
  async post(text: string): Promise<number> {
    this.ctx.storage.sql.exec("INSERT INTO messages VALUES (?, ?)", Date.now(), text)
    for (const ws of this.ctx.getWebSockets()) ws.send(text)
    if ((await this.ctx.storage.getAlarm()) === null) {
      await this.ctx.storage.setAlarm(Date.now() + DAY)
    }
    return this.ctx.storage.sql.exec<{ n: number }>("SELECT count(*) AS n FROM messages").one().n
  }

  // Hibernatable WebSockets: the object may leave memory while clients stay connected.
  override async fetch(_request: Request): Promise<Response> {
    const pair = new WebSocketPair()
    this.ctx.acceptWebSocket(pair[1])
    return new Response(null, { status: 101, webSocket: pair[0] })
  }

  override async webSocketMessage(_ws: WebSocket, message: string | ArrayBuffer) {
    await this.post(String(message))
  }

  // Runs when the alarm is due, also while the environment sleeps.
  override async alarm() {
    this.ctx.storage.sql.exec("DELETE FROM messages WHERE at < ?", Date.now() - DAY)
  }
}

export default {
  async fetch(request: Request, workerEnv: Record<string, unknown>) {
    const env = createEnv({ vars: workerEnv })
    const room = env.rooms.getByName(new URL(request.url).searchParams.get("room") ?? "lobby")
    if (request.headers.get("upgrade") === "websocket") return room.fetch(request)
    return Response.json({ messages: await room.post(await request.text()) })
  },
}
```

- `@opngw/sdk/workers` re-exports `DurableObject`, `WorkerEntrypoint` and `RpcTarget` from
  workerd's `cloudflare:workers`, typed with this SDK's types. It loads only inside workerd or a
  bundle that keeps `cloudflare:workers` external (esbuild `--external:cloudflare:workers`;
  wrangler does that by itself); the main entry `@opngw/sdk` never imports it and keeps working
  in Node. Cloudflare's `WorkflowEntrypoint` is not re-exported: opngw's workflow engine calls the
  SDK's own `WorkflowEntrypoint`.
- `createEnv({ vars: env })` and `durableObject<ChatRoom>("rooms", env)` hand out workerd's
  namespace unchanged. `DurableObjectNamespace<T>` gives stubs `T`'s public methods as RPC
  methods returning promises; the types (`DurableObjectStub`, `DurableObjectState`,
  `DurableObjectStorage`, `SqlStorage`, …) are structural and small, and
  `@cloudflare/workers-types` (with `cloudflare:workers` directly) works just as well. The
  example takes `WebSocketPair` and `webSocket` in `ResponseInit` from `@cloudflare/workers-types`.
- Location hints and jurisdictions are accepted and ignored: an environment's objects live on one
  runner.
- **Everywhere else** (containers, and isolates calling a class of a container component)
  `env.rooms` is a `DurableObjectClient` (ADR-0121): `idFromName` computes workerd's ids from the
  namespace's `unique_key`, and stubs call `fetch` and RPC methods through the bindings proxy.
  RPC arguments and results are JSON with tagged values (`bigint`, bytes, `Date`, `undefined`,
  `Map`, `Set`, `Error`; functions, stubs and streams throw `UnsupportedError`); a method that
  threw rejects with an `Error` carrying the remote `name` and `message`.

### Classes in containers (`@opngw/sdk/objects`, Node ≥ 22.13)

A namespace whose `component` is a container (`kind: api`, `application`, `worker`) runs in a
class host: the component's program, run once more with `OPNGW_OBJECT_HOST=1`. Classes extend
`DurableObject` of `@opngw/sdk/objects` and are registered where invocations are answered:

```ts
import { opngwMiddleware } from "@opngw/sdk"
import { DurableObject, forwardWebSocket } from "@opngw/sdk/objects"

export class Counter extends DurableObject {
  async increment(by: number): Promise<number> {
    const n = ((await this.ctx.storage.get<number>("count")) ?? 0) + by // settled at once
    await this.ctx.storage.put("count", n)
    return n
  }
  override async fetch(request: Request): Promise<Response> {
    if (request.headers.get("upgrade") === "websocket") {
      this.ctx.acceptWebSocket(request, ["room"]) // hibernation; the socket lives in the proxy
      return new Response(null) // ignored: the event answers 101
    }
    return Response.json(this.ctx.storage.sql.exec("SELECT 1 AS one").one())
  }
}

app.use(opngwMiddleware({ objects: { Counter } })) // or handleOpngw(request, { objects: { Counter } })
server.on("upgrade", (req, socket, head) =>
  forwardWebSocket(env.counters.getByName("lobby"), req, socket, head),
)
```

Storage is workerd's shape on `node:sqlite`, one file per object in workerd's layout: the
key-value calls return promises that are already settled, `sql.exec` and `transactionSync` are
synchronous, `transaction(async fn)` spans awaits. The WebSocket handle's `send`, `close` and
`serializeAttachment` and `ctx.getWebSockets()` call the proxy and return promises.

## Frameworks

**Next.js route handler** (`app/api/carts/[id]/route.ts`). Keep one `env` per process; route
handlers read from it:

```ts
import { sqlite } from "@opngw/sdk"

export async function GET(_req: Request, { params }: { params: Promise<{ id: string }> }) {
  const { id } = await params
  const cart = await sqlite("cache").prepare("select * from carts where id = ?").bind(id).first()
  return cart ? Response.json(cart) : new Response(null, { status: 404 })
}
```

Mark the route `export const runtime = "nodejs"` when it uses a local `file` binding.

**Hono:**

```ts
import { Hono } from "hono"
import { bucket, sqlite } from "@opngw/sdk"

const app = new Hono()
app.get("/carts/:id", async (c) => {
  const cart = await sqlite("cache")
    .prepare("select * from carts where id = ?")
    .bind(c.req.param("id"))
    .first()
  return cart ? c.json(cart) : c.notFound()
})
app.put("/files/:key", async (c) => {
  const stored = await bucket("files").put(c.req.param("key"), c.req.raw.body, {
    httpMetadata: { contentType: c.req.header("content-type") ?? "application/octet-stream" },
  })
  return c.json(stored)
})
export default app
```

**Isolates on opngw (`kind: isolate`, workerd):** the runner puts the bindings into the
isolate's `env` itself, as the objects this SDK builds, so Workers-style code needs no import:

```ts
export default {
  async fetch(request: Request, env: { cache: SqliteBinding; files: BucketBinding }) {
    const { results } = await env.cache.prepare("SELECT * FROM posts LIMIT 10").all()
    return Response.json(results)
  },
}
```

Code that uses the SDK's helpers works too: `createEnv({ vars: env })` hands out the bindings
the runtime built (`sqlite("cache", e)`). PostgreSQL bindings are not available in isolates yet
and throw `unsupported_in_isolates`. The runner loads `@opngw/sdk/workerd-bindings` (a
self-contained build of `src/workerd.ts`) as workerd's internal module `opngw:bindings`.

**workerd elsewhere:** variables arrive with each request, so build the env from them:
`const e = createEnv({ vars: workerEnv })`.

## Components

The runner gives each container `OPNGW_COMPONENTS` (opngw ADR-0162 §1): the environment's other
components by name, with host, port, protocol (`http`, `http2`, `grpc` or `tcp`) and, except for
`tcp`, a base URL. A missing or empty variable means no components; a newer version of the
format or malformed JSON is a configuration error. The names resolve only inside the
environment's private network, from one component to another, never from browsers.

```ts
import { component, components } from "@opngw/sdk"

const api = component("api") // ConfigurationError if unknown
await fetch(`${api.url}/health`) // http://api:8080/health
const target = component("rpc").address // "rpc:9090", for a gRPC client
Object.keys(components()) // every name
```

## Caller identity

Every container component has an identity (opngw ADR-0162): `tls.crt`, `tls.key` and `ca.pem`
in `OPNGW_IDENTITY_DIR` (default `/etc/opngw-identity`). A component signs a caller token for
one target with its own key (ES256, valid 300 seconds) and sends it as
`Authorization: Opngw-Identity <token>` or in the gRPC metadata `opngw-identity`. The target
checks the chain to the installation root, the signature, `aud`, the lifetime (±60 s), replays
of the `jti` and `OPNGW_CALLERS` (without it every token is refused); a refused token throws a
`RejectedError` with the code `unauthorized`. Node.js only (files and `node:crypto`).

```ts
import {
  callerAuthorization,
  callerToken,
  component,
  parseCallerAuthorization,
  verifyCaller,
} from "@opngw/sdk"

await fetch(`${component("pay").url}/charge`, {
  headers: { authorization: callerAuthorization(callerToken("pay")) },
})

// in pay:
const caller = verifyCaller(parseCallerAuthorization(req.headers.authorization) ?? "")
caller.component // "api"
```

`new CallerIdentity({ dir, now, env })` takes another directory, clock or environment.

### mTLS

A component with `components.<c>.mtls` gets `OPNGW_MTLS=optional|required` (opngw ADR-0162 §3);
its siblings see `tls: true` and an `https://` URL in `component(name)`. The server presents its
identity and accepts a client certificate only with a chain to `ca.pem` through the workload CA
(a component) or through the tenant mTLS CA with `spiffe://opngw/gateway|edge/<node>` (the
tenant's gateways), and only with `clientAuth` in its extended key usage; the client accepts only
the named component with `serverAuth` in its extended key usage (component certificates carry
both, gateway certificates only `clientAuth`, certificates of the internal ACME server only
`serverAuth`). Node.js has no verification hook in the handshake: `secureMtlsServer` disconnects
a refused client right after the handshake, before any request is read.

New handshakes use renewed files; established connections stay. The server of
`secureMtlsServer` serves the renewed certificate, and `mtlsAgent` builds every new connection
from the files as they are then (pooled keep-alive connections keep their certificate, TLS
sessions are not cached), so a long-lived agent follows a renewal.

```ts
import * as https from "node:https"
import { component, mtlsAgent, mtlsServerOptions, peerCaller, secureMtlsServer } from "@opngw/sdk"

const server = secureMtlsServer(
  https.createServer(mtlsServerOptions(), (req, res) => {
    const caller = peerCaller(req.socket as import("node:tls").TLSSocket) // undefined without a certificate
    res.end(caller?.isGateway ? "gateway" : caller?.component)
  }),
)

// in api:
https.get(`${component("pay").url}/charge`, { agent: mtlsAgent("pay") }, onResponse)
```

`mtlsClientOptions("pay")` are the options for `tls.connect` and `http2.connect`; gRPC
(`@grpc/grpc-js`) takes them as `credentials.createSsl(ca, key, cert, { checkServerIdentity })`,
undici's `fetch` as `new Agent({ connect: mtlsClientOptions("pay") })` (made again after a
renewal).

Isolates (workerd) have no identity files: the runner gives each worker its identity as the text
bindings `OPNGW_IDENTITY_CERT`, `OPNGW_IDENTITY_KEY` and `OPNGW_IDENTITY_CA`, and
`isolateCallerToken(env, audience)` signs the same token with WebCrypto:

```ts
import { callerAuthorization, isolateCallerToken } from "@opngw/sdk"

export default {
  async fetch(request: Request, env: Env) {
    const token = await isolateCallerToken(env, "pay")
    return env.PAY.fetch("http://pay/charge", {
      headers: { authorization: callerAuthorization(token) },
    })
  },
}
```

Verifying caller tokens needs Node.js (`node:crypto`).

## Errors

Every error is an `OpngwError` with `code` and `status`. The subclasses are
`BindingNotFoundError`, `WrongKindError`, `InvalidRequestError`, `ObjectNotFoundError` (a
`NotFoundError`), `UnknownCallError`, `MethodNotAllowedError` (with `allow`),
`PreconditionFailedError`, `NotModifiedError`, `RangeNotSatisfiableError` (with `size`),
`TooLargeError`, `FullError`, `InstanceNotFoundError` and `WorkflowNotFoundError` (both
`NotFoundError`s), `InstanceExistsError`, `InstanceFinishedError`, `InstanceBusyError`,
`MessageNotFoundError` (a `NotFoundError`), `EmailSendError` (Cloudflare's `E_*` codes,
`retryAfter`), `RejectedError`, `RateLimitedError` (with `retryAfter`), `UnavailableError`, `TimeoutError`, `SqliteError` and `ConfigurationError`. See
[docs/contract.md](../../docs/contract.md).
