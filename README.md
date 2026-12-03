# opngw SDKs

Client libraries for applications that run on [opngw](https://opngw.com): bindings to the data
services of their environment, and **Strata**, the opngw ORM.

| Language | Package | Folder | Status |
| --- | --- | --- | --- |
| TypeScript / JavaScript | `@opngw/sdk` | [`js/sdk`](js/sdk) | 0.1 |
| TypeScript / JavaScript | `@opngw/strata` | [`js/strata`](js/strata) | 0.1 |
| Go | `github.com/benouarets-dev/opngw-sdk/go` | [`go/`](go) | planned |

Python, Rust, .NET and Java follow the Go SDK, organized like the TypeScript one.

## Bindings in one example

```ts
import { env } from "@opngw/sdk"

const carts = await env.cache.prepare("select * from carts where id = ?").bind(id).all() // SQLite, like D1
await env.files.put(`receipts/${id}.pdf`, body) // bucket, like R2
const pool = new pg.Pool({ connectionString: (await env.db.info()).connectionString }) // PostgreSQL, like Hyperdrive
```

The runner injects `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS` into every component; the SDK speaks
the bindings RPC (version 1) of [ADR-0083](docs/contract.md) to the shared bindings proxy of the
host. Outside opngw the same binding names point at local resources (a SQLite file, a PostgreSQL
URL, an in-memory bucket).

## Layout

```
docs/          the bindings RPC contract as the SDKs use it
js/            pnpm workspace: sdk (@opngw/sdk) and strata (@opngw/strata)
go/            Go SDK and Strata codegen (next)
scripts/       check.sh, the gate before every commit
```

## Development

```sh
scripts/check.sh            # install, prettier, eslint, typecheck, tests, build, gitleaks
cd js && pnpm test          # tests only
```

`check.sh` starts a throwaway `pgvector/pgvector:pg18` container (port 55433) for the PostgreSQL
integration tests when Docker is reachable and removes it afterwards.

## License

AGPL-3.0-only, like opngw.
