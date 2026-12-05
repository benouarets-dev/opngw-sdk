# Opngw.Sdk — the opngw SDK for .NET

An application's bindings on [opngw](https://opngw.com) from C# and every other .NET language:
SQLite (D1), buckets (R2), KV, queues, workflows, email, Vectorize, images, browsers and Durable
Objects through opngw's bindings proxy, plus workflows, invocations (cron, queues, workflows,
email) and the identity verifier. The same features as the TypeScript, Go, Python, Rust and Java
SDKs (opngw ADR-0132), with a Task-based async API.

Requires .NET 8 or later.

| Package | Contents |
| --- | --- |
| `Opngw.Sdk` | Bindings, workflows, invocations, email, Durable Object clients, identity |
| `Opngw.Sdk.AspNetCore` | Invocations as ASP.NET Core middleware |
| `Opngw.Sdk.Objects` | Durable Object classes in a class host (SQLite storage) |
| `Opngw.Sdk.Dev` | A local opngw for development and tests |

License: AGPL-3.0-only.
