# Bindings RPC, version 1, as the SDKs use it

The authoritative contract is ADR-0083 ("SDK endpoint (bindings RPC, version 1)", section
Decision) in the opngw repository. This page records how the SDKs read it and where they still
differ. The whole contract lives in one place per SDK: `js/sdk/src/transport.ts` for TypeScript;
`transport.go` (HTTP and errors) with `sqlite.go`, `bucket.go` and `postgres.go` for Go.

## Discovery

- Components receive `OPNGW_BINDINGS_URL` (`http://opngw-bindings`) and
  `OPNGW_BINDINGS` (`{"<name>": {"kind": "sqlite" | "bucket" | "postgres"}}`). PostgreSQL entries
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
  TypeScript returns the strings (`meta.last_row_id` is `number | string`). The local
  `node:sqlite` executor and the mock proxy (`@opngw/sdk/testing`) answer the same way.
- `exec()` / `Exec` split SQL text at top-level semicolons and send one batch.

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

## Errors

`{"error": {"code", "message"}}`; the code is also in the header `x-opngw-error`, which is all a
`HEAD` answer carries.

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
| `413 too_large` | `TooLargeError` | `ErrTooLarge` |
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

`integration/contract_test.go` (Go) and `js/sdk/test/contract.test.ts` (TypeScript) check the
points above against a real proxy: opngw-agent's test-only RPC server
(`scripts/bindings-rpc-test-server.sh` there; the server exists only in the agent's test binary)
in front of a real storage node and database node. Set `OPNGW_SDK_TEST_RPC_URL` (or run
`scripts/contract-tests.sh <url>`); without it they are skipped.
