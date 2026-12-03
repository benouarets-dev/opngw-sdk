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
  keeps them as strings in `Row.Values` and reads them exactly in `Row.Scan` into integers.
- `exec()` / `Exec` split SQL text at top-level semicolons and send one batch.

## Buckets

- `GET|HEAD|PUT|DELETE /v1/buckets/{name}/objects/{key}`: the key is percent-encoded per segment
  and `/` stays a separator (the proxy decodes the whole rest); 1–1024 bytes. Go encodes every
  byte but RFC 3986's unreserved characters.
- `GET` streams the body with `content-type`, `content-length`, `etag` (quoted), `last-modified`,
  `cache-control`, `content-encoding`, `content-disposition`, `content-language`. `Range` → `206`
  with `content-range`; an unsatisfiable range → `416 range_not_satisfiable` with
  `content-range: bytes */<size>`. `if-match` → `412 precondition_failed`, `if-none-match` →
  `304`. `HEAD`: the same headers, no body.
- `PUT` (≤ 5 GiB) with `content-type` and the other headers above → `{"key", "size", "etag"}`;
  with `content-length` in one request, without it (chunked) the proxy stores a long body in
  parts of 8 MiB.
- `DELETE` → `204`, also for a missing object.
- Custom metadata: `x-opngw-meta-<name>` request headers on `PUT` (at most 2 KiB together),
  returned on `GET` and `HEAD`. Names come back in lower case.
- `GET /v1/buckets/{name}/objects?prefix=&delimiter=&cursor=&limit=` (limit 1–1000, default 1000)
  → `{"objects": [{"key", "size", "etag", "uploaded"}], "prefixes", "truncated", "cursor"}`;
  `uploaded` is ISO 8601 in UTC with milliseconds, `cursor` is `null` unless `truncated`. Entity
  tags in JSON carry no quotes.

## PostgreSQL

`GET /v1/postgres/{name}?role=app|owner` → `{"connection_string", "host", "port", "database",
"user", "password"}` (standalone databases only). The SDKs cache the answer per role. Go builds
the application role's connection string from `OPNGW_BINDINGS` and the password variable without
a call when both are there (always so for an own instance), and keeps the proxy's string only when
it parses back to the same user and password (otherwise it builds an escaped one).

## Errors

`{"error": {"code", "message"}}`; the code is also in the header `x-opngw-error`, which is all a
`HEAD` answer carries.

| Status / code | TypeScript | Go (`errors.Is`) |
| --- | --- | --- |
| `400 invalid` | `InvalidRequestError` | `ErrInvalid` |
| `404 binding_not_found` | see below | `ErrBindingNotFound` |
| `404 object_not_found` | `null` from `get`/`head` | `ErrObjectNotFound` |
| `404 unknown_call`, `405 method_not_allowed` | `OpngwError` | `*Error` with the code |
| `409 wrong_kind` | `WrongKindError` | `ErrWrongKind` |
| `412 precondition_failed` | `OpngwError` | `ErrPreconditionFailed` |
| `304` (if-none-match) | — | `ErrNotModified` |
| `413 too_large` | `TooLargeError` | `ErrTooLarge` |
| `416 range_not_satisfiable` | `OpngwError` | `ErrRangeNotSatisfiable` (`Error.Size`) |
| `502 unavailable`, network failure | `UnavailableError` | `ErrUnavailable` |
| `504 timeout`, `408 timeout`, deadline | `TimeoutError` | `ErrTimeout` (and `context.DeadlineExceeded`) |
| `400 sql` and other codes on a SQLite call | `SqliteError` | `ErrSQLite` |

Every error carries `code` and `status`. Both SDKs still accept the code `not_found` of proxies
before ADR-0083's codes: on an object call it means the object unless the message names the
binding, elsewhere the binding.

**Open in TypeScript:** `transport.ts` predates the final codes. It knows `not_found` but not
`binding_not_found` / `object_not_found`, so a `GET` on a missing bucket binding returns `null`
like a missing object, and other calls raise a plain `OpngwError` (or `SqliteError`) instead of
`BindingNotFoundError`; it sends no `if-match` / `if-none-match` and has no typed errors for 412
and 416. The Go SDK follows the ADR.
