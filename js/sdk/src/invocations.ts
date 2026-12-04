/**
 * The calls opngw makes to a component (opngw ADR-0087, ADR-0090, ADR-0111): cron fires
 * (`POST /.opngw/v1/scheduled`), workflow calls (`POST /.opngw/v1/workflow`), queue batches
 * (`POST /.opngw/v1/queue`) and received mail (`POST /.opngw/v1/email`). The runner sends them to the component's own
 * port, never through a route, with `authorization: Bearer $OPNGW_INVOCATION_TOKEN`; requests
 * through public routes never carry the token.
 *
 * In an isolate the runner's entry module answers these paths itself and calls the main
 * module's `scheduled(controller, env, ctx)`, `workflow(body, env, ctx)` and
 * `queue(batch, env, ctx)` and `email(message, env, ctx)`, as on Workers. In a
 * container, {@link handleOpngw}, {@link withOpngw} or {@link opngwMiddleware} answer them.
 */
import type { IncomingMessage, ServerResponse } from "node:http"
import { EMAIL_PATH, emailMessage, type ForwardableEmailMessage } from "./email.js"
import { env as defaultEnv } from "./env.js"
import { messageBatch, type MessageBatch } from "./queue.js"
import { workflowHandler, type WorkflowClass } from "./workflows.js"

/** Path of a cron fire. */
export const SCHEDULED_PATH = "/.opngw/v1/scheduled"
/** Path of a workflow call. */
export const WORKFLOW_PATH = "/.opngw/v1/workflow"
/** Path of a queue batch (ADR-0090). */
export const QUEUE_PATH = "/.opngw/v1/queue"
export { EMAIL_PATH }
/** The root of the object protocol a class host serves (ADR-0121 §4). */
export const OBJECTS_PATH = "/.opngw/v1/objects"
/** The variable that holds the invocation token. */
export const TOKEN_VARIABLE = "OPNGW_INVOCATION_TOKEN"
/** The largest body of an invocation, in each direction. */
export const MAX_INVOCATION_BODY = 1 << 20

/** A cron fire, like `ScheduledController` on Workers. */
export interface ScheduledController {
  /** The trigger's expression, e.g. `"*\/15 * * * *"`. */
  readonly cron: string
  /** The minute the fire was due, in milliseconds since the epoch. */
  readonly scheduledTime: number
  /** Accepted for Workers compatibility; a failed fire is never retried on opngw. */
  noRetry(): void
}

/** What a handler may do beyond its answer, like `ExecutionContext` on Workers. */
export interface ExecutionContext {
  /** Keeps the call open until `promise` settles (invocations answer after it). */
  waitUntil(promise: Promise<unknown>): void
  /** Accepted for Workers compatibility; does nothing. */
  passThroughOnException(): void
}

/** A `scheduled` handler, as on Workers. */
export type ScheduledHandler<E = unknown> = (
  controller: ScheduledController,
  env: E,
  ctx: ExecutionContext,
) => unknown

/** A workflow handler: takes a call's body and returns its answer (see `workflows`). */
export type WorkflowCallHandler<E = unknown> = (
  body: Record<string, unknown>,
  env: E,
  ctx: ExecutionContext,
) => unknown

/** A `queue` handler, as on Workers: acknowledge or retry messages of the batch. */
export type QueueHandler<E = unknown, B = unknown> = (
  batch: MessageBatch<B>,
  env: E,
  ctx: ExecutionContext,
) => unknown

/**
 * An `email` handler, as on Workers (ADR-0111 §6): reject, forward or reply to a received
 * message. A throw is a temporary failure (the sender delivers again, so a handler may see a
 * message more than once).
 */
export type EmailHandler<E = unknown> = (
  message: ForwardableEmailMessage,
  env: E,
  ctx: ExecutionContext,
) => unknown

/** A `fetch` handler, as on Workers. */
export type FetchHandler<E = unknown> = (
  request: Request,
  env: E,
  ctx: ExecutionContext,
) => Response | Promise<Response>

/**
 * A module's default export, as on Workers: `export default { fetch, scheduled, queue, email,
 * workflow }`.
 */
export interface ExportedHandler<E = unknown> {
  fetch?: FetchHandler<E>
  scheduled?: ScheduledHandler<E>
  queue?: QueueHandler<E>
  email?: EmailHandler<E>
  workflow?: WorkflowCallHandler<E>
}

