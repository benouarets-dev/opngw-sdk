# opngw SDK for Go (planned)

Nothing to import yet. The Go module `github.com/benouarets-dev/opngw-sdk/go` comes next, after the
TypeScript packages, and follows the same bindings RPC contract (ADR-0083, version 1):

- `opngw.Env()` built from `OPNGW_BINDINGS_URL` and `OPNGW_BINDINGS`, with explicit configuration
  for local development;
- a SQLite binding with `Prepare(sql).Bind(…).All/First/Run` and `Batch`, a bucket binding
  (`Get/Put/Head/List/Delete` with `io.Reader` bodies) and a PostgreSQL binding that hands pgx a
  connection string;
- **Strata codegen for Go** (in [opngw-strata](https://github.com/benouarets-dev/opngw-strata)): the TypeScript schema stays the source of truth; a generator emits typed
  Go models and query functions (pgx for PostgreSQL, the SQLite binding for SQLite) that use the same
  migrations. This is what Manduo's Go API needs.
