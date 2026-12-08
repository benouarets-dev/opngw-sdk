# Bindings RPC, version 1, as the SDKs use it

The authoritative contract is ADR-0083 ("SDK endpoint (bindings RPC, version 1)", section
Decision) in the opngw repository. This page records how the SDKs read it and where they still
differ. The whole contract lives in one place per SDK: `js/sdk/src/transport.ts` for TypeScript;
`transport.go` (HTTP and errors) with `sqlite.go`, `bucket.go`, `postgres.go`, `service.go`,
`kv.go`, `queue.go`, `workflow_binding.go`, `email_binding.go`, `vectorize.go` and `images.go` for Go; `python/src/opngw/_http.py` (HTTP and
errors) with one module per binding (`sqlite.py`, `bucket.py`, …) for Python;
`rust/src/rpc.rs` (HTTP and errors) with one module per binding for Rust. KV and queues
are ADR-0090's additions within v1, workflow bindings ADR-0091's, email bindings ADR-0108's
(§8), vector indexes ADR-0126's (§5), images ADR-0131's (§2), stream and media ADR-0131's
(§7); Durable Objects (ADR-0091)
are not part of it.

## Discovery

- Components receive `OPNGW_BINDINGS_URL` (`http://opngw-bindings`) and
  `OPNGW_BINDINGS` (`{"<name>": {"kind": "sqlite" | "bucket" | "postgres" | "service" | "kv" |
  "queue" | "workflow" | "email" | "vectorize" | "images" |
  "browser" | "stream" | "media" | "realtime" | "analytics_engine"}}`; a workflow entry also
  names its component:
  `{"kind": "workflow", "workflow": "<component>"}`; a vector index carries its settings:
  `{"kind": "vectorize", "dimensions": <int> | null, "metric": "cosine" | "euclidean" |
  "dot-product"}`; a Durable Object namespace is `{"kind": "durable_object", "class_name",
  "component"}`, see below). PostgreSQL entries
  (bindings and the environment's own instances) also carry the application role's `host`,
  `port`, `database` and `user`; the password is in `OPNGW_BINDING_<NAME>_PASSWORD` (the name in
  upper case, `-` as `_`).
- `GET /v1/bindings` → `{"version": 1, "bindings": {"<name>": {…}}}` for the bindings the proxy
  serves (an own PostgreSQL instance is only in `OPNGW_BINDINGS`). `loadEnv()` (TypeScript) uses
  it when `OPNGW_BINDINGS` is missing; `Env.Discover` (Go) adds what is not configured yet.
- The SDKs send no credentials; the proxy knows the caller by its network. HTTP/1.1 (the proxy
  also speaks HTTP/2 with prior knowledge). The Go client ignores `HTTP_PROXY` for these calls.

## SQLite

`POST /v1/sqlite/{name}/query` with `{"sql", "params"}` for one statement or
`{"batch": [{"sql", "params"}, …]}` (one transaction) → `{"results": [{"columns", "rows",
"meta": {"changes", "last_row_id", "duration_ms"}}]}`.

- Parameters: `null`, numbers (integers exact up to 64 bits), strings, `{"blob": "<base64>"}`.
  Both SDKs send booleans as `0`/`1` (v1 also takes JSON booleans) and 64-bit integers as exact
  JSON numbers. Go sends floats with a fraction (`3.0`), so SQLite stores a REAL.
- Results: integers outside ±(2^53 − 1), in rows and `last_row_id`, are **decimal strings**. Go
  keeps them as strings in `Row.Values` and reads them exactly in `Row.Scan` into integers;
  TypeScript returns the strings. The local `node:sqlite` executor, the mock proxy
  (`@opngw/sdk/testing`) and every dev runtime answer the same way.
- `last_row_id`, exact in every SDK: TypeScript `number | string` (a number within ±(2^53 − 1),
  the decimal string beyond: the wire's form, JSON-safe, the same as row values; Strata's
  `RowId` and `lastInsertId` use it too, so `SqliteBinding` fits Strata's `SqliteBindingLike`
  without a cast), Go `int64`, Python `int`, Rust `i64`.
- `exec()` / `Exec` split SQL text at top-level semicolons and send one batch.
- **Sessions and read replicas** (opngw ADR-0125): a query of a session sends the header
  `x-opngw-session` with `first-primary`, `first-unconstrained` or a bookmark
  (`<16 lowercase hex>-<16 lowercase hex>`; opaque, but a larger string is a later state); any
  other value answers `400 invalid`. Queries outside a session send no header and reach the
  primary (D1 without sessions). The answer carries a top-level `"bookmark"` (the state the batch
  saw; after a write its commit) and every result's `meta` carries `"served_by_primary"`
  (`false`: a read replica answered). Both are additions within v1: servers before read
  replicas send neither, so the SDKs treat them as optional (no bookmark: the session keeps its
  own; no `served_by_primary`: `undefined` / `nil` / `None`). A session sends the constraint
  (or the bookmark it started from) until it has seen a bookmark, then always the largest
  bookmark it has seen, so its position only moves forward. API: TypeScript
  `withSession(constraintOrBookmark?)` with `prepare`, `batch`, `getBookmark()` (D1's
  `D1DatabaseSession`, also on the isolates' bindings), Go `WithSession` / `Session.Bookmark`,
  Python `with_session` / `Session.bookmark` (and `aio`), Rust `with_session` /
  `Session::bookmark`. The dev runtimes (and the local `node:sqlite` executor and mock proxy)
  check the header the same way, always answer as the primary (`served_by_primary: true`) and
  return bookmarks `0000000000000000-<commits>` of a local counter of committed batches.

## Buckets

- `GET|HEAD|PUT|DELETE /v1/buckets/{name}/objects/{key}`: the key is percent-encoded per segment
  and `/` stays a separator (the proxy decodes the whole rest); 1–1024 bytes of UTF-8. Both SDKs
  encode every byte but RFC 3986's unreserved characters. TypeScript sends a key with a `.` or
  `..` segment with every `/` as `%2F` (WHATWG URL parsers, as in `fetch`, would remove such
  segments) and refuses the keys `.` and `..`; Go sends them as they are.
- `GET` streams the body with `content-type`, `content-length`, `etag` (quoted), `last-modified`,
  `cache-control`, `content-encoding`, `content-disposition`, `content-language`. `Range` → `206`
  with `content-range`; an unsatisfiable range → `416 range_not_satisfiable` with
  `content-range: bytes */<size>`. `HEAD`: the same headers, no body.
- Conditions (ADR-0083's addendum) on `GET`, `HEAD` and `PUT`: `if-match`, `if-none-match`
  (entity tags in quotes, lists or `*`), `if-unmodified-since`, `if-modified-since`
  (IMF-fixdate, to the second; anything else is `400 invalid`), in RFC 9110's order (a date
  yields to the entity tag condition of its side). Reads: `if-match` / `if-unmodified-since` →
  `412 precondition_failed`, `if-none-match` / `if-modified-since` → `304` (with `etag` and
  `last-modified` only). Uploads: any condition that does not hold → `412`, nothing stored; the
  proxy evaluates them against the current object (a date condition needs one) and pins it, so
  an object that changes during the upload fails too.
- SDK shape: R2's `onlyIf` with `etagMatches`, `etagDoesNotMatch`, `uploadedBefore`
  (`if-unmodified-since`) and `uploadedAfter` (`if-modified-since`). TypeScript follows R2: `get`
  returns the object's metadata without a body (from a `HEAD` after the 412 or 304), `null` when
  the object is gone; `put` returns `null`. Go: `GetOptions` / `PutOptions` with `IfMatch`,
  `IfNoneMatch`, `UploadedBefore`, `UploadedAfter`; `Get` fails with `ErrPreconditionFailed` /
  `ErrNotModified`, `Put` with `ErrPreconditionFailed`.
- `PUT` (≤ 5 GiB) with `content-type` and the other headers above → `{"key", "size", "etag"}`;
  with `content-length` in one request, without it (chunked) the proxy stores a long body in
  parts of 8 MiB.
- `DELETE` → `204`, also for a missing object.
- Versions (opngw ADR-0107, a bucket with versioning): `GET|HEAD|DELETE …/objects/{key}?version_id=`
  read or remove that version (removing one for good; the newest remaining one becomes current);
  answers carry `x-opngw-version-id` once the bucket has had versioning, a plain `DELETE` of a
  versioned bucket adds a delete marker (`x-opngw-delete-marker: true` and its id), and a delete
  marker read by its id is `404 object_not_found` with `x-opngw-delete-marker: true`; `PUT`
  answers `"version_id"` (`null` without versioning). `GET /v1/buckets/{name}/versions?prefix=&
  cursor=&limit=` (limit 1–1000 counts keys; a page ends at a key) → `{"versions": [{"key",
  "version_id", "latest", "delete_marker", "size", "etag" | null, "uploaded"}], "truncated",
  "cursor"}`, keys ascending and newest first within a key; an unversioned bucket lists
  `"null"`. SDKs: TypeScript `get/head(key, { versionId })`, `object.version`,
  `deleteVersion`, `listVersions`; Go `GetOptions.VersionID`, `HeadVersion`, `DeleteVersion`,
  `ListVersions`, `Object.VersionID`; Python `get/head(key, version_id=)`, `delete_version`,
  `list_versions`, `Object.version_id`; Rust `GetOptions::version_id`, `head_version`,
  `delete_version`, `list_versions`, `Object::version_id`.
- Custom metadata: `x-opngw-meta-<name>` request headers on `PUT`, returned on `GET` and `HEAD`.
  Names come back in lower case. The storage node takes ASCII values (`400 invalid` otherwise)
  and at most 2 KiB of names and values together (`413 too_large`). TypeScript checks both
  before sending (names as HTTP tokens, printable ASCII values without surrounding spaces, which
  `fetch` would trim); Go checks the names.
- `GET /v1/buckets/{name}/objects?prefix=&delimiter=&cursor=&limit=` (limit 1–1000, default 1000)
  → `{"objects": [{"key", "size", "etag", "uploaded"}], "prefixes", "truncated", "cursor"}`;
  `uploaded` is ISO 8601 in UTC with milliseconds, `cursor` is `null` unless `truncated`. Entity
  tags in JSON carry no quotes.

## PostgreSQL

`GET /v1/postgres/{name}?role=app|owner` → `{"connection_string", "host", "port", "database",
"user", "password"}` (standalone databases only). The SDKs cache the answer per role. Both
build the application role's connection string from `OPNGW_BINDINGS` and the password variable
without a call when both are there (always so for an own instance, which the proxy does not
serve), and keep the proxy's string only when it parses back to the same host, database, user
and password (otherwise they build an escaped one).

## Service bindings

`ANY /v1/service/{name}/{path}?{query}` (ADR-0087): the proxy passes the request on as `ANY
/{path}?{query}` with its method, headers and body (streamed both ways), sets `host:
<component>` and `x-opngw-caller: <application id>/<environment>` (replacing the caller's),
drops hop-by-hop headers, and returns the target's answer unchanged. `GET /v1/bindings` lists
the binding as `{"kind": "service"}`. The proxy's own failures carry `x-opngw-error`:
`404 binding_not_found`, `409 wrong_kind`, `503 unavailable` (the gateway closed the connection:
no ready instance of the target within 30 s). Both SDKs throw (TypeScript) or return (Go) an
error only for those codes in that header (also `unknown_call`, `invalid`, `timeout`); every
other answer is the target's. TypeScript: `ServiceBinding.fetch(input, init)` (`redirect:
"manual"`); Go: `Service.Do(*http.Request)`, `http.RoundTripper`, `Client()` (redirects not
followed by `Do`). In isolates the runtime builds `env.<name>` from the bindings module's
`service` entrypoint over the environment's socket.

## KV namespaces

ADR-0090, like Workers KV. `{key}` is percent-encoded (both SDKs encode `/` as `%2F` too; the
proxy decodes the whole rest of the path); 1–512 bytes of UTF-8, no NUL.

- `GET /v1/kv/{name}/values/{key}?cache_ttl=` → `200` with the value as the body,
  `x-opngw-kv-metadata` (the metadata's JSON, percent-encoded UTF-8) and `x-opngw-kv-expiration`
  (seconds since the epoch) when set; `404 key_not_found` for a missing or expired key.
  `cache_ttl` (≥ 30 s) lets the proxy serve the value (or its absence) from its cache; its own
  writes drop the entry. Without it reads are strongly consistent.
- `PUT /v1/kv/{name}/values/{key}?expiration=&expiration_ttl=` with the value (≤ 2 MiB) as the
  body and optional `x-opngw-kv-metadata` (JSON ≤ 1024 bytes) → `204`; an expiration less than
  60 s ahead is `400 invalid`.
- `DELETE /v1/kv/{name}/values/{key}` → `204`, also for a missing key.
- `GET /v1/kv/{name}/keys?prefix=&cursor=&limit=` (1–1000, default 1000) → `{"keys": [{"name",
  "expiration"?, "metadata"?}], "list_complete", "cursor"}`, keys in the order of their UTF-8
  bytes; `cursor` is `null` when the list is complete.
- SDK shape: TypeScript follows Workers KV (`get` with `"text" | "json" | "arrayBuffer" |
  "stream"` or `{ type, cacheTtl }`, `null` for a missing key, `get([keys])` as a `Map`,
  `getWithMetadata`, `put` with `expiration`, `expirationTtl`, `metadata`, `delete`, `list` with
  `list_complete` and `cursor` only while incomplete, `cacheStatus: null`). Go: `KV.Get` fails
  with `ErrKeyNotFound`, `KVPutOptions`, `KVListOptions`/`KVList`.

## Queues

ADR-0090, like Cloudflare Queues. All queues of an environment share one database; each binding
sees only its own queue.

- `POST /v1/queue/{name}/messages` with `{"messages": [{"body", "content_type": "json" | "text" |
  "bytes", "delay_seconds"?}]}` (1–100 messages, each ≤ 128 KiB, together ≤ 256 KiB; delays ≤
  43200 s) → `{"ids": […]}`. `body` is the JSON value, the text, or base64 for bytes. Workers'
  `v8` is not a wire type: the SDKs send `v8` (and no content type) as `bytes` for binary bodies
  and `json` otherwise.
- `POST /v1/queue/{name}/pull` with `{"batch_size"? (1–100, default 10),
  "visibility_timeout_ms"? (default 30000, ≤ 12 h)}` → `{"messages": [{"id", "lease_id",
  "timestamp" (ms), "attempts", "content_type", "body"}]}`, in the order they were sent.
- `POST /v1/queue/{name}/ack` with `{"acks": [lease_id], "retries": [{"lease_id",
  "delay_seconds"?}]}` → `{"acked", "retried"}`; a lease that ran out settles nothing.
- SDK shape: TypeScript `send(body, { contentType, delaySeconds })`, `sendBatch(messages, {
  delaySeconds })`, `pull({ batchSize, visibilityTimeoutMs })`, `ack(leaseIds | { acks, retries
  })`; Go `Queue.Send`, `SendBatch`, `Pull`, `Ack`.

## Workflows

ADR-0091, like a Cloudflare Workflows binding: instances of a workflow of the same application
and environment, started and steered from code. The proxy passes each call to the control
plane's bindings API with the environment's workflows token, which only it holds. Instance ids
are 1–100 characters of `[A-Za-z0-9_-]`, not starting with `-` (both SDKs refuse others before
sending: `InvalidRequestError` / `ErrInvalid`); without one the engine's UUID is the id. Params,
event payloads and outputs are JSON of at most 1 MiB each.

- `POST /v1/workflow/{name}/instances` with `{"id"?, "params"?}` → `201 {"id", "status"}`;
  `409 instance_exists` for a taken id, `400 invalid` for a bad one.
- `GET /v1/workflow/{name}/instances/{id}` → `{"id", "status", "output"?, "error"?: {"name",
  "message"}}`; `404 instance_not_found`.
- `POST /v1/workflow/{name}/instances/{id}/pause` | `resume` | `terminate` | `restart` (body
  `{}`) → `200 {"id", "status"}`; `409 instance_finished` for pause or resume after the end,
  `409 busy` for a restart while a call of the engine holds the instance. Restart drops steps and
  events and queues the instance again with its params, also after the end.
- `POST /v1/workflow/{name}/instances/{id}/events` with `{"type" (1–256 characters),
  "payload"?}` → `204`; `409 instance_finished` after the end.
- Also `404 workflow_not_found` (no live deployment has the workflow) and `401 denied` (the
  control plane refused the proxy's token: redeploy the environment), besides the generic codes.
- Statuses (Cloudflare's): `queued`, `running` (also while retrying), `waiting` (sleeping or
  waiting for an event), `paused`, `waitingForPause`, `complete`, `errored`, `terminated`.
  TypeScript reports a status it does not know as `unknown`; Go passes the string on.
- SDK shape: TypeScript `create({ id, params })`, `createBatch([…])` (at most 100, one after
  another; a taken id gives the existing instance, as Cloudflare's is idempotent), `get(id)` (a
  status call, so a missing id throws), and the instance's `id`, `status()`, `pause()`,
  `resume()`, `terminate()`, `restart()`, `sendEvent({ type, payload })`. Go: `Env.Workflow` →
  `*WorkflowBinding` with `Create`, `CreateBatch`, `Get`, and `*WorkflowInstance` with `Status`
  (`InstanceStatus{Status, Output json.RawMessage, Error *InstanceError}`), `Pause`, `Resume`,
  `Terminate`, `Restart`, `SendEvent(ctx, type, payload)`. In isolates the runtime builds
  `env.<name>` from the bindings module's `workflow` entrypoint.

## Email

ADR-0117 §4 (and ADR-0108 §8, §9): Cloudflare's `send_email` binding. The binding's policy is
the manifest's (`allowed_sender_addresses`, `destination_address` or
`allowed_destination_addresses`); the proxy forwards to the control plane's
`/v1/environments/{application}/{environment}/email/{name}/…` with the environment's email
token, which only it holds, and passes the answer back unchanged (status, body,
`x-opngw-error`, `Retry-After`, `Idempotent-Replayed`).

- `POST /v1/email/{name}/send` with Cloudflare's builder in snake case: `{"from": "a@x" |
  "Name <a@x>" | {"address", "name"?}, "to"?, "cc"?, "bcc"? (one address or an array; together
  1–50), "reply_to"?, "subject" (1–998 characters), "text"?, "html"? (one of them non-empty),
  "headers"? (Cloudflare's rules), "attachments"? (at most 32): [{"content" (base64),
  "filename", "type", "disposition": "attachment" | "inline", "content_id"? (required for
  inline)}], "unsubscribe"? (opngw)}`; address objects also take `email` for `address`.
- `POST /v1/email/{name}/send_raw` with `{"from", "recipients": [..], "mime_message"}` (the MIME
  text itself, not base64).
- Both take an optional `Idempotency-Key` (1–255 characters; a replay answers the first result
  with `Idempotent-Replayed: true`) and answer `200 {"message_id": "<…@domain>", "queued":
  [..], "suppressed_recipients": [..]}`.
- Refusals: `{"error": {"code": "E_…", "message"}}` and `x-opngw-error: E_…` with ADR-0117 §3's
  status: `400 E_VALIDATION_ERROR`, `E_TOO_MANY_RECIPIENTS`, `E_TOO_MANY_ATTACHMENTS`,
  `E_HEADER_NOT_ALLOWED`, `E_HEADER_USE_API_FIELD`, `E_HEADER_VALUE_INVALID`,
  `E_HEADER_VALUE_TOO_LONG`, `E_HEADER_NAME_INVALID`, `E_HEADERS_TOO_LARGE`,
  `E_HEADERS_TOO_MANY`, `E_CONTENT_TOO_LARGE`, `E_FIELD_MISSING`, `E_RECIPIENT_SUPPRESSED`;
  `403 E_SENDER_NOT_VERIFIED`, `E_RECIPIENT_NOT_ALLOWED`, `E_SENDER_DOMAIN_NOT_CONFIGURED`,
  `E_SENDER_DOMAIN_NOT_AVAILABLE`; `409 E_EMAIL_SENDING_NOT_READY`, `E_VALIDATION_ERROR` (an
  idempotency key reused for another body); `429 E_RATE_LIMIT_EXCEEDED` with `Retry-After`;
  `500 E_INTERNAL_SERVER_ERROR`. The proxy's own failures keep their codes
  (`binding_not_found`, `wrong_kind`, `unavailable`, …); its `413 too_large` is reported by the
  SDKs as `E_CONTENT_TOO_LARGE`.
- `GET /v1/email/{name}/messages/{id}` (opngw's) → the message view `{"id", "status" (queued |
  deferred | sent | failed), "from", "recipients", "size", "attempts", "last_error",
  "created_at", "sent_at", …, "events": [{"id", "type", "recipient"?, "detail"?,
  "created_at"}]}`; `404 message_not_found`. The SDKs send a `message_id` of opngw's form
  (`<{uuid without dashes}@domain>`) as that uuid.
- Deprecated (ADR-0108, removed in 0.3.0): `POST /v1/email/{name}/messages` with ADR-0108's
  structured or `{"from", "to", "raw" (base64)}` body → `202` with the message view, and its
  string codes (`from_not_allowed`, `destination_not_allowed`, `domain_not_verified`,
  `recipient_suppressed`, `idempotency_conflict`, `rate_limited`, `queue_full`, …). The SDKs no
  longer call it.
- SDK shape: `email(name)` / `Env.Email` / `env.email` / `Env::email` with `send(message)` →
  `{messageId}` / `EmailSendResult{MessageID}` / `EmailSendResult(message_id)` /
  `EmailSendResult { message_id }` (Cloudflare's builder: TypeScript `EmailMessageBuilder` with
  `{email, name}` addresses, Go `EmailMessageBuilder`/`EmailAddress`/`Attachment`, Python
  `EmailMessageBuilder`/`EmailAddress`/`Attachment`, Rust `EmailMessageBuilder`/`EmailAddress`/
  `Attachment`; or a raw message: TypeScript Cloudflare's `EmailMessage` and this SDK's, the
  others `RawEmail`), `sendRaw(from, to, raw)` and `status(id)`. Errors: TypeScript
  `EmailSendError` (an `Error` with `code`), Go `*Error` in `ErrEmail`, Python `EmailSendError`,
  Rust `ErrorKind::Email`, each with the `E_*` code; argument mismatches are TypeScript and
  Python `TypeError`, Go `ErrInvalid`, Rust `ErrorKind::Invalid`, before any request. The dev
  runtimes serve `send` and `send_raw` with the same checks (50 recipients, 32 attachments,
  25 MiB, header rules) and codes, apply the policy (`E_SENDER_NOT_VERIFIED`,
  `E_RECIPIENT_NOT_ALLOWED`) and keep every message as `<dir>/email/<binding>/<id>.eml` instead
  of sending it.

## Vector indexes (ADR-0126)

ADR-0126 §5–§8: a `kind: vectorize` binding is a vector index like Cloudflare Vectorize, kept in
pgvector in the environment's own PostgreSQL instance; the proxy runs the SQL (the control plane
is not in the data path). JSON with Cloudflare's field names. Its dimensions are the manifest's
or fixed by the first write, its metric `cosine` (default), `euclidean` or `dot-product`, its
metadata indexes (property → `string` | `number` | `boolean`) decide what `returnMetadata:
"indexed"` returns. Mutations are synchronous: the next query sees them.

- `POST /v1/vectorize/{name}/insert` and `…/upsert` with `{"vectors": [{"id", "values":
  [numbers], "namespace"?, "metadata"? (an object)}]}` → `200 {"mutationId": "<decimal
  string>", "count", "ids"}`. `insert` keeps an id the index has (it is not in `ids` or
  `count`), `upsert` replaces the vector in full; within one call an insert keeps the first of
  a repeated id, an upsert the last.
- `POST /v1/vectorize/{name}/query` with `{"vector": [..]}` or `{"id"}` (`queryById`; an unknown
  id finds nothing) plus `"topK"?` (default 5, 1–100, at most 50 with `returnValues` or
  `returnMetadata: "all"`), `"namespace"?`, `"returnValues"?` (bool), `"returnMetadata"?`
  (`"none"` | `"indexed"` | `"all"`, or a bool), `"filter"?` → `{"count", "matches": [{"id",
  "score", "values"?, "namespace"?, "metadata"?}]}`, best first. Scores: cosine similarity
  (higher is closer), Euclidean distance, the negative dot product (lower is closer); `null`
  where it is no number (a cosine with a zero vector).
- `POST /v1/vectorize/{name}/get_by_ids` with `{"ids"}` → `{"vectors": [{"id", "values",
  "namespace"?, "metadata"?}]}` in the order asked for, each id once, unknown ids left out.
- `POST /v1/vectorize/{name}/delete_by_ids` with `{"ids"}` → the mutation shape, with the ids
  that were there.
- `GET /v1/vectorize/{name}` → `{"dimensions" (0 while none are fixed), "metric",
  "vectorCount", "processedUpToDatetime" (Unix ms of the last mutation, 0 before any),
  "processedUpToMutation"}`.
- Filters (§6): keys are dot paths (`a.b`; a number indexes an array, negative from the end),
  keys combine with AND; `{k: x}` is `$eq`; `$eq`/`$ne` take a string, number, boolean or null,
  `$in`/`$nin` a list of those, `$lt`/`$lte`/`$gt`/`$gte` a string (byte order, only string
  values match) or a number (numeric order, only number values match). A missing key matches
  `$ne` and `$nin`; `$eq: null` matches a missing key or JSON null; numbers compare by value
  (`1999` = `1999.0`), booleans are no numbers. On one key either one of `$eq`, `$ne`, `$in`,
  `$nin`, or a lower and/or an upper bound; keys are 1–512 characters without `"` or `|`, not
  starting with `$`; the compact filter is non-empty and under 2048 bytes. Every property can
  be filtered, not only indexed ones.
- Limits (§7): ids 1–64 bytes, namespaces at most 64 bytes, 1–1536 finite values (32-bit floats),
  metadata an object of at most 10 KiB as compact JSON, at most 1000 vectors per insert or upsert
  and 1000 ids per call. Errors as every call: `400 invalid` (shape, limits, dimensions other
  than the index's, filter), `404 binding_not_found`, `409 wrong_kind`, `413 too_large` (a batch
  over the limit), `502 unavailable` (the store), `504 timeout` (statements over 30 s). The SDKs
  check the limits before they send a call (`invalid`, or `too_large` for a batch).
- SDK shape: `vectorize(name)` / `Env.Vectorize` / `env.vectorize` / `Env::vectorize` with
  insert, upsert, query, queryById (`QueryByID`, `query_by_id`), getByIds, deleteByIds and
  describe; Python also as `AsyncVectorizeIndex` in `opngw.aio`. The dev runtimes search
  exhaustively with the same scores, filters and limits and keep the vectors in the state
  database (tables `vector_indexes` and `vectors`, values as little-endian 32-bit floats); a dev
  binding takes `dimensions`, `metric` and `metadata_indexes` as the manifest has them.

## Images (ADR-0131)

ADR-0131 §2: a `kind: images` binding transforms images like Cloudflare's `images` binding. Its
OPNGW_BINDINGS entry is `{"kind": "images"}` (no settings). The runner's bindings proxy forwards
the calls to the control plane, which runs the image engine (opngw-images, §1); the calls carry
no token and touch no tenant data.

- `POST /v1/images/{name}/info`, body: the image → `{"format": "image/png", "fileSize",
  "width", "height"}`; SVG answers `{"format": "image/svg+xml"}` only.
- `POST /v1/images/{name}/transform`, `multipart/form-data`: part `options` (JSON
  `{"transforms": [{…}], "draws": [{"image": "draw-<n>", "transforms": [{…}], "opacity",
  "repeat", "top", "left", "bottom", "right"}], "output": {"format", "quality", "anim",
  "background"}}`), part `image` (the input) and parts `draw-<n>` (the overlays, in the order of
  `draws`) → the image with `content-type`, `x-opngw-images-width` and `x-opngw-images-height`.
  Transforms carry Cloudflare's options as the caller gave them; `output.format` is always a
  MIME type (`image/avif`, `image/webp`, `image/jpeg`, `image/png`, `image/gif`): the SDKs map
  the short names (`avif`, `webp`, `jpeg`/`jpg`, `png`, `gif`).
- Errors: the RPC's envelope with `code` `images_<Cloudflare code>` (`images_9401` options,
  `images_9412` not an image, `images_9413` too large, `images_9432` not supported,
  `images_9520` input format, …) and `x-opngw-error`; status 400, 413, 415, 422 or 500. The SDKs
  raise Cloudflare's shape: an images error with the numeric `code` and the message
  `IMAGES_TRANSFORM_ERROR <code>: <message>` (TypeScript `ImagesError` with `code: number`, Go
  `*ImagesError{Code, Message, Status}`, Python `ImagesError(code, message)`, Rust
  `ErrorKind::Images` with `Error::images_code()`); any other code is the RPC's usual error
  (`404 binding_not_found`, `409 wrong_kind`, …).
- Refused before a call with 9432: `text()` ("text overlays are not supported"), output formats
  `rgb`/`rgba`, a draw's `composite` other than `over`, and a drawn chain with draws of its own;
  an unknown or missing output format is 9401. A drawn chain sends its input as the overlay and
  its transformations as the draw's `transforms`. Hosted images (`hosted`) are not offered.
- SDK shape: `images(name)` / `Env.Images` / `env.images` / `Env::images` with `info(image)` and
  `input(image).transform(t).draw(image or chain, options).output({format, quality,
  background, anim})`, whose result has `contentType()` and `image()` (TypeScript also
  `response()`, Go `Bytes()`, Rust `into_bytes()`); TypeScript takes `ReadableStream`s (and
  `encoding: "base64"`) as Cloudflare does and its workerd entry `images` makes `env.<NAME>` the
  same object in isolates; Python also as `AsyncImagesBinding` in `opngw.aio`.
- Dev runtimes are low fidelity, like `wrangler dev`: `info` reads format and dimensions from
  the PNG, JPEG, GIF and WebP headers (SVG: the format only; anything else is 9412); `transform`
  applies neither transformations nor draws and returns the input unchanged when the output
  format is the input's (SVG always passes through); a format conversion is refused with 9432
  ("format conversion … needs opngw (the dev runtime is low fidelity)").
- Contract tests: the agent's test server does not serve images (the control plane does), so
  the SDKs test the calls against a fake proxy and the discovery checks ignore an optional
  `images` binding.

## Stream and media (ADR-0131 §7)

A `kind: stream` binding manages the environment's videos like Cloudflare's Workers `stream`
binding; a `kind: media` binding transforms videos like Cloudflare's `media` binding. Their
OPNGW_BINDINGS entries are `{"kind": "stream"}` and `{"kind": "media"}` (no settings). The
runner's bindings proxy forwards the calls to the control plane: stream calls with the
environment's stream token (the SDKs send none), media calls without one.

Stream calls are below `/v1/stream/{name}/` (the name percent-encoded), JSON bodies up to 4 MiB:

| SDK call | Request | Answer |
|---|---|---|
| `upload(url, params)` | `POST upload` `{"url", …params}` | the video |
| `createDirectUpload(params)` | `POST direct_upload` (`maxDurationSeconds` required) | `{"uploadURL", "id", "watermark", "scheduledDeletion"}` |
| `clip(id, {startTimeSeconds, endTimeSeconds, …})` | `POST clip` `{"id", …}` | the video |
| `videos.list({limit, before, beforeComp, after, afterComp})` | `GET videos?…` (times RFC 3339, comparisons `eq`/`gt`/`gte`/`lt`/`lte`) | `[video]` |
| `video(id).details()` / `update(params)` / `delete()` | `GET` / `POST` (JSON) / `DELETE videos/{id}` | the video / the video / `{}` |
| `video(id).generateToken({signingKey: {id, pem}, expiresAt, notBefore, downloadable, accessRules, flags})` | `POST videos/{id}/token` | `{"token"}`; the SDKs answer the string |
| `video(id).downloads.generate()` / `get()` / `delete()` | `POST {"type": "default"}` / `GET` / `DELETE videos/{id}/downloads` | `{"default"?: {"status", "url", "percentComplete"}}` |
| `video(id).captions.upload(language, vtt)` | `PUT videos/{id}/captions/{language}` (`text/vtt` body) | `{"language", "label", "generated", "status"}` |
| `video(id).captions.generate(language)` | `POST videos/{id}/captions/{language}/generate` | always `400 stream_bad_request` (no AI models) |
| `video(id).captions.list(language?)` | `GET videos/{id}/captions[?language=]` | `[caption]` |
| `video(id).captions.get(language)` | `GET videos/{id}/captions/{language}/vtt` | the WebVTT text (`text/vtt`) |
| `video(id).captions.delete(language)` | `DELETE videos/{id}/captions/{language}` | `{}` |
| `watermarks.generate(image, {name, opacity, padding, scale, position})` | `POST watermarks`, `multipart/form-data`: part `file` (the image) and one text part per parameter | the watermark |
| `watermarks.list()` / `get(id)` / `delete(id)` | `GET watermarks` / `GET` / `DELETE watermarks/{id}` | `[watermark]` / the watermark / `{}` |

- Parameters of upload, direct upload, clip and update are Cloudflare's: `allowedOrigins`,
  `creator`, `meta`, `requireSignedURLs`, `scheduledDeletion`, `thumbnailTimestampPct`,
  `maxDurationSeconds`, `expiry` (direct upload), `watermarkId` (upload, clip) or
  `watermark: {"id"}` (direct upload). Token times are epoch seconds, milliseconds (a
  JavaScript Date) or RFC 3339; the SDKs send a date as epoch milliseconds (TypeScript) or RFC
  3339.
- A video: `id`, `creator`, `meta`, `allowedOrigins`, `requireSignedURLs`, `scheduledDeletion`,
  `created`, `modified`, `uploaded`, `thumbnail`, `thumbnailTimestampPct`, `preview`,
  `hlsPlaybackUrl`, `dashPlaybackUrl`, `readyToStream`, `readyToStreamAt`, `status` (`state`,
  `pctComplete`, `errorReasonCode`, `errorReasonText`), `duration`, `size`, `input` (`width`,
  `height`), `maxDurationSeconds`, `maxSizeBytes`, `uploadExpiry`, `clippedFromId`, `watermark`
  (`{"id"}` or null). A watermark: `id`, `name`, `size`, `width`, `height`, `opacity`,
  `padding`, `scale`, `position`, `downloadedFrom`, `created`.
- Errors: `{"error": {"code", "message", "status": <Cloudflare's number>}}` plus
  `x-opngw-error`. The SDKs raise Cloudflare's stream errors, all a stream error with `code` =
  the envelope's `status` (the HTTP status when it is missing) and `statusCode` = the HTTP
  status: `stream_bad_request` → BadRequestError, `stream_not_found`, `binding_not_found` and
  `unknown_call` → NotFoundError, `stream_forbidden` and `denied` → ForbiddenError,
  `stream_rate_limited` → RateLimitedError, `stream_max_file_size` → MaxFileSizeError, anything
  else → InternalError. QuotaReachedError, InvalidURLError, AlreadyUploadedError and
  TooManyWatermarksError exist with Cloudflare's names but opngw rarely raises them.
- Refused before a call with BadRequestError (10006, HTTP 400): a direct upload without
  `maxDurationSeconds`, a watermark from a URL (upload the image instead) and a download type
  other than `default`.

Media: `POST /v1/media/{name}/transform`, `multipart/form-data` with part `options` (JSON
`{"transform": {"width", "height", "fit"}, "output": {"mode", "time", "duration",
"imageCount", "format", "audio"}}`) and part `input` (the video, at most 100 MB) → the output
with its `content-type` (up to 120 s).

- Checked before a call with Cloudflare's 9401: `width`/`height` integers 10–2000, `fit`
  `contain`/`cover`/`scale-down`, `mode` `video` (the default)/`frame`/`spritesheet`/`audio`,
  `format` `jpg`/`png` for frames and `m4a` for audio only, `audio: false` not in audio mode,
  `imageCount` 1–100; an input over 100 MB is 9402. `time` and `duration` (`5s`, `2m`) are
  checked by the control plane.
- Errors: `{"error": {"code": "media_<n>", "message", "status": <n>}}` → a media error with the
  numeric `code` (9401 options, 9402 too large, 9523 transformation failed or unavailable, …)
  and the message; any other code is the RPC's usual error (`404 binding_not_found`, …). As on
  Cloudflare an input is used once: a second `output()` on the same input is 9401.
- SDK shape: `stream(name)` / `media(name)` (TypeScript), `Env.Stream` / `Env.Media` (Go, .NET),
  `env.stream` / `env.media` (Python, Java), `Env::stream` / `Env::media` (Rust).
  TypeScript's `StreamBinding` and `MediaBinding` are Cloudflare's shapes (ReadableStreams,
  `MediaTransformationResult` with `media()`, `response()`, `contentType()`), and the workerd
  entries `stream` and `media` make `env.<NAME>` the same objects in isolates.
- Dev runtimes are low fidelity: they accept both kinds and answer every `/v1/stream/…` and
  `/v1/media/…` call with `501 {"error": {"code": "unsupported_in_dev", …}}` (videos and media
  jobs live on opngw's control plane; Cloudflare's local simulation is limited as well).
- Contract tests: the agent's test server serves neither, so the SDKs test the calls against a
  fake proxy and the discovery checks ignore optional `stream` and `media` bindings.

## Browsers (ADR-0130)

A `kind: browser` binding is headless Chromium on the environment's runners, like Cloudflare
Browser Rendering; `{"kind": "browser"}` in `OPNGW_BINDINGS` and discovery. Paths below
`/v1/browser/<name>` (the name percent-encoded) mirror Cloudflare's:

| Request | Answer |
|---|---|
| `POST …/v1/devtools/browser?keep_alive=<ms>` | `{"sessionId"}`; `keep_alive` optional, 10000–1200000 |
| `GET …/v1/devtools/browser/<id>` with `Upgrade: websocket` | the session's Chrome DevTools Protocol WebSocket |
| `GET …/v1/devtools/browser/<id>` | `{"sessionId", "startTime", "connectionId"?, "connectionStartTime"?}` or 404 |
| `DELETE …/v1/devtools/browser/<id>` | `{"status": "closing"}` or `{"status": "closed"}` |
| `GET …/v1/sessions` | `{"sessions": [{"sessionId", "startTime", "connectionId"?, "connectionStartTime"?}]}` |
| `GET …/v1/history` | `{"history": [{"sessionId", "startTime", "endTime", "closeReason", "closeReasonText"}]}` |
| `GET …/v1/limits` | `{"activeSessions": [{"id"}], "maxConcurrentSessions", "allowedBrowserAcquisitions", "timeUntilNextAllowedBrowserAcquisition"}` |
| `POST …/quick/<action>` | a quick action with Cloudflare's body (below) |

- Times are milliseconds since the epoch. Errors of the session calls are the usual body:
  `400 invalid` (a `keep_alive` outside its range), `404 session_not_found`,
  `429 rate_limited` (new sessions per minute used up) or `429 too_many_sessions`
  (`maxConcurrentSessions` reached), `502`/`503 unavailable` (the browser did not start).
- Quick actions: `content`, `screenshot`, `pdf`, `markdown`, `snapshot`, `scrape`, `json`,
  `links`, `accessibilityTree`. JSON results come in Cloudflare's envelope
  `{"success": true, "result", "meta": {…}, "errors": []}`; `screenshot` answers `image/png` or
  `image/jpeg` bytes, `pdf` `application/pdf`; failures are
  `{"success": false, "errors": [{"code", "message"}]}` with 4xx/5xx (code 2000 invalid body,
  2001 rate limited with `Retry-After`, 2002 page load or `actionTimeout`, 2003 `json` without
  Workers AI). The header `X-Browser-Ms-Used` carries the browser time.
- SDK shape: `browser(name)` / `Env.Browser` / `env.browser` (and `AsyncBrowser` in
  `opngw.aio`) / `Env::browser` with acquire, sessions, history, limits, getSession (`null`,
  `nil`, `None` for a 404), closeSession, the session's WebSocket URL (`ws://`, `wss://` for an
  https bindings URL) for `puppeteer.connect({ browserWSEndpoint })`, Playwright's
  `connectOverCDP`, chromedp or pyppeteer, a raw `quickAction(action, body)` (status, headers,
  bytes) and typed content, markdown, links, scrape, snapshot, json, accessibilityTree,
  screenshot and pdf. A failure envelope becomes the SDK's error with the first error's code as
  a string (`"2001"`) and the HTTP status; `too_many_sessions` is a rate-limit error.