export interface InvocationOptions<E = unknown> {
  /** Called for cron fires. */
  scheduled?: ScheduledHandler<E> | undefined
  /**
   * The component's workflow class (a `WorkflowEntrypoint`), or several by workflow name; the SDK
   * replays and answers each call.
   */
  workflows?: WorkflowClass<E> | Record<string, WorkflowClass<E>> | undefined
  /** A lower-level workflow handler: gets the call's body, its result is the answer. */
  workflow?: WorkflowCallHandler<E> | undefined
  /** Called for batches of the queues this component consumes (`triggers.queues`, ADR-0090). */
  queue?: QueueHandler<E> | undefined
  /** Called for received mail (`triggers.email: true`, ADR-0111 §6). */
  email?: EmailHandler<E> | undefined
  /**
   * Durable Object classes this component hosts (ADR-0121): `{ Counter }`, classes extending
   * `DurableObject` of `@opngw/sdk/objects` (Node only; import it so the host is available). The
   * object protocol under `/.opngw/v1/objects` is answered with the token; without the token
   * those paths are the application's.
   */
  objects?: Record<string, new (ctx: never, env: never) => object> | undefined
  /** The `env` handlers get; default the SDK's `env` (the environment's bindings). */
  env?: E
  /** The expected token; default `process.env.OPNGW_INVOCATION_TOKEN` at the time of the call. */
  token?: string
}

function problem(status: number, code: string, message: string): Response {
  return Response.json({ error: { code, message } }, { status })
}

const encoder = new TextEncoder()

/** Compares two strings in time that depends only on their lengths. */
export function sameToken(a: string, b: string): boolean {
  const x = encoder.encode(a)
  const y = encoder.encode(b)
  let diff = x.length ^ y.length
  const n = Math.max(x.length, y.length)
  for (let i = 0; i < n; i++) diff |= (x[i] ?? 0) ^ (y[i] ?? 0)
  return diff === 0
}

function processToken(): string | undefined {
  const proc = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process
  return proc?.env?.[TOKEN_VARIABLE]
}

/** Error text for an answer, at most 4 KiB like the runner keeps. */
export function errorText(error: unknown): string {
  const message = error instanceof Error ? error.message : String(error)
  return message.slice(0, 4096)
}

/**
 * The invocation kind of a request (`scheduled`, `workflow`, `queue`, `email`), or `null` for any
 * other.
 */
export function invocationKind(
  request: Request,
): "scheduled" | "workflow" | "queue" | "email" | null {
  if (request.method !== "POST") return null
  const path = new URL(request.url).pathname
  if (path === SCHEDULED_PATH) return "scheduled"
  if (path === WORKFLOW_PATH) return "workflow"
  if (path === QUEUE_PATH) return "queue"
  if (path === EMAIL_PATH) return "email"
  return null
}

/** Whether a path is under the object protocol's root. */
function isObjectsPath(path: string): boolean {
  return path === OBJECTS_PATH || path.startsWith(`${OBJECTS_PATH}/`)
}

function validToken(request: Request, expected: string | undefined): boolean {
  const token = expected ?? processToken()
  const given = request.headers.get("authorization") ?? ""
  return !!token && sameToken(given, `Bearer ${token}`)
}

interface ObjectHostLike {
  handle(request: Request): Promise<Response>
}

const hosts = new WeakMap<object, ObjectHostLike>()

/** The class host of a set of classes, built by `@opngw/sdk/objects` (which registers itself). */
function objectHostOf(classes: Record<string, unknown>, env: unknown): ObjectHostLike {
  let host = hosts.get(classes)
  if (!host) {
    const factory = (globalThis as Record<symbol, unknown>)[Symbol.for("opngw.objectHost")]
    if (typeof factory !== "function") {
      return {
        handle: () =>
          Promise.resolve(
            problem(
              500,
              "not_configured",
              "Durable Object classes need @opngw/sdk/objects (import DurableObject from it)",
            ),
          ),
      }
    }
    host = (factory as (c: unknown, o: unknown) => ObjectHostLike)(
      classes,
      env === undefined ? {} : { env },
    )
    hosts.set(classes, host)
  }
  return host
}

/** An execution context whose promises are awaited before the invocation answers. */
function context(): { ctx: ExecutionContext; settle: () => Promise<void> } {
  const pending: Promise<unknown>[] = []
  return {
    ctx: {
      waitUntil(promise) {
        pending.push(promise)
      },
      passThroughOnException() {},
    },
    async settle() {
      // Promises added while settling are awaited too.
      for (let i = 0; i < pending.length; i++) await pending[i]
    },
  }
}

