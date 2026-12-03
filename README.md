# opngw SDKs

Client libraries for applications that run on [opngw](https://opngw.com): bindings to the data
services of their environment. **Strata**, the opngw ORM, has its own repository and package:
[opngw-strata](https://github.com/benouarets-dev/opngw-strata) (`@opngw/strata`).

| Language | Package | Folder | Status |
| --- | --- | --- | --- |
| TypeScript / JavaScript | `@opngw/sdk` | [`js/sdk`](js/sdk) | 0.1 |
| Go | `github.com/benouarets-dev/opngw-sdk` (package `opngw`) | repository root | in development |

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
*.go, go.mod   Go SDK: the module github.com/benouarets-dev/opngw-sdk (package opngw)
docs/          the bindings RPC contract as the SDKs use it
js/            pnpm workspace: sdk (@opngw/sdk)
scripts/       check.sh (the gate before every commit), publish.sh (release fallback), Go tools
```

The Go module is the repository root, so `go get github.com/benouarets-dev/opngw-sdk` imports
`opngw "github.com/benouarets-dev/opngw-sdk"`. Its zip holds only Go sources, `go.mod`, `README.md`
and `LICENSE`: `js/`, `docs/` and `scripts/` carry a `go.mod` of their own (which leaves them out
of the module), dotfiles are `export-ignore` in `.gitattributes`, and `scripts/check.sh` builds the
zip like the Go proxy (`scripts/modzip`) and fails on anything else.

**Strata codegen for Go** comes in [opngw-strata](https://github.com/benouarets-dev/opngw-strata):
the TypeScript schema stays the source of truth; a generator emits typed Go models and query
functions (pgx for PostgreSQL, this module's SQLite binding for SQLite) on the same migrations.

## Development

```sh
scripts/check.sh            # install, prettier, eslint, typecheck, tests, build, gitleaks
cd js && pnpm test          # tests only
```

## Release

`@opngw/sdk` is released on its own, independently of `@opngw/strata`:

1. Raise `version` in `js/sdk/package.json` (`X.Y.Z`, or `X.Y.Z-beta.N` for a beta) and commit.
2. Run `scripts/check.sh`, then tag and push: `git tag -a vX.Y.Z -m "@opngw/sdk X.Y.Z"`,
   `git push origin vX.Y.Z`.
3. The workflow `.github/workflows/release.yml` runs the gate and
   `npm publish --access public --provenance` for `js/sdk` under the dist-tag `latest`, or `beta`
   for a prerelease. It authenticates with npm trusted publishing (OIDC, no stored token); the secret `NPM_TOKEN`
   is only a fallback.

One-time setup on npm (needs the `opngw` npm organization, 2FA and npm >= 11.15): publish the first
version from a machine with `scripts/publish.sh` (trusted publishing needs an existing package),
then trust this workflow:

```sh
npm trust github @opngw/sdk --repo benouarets-dev/opngw-sdk --file release.yml --allow-publish
```

Fallback from a machine: `scripts/publish.sh` (gate, `npm publish`, local tag; no provenance).
`OPNGW_PUBLISH_DRY_RUN=1 scripts/publish.sh` shows what would be published. The same tag `vX.Y.Z`
is the version of the Go module (the repository root).

## License

AGPL-3.0-only, like opngw.