- Live View (ADR-0130 L2): `GET …/v1/devtools/browser/<id>/live_view?mode=view|interactive
  &target_id=<id>&expires_in_ms=<1–3600000>` → `{"liveViewUrl", "devtoolsFrontendUrl",
  "expiresAt"}` (both URLs the console's page; 5 minutes to connect by default). SDKs:
  `liveViewUrl(id, {targetId, mode, expiresInMs})` / `LiveViewURL(ctx, id, LiveViewOptions)` /
  `live_view_url(id, target_id=, mode=, expires_in_ms=)` / `live_view_url(id, &LiveViewOptions)`;
  the mode and lifetime are checked before the call.
- The isolate entry `browser` of `opngw-bindings.js` returns Cloudflare's binding shape for
  `@cloudflare/puppeteer` and `@cloudflare/playwright` (`fetch` on any host mapped to these
  paths, `acquire`, `launch`, `connectSession`, `listSessions`, `getSession`, `closeSession`,
  `history`, `limits`, `quickAction`, `getLiveView`); `script`, `devtools`, `recording`,
  `guardrails` and `outboundByHost` throw `unsupported_in_opngw`.
- The dev runtimes accept the kind and answer every `/v1/browser/…` call with
  `501 {"error": {"code": "unsupported_in_dev", …}}`; browsers run on opngw runners.

## Durable Objects

ADR-0091: a `kind: durable_object` resource is a namespace of a class exported by a `kind:
isolate` component. It is **not** a binding of the bindings proxy: there is no RPC call for it,
`GET /v1/bindings` does not list it, and the isolates' bindings module has no entrypoint for it.
The runner builds workerd's native namespace binding (`idFromName`, `newUniqueId`,
`idFromString`, `get`, `getByName`, `jurisdiction`; stubs with `fetch` and JS RPC methods) as
`env.<name>` in every isolate of the environment, and describes it in `OPNGW_BINDINGS` as
`{"kind": "durable_object", "class_name", "component"}`, in isolates and containers alike.

