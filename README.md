# opngw SDKs

Client libraries for applications that run on [opngw](https://opngw.com): bindings to the data
services of their environment. **Strata**, the opngw ORM, has its own repository and package:
[opngw-strata](https://github.com/benouarets-dev/opngw-strata) (`@opngw/strata`).

| Language | Package | Folder | Status |
| --- | --- | --- | --- |
| TypeScript / JavaScript | `@opngw/sdk` | [`js/sdk`](js/sdk) | 0.1 |
| Go | `github.com/benouarets-dev/opngw-sdk` (package `opngw`) | repository root | 0.1 |

Python, Rust, .NET and Java follow, organized like the TypeScript and Go SDKs.

The runner injects `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` into every component; the SDKs speak
the bindings RPC (version 1) of opngw's ADR-0083 ([as the SDKs read it](docs/contract.md)) to
the shared bindings proxy of the host. Outside opngw the same binding names point at local
resources (a PostgreSQL URL, a database node's query API; in TypeScript also a SQLite file and an
in-memory bucket).

## TypeScript

```ts
import { env } from "@opngw/sdk"

const carts = await env.cache.prepare("select * from carts where id = ?").bind(id).all() // SQLite, like D1
await env.files.put(`receipts/${id}.pdf`, body) // bucket, like R2
const pool = new pg.Pool({ connectionString: (await env.db.info()).connectionString }) // PostgreSQL, like Hyperdrive
```

Durable Objects (opngw ADR-0091) run in isolates: the SDK types workerd's namespace binding
(`DurableObjectNamespace<ChatRoom>`) and `@opngw/sdk/workers` re-exports its `DurableObject`
class; containers get `unsupported_in_containers`. See [`js/sdk`](js/sdk/README.md).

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

jobs, err := env.Queue("jobs") // like Cloudflare Queues
id, err := jobs.Send(ctx, map[string]int{"order": 7}, nil)

checkout, err := env.Workflow("checkout") // like a Cloudflare Workflows binding (ADR-0091)
instance, err := checkout.Create(ctx, &opngw.WorkflowCreateOptions{ID: "order-7", Params: order})
status, err := instance.Status(ctx) // status.Status, status.Output; Pause/Resume/Terminate/Restart/SendEvent

_, err = env.DurableObject("rooms") // errors.Is(err, opngw.ErrUnsupported): Durable Objects live in isolates (ADR-0091)

payments, err := env.Service("payments") // like a Workers service binding
req, _ := http.NewRequestWithContext(ctx, "POST", "http://payments/charges", body)
res, err := payments.Do(req)               // or payments.Client(), or as an http.RoundTripper

// Cron fires and durable workflows (POST /.opngw/v1/…, token-checked), the rest to the app:
http.ListenAndServe(":8080", &opngw.Invocations{
	Scheduled: func(ctx context.Context, c opngw.ScheduledController) error { return cleanUp(ctx) },
	Queue: func(ctx context.Context, b *opngw.MessageBatch) error { return ship(ctx, b) }, // triggers.queues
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
- **Locally:** `opngw.New(opngw.Options{Bindings: …})`, or `OPNGW_BINDINGS` entries with
  `"connectionString"` (PostgreSQL), `"queryUrl"` and `"token"` (SQLite through a database
  node's query API) or `"target"` (a service binding to a local server).
- Go code runs in containers; isolates (opngw ADR-0086) run JavaScript, TypeScript and Wasm with
  the TypeScript SDK.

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
err = q.WithTenant(ctx, orgID, func(q *db.Queries) error { … }) // RLS on PostgreSQL
```

Values are stored as Strata's TypeScript runtime stores them (booleans 0/1 and ISO 8601
timestamps on SQLite), so both read the same tables; tenancy works like `db.withTenant`
(filters, filled-in tenant column, `set_config('app.tenant_id', …, true)` for the row-level
security of Strata's migrations). Type mapping and design:
[docs/go.md in opngw-strata](https://github.com/benouarets-dev/opngw-strata/blob/main/docs/go.md).
`integration/testschema` holds code Strata generated, run against SQLite (modernc.org/sqlite),
the SQLite binding (contract tests) and PostgreSQL.

## Layout

```
*.go, go.mod   Go SDK: the module github.com/benouarets-dev/opngw-sdk (package opngw)
strata/        Go runtime of the code Strata generates (package strata, same module)
docs/          the bindings RPC contract as the SDKs use it
js/            pnpm workspace: sdk (@opngw/sdk)
integration/   Go integration tests against real services (own module, pgx, modernc SQLite)
scripts/       check.sh (the gate before every commit), publish.sh (release fallback),
               modzip (own Go module: builds the Go module zip like the Go proxy)
```

The Go module is the repository root. Its zip (what `go get` downloads) holds only Go sources,
`go.mod`, `README.md` and `LICENSE`: `js/`, `docs/`, `integration/` and `scripts/` carry a
`go.mod` of their own, which leaves them out of the module; dotfiles are `export-ignore` in
`.gitattributes`. `scripts/check.sh` builds the zip like the Go proxy and fails on anything else.

## Development

```sh
scripts/check.sh            # Go: gofmt, vet, tests, staticcheck, integration, module zip;
                            # JS: install, prettier, eslint, typecheck, tests, build; gitleaks
go test ./...               # Go tests only
cd js && pnpm test          # JS tests only
```

The PostgreSQL integration tests run when `OPNGW_SDK_TEST_PG_URL` is set or
`~/.config/opngw-dev-pg-url` holds a URL; `OPNGW_SKIP_PG=1` skips them.

## Release

One tag `vX.Y.Z` releases both SDKs with the same version: `@opngw/sdk` on npm and the Go module
(whose version is the tag itself). `@opngw/strata` is released on its own.

1. Raise `version` in `js/sdk/package.json` (`X.Y.Z`, or `X.Y.Z-beta.N` for a beta) and commit.
2. Run `scripts/check.sh`, then tag and push: `git tag -a vX.Y.Z -m "opngw SDK X.Y.Z"`,
   `git push origin vX.Y.Z`.
3. The workflow `.github/workflows/release.yml` checks the tag against `js/sdk/package.json`, runs
   `go vet` and `go test`, the gate, and `npm publish --access public --provenance` for `js/sdk`
   under the dist-tag `latest`, or `beta` for a prerelease. It authenticates with npm trusted
   publishing (OIDC, no stored token); the secret `NPM_TOKEN` is only a fallback. Last, it asks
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

Fallback from a machine: `scripts/publish.sh` (gate, `npm publish`, local tag; no provenance).
`OPNGW_PUBLISH_DRY_RUN=1 scripts/publish.sh` shows what would be published. Pushing the tag
publishes the Go module.

## License

AGPL-3.0-only, like opngw.
