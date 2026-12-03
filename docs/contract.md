# Bindings RPC, version 1, as the SDKs use it

The authoritative contract is ADR-0083 ("SDK endpoint (bindings RPC, version 1)") in the opngw
repository. This page records how the SDKs read it, and what they assume where the ADR is silent.
In the TypeScript SDK the whole contract lives in `js/sdk/src/transport.ts`.

## Discovery

- Components receive `OPNGW_BINDINGS_URL` (`http://opngw-bindings`) and
  `OPNGW_BINDINGS` (`{"<name>": {"kind": "sqlite" | "bucket" | "postgres"}}`).
- `GET /v1/bindings` → `{"version": 1, "bindings": {"<name>": {"kind": "…"}}}`; `loadEnv()` uses
  it when `OPNGW_BINDINGS` is missing.
- The SDK sends no credentials; the proxy knows the caller by its network.

## SQLite

`POST /v1/sqlite/{name}/query` with `{"sql", "params"}` for one statement or
`{"batch": [{"sql", "params"}, …]}` (one transaction) → `{"results": [{"columns", "rows",
"meta": {"changes", "last_row_id", "duration_ms"}}]}`.

Parameters: `null`, numbers, strings, `{"blob": "<base64>"}`. The SDK sends booleans as `0`/`1`
and bigints outside the safe range as exact JSON numbers.

## Buckets

- `GET|HEAD|PUT|DELETE /v1/buckets/{name}/objects/{key}`; the SDK percent-encodes the key per
  segment and keeps `/` as a separator.
- `GET` answers `206` with `content-range` for a `Range` request.
- `PUT` sends `content-type` and streams the body (chunked when the length is unknown) → `{"key",
  "size", "etag"}`.
- `GET /v1/buckets/{name}/objects?prefix=&delimiter=&cursor=&limit=` → `{"objects": [{"key",
  "size", "etag", "uploaded"}], "prefixes", "truncated", "cursor"}`.
- **Assumption, not in v1 yet:** custom metadata travels as `x-opngw-meta-<name>` request and
  response headers. A proxy without support ignores them, so `customMetadata` comes back empty.

## PostgreSQL

`GET /v1/postgres/{name}?role=app|owner` → `{"connection_string", "host", "port", "database",
"user", "password"}`. The SDK caches the answer per role.

## Errors

`{"error": {"code", "message"}}` maps to typed errors:

| Status / code | Error |
| --- | --- |
| `400 invalid` | `InvalidRequestError` |
| `404 not_found` | `BindingNotFoundError`; for bucket objects `null` or `NotFoundError` |
| `409 wrong_kind` | `WrongKindError` |
| `413 too_large` | `TooLargeError` |
| `502 unavailable`, network failure | `UnavailableError` |
| `504 timeout`, `408 timeout` | `TimeoutError` |
| any other code on a SQLite call | `SqliteError` (passed through from ADR-0064) |
| anything else | `OpngwError` |

Every error carries `code` and `status`.