- TypeScript: `createEnv({ vars: env })` / `durableObject(name, env)` hand out workerd's object
  unchanged (it has no `kind`; it is taken where `OPNGW_BINDINGS` says `durable_object` or where
  its class is `DurableObjectNamespace`). In a container, `env.<name>` is a placeholder whose
  `kind`, `name`, `className` and `component` are readable and whose every other use throws
  `ConfigurationError` with code `unsupported_in_containers`. The typings
  (`DurableObjectNamespace<T>`, `DurableObjectStub<T>`, `DurableObjectState`, …) are structural
  and compatible with `@cloudflare/workers-types`; `@opngw/sdk/workers` re-exports workerd's
  `DurableObject`, `WorkerEntrypoint` and `RpcTarget` from `cloudflare:workers` (not
  `WorkflowEntrypoint`: opngw's engine calls the SDK's own).
- Go: `KindDurableObject`, `BindingConfig.ClassName`/`Component`; `ParseBindings` and
  `Env.Discover` keep the entry, and `Env.DurableObject(name)` fails with an `*Error` of code
  `unsupported_in_containers` matching `ErrUnsupported` (`ErrBindingNotFound`/`ErrWrongKind`
  as usual).
- Rust: `Env::durable_object(name)` returns a `DurableObjectNamespace` shaped like the TypeScript
  binding (`name`, `class_name`, `component`, `id_from_name`, `id_from_string`, `new_unique_id`,
  `get`, `get_by_name`, `DurableObjectStub::fetch`), like TypeScript's placeholder: every use
  that needs an object fails with `ErrorKind::Unsupported` (`unsupported_in_containers`) until
  the proxy routes calls to objects; the module is kept apart so a client can take its place.

