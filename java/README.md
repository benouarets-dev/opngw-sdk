# com.opngw:sdk — the opngw SDK for Java

An application's bindings on [opngw](https://opngw.com) from Java 21 and later: SQLite (D1),
buckets (R2), KV, queues, workflows, email, Vectorize, images, browsers and Durable Objects
through opngw's bindings proxy, plus workflows, invocations (cron, queues, workflows, email) and
the identity verifier. The same features as the TypeScript, Go, Python, Rust and .NET SDKs (opngw
ADR-0132).

Calls block and are built for virtual threads: run them on
`Executors.newVirtualThreadPerTaskExecutor()` (or wrap one in `CompletableFuture.supplyAsync`)
when you want concurrency.

| Artifact | Contents |
| --- | --- |
| `com.opngw:sdk` | Bindings, workflows, invocations, email, Durable Object clients, identity; no dependencies |
| `com.opngw:sdk-servlet` | Invocations as a Jakarta Servlet filter |
| `com.opngw:sdk-objects` | Durable Object classes in a class host (SQLite storage) |
| `com.opngw:sdk-dev` | A local opngw for development and tests |

License: AGPL-3.0-only.
