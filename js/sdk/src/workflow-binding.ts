/**
 * Workflow bindings (opngw ADR-0091): start and steer instances of a workflow of the same
 * application and environment from code, shaped like Cloudflare Workflows' binding (`create`,
 * `createBatch`, `get`, and an instance with `status`, `pause`, `resume`, `terminate`,
 * `restart`, `sendEvent`). Writing the workflow itself is `WorkflowEntrypoint` (workflows.ts).
 */
import { InstanceExistsError, InvalidRequestError, TooLargeError } from "./errors.js"

/** Longest instance id (Cloudflare's limit). */
export const WORKFLOW_MAX_ID = 100
/** Most instances `createBatch` takes at once. */
export const WORKFLOW_MAX_BATCH = 100
/** Largest params, event payload or output as JSON. */
export const WORKFLOW_MAX_JSON = 1 << 20
/** Longest event type. */
export const WORKFLOW_MAX_EVENT_TYPE = 256

/** Instance statuses in Cloudflare's words; a status this SDK does not know is `unknown`. */
export type InstanceStatusName =
  | "queued"
  | "running"
  | "paused"
  | "errored"
  | "terminated"
  | "complete"
  | "waiting"
  | "waitingForPause"
  | "unknown"

const STATUSES: ReadonlySet<string> = new Set([
  "queued",
  "running",
  "paused",
  "errored",
  "terminated",
  "complete",
  "waiting",
  "waitingForPause",
])

/** What `status()` returns (Cloudflare's `InstanceStatus`). */
export interface InstanceStatus {
  status: InstanceStatusName
  /** The workflow's result, once it is complete. */
  output?: unknown
  /** Why it failed, once it errored. */
  error?: { name: string; message: string }
}

/** Options of `create`, like Cloudflare's `WorkflowInstanceCreateOptions`. */
export interface WorkflowInstanceCreateOptions<P = unknown> {
  /** 1–100 characters of `[A-Za-z0-9_-]`, not starting with `-`; default the engine's UUID. */
  id?: string
  /** The instance's params (JSON, at most 1 MiB), `event.payload` in `run`. */
  params?: P
}

/** An event for an instance waiting in `step.waitForEvent`. */
export interface WorkflowInstanceEvent {
  /** The type `waitForEvent` waits for (1–256 characters). */
  type: string
  /** Any JSON value, at most 1 MiB. */
  payload?: unknown
}

/** The steering calls of an instance. */
export type WorkflowAction = "pause" | "resume" | "terminate" | "restart"

/** `{"id", "status"}` as the RPC answers create and the steering calls. */
export interface WireInstance {
  id: string
  status: string
}

/** `GET …/instances/{id}`. */
export interface WireInstanceStatus extends WireInstance {
  output?: unknown
  error?: { name: string; message: string }
}

/** The calls behind a workflow binding: the bindings RPC, or a test double. */
export interface WorkflowBackend {
  create(body: { id?: string; params?: unknown }): Promise<WireInstance>
  status(id: string): Promise<WireInstanceStatus>
  action(id: string, action: WorkflowAction): Promise<WireInstance>
  event(id: string, event: WorkflowInstanceEvent): Promise<void>
}

const ID = /^[A-Za-z0-9_][A-Za-z0-9_-]{0,99}$/

/** Whether `id` can be an instance's id: 1–100 of `[A-Za-z0-9_-]`, not starting with `-`. */
export function isWorkflowInstanceId(id: unknown): id is string {
  return typeof id === "string" && ID.test(id)
}

function checkId(id: unknown): string {
  if (!isWorkflowInstanceId(id)) {
    throw new InvalidRequestError(
      "invalid",
      "an instance id has 1–100 characters of [A-Za-z0-9_-] and does not start with -",
    )
  }
  return id
}

const encoder = new TextEncoder()

/** Checks that `value` is JSON of at most 1 MiB. */
function checkJson(value: unknown, what: string): void {
  let text: string | undefined
  try {
    text = JSON.stringify(value)
  } catch (cause) {
    throw new InvalidRequestError("invalid", `${what} is not JSON`, 0, { cause })
  }
  if (text !== undefined && encoder.encode(text).length > WORKFLOW_MAX_JSON) {
    throw new TooLargeError("too_large", `${what} has at most 1 MiB as JSON`)
  }
}

function statusName(status: unknown): InstanceStatusName {
  return typeof status === "string" && STATUSES.has(status)
    ? (status as InstanceStatusName)
    : "unknown"
}

