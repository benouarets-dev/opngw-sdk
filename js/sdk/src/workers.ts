/**
 * `@opngw/sdk/workers`: the classes of workerd's `cloudflare:workers` module, typed with this
 * SDK's structural types, for Durable Objects (opngw ADR-0091) and JS RPC in isolates.
 *
 * ```ts
 * import { DurableObject } from "@opngw/sdk/workers"
 * export class ChatRoom extends DurableObject<Env> { … }
 * ```
 *
 * The classes are workerd's own (re-exported, not wrapped), so the runtime recognizes them. This
 * module imports `cloudflare:workers` and therefore only loads inside workerd (opngw's isolates,
 * wrangler) or in a bundle that keeps `cloudflare:workers` external (esbuild
 * `--external:cloudflare:workers`, which wrangler does by itself); in Node use the main entry,
 * which never imports it. Importing from `cloudflare:workers` directly with
 * `@cloudflare/workers-types` works just as well.
 *
 * Cloudflare's `WorkflowEntrypoint` is deliberately missing: opngw's workflow engine (ADR-0087)
 * calls workflows written with the `WorkflowEntrypoint` of `@opngw/sdk`.
 */
import {
  DurableObject as WorkerdDurableObject,
  RpcTarget as WorkerdRpcTarget,
  WorkerEntrypoint as WorkerdWorkerEntrypoint,
} from "cloudflare:workers"
import type { AlarmInvocationInfo, DurableObjectState } from "./durable-objects.js"
import type { ExecutionContext } from "./invocations.js"

/** The shape of workerd's `DurableObject` class. */
declare abstract class DurableObjectClass<Env = unknown> {
  protected ctx: DurableObjectState
  protected env: Env
  constructor(ctx: DurableObjectState, env: Env)
  fetch?(request: Request): Response | Promise<Response>
  alarm?(alarmInfo?: AlarmInvocationInfo): void | Promise<void>
  webSocketMessage?(ws: WebSocket, message: string | ArrayBuffer): void | Promise<void>
  webSocketClose?(
    ws: WebSocket,
    code: number,
    reason: string,
    wasClean: boolean,
  ): void | Promise<void>
  webSocketError?(ws: WebSocket, error: unknown): void | Promise<void>
}

/** The shape of workerd's `WorkerEntrypoint` class (a named entrypoint with RPC methods). */
declare abstract class WorkerEntrypointClass<Env = unknown> {
  protected ctx: ExecutionContext
  protected env: Env
  constructor(ctx: ExecutionContext, env: Env)
  fetch?(request: Request): Response | Promise<Response>
}

/** The shape of workerd's `RpcTarget` class (objects passed by reference over JS RPC). */
// eslint-disable-next-line @typescript-eslint/no-extraneous-class -- a marker base class
declare abstract class RpcTargetClass {}

/**
 * The base class of a Durable Object: `ctx` (`DurableObjectState`: `id`, `storage` with `sql`
 * and alarms, `acceptWebSocket`, …) and `env`; optional `fetch`, `alarm` and the WebSocket
 * handlers. Public methods are callable over JS RPC from stubs.
 */
export const DurableObject = WorkerdDurableObject as typeof DurableObjectClass
export type DurableObject<Env = unknown> = DurableObjectClass<Env>

/** The base class of a named entrypoint whose public methods are callable over JS RPC. */
export const WorkerEntrypoint = WorkerdWorkerEntrypoint as typeof WorkerEntrypointClass
export type WorkerEntrypoint<Env = unknown> = WorkerEntrypointClass<Env>

/** The base class of objects passed by reference over JS RPC. */
export const RpcTarget = WorkerdRpcTarget as typeof RpcTargetClass
export type RpcTarget = RpcTargetClass