async function readBody(request: Request): Promise<Record<string, unknown> | Response> {
  let text: string
  try {
    text = await request.text()
  } catch {
    return problem(400, "bad_request", "the body could not be read")
  }
  if (encoder.encode(text).length > MAX_INVOCATION_BODY) {
    return problem(413, "too_large", "the body is larger than 1 MiB")
  }
  let body: unknown
  try {
    body = JSON.parse(text)
  } catch {
    return problem(400, "bad_request", "the body is not JSON")
  }
  if (body === null || typeof body !== "object" || Array.isArray(body)) {
    return problem(400, "bad_request", "the body is not a JSON object")
  }
  return body as Record<string, unknown>
}

/**
 * Answers opngw's invocations: `POST /.opngw/v1/scheduled` calls `options.scheduled`,
 * `POST /.opngw/v1/workflow` runs `options.workflows` (or calls `options.workflow`),
 * `POST /.opngw/v1/queue` calls `options.queue` and `POST /.opngw/v1/email` calls
 * `options.email` and answers with its reject, forwards and reply. Returns `null` for every other request,
 * which the application answers itself.
 *
 * The bearer token is compared in constant time with `OPNGW_INVOCATION_TOKEN`; a missing or
 * wrong one (or no token configured) is `401`. A handler that throws is `500` with the error's
 * message, a missing handler `501`. A cron fire answers `200 {"ok": true}` once the handler and
 * everything it passed to `ctx.waitUntil` are done.
 *
 * ```ts
 * Bun.serve({
 *   fetch: async (request) =>
 *     (await handleOpngw(request, { scheduled: async (controller) => cleanUp(controller.cron) })) ??
 *     app.fetch(request),
 * })
 * ```
 */
export async function handleOpngw<E = typeof defaultEnv>(
  request: Request,
  options: InvocationOptions<E> = {},
): Promise<Response | null> {
  if (options.objects && isObjectsPath(new URL(request.url).pathname)) {
    if (!validToken(request, options.token)) return null
    return objectHostOf(options.objects, options.env).handle(request)
  }
  const kind = invocationKind(request)
  if (!kind) return null
  if (!validToken(request, options.token)) {
    return problem(401, "unauthorized", "the invocation token is missing or wrong")
  }
  const body = await readBody(request)
  if (body instanceof Response) return body
  const env = (options.env ?? defaultEnv) as E
  const { ctx, settle } = context()
  try {
    if (kind === "scheduled") {
      if (!options.scheduled) {
        return problem(501, "no_handler", "this component has no scheduled handler")
      }
      const controller: ScheduledController = {
        cron: typeof body.cron === "string" ? body.cron : "",
        scheduledTime: typeof body.scheduled_time === "number" ? body.scheduled_time : Date.now(),
        noRetry() {},
      }
      await options.scheduled(controller, env, ctx)
      await settle()
      return Response.json({ ok: true })
    }
    if (kind === "queue") {
      const handler = options.queue
      if (!handler) {
        return problem(501, "no_handler", "this component has no queue handler")
      }
      // Messages acknowledged before a throw stay acknowledged; the rest is retried.
      const { batch, answer } = messageBatch(body)
      try {
        await handler(batch, env, ctx)
        await settle()
      } catch (error) {
        return Response.json({ ...answer(true), error: errorText(error) })
      }
      return Response.json(answer(false))
    }
    if (kind === "email") {
      if (!options.email) {
        return problem(501, "no_handler", "this component has no email handler")
      }
      const { message, answer } = emailMessage(body)
      await options.email(message, env, ctx)
      await settle()
      return Response.json(await answer())
    }
    const workflow =
      options.workflow ?? (options.workflows ? workflowHandler(options.workflows) : undefined)
    if (!workflow) {
      return problem(501, "no_handler", "this component has no workflow handler")
    }
    const answer = await workflow(body, env, ctx)
    await settle()
    return Response.json(answer)
  } catch (error) {
    return problem(500, "failed", errorText(error))
  }
}

/**
 * Serves a Workers-style module (`{ fetch, scheduled, queue, email, workflow }`) in a container: the
 * returned function answers opngw's invocations with the module's handlers and passes every
 * other request to its `fetch`. For `Bun.serve`, `Deno.serve` and other fetch-style servers.
 *
 * ```ts
 * import worker from "./worker.js"
 * Bun.serve({ port: 8080, fetch: withOpngw(worker) })
 * ```
 */
export function withOpngw<E = typeof defaultEnv>(
  handler: ExportedHandler<E>,
  options: Omit<InvocationOptions<E>, "scheduled" | "workflow" | "queue" | "email"> = {},
): (request: Request) => Promise<Response> {
  return async (request) => {
    const answer = await handleOpngw(request, {
      ...options,
      scheduled: handler.scheduled?.bind(handler),
      workflow: handler.workflow?.bind(handler),
      queue: handler.queue?.bind(handler),
      email: handler.email?.bind(handler),
    })
    if (answer) return answer
    if (!handler.fetch) return problem(501, "no_handler", "this component has no fetch handler")
    const env = (options.env ?? defaultEnv) as E
    const ctx: ExecutionContext = {
      waitUntil(promise) {
        promise.catch(() => undefined)
      },
      passThroughOnException() {},
    }
    return handler.fetch(request, env, ctx)
  }
}