/** An instance of a workflow, like Cloudflare's `WorkflowInstance`. */
export class WorkflowInstance {
  readonly id: string
  private readonly backend: WorkflowBackend

  constructor(id: string, backend: WorkflowBackend) {
    this.id = id
    this.backend = backend
  }

  /** The instance's status, with its output once complete and its error once errored. */
  async status(): Promise<InstanceStatus> {
    const wire = await this.backend.status(this.id)
    return {
      status: statusName(wire.status),
      ...(wire.output !== undefined && wire.output !== null ? { output: wire.output } : {}),
      ...(wire.error ? { error: { name: wire.error.name, message: wire.error.message } } : {}),
    }
  }

  /**
   * Pauses the instance: the engine does not call it until `resume` (a call in flight finishes
   * first, `waitingForPause`). Throws `InstanceFinishedError` once it has ended.
   */
  async pause(): Promise<void> {
    await this.backend.action(this.id, "pause")
  }

  /** Resumes a paused instance. Throws `InstanceFinishedError` once it has ended. */
  async resume(): Promise<void> {
    await this.backend.action(this.id, "resume")
  }

  /** Ends the instance as `terminated`. */
  async terminate(): Promise<void> {
    await this.backend.action(this.id, "terminate")
  }

  /**
   * Starts the instance again with its params, dropping its steps and events (also once it has
   * ended). Throws `InstanceBusyError` while a call of the engine holds it.
   */
  async restart(): Promise<void> {
    await this.backend.action(this.id, "restart")
  }

  /** Delivers an event to `step.waitForEvent(…, { type })`; kept until a step waits for it. */
  async sendEvent(event: WorkflowInstanceEvent): Promise<void> {
    if (
      typeof event?.type !== "string" ||
      event.type.trim() === "" ||
      encoder.encode(event.type).length > WORKFLOW_MAX_EVENT_TYPE
    ) {
      throw new InvalidRequestError("invalid", "an event's type has 1–256 characters")
    }
    if (event.payload !== undefined) checkJson(event.payload, "an event's payload")
    await this.backend.event(
      this.id,
      event.payload === undefined
        ? { type: event.type }
        : { type: event.type, payload: event.payload },
    )
  }
}

/** A workflow binding (`kind: workflow`), like Cloudflare's `Workflow`. */
export class WorkflowBinding<P = unknown> {
  readonly kind = "workflow" as const
  readonly name: string
  private readonly backend: WorkflowBackend

  constructor(name: string, backend: WorkflowBackend) {
    this.name = name
    this.backend = backend
  }

  private body(options: WorkflowInstanceCreateOptions<P> | undefined): {
    id?: string
    params?: unknown
  } {
    const body: { id?: string; params?: unknown } = {}
    if (options?.id !== undefined) body.id = checkId(options.id)
    if (options?.params !== undefined) {
      checkJson(options.params, "params")
      body.params = options.params
    }
    return body
  }

  /**
   * Starts an instance (with the engine's UUID as its id unless `id` is given). Throws
   * `InstanceExistsError` when the id is taken, `WorkflowNotFoundError` when no live deployment
   * has the workflow.
   */
  async create(options?: WorkflowInstanceCreateOptions<P>): Promise<WorkflowInstance> {
    const created = await this.backend.create(this.body(options))
    return new WorkflowInstance(created.id, this.backend)
  }

  /**
   * Starts up to 100 instances, one after another. Like Cloudflare's, it is idempotent: an id
   * that exists already gives a handle to that instance instead of an error.
   */
  async createBatch(batch: WorkflowInstanceCreateOptions<P>[]): Promise<WorkflowInstance[]> {
    if (batch.length > WORKFLOW_MAX_BATCH) {
      throw new InvalidRequestError("invalid", "createBatch takes at most 100 instances")
    }
    const bodies = batch.map((options) => this.body(options))
    const instances: WorkflowInstance[] = []
    for (const body of bodies) {
      try {
        const created = await this.backend.create(body)
        instances.push(new WorkflowInstance(created.id, this.backend))
      } catch (error) {
        if (!(error instanceof InstanceExistsError) || body.id === undefined) throw error
        instances.push(new WorkflowInstance(body.id, this.backend))
      }
    }
    return instances
  }

  /** The instance of that id; throws `InstanceNotFoundError` when there is none. */
  async get(id: string): Promise<WorkflowInstance> {
    checkId(id)
    const found = await this.backend.status(id)
    return new WorkflowInstance(found.id || id, this.backend)
  }
}
