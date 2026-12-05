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
import { DurableObjectClient } from "./durable-objects.js"
import { ConfigurationError } from "./errors.js"
import { KvNamespace } from "./kv.js"
import { VectorizeIndex } from "./vectorize.js"
import { ImagesBinding } from "./images.js"
import { PostgresBinding, type PostgresConnectionInfo } from "./postgres.js"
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
    query: (statements, session) => rpc.sqliteQuery(env.name, statements, session),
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

/** `kind: vectorize` (opngw ADR-0126): `env.<name>.query(vector)` like Cloudflare Vectorize. */
export function vectorize(env: WrappedEnv): VectorizeIndex {
  const rpc = rpcOf(env)
  return new VectorizeIndex(env.name, {
    call: (op, body) => rpc.vectorizeCall(env.name, op, body),
    describe: () => rpc.vectorizeDescribe(env.name),
  })
}

/** `kind: images` (opngw ADR-0131): `env.<name>.input(stream)` like Cloudflare's images binding. */
export function images(env: WrappedEnv): ImagesBinding {
  const rpc = rpcOf(env)
  return new ImagesBinding(env.name, {
    info: (image) => rpc.imagesInfo(env.name, image),
    transform: (options, image, draws) => rpc.imagesTransform(env.name, options, image, draws),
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
 * `kind: durable_object` of a namespace whose class runs in a class host (`runtime: container`,
 * opngw ADR-0121 §6): the same client as in containers, over the environment's socket. Inner
 * bindings: `rpc`, `name`, and the texts `class_name` and `unique_key`. Nothing random and no I/O
 * happens while it is built (workerd runs entrypoints in global scope).
 */
export function durable_object(
  env: WrappedEnv & { class_name?: string; unique_key?: string },
): DurableObjectClient {
  return new DurableObjectClient(
    env.name,
    { class_name: env.class_name, unique_key: env.unique_key, runtime: "container" },
    () => rpcOf(env),
  )
}

/** workerd's hyperdrive binding (open-source workerd, ADR-0121 §11). */
interface Hyperdrive {
  readonly connectionString: string
  readonly host: string
  readonly port: number
  readonly user: string
  readonly password: string
  readonly database: string
  connect(): unknown
}

/**
 * `kind: postgres` (ADR-0121 §11): `info(role)` over the bindings RPC as in containers, and, when
 * the runner gave the binding workerd's `hyperdrive` inner binding, Hyperdrive's
 * `connectionString`, `host`, `port`, `user`, `password`, `database` and `connect()` for the
 * application role, read lazily (workerd forbids random values in global scope, where entrypoints
 * run), and `owner()` with the same values for the owner role. Drivers that use
 * `cloudflare:sockets` (`pg`, `postgres`) connect with the connection string; the proxy pools
 * the connections.
 */
export function postgres(env: WrappedEnv & { hyperdrive?: Hyperdrive }): PostgresBinding & {
  readonly connectionString: string
  readonly host: string
  readonly port: number
  readonly user: string
  readonly password: string
  readonly database: string
  connect(): unknown
  owner(): Promise<PostgresConnectionInfo>
} {
  const rpc = rpcOf(env)
  const binding = new PostgresBinding(env.name, (role) => rpc.postgres(env.name, role))
  const hyperdrive = (): Hyperdrive => {
    if (!env.hyperdrive) {
      throw new ConfigurationError(
        "not_configured",
        `binding ${env.name}: this isolate has no PostgreSQL connection (the runner gave no hyperdrive binding); info() still works`,
      )
    }
    return env.hyperdrive
  }
  return Object.defineProperties(binding, {
    connectionString: { get: () => hyperdrive().connectionString, enumerable: true },
    host: { get: () => hyperdrive().host, enumerable: true },
    port: { get: () => hyperdrive().port, enumerable: true },
    user: { get: () => hyperdrive().user, enumerable: true },
    password: { get: () => hyperdrive().password, enumerable: true },
    database: { get: () => hyperdrive().database, enumerable: true },
    connect: { value: () => hyperdrive().connect() },
    owner: {
      value: async (): Promise<PostgresConnectionInfo> => {
        const h = hyperdrive()
        const owner = await rpc.postgres(env.name, "owner")
        const host = h.host
        const port = h.port
        return {
          connectionString: `postgresql://${encodeURIComponent(owner.user)}:${encodeURIComponent(owner.password)}@${host}:${port}/${encodeURIComponent(owner.database)}?sslmode=disable`,
          host,
          port,
          user: owner.user,
          password: owner.password,
          database: owner.database,
        }
      },
    },
  }) as ReturnType<typeof postgres>
}
