// Package opngw is the Go client for applications that run on opngw (https://opngw.com): the
// bindings to the data services of their environment, over the bindings RPC, version 1 (opngw
// ADR-0083; docs/contract.md in the repository).
//
// The runner injects OPNGW_BINDINGS_URL and OPNGW_BINDINGS into every component; [FromEnv]
// reads them and hands out the bindings by name:
//
//   - [Env.SQLite]: a SQLite database, like Cloudflare D1 (Prepare, Bind, All, First, Run, Batch
//     in one transaction, Exec);
//   - [Env.Bucket]: an object bucket, like Cloudflare R2 (Get with ranges and conditions, Head,
//     Put from an io.Reader, Delete, List);
//   - [Env.Postgres]: a PostgreSQL database, like Hyperdrive: the connection values for a native
//     driver, through the host's pooling proxy;
//   - [Env.Service]: another application's component, like a Workers service binding
//     ([Service.Do], an http.RoundTripper);
//   - [Env.Workflow]: instances of a workflow of the same application, started and steered from
//     code like a Cloudflare Workflows binding ([WorkflowBinding.Create], [WorkflowInstance]).
//
// [Env.DurableObject] is the client of a Durable Object namespace (opngw ADR-0091, ADR-0121),
// whether its class runs in an isolate or in a class host: ids by name ([DurableObjectNamespace.IDFromName]),
// [DurableObjectStub.Call] for RPC and [DurableObjectStub.Fetch]. Classes written in Go live in
// the module github.com/benouarets-dev/opngw-sdk/objects and are served by [Invocations.Objects].
//
// [Invocations] answers the calls opngw makes to a component (opngw ADR-0087): cron fires
// (Scheduled), queue batches ([MessageBatch]), received mail ([EmailMessage], ADR-0111) and
// durable workflows ([Workflow], with [Do], [Step.Sleep], [Step.SleepUntil] and
// [WaitForEvent], like Cloudflare Workflows), checking OPNGW_INVOCATION_TOKEN.
//
// Every call takes a context. Errors are *[Error] values with the RPC code and HTTP status;
// match their category with errors.Is and the Err… sentinels (ErrObjectNotFound, ErrSQLite, …).
//
// The package strata of this module (github.com/benouarets-dev/opngw-sdk/strata) runs the Go
// code that Strata, the opngw ORM, generates from its TypeScript schema.
//
// The module has no dependencies. Outside opngw, configure bindings with [New] and
// [Options.Bindings], or OPNGW_BINDINGS entries with a connectionString (PostgreSQL) or a
// queryUrl and token (SQLite through a database node's query API).
package opngw
