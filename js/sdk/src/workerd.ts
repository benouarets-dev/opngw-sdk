/**
 * The bindings module of opngw's isolate hosts (opngw ADR-0086). The runner loads this file's
 * self-contained build (`dist/workerd-bindings.js`) into workerd as the internal module
 * `opngw:bindings`; each binding of an isolate is a wrapped binding whose entrypoint is the
 * binding's kind. workerd passes the environment's bindings socket as `rpc` and the binding's
 * name, and the isolate's `env.<name>` is what the entrypoint returns: the same objects the SDK
 * builds in a container, so `env.cache.prepare(…)` (D1-like) and `env.files.get(…)` (R2-like)
 * work without importing anything.
 */
import { BucketBinding, rpcBucketBackend } from "./bucket.js"
import { ConfigurationError } from "./errors.js"
import { KvNamespace } from "./kv.js"
import { QueueBinding } from "./queue.js"
import { ServiceBinding } from "./service.js"
import { SqliteBinding } from "./sqlite.js"
import { BindingsRpc } from "./transport.js"
import { WorkflowBinding } from "./workflow-binding.js"

/** The inner bindings workerd hands to an entrypoint. */
export interface WrappedEnv {
  /** The environment's socket of the bindings proxy (a service binding). */
  rpc: { fetch(input: string, init?: RequestInit): Promise<Response> }
  /** The binding's name. */
  name: string
}

/** The SDK endpoint's base URL; the socket ignores the host, the proxy expects this name. */
const BASE = "http://opngw-bindings"

function rpcOf(env: WrappedEnv): BindingsRpc {
  return new BindingsRpc(BASE, (input, init) => env.rpc.fetch(input, init))
}

/** `kind: sqlite`. */
export function sqlite(env: WrappedEnv): SqliteBinding {
  const rpc = rpcOf(env)
  return new SqliteBinding(env.name, {
    query: (statements) => rpc.sqliteQuery(env.name, statements),
  })
}

/** `kind: bucket`. */
export function bucket(env: WrappedEnv): BucketBinding {
  return new BucketBinding(env.name, rpcBucketBackend(rpcOf(env), env.name))
}

/** `kind: service` (opngw ADR-0087): `env.<name>.fetch(request)` to another application. */
export function service(env: WrappedEnv): ServiceBinding {
  const rpc = rpcOf(env)
  return new ServiceBinding(env.name, (path, init) => rpc.service(env.name, path, init))
}

/** `kind: kv` (opngw ADR-0090): `env.<name>.get(key)` like Workers KV. */
export function kv(env: WrappedEnv): KvNamespace {
  const rpc = rpcOf(env)
  return new KvNamespace(env.name, {
    get: (k, ttl) => rpc.kvGet(env.name, k, ttl),
    put: (k, v, o) => rpc.kvPut(env.name, k, v, o),
    delete: (k) => rpc.kvDelete(env.name, k),
    list: (o) => rpc.kvList(env.name, o),
  })
}

/** `kind: queue` (opngw ADR-0090): `env.<name>.send(body)` like Cloudflare Queues. */
export function queue(env: WrappedEnv): QueueBinding {
  const rpc = rpcOf(env)
  return new QueueBinding(env.name, {
    send: (m) => rpc.queueSend(env.name, m),
    pull: (o) => rpc.queuePull(env.name, o),
    ack: (r) => rpc.queueAck(env.name, r),
  })
}

/**
 * `kind: workflow` (opngw ADR-0091): `env.<name>.create({ params })` like Cloudflare Workflows'
 * binding, for a workflow of the same application and environment.
 */
export function workflow(env: WrappedEnv): WorkflowBinding {
  const rpc = rpcOf(env)
  return new WorkflowBinding(env.name, {
    create: (b) => rpc.workflowCreate(env.name, b),
    status: (id) => rpc.workflowStatus(env.name, id),
    action: (id, a) => rpc.workflowAction(env.name, id, a),
    event: (id, e) => rpc.workflowEvent(env.name, id, e),
  })
}

/**
 * `kind: postgres`: not available in isolates yet (it needs a socket binding with `connect()`);
 * every use but `kind` and `name` throws `unsupported_in_isolates`.
 */
export function postgres(env: WrappedEnv): object {
  const fail = (): never => {
    throw new ConfigurationError(
      "unsupported_in_isolates",
      `binding ${env.name}: PostgreSQL bindings are not available in isolates yet (opngw ADR-0086); use a container component`,
    )
  }
  return new Proxy(
    { kind: "postgres", name: env.name },
    {
      get(target, prop) {
        if (prop === "kind" || prop === "name") return target[prop]
        if (typeof prop === "symbol" || prop === "then" || prop === "toJSON") return undefined
        return fail()
      },
    },
  )
}
