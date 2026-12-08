# Realtime changes: contract vectors

Shared test vectors of the parity feature `realtime-changes` (opngw ADR-0170 §1, §4, §7). Every
SDK runs every file here against its `RealtimeClient` with a fake socket, a fake scheduler and a
fixed clock; none of them needs a server. The server frames are those of opngw's realtime
listener (`crates/opngw-control/src/realtime_changes/{protocol,socket}.rs`; the lifecycle frames
are the ones `@supabase/realtime-js` 2.x sends, recorded in
`crates/opngw-control/tests/realtime_changes/checks/socket.rs`).

`changes-token.json` is of another kind: the bindings RPC call of `createChangesToken` (below).

## The client the vectors describe

- **URL:** `<url>` without a trailing `/`, plus `/websocket` unless it already ends so, plus
  `?apikey=<api_key>&vsn=<vsn>` (`&` when the URL has a query). `vsn` defaults to `2.0.0`
  (JSON arrays `[join_ref, ref, topic, event, payload]`); `1.0.0` is JSON objects
  `{join_ref, ref, topic, event, payload}`. Text frames only.
- **Refs:** one counter per client, starting at 1, sent as strings, incremented by every frame
  the client sends (join, heartbeat, access_token, leave), across sockets. A join's `join_ref`
  is its own `ref`; later frames of the channel carry that `join_ref`; heartbeats carry `null`.