## Invocations (cron, queues, mail and workflows)

Not part of the bindings RPC, but the other contract the SDKs implement (ADR-0087, ADR-0090,
ADR-0111): the
runner sends `POST /.opngw/v1/scheduled` (`{"cron", "scheduled_time"}`), `POST /.opngw/v1/queue`
(`{"version": 1, "queue", "messages": [{"id", "timestamp", "attempts", "content_type", "body"}]}`,
answered `200 {"ack": [id], "retry": [{"id", "delay_seconds"?}], "error"?}`: undecided messages
are acknowledged after the handler returns and retried after it throws, the first decision per
message wins; a handler that throws still answers 200 so its explicit acks count),
`POST /.opngw/v1/email` (ADR-0111 §6: `{"version": 1, "id", "from", "to", "domain",
"received_at", "headers": [[name, value]], "subject"?, "message_id"?, "text"?, "html"?,
"attachments": [{"filename"?, "content_type", "size"}], "raw" (base64), "raw_size", "truncated",
"auth": {"spf", "dkim", "dmarc", "dmarc_policy"?}}`, answered `200 {"reject"?: reason,
"forward"?: [{"to", "headers": {X-…}}], "reply"?: [{"subject"?, "text"?, "html"?, "headers"?} |
{"raw": base64}]}`, `{}` for nothing; a reject leaves out the rest, a second reply and non-`X-`
forward headers are refused in the SDK, a throw is `500` and the sender retries) and
`POST /.opngw/v1/workflow`
(`{"version": 1, "workflow", "instance": {"id", "params", "created_at"}, "steps": {name:
{"output"} | {"attempts"} | {"error", "attempts"}}}`) to the component with `authorization:
Bearer $OPNGW_INVOCATION_TOKEN`. Answers: `401 unauthorized`, `400 bad_request`, `413 too_large`,
`501 no_handler`, `500 failed` (message ≤ 4 KiB), `200 {"ok": true}` for a fire, `200 {"steps":
[{"name", "output"}], "next": {"kind": "continue" | "sleep" | "wait" | "retry" | "complete" |
"fail", …}}` for a workflow call. The TypeScript SDK answers them with the same codes as
opngw-agent's isolate entry module.

