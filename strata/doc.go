// Package strata is the Go runtime of the code that Strata, the opngw ORM
// (https://github.com/benouarets-dev/opngw-strata), generates from a schema written in
// TypeScript:
//
//	strata generate go --out ./db --package db
//
// writes db/strata_gen.go with a struct per table, typed columns, insert and update types and a
// Queries type whose tables have Get, First, List, Count, Page (cursor pagination), Insert,
// Upsert, Update, UpdateWhere, Delete and DeleteWhere. Relations of the schema load with
// <Table>Rel.<Name>.With (one query per relation and level) and join with [Query.JoinRel];
// [Select] maps the columns of a join into a struct of your own; a [Batch] runs statements
// atomically. Search columns (tsvector in the schema) are a [Search] of the typed columns:
// [Search.Match], [Search.Rank] and [Search.Headline] search text with web search syntax on
// PostgreSQL (a generated tsvector column) and SQLite (an FTS5 table kept in sync by triggers)
// alike. Vector columns (pgvector, PostgreSQL only) are []float32: [CosineDistance],
// [L2Distance], [InnerProduct] and [L1Distance] are Select fields and ORDER BY terms (ascending is
// nearest first), and the schema's vector indexes are a [VectorIndex] each. This package runs
// them on
//
//   - the SQLite binding of the opngw SDK ([NewSQLite], D1-like, every call one transaction), or
//   - a database/sql handle for PostgreSQL ([NewSQL] with [Postgres]; pgx's stdlib driver, also
//     through the SDK's PostgreSQL binding, opngw.Postgres.Open) or for SQLite ([SQLite]).
//
// Values are stored the way the TypeScript side of Strata stores them, so both read and write
// the same tables: booleans as 0/1 and timestamps as ISO 8601 text (UTC, milliseconds) on SQLite,
// JSON as text, vectors in pgvector's text form.
//
// Tenancy works like Strata's db.withTenant: inside [DB.WithTenant] reads, updates and deletes
// of tables with a tenant column are filtered by it, inserts fill it in, and writes to another
// tenant fail with [ErrTenant]. On PostgreSQL the function runs in a transaction that sets
// app.tenant_id (set_config(…, true)), so the row-level security policy of Strata's
// migrations (FORCE ROW LEVEL SECURITY) applies as well.
//
// The package uses the standard library and the opngw package only.
package strata