- **Join:** topic `realtime:<name>`, event `phx_join`, payload
  `{config: {postgres_changes: [{event, schema, table?, filter?}], opngw?: {database?, after?}},
  access_token?}`. A binding defaults to `event: "*"`, `schema: "public"`; `table` and `filter`
  only when given. `config.opngw` only when the channel names a database or has a cursor
  (`after` = the channel's cursor). `access_token` only when the client has a token.
- **Cursor:** starts as the channel's `after` option; every `postgres_changes` frame of the
  current join with a string `data.cursor` sets it (also when no binding matches); `system
  refetch` with any `reason` but `truncate` clears it.
- **Routing:** the join reply's `response.postgres_changes[i].id` is the id of the channel's
  binding `i`. A `postgres_changes {ids, data}` calls the callback of every binding whose id is
  in `ids`, in binding order. Frames whose `join_ref` is not null and not the channel's current
  join's are ignored.
- **DatabaseChange** (ADR-0128's type) from `data`: `cursor`, `type`, `schema`, `table`,
  `commit_timestamp`, `record`, `old_record` as they are; `database` = the channel's `database`
  option or `""`; `id` = `<database>:<cursor>`, or the cursor without a database; `engine` =
  `postgres` when the cursor has a `-`, else `sqlite`; `primary_key` = null (realtime events do
  not carry it); `too_large` only when `data.too_large` is true. `columns` and `errors` are
  dropped.
- **Statuses** (subscribe callback): `SUBSCRIBED` on an ok join reply; `CHANNEL_ERROR` with
  error `{kind, message}` on an error join reply (`kind` = the reason up to the first `:`,
  `message` = the whole reason); `CLOSED` after a leave reply, an unsubscribe without an open
  join, `disconnect`, a server `phx_close` (error kind = the code of the channel's last `system`
  notice, or `closed` without one) and a fatal socket close (error kind of the close).
- **Rejoin** (timer `rejoin:<name>`, the channel's backoff): after an error join reply with
  kind `rate_limited` or `unavailable`; after `phx_close` whose kind is `identity_changed`,
  `checks_behind` or `unavailable`, or `token_expired` when the client has `getAccessToken`.
  Other kinds end the channel; `subscribe()` again starts it anew.
- **Backoff:** delays 1000, 2000, 5000, 10000 ms, then 10000. The socket's count restarts when a
  socket opens, a channel's when its join succeeds.
- **Socket close** (by the server or a failed connect, which counts as 1006): an error output
  `{kind, code, fatal}` with kind `heartbeat_timeout` (4000), `kicked` (4001, fatal),
  `key_rotated` (4003, fatal), `slow_consumer` (4008), `join_timeout` (4009), else
  `connection_lost`. Fatal: every open channel gets `CLOSED` with that kind, no reconnect. Not
  fatal: channels leaving are `CLOSED`, the others rejoin once a new socket opens (timer
  `reconnect`, the socket's backoff), each with its cursor. No reconnect without channels.
- **Heartbeat** (timer `heartbeat`, 25000 ms, armed when a socket opens and after each beat):
  `[null, ref, "phoenix", "heartbeat", {}]`; when the previous beat has no reply yet, the client
  outputs error `heartbeat_timeout` (not fatal, no code), closes the socket with 1000 and
  reconnects.
- **Tokens:** a static `accessToken`, or `getAccessToken` (output `token_request` each time it is
  asked): asked before every connect, by the timer `refresh` (the JWT's `exp` minus 60 s minus
  now, at least 0; only for tokens with `exp`) and on `system token_expired` (one request at a
  time). `setAuth(token)` and a new token from `getAccessToken` send
  `access_token {access_token}` on every joined channel (with its `join_ref`); the same token is
  not sent again.
- **Unsubscribe:** with an open join, `phx_leave {}` and `CLOSED` on its reply; otherwise
  `CLOSED` at once. **Disconnect:** closes the socket with 1000, cancels every timer, `CLOSED`
  for every channel, in subscribe order.

## Format

```jsonc
{
  "name": "…", "description": "…",
  "client": {
    "url": "wss://api.example.com/realtime/v1", "api_key": "rtpk_…", "vsn": "1.0.0" | "2.0.0",
    "access_token": "…",          // optional: a static token
    "token_source": ["…", …],     // optional: getAccessToken answers these in turn (then null)
    "now_ms": 1767225600000       // optional: the client's clock (fixed)
  },
  "channels": [{"name": "…", "database": "…"?, "after": "…"?, "bindings": [{event, schema, table, filter?}]}],
  "steps": [{"op": "…", …}, …]
}
```

Before the steps, the runner creates the client, then each channel with
`client.channel(name, {database, after})`, registers one `postgres_changes` callback per binding
(in order; binding index = position) and one `system` callback. Every callback appends an
**output** to one ordered log:

| output | fields |
|---|---|
| `change` | `channel`, `binding` (index), `change` (the DatabaseChange as JSON: the eleven fields, plus `too_large: true` only when set; no `webhook`) |
| `system` | `channel`, `payload` (the notice as received) |
| `status` | `channel`, `status`, `error` (`{kind, message}`, absent without an error) |
| `error` | `kind`, `code` (close code or null), `fatal` (the client's error callback) |
| `token_request` | (getAccessToken was called) |

Steps:

| op | fields | meaning |
|---|---|---|
| `subscribe` / `unsubscribe` | `channel` | call it on that channel (the subscribe callback logs `status`) |
| `set_auth` | `token` | `client.setAuth(token)` |
| `disconnect` | | `client.disconnect()` |
| `expect_connect` | `url` | the client asked the socket factory for this URL (consumes one) |
| `open` | | the socket of the last connect opens (Go/Python: the dial returns) |
| `close` | `code`, `reason` | the server or the network closes that socket; before `open`, the connect fails (1006) |
| `expect_closed` | `code` | the client closed its socket with this code |
| `expect_send` | `frame` | the next frame the client sent, decoded with the vector's vsn (1.0.0: an object, 2.0.0: an array of five, checked), equals `frame` as JSON |
| `receive` | `frame` or `text` | the server sends it: `text` as is, `frame` encoded with the vector's vsn |
| `expect` | `output` | the next output of the log matches |
| `expect_cursor` | `channel`, `cursor` | the channel's cursor (null: none) |
| `expect_timer` | `timer`, `delay_ms` | a timer of that kind is pending with that delay |
| `expect_no_timer` | `timer` | no timer of that kind is pending |
| `fire` | `timer` | run the pending timer of that kind (it is no longer pending) |
| `expect_idle` | | nothing sent, no output and no connect left unconsumed |

Matching: `frame` and `change` compare as JSON values, exactly (object key order aside). Other
outputs match when every field the step names is equal; objects inside them (`payload`,
`error`) match the same way, by the fields named. After the last step nothing sent, no output
and no connect may be left unconsumed.

Runners wait for asynchronous work before each `expect*` (the token callback, a dial, a loop
goroutine): until the expected item exists, or, for `expect_no_timer` and `expect_idle`, until
the client is quiet. The fake scheduler keeps one pending timer per kind (a new one of the same
kind replaces it; a cancelled one is no longer pending); timer kinds are `heartbeat`,
`reconnect`, `refresh` and `rejoin:<channel>`.

## changes-token.json

`cases[]`: `input` (`claims`, `ttl` optional) is what the application passes to
`createChangesToken`; `request` is the bindings RPC call the binding must make (`body` compared
as JSON; no `ttl` key when none was given); `response` is the fake proxy's answer; `result` the
value the call returns (`token`, `expires_at`, `public_key`), or `error` (`code`, `status`) the
SDK's error.

## Runners

- TypeScript: `js/sdk/test/realtime-changes.test.ts`
- Go: `realtime_changes_test.go`
- Python: `python/tests/test_realtime_changes.py`
- Rust: `rust/tests/realtime_changes.rs` (and `create_changes_token_vectors` in `rust/tests/realtime.rs`)
- C#: `dotnet/tests/Opngw.Sdk.Tests/RealtimeChangesTests.cs`
- Java: `java/sdk/src/test/java/com/opngw/sdk/RealtimeChangesTest.java`