## Errors

`{"error": {"code", "message"}}`; the code is also in the header `x-opngw-error`, which is all a
`HEAD` answer carries.

Rust returns `opngw::Error` whose `kind()` is the category (`ErrorKind::ObjectNotFound`, …,
named as Go's sentinels; `ErrorKind::Sqlite` for SQLite calls), with `code()`, `status()`,
`binding()`, `size()` and `allow()`; like Go, bucket `get` fails for a missing object and failed
conditions and KV `get` with `KeyNotFound`. A conditional bucket upload sends `Expect:
100-continue` and `Connection: close` (as Go) and sends the body only after `100 Continue`.

Python raises one class per category (`opngw.BindingNotFoundError`, `ObjectNotFoundError`,
`KeyNotFoundError`, …, named as in TypeScript; `SQLiteError` for SQLite calls), with `code`,
`status`, `binding`, `RangeNotSatisfiableError.size` and `MethodNotAllowedError.allow`. Like Go,
bucket `get` raises for a missing object and failed conditions, and KV `get` raises
`KeyNotFoundError`.

| Status / code | TypeScript | Go (`errors.Is`) |
| --- | --- | --- |
| `400 invalid` | `InvalidRequestError` | `ErrInvalid` |
| `404 binding_not_found` | `BindingNotFoundError` (also on `HEAD`) | `ErrBindingNotFound` |
| `404 object_not_found` | `null` from `get`/`head` (`ObjectNotFoundError` below) | `ErrObjectNotFound` |
| `404 unknown_call` | `UnknownCallError` | `*Error` with the code |
| `405 method_not_allowed` | `MethodNotAllowedError` (`allow`) | `*Error` with the code |
| `409 wrong_kind` | `WrongKindError` | `ErrWrongKind` |
| `412 precondition_failed` | object without body from `get` (`PreconditionFailedError` below) | `ErrPreconditionFailed` |
| `304` (if-none-match) | object without body from `get` (`NotModifiedError` below) | `ErrNotModified` |
| `404 key_not_found` | `null` from `get` | `ErrKeyNotFound` |
| `404 instance_not_found` | `InstanceNotFoundError` (a `NotFoundError`) | `ErrInstanceNotFound` |
| `404 workflow_not_found` | `WorkflowNotFoundError` (a `NotFoundError`) | `ErrWorkflowNotFound` |
| `409 instance_exists` | `InstanceExistsError` (not from `createBatch`) | `ErrInstanceExists` (not from `CreateBatch`) |
| `409 instance_finished` | `InstanceFinishedError` | `ErrInstanceFinished` |
| `409 busy` | `InstanceBusyError` | `ErrBusy` |
| `404 message_not_found` | `MessageNotFoundError` (a `NotFoundError`) | `ErrMessageNotFound` |
| `403 from_not_allowed`, `destination_not_allowed`, `422 domain_not_verified`, `recipient_suppressed` | `RejectedError` | `ErrRejected` |
| `429 rate_limited`, `queue_full` (also a bare `429`) | `RateLimitedError` (`retryAfter`, seconds) | `ErrRateLimited` (`Error.RetryAfter`) |
| `409 idempotency_conflict` | `OpngwError` with the code | `*Error` with the code |
| `413 too_large` | `TooLargeError` | `ErrTooLarge` |
| `507 full` | `FullError` | `ErrFull` |
| `416 range_not_satisfiable` | `RangeNotSatisfiableError` (`size`) | `ErrRangeNotSatisfiable` (`Error.Size`) |
| `502 unavailable`, network failure | `UnavailableError` | `ErrUnavailable` |
| `504 timeout`, `408 timeout`, deadline | `TimeoutError` | `ErrTimeout` (and `context.DeadlineExceeded`) |
| `400 sql` and other codes on a SQLite call | `SqliteError` | `ErrSQLite` |

Every error carries `code` and `status`. Both SDKs take the code from the JSON body, else from
`x-opngw-error`, else from the status (a bare `404` on `GET`/`HEAD` of an object is the object,
elsewhere the binding). "Below" means the bucket layer turns the error into R2's answer; the
transport (`BindingsRpc`, `BucketBackend`) raises it. Both SDKs still accept the code
`not_found` of proxies before ADR-0083's codes: on `GET`/`HEAD` of an object it means the
object unless the message names the binding, elsewhere the binding.

TypeScript differs from Go only where R2 or D1 answer differently (conditions, `null` for a
missing object) and where `fetch` decides: it decodes bodies stored with `content-encoding`
(`gzip`, `br`, `deflate`) while reading them, Go returns them as stored.

## Contract tests

`integration/contract_test.go` (Go), `js/sdk/test/contract.test.ts` (TypeScript) and
`python/tests/test_contract.py` (Python, sync and async API) and `rust/tests/contract.rs` (Rust)
check the
points above against a real proxy: opngw-agent's test-only RPC server
(`scripts/bindings-rpc-test-server.sh` there; the server exists only in the agent's test binary)
in front of a real storage node and database node. Set `OPNGW_SDK_TEST_RPC_URL` (or run
`scripts/contract-tests.sh <url>`); without it they are skipped.

## Realtime (ADR-0156 §4)

A `kind: realtime` binding gives the environment TURN credentials, Cloudflare Realtime SFU calls
and meetings like RealtimeKit for the environment's own TURN key and SFU app, which opngw creates
on first use. Its OPNGW_BINDINGS entry is `{"kind": "realtime"}`. The proxy forwards every call
below `/v1/realtime/{name}/` to the control plane with the environment's realtime token; bodies
and answers are JSON objects, errors the usual `{"error": {"code", "message"}}`.

| Call | Body | Answer |
|---|---|---|
| `POST turn/ice-servers` | `{ttl?}` (1–172800 s) | `{iceServers: [{urls, username?, credential?}]}` |
| `POST sfu/sessions/new` | `{sessionDescription?}` | `{sessionId, sessionDescription?}` |
| `POST sfu/sessions/{id}/tracks/new` | Cloudflare's | Cloudflare's |
| `PUT sfu/sessions/{id}/renegotiate` | `{sessionDescription}` | `{}` or `{sessionDescription}` |
| `PUT sfu/sessions/{id}/tracks/close`, `…/tracks/update` | Cloudflare's | Cloudflare's |
| `GET sfu/sessions/{id}` | – | `{tracks}` |
| `POST meetings` | `{title?, record_on_start?}` | the meeting |
| `GET meetings/{id}` | – | the meeting |
| `POST meetings/{id}/participants` | `{name, preset_name, custom_participant_id, picture?}` | the participant with `token` |
| `POST meetings/{id}/participants/{pid}/token` | – | the participant with a new `token` |
| `POST changes/tokens` (ADR-0170) | `{claims, ttl?}` (10–3600 s, default 600) | `{token, expires_at, public_key}` |

- SDK shape: `realtime(name)` (TypeScript, `env.<NAME>` in isolates), `Env.Realtime` (Go, .NET),
  `env.realtime` (Python, Java), `Env::realtime` (Rust); flat methods as listed in parity.toml.
- Dev runtimes accept the kind and answer `501 unsupported_in_dev`.

### Realtime database changes (ADR-0170)

Not a bindings RPC call: browsers, apps and services subscribe to table changes over a WebSocket
of the control plane, `wss://<api host>/realtime/v1/websocket?apikey=<rtpk_…>&vsn=1.0.0|2.0.0`,
in Phoenix channels as `@supabase/realtime-js` speaks them (which works unchanged:
`new RealtimeClient("wss://<api host>/realtime/v1", {params: {apikey}})`). The token is a
directory access token or a changes token from `createChangesToken` above; the public key comes
with it.

- SDK client (parity feature `realtime-changes`): `RealtimeClient(url, apiKey, {accessToken |
  getAccessToken})` → `channel(name, {database?, after?})` → `on("postgres_changes", {event,
  schema, table, filter}, callback)` / `on("system", callback)` → `subscribe(statusCallback)`;
  `setAuth(token)`, `unsubscribe()`, `disconnect()`. Changes arrive as `DatabaseChange`
  (ADR-0128); the client remembers the last cursor and rejoins after it (`config.opngw.after`)
  when it reconnects (backoff 1, 2, 5, 10 s), refreshes tokens 60 s before `exp`, and forgets the
  cursor on `system refetch` (reload the data then).
- The behaviour is pinned by `testdata/realtime-changes/` (its README describes the protocol the
  client speaks and the vector format); every SDK runs those vectors.
- Dev runtimes have no realtime listener: connect to a deployed environment.

## Analytics Engine (ADR-0140)

A `kind: analytics_engine` binding writes data points into a dataset of the tenant, like
Cloudflare Workers Analytics Engine's `analytics_engine_datasets`. Its OPNGW_BINDINGS entry (and
discovery) is `{"kind": "analytics_engine", "dataset": "<dataset>"}`. Data is read with the
control plane's SQL API (`POST /client/v4/accounts/<tenant>/analytics_engine/sql`), never through
the binding.

- `POST /v1/analytics_engine/{name}/write` with `{"data_points": [{"blobs"?, "doubles"?,
  "indexes"?}, …]}` (1–250 points) → `204`. Blobs and indexes are strings, `{"base64": "…"}`
  (bytes; stored as their UTF-8 decoding with replacement characters) or `null` (stored as
  `""`); doubles are finite numbers. A point that breaks a limit answers `400 invalid` with
  Cloudflare's message, and nothing of the request is written.
- Limits and messages (Cloudflare's, also thrown by the SDKs before any request):

  | Limit | Message |
  |---|---|
  | 20 blobs | `writeDataPoint(): Maximum of 20 blobs supported.` |
  | 16,000 bytes of blobs together | `writeDataPoint(): Cumulative size of blobs exceeds 16000 bytes).` |
  | 20 doubles | `writeDataPoint(): Maximum of 20 doubles supported.` |
  | 1 index | `writeDataPoint(): Maximum of 1 indexes supported.` |
  | 96 bytes per index | `writeDataPoint(): Size of indexes[0] exceeds 96 bytes).` |

  Sizes count UTF-8 bytes of strings and the bytes of binary values; `null` counts 0. Doubles
  that are not finite numbers: `writeDataPoint(): doubles are finite numbers`.
- `writeDataPoint` is fire-and-forget in every SDK: it checks the point synchronously (TypeScript
  throws a `TypeError` as workerd does; the other languages raise their invalid-request error
  with the same message), then sends it without waiting. Points written in the same turn are sent
  together (at most 250 per request). Failed sends are logged, never raised. `flush()` waits for
  everything sent so far (opngw's; Cloudflare has none). In isolates every invocation has its
  own dataset object whose sends go to `ctx.waitUntil`; points beyond 250 in one invocation are
  dropped with a logged warning, as Cloudflare drops them. Isolate datasets carry
  `[Symbol.for("opngw.analytics_engine")] = true` and `withContext(ctx)`, which the isolate's
  entry module uses.
- Stored rows: `data_points (dataset, timestamp` (Unix milliseconds, set by the proxy)`, index1,
  blob1…blob20, double1…double20)`; missing blobs are `""`, missing doubles `0`. Sampling is
  never applied: `_sample_interval` is always 1.
- SDK shape: `analyticsEngine(name)` (TypeScript, `env.<NAME>` in isolates), `Env.AnalyticsEngine`
  (Go, .NET), `env.analytics_engine` (Python), `Env::analytics_engine` (Rust),
  `env.analyticsEngine` (Java); methods `writeDataPoint` / `WriteDataPoint` /
  `write_data_point` and `flush` / `Flush` / `FlushAsync`.
- Dev runtimes accept the kind (`dataset` defaults to the binding's name), answer the write call
  with the same checks and keep the rows in `state.sqlite`, table `data_points` as above, so a
  local query can read them; they do not serve the SQL API.