/**
 * The same as {@link handleOpngw} for `node:http` servers and Express: answers opngw's
 * invocations and calls `next()` for every other request.
 *
 * ```ts
 * app.use(opngwMiddleware({ scheduled: async (controller) => cleanUp(controller.cron) }))
 * // or: createServer((req, res) => opngw(req, res, () => app(req, res)))
 * ```
 */
export function opngwMiddleware<E = typeof defaultEnv>(
  options: InvocationOptions<E> = {},
): (req: IncomingMessage, res: ServerResponse, next?: (error?: unknown) => void) => void {
  return (req, res, next) => {
    const path = (req.url ?? "/").split("?")[0] ?? "/"
    if (options.objects && isObjectsPath(path)) {
      void answerObjects(req, res, options).then(
        (answered) => {
          if (!answered) {
            if (next) next()
            else {
              res.statusCode = 404
              res.end()
            }
          }
        },
        (error: unknown) => {
          if (next) next(error)
          else {
            res.statusCode = 500
            res.end()
          }
        },
      )
      return
    }
    if (
      req.method !== "POST" ||
      (path !== SCHEDULED_PATH &&
        path !== WORKFLOW_PATH &&
        path !== QUEUE_PATH &&
        path !== EMAIL_PATH)
    ) {
      if (next) next()
      else {
        res.statusCode = 404
        res.end()
      }
      return
    }
    void answerNode(req, res, options).catch((error: unknown) => {
      if (next) next(error)
      else {
        res.statusCode = 500
        res.end()
      }
    })
  }
}

/** The object protocol on `node:http`: the request streams in, the answer streams out. */
async function answerObjects<E>(
  req: IncomingMessage,
  res: ServerResponse,
  options: InvocationOptions<E>,
): Promise<boolean> {
  const headers = new Headers()
  for (const [name, value] of Object.entries(req.headers)) {
    if (value === undefined) continue
    for (const v of Array.isArray(value) ? value : [value]) headers.append(name, v)
  }
  const method = req.method ?? "GET"
  const init: RequestInit & { duplex?: "half" } = { method, headers }
  if (method !== "GET" && method !== "HEAD") {
    init.body = new ReadableStream<Uint8Array>({
      start(controller) {
        req.on("data", (chunk: Uint8Array | string) =>
          controller.enqueue(typeof chunk === "string" ? encoder.encode(chunk) : chunk),
        )
        req.on("end", () => controller.close())
        req.on("error", (error) => controller.error(error))
      },
    })
    init.duplex = "half"
  }
  const request = new Request(new URL(req.url ?? "/", "http://localhost"), init)
  const answer = await handleOpngw(request, options)
  if (!answer) return false
  res.statusCode = answer.status
  answer.headers.forEach((value, name) => res.setHeader(name, value))
  if (answer.body) {
    for await (const chunk of answer.body as unknown as AsyncIterable<Uint8Array>) res.write(chunk)
  }
  res.end()
  return true
}

async function answerNode<E>(
  req: IncomingMessage,
  res: ServerResponse,
  options: InvocationOptions<E>,
): Promise<void> {
  const chunks: Uint8Array[] = []
  let size = 0
  for await (const chunk of req as AsyncIterable<Uint8Array | string>) {
    const bytes = typeof chunk === "string" ? encoder.encode(chunk) : chunk
    size += bytes.length
    // One byte over the limit is enough for the handler to refuse it.
    if (size <= MAX_INVOCATION_BODY + 1) chunks.push(bytes)
  }
  const headers = new Headers()
  for (const [name, value] of Object.entries(req.headers)) {
    if (value === undefined) continue
    for (const v of Array.isArray(value) ? value : [value]) headers.append(name, v)
  }
  const body = new Uint8Array(Math.min(size, MAX_INVOCATION_BODY + 1))
  let offset = 0
  for (const chunk of chunks) {
    const part = chunk.subarray(0, body.length - offset)
    body.set(part, offset)
    offset += part.length
  }
  const request = new Request(new URL(req.url ?? "/", "http://localhost"), {
    method: "POST",
    headers,
    body,
  })
  const answer = (await handleOpngw(request, options))!
  res.statusCode = answer.status
  answer.headers.forEach((value, name) => res.setHeader(name, value))
  res.end(new Uint8Array(await answer.arrayBuffer()))
}
