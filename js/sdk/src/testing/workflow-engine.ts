/**
 * A local stand-in for opngw's workflow engine (opngw ADR-0087, `workflows.rs` in the control
 * plane) for tests: it keeps the instance's steps, calls the workflow the way the engine does
 * (replay plus new work), applies the answer's `next` (sleeps, waits, retries with backoff) and
 * runs on a virtual clock, so a test sees a workflow through to its end in milliseconds.
 */
import { runWorkflow, type WorkflowAnswer, type WorkflowBackoff } from "../workflows.js"

export type WorkflowInstanceStatus =
  | "queued"
  | "running"
  | "sleeping"
  | "waiting"
  | "retrying"
  | "paused"
  | "complete"
  | "errored"
  | "terminated"

/** A clock the engine shares with others (the dev runtime's): time in ms since the epoch. */
export interface WorkflowClock {
  now(): number
  /** Moves the clock forward to `ms` (a real clock ignores it). */
  set(ms: number): void
}

export interface TestWorkflowStep {
  name: string
  status: "complete" | "failed" | "sleeping" | "waiting"
  output?: unknown
  error?: string
  attempts: number
}

/** One call as the engine sends it; answers like the component would (status and JSON body). */
export type WorkflowCaller = (
  body: Record<string, unknown>,
) => Promise<{ status: number; body: unknown }>

export interface WorkflowTestEngineOptions {
  /** The workflow: anything with `run(event, step)`, or a caller that sends the call itself. */
  workflow: { run(event: never, step: never): unknown } | WorkflowCaller
  /** The workflow's name, sent as `workflow`; default `workflow`. */
  name?: string
  /** The component's `workflow.retries`; default 3. */
  retries?: number
  /** The virtual clock's start; default now. */
  now?: Date
  /** A clock shared with others instead of the engine's own virtual clock. */
  clock?: WorkflowClock
}

const RETRY_DELAY = 10_000
/** A retry is never immediate: a delay of 0 (or below a second) becomes a second. */
const MIN_RETRY_DELAY = 1_000
const MAX_RETRY_DELAY = 3_600_000
/** Most retries of one step, whatever the step asks for. */
const MAX_STEP_RETRIES = 100
/** Most calls of one instance; then it ends `errored` with `invocation_limit`. */
export const MAX_INSTANCE_CALLS = 10_000
const WAIT_TIMEOUT = 86_400_000
const MAX_SLEEP = 365 * 86_400_000

const clamp = (ms: number) => Math.min(Math.max(ms, MIN_RETRY_DELAY), MAX_RETRY_DELAY)

function retryDelay(base: number, backoff: WorkflowBackoff, attempt: number): number {
  const n = Math.max(attempt, 1)
  const start = clamp(base)
  const delay =
    backoff === "constant"
      ? start
      : backoff === "linear"
        ? start * n
        : start * 2 ** Math.min(n - 1, 30)
  return clamp(delay)
}

/** One instance of a workflow in a {@link WorkflowTestEngine}. */
export class WorkflowTestInstance {
  readonly id: string
  status: WorkflowInstanceStatus = "queued"
  output: unknown = undefined
  error: string | undefined = undefined
  /** Failed calls in a row. */
  attempt = 0
  /** Calls so far; at {@link MAX_INSTANCE_CALLS} the instance ends `errored`. */
  calls = 0
  /** When the instance is due next (virtual clock, ms). */
  nextAt: number | undefined
  waitStep: string | undefined
  waitEvent: string | undefined
  readonly steps = new Map<string, TestWorkflowStep>()
  /** Every call's answer, in order. */
  readonly answers: WorkflowAnswer[] = []
  readonly events: { type: string; payload: unknown }[] = []
  private pausedFrom: WorkflowInstanceStatus = "queued"
  /** A call is running. */
  busy = false

  constructor(
    readonly engine: WorkflowTestEngine,
    readonly params: unknown,
    readonly createdAt: Date,
    id?: string,
  ) {
    this.id = id ?? crypto.randomUUID()
    this.nextAt = createdAt.getTime()
  }

  /** Holds the instance after its current call, as `pause()` of a workflow binding. */
  pause(): void {
    if (this.ended) throw new Error(`instance ${this.id} has ended`)
    if (this.status !== "paused") {
      this.pausedFrom = this.status
      this.status = "paused"
    }
  }

  /** Lets a paused instance go on. */
  resume(): void {
    if (this.ended) throw new Error(`instance ${this.id} has ended`)
    if (this.status === "paused") this.status = this.pausedFrom
  }

  /** Ends the instance. */
  terminate(): void {
    if (this.ended) throw new Error(`instance ${this.id} has ended`)
    this.status = "terminated"
    this.nextAt = undefined
  }

  /** Drops steps and events and queues the instance again with its params. */
  restart(): void {
    this.status = "queued"
    this.output = undefined
    this.error = undefined
    this.attempt = 0
    this.calls = 0
    this.nextAt = this.engine.now
    this.waitStep = undefined
    this.waitEvent = undefined
    this.steps.clear()
    this.events.length = 0
    this.answers.length = 0
  }

  /** Whether the instance should be called at the engine's time. */
  get due(): boolean {
    if (this.busy || this.ended || this.status === "paused" || this.nextAt === undefined) {
      return false
    }
    return this.nextAt <= this.engine.now
  }

  /** Sends an event, as `POST …/instances/{id}/events` does. */
  sendEvent(type: string, payload: unknown = null): void {
    this.events.push({ type, payload: JSON.parse(JSON.stringify(payload ?? null)) as unknown })
    if (this.status === "waiting" && this.waitEvent === type) this.nextAt = this.engine.now
  }

  private takeEvent(type: string): { found: boolean; payload?: unknown } {
    const i = this.events.findIndex((e) => e.type === type)
    if (i < 0) return { found: false }
    return { found: true, payload: this.events.splice(i, 1)[0]!.payload }
  }

  private record(step: TestWorkflowStep): void {
    this.steps.set(step.name, step)
    if (this.steps.size > 1024) throw new Error("more than 1024 steps")
  }

  private replay(): Record<string, unknown> {
    const out: Record<string, unknown> = {}
    for (const step of this.steps.values()) {
      if (step.status === "complete") out[step.name] = { output: step.output ?? null }
      else if (step.status === "failed") {
        out[step.name] =
          step.error === undefined
            ? { attempts: step.attempts }
            : { error: step.error, attempts: step.attempts }
      }
    }
    return out
  }

  /** Whether the instance has ended. */
  get ended(): boolean {
    return ["complete", "errored", "terminated"].includes(this.status)
  }

  /** One call of the engine, and what follows from its answer. */
  async call(): Promise<void> {
    if (this.busy || this.ended || this.status === "paused") return
    const now = this.engine.now
    if (this.calls >= MAX_INSTANCE_CALLS) {
      this.error = `invocation_limit: the instance was called ${this.calls} times, the most one instance may be called; retry or restart it to go on`
      this.finish("errored")
      return
    }
    this.calls++
    if (this.waitStep !== undefined) {
      const name = this.waitStep
      if (this.status === "sleeping") {
        this.record({ name, status: "complete", output: null, attempts: 1 })
      } else if (this.status === "waiting") {
        const event = this.takeEvent(this.waitEvent ?? "")
        if (event.found) {
          this.record({ name, status: "complete", output: event.payload, attempts: 1 })
        } else if (this.nextAt !== undefined && this.nextAt <= now) {
          this.record({ name, status: "failed", error: "timeout", attempts: 1 })
        } else return
      }
      this.waitStep = undefined
      this.waitEvent = undefined
    }
    this.status = "running"
    const body = {
      version: 1,
      workflow: this.engine.name,
      instance: { id: this.id, params: this.params, created_at: this.createdAt.toISOString() },
      steps: this.replay(),
    }
    let answer: WorkflowAnswer | undefined
    let problem = ""
    this.busy = true
    try {
      const reply = await this.engine.caller(JSON.parse(JSON.stringify(body)) as typeof body)
      if (reply.status === 200) answer = reply.body as WorkflowAnswer
      else problem = `status ${reply.status}: ${JSON.stringify(reply.body)}`
    } catch (error) {
      problem = error instanceof Error ? error.message : String(error)
    } finally {
      this.busy = false
    }
    // Terminated meanwhile; a pause during the call holds what the answer leads to.
    if ((this.status as WorkflowInstanceStatus) === "terminated") return
    const paused = (this.status as WorkflowInstanceStatus) === "paused"
    try {
      this.settle(answer, problem, now)
    } finally {
      if (paused && !this.ended) {
        this.pausedFrom = this.status
        this.status = "paused"
      }
    }
  }

  private settle(answer: WorkflowAnswer | undefined, problem: string, now: number): void {
    if (!answer || typeof answer !== "object" || !answer.next) {
      this.attempt++
      this.error = problem || "invalid answer"
      if (this.attempt > this.engine.retries) this.finish("errored")
      else {
        this.status = "retrying"
        this.nextAt = now + retryDelay(RETRY_DELAY, "exponential", this.attempt)
      }
      return
    }
    this.answers.push(answer)
    this.attempt = 0
    this.error = undefined
    try {
      this.apply(answer, now)
    } catch (error) {
      this.error = error instanceof Error ? error.message : String(error)
      this.finish("errored")
    }
  }

  private finish(status: WorkflowInstanceStatus): void {
    this.status = status
    this.nextAt = undefined
  }

  private apply(answer: WorkflowAnswer, now: number): void {
    const attempts = (name: string) => (this.steps.get(name)?.attempts ?? 0) + 1
    let finished = 0
    for (const done of answer.steps ?? []) {
      if (this.steps.get(done.name)?.status === "complete") continue
      this.record({
        name: done.name,
        status: "complete",
        output: done.output ?? null,
        attempts: attempts(done.name),
      })
      finished++
    }
    const next = answer.next
    switch (next.kind) {
      case "continue":
        // Without progress the next call waits a second.
        this.status = "queued"
        this.nextAt = finished === 0 ? now + MIN_RETRY_DELAY : now
        return
      case "sleep": {
        const until = Math.min(Math.max(Date.parse(next.until), now), now + MAX_SLEEP)
        this.record({ name: next.name, status: "sleeping", attempts: attempts(next.name) })
        this.status = "sleeping"
        this.nextAt = until
        this.waitStep = next.name
        return
      }
      case "wait": {
        const event = this.takeEvent(next.event)
        if (event.found) {
          this.record({
            name: next.name,
            status: "complete",
            output: event.payload,
            attempts: attempts(next.name),
          })
          this.status = "queued"
          this.nextAt = now
          return
        }
        this.record({ name: next.name, status: "waiting", attempts: attempts(next.name) })
        this.status = "waiting"
        this.nextAt = now + Math.min(next.timeout_ms ?? WAIT_TIMEOUT, MAX_SLEEP)
        this.waitStep = next.name
        this.waitEvent = next.event
        return
      }
      case "retry": {
        const previous = this.steps.get(next.name)
        if (previous?.status === "failed" && previous.error !== undefined) {
          // The recorded error was not thrown: no further attempt, whatever the answer asks.
          throw new Error(
            `retries_exhausted: step ${JSON.stringify(next.name)} failed for good after ${previous.attempts} attempts and was answered with retry again: ${next.error}`,
          )
        }
        if (previous?.status === "complete") {
          throw new Error(
            `step ${JSON.stringify(next.name)} finished already and cannot be retried`,
          )
        }
        const failed = attempts(next.name)
        const limit = Math.min(next.retries?.limit ?? this.engine.retries, MAX_STEP_RETRIES)
        const exhausted = failed > limit
        this.record({
          name: next.name,
          status: "failed",
          attempts: failed,
          ...(exhausted ? { error: next.error } : {}),
        })
        if (exhausted) {
          this.status = "queued"
          this.nextAt = now
        } else {
          this.status = "retrying"
          this.error = next.error
          this.nextAt =
            now +
            retryDelay(
              next.retries?.delay_ms ?? RETRY_DELAY,
              next.retries?.backoff ?? "exponential",
              failed,
            )
        }
        return
      }
      case "complete":
        this.output = next.output ?? null
        this.finish("complete")
        return
      case "fail":
        this.error = next.error
        this.finish("errored")
        return
    }
  }

  /**
   * Calls the instance until it ends or waits for an event that has not come, moving the
   * virtual clock to each sleep's or retry's end. With `timeouts: true` a wait runs into its
   * timeout as well. Returns the instance.
   */
  async run(options: { timeouts?: boolean; maxCalls?: number } = {}): Promise<this> {
    const max = options.maxCalls ?? MAX_INSTANCE_CALLS + 1
    for (let calls = 0; calls < max; calls++) {
      if (this.ended) return this
      if (this.status === "paused") return this
      if (this.status === "waiting") {
        const due =
          this.events.some((e) => e.type === this.waitEvent) ||
          (this.nextAt !== undefined && this.nextAt <= this.engine.now)
        if (!due && !options.timeouts) return this
      }
      if (this.nextAt !== undefined && this.nextAt > this.engine.now) {
        if (this.status !== "waiting" || options.timeouts) this.engine.now = this.nextAt
      }
      await this.call()
    }
    if (this.ended) return this
    throw new Error(`the workflow made more than ${max} calls`)
  }
}

/** A local workflow engine for tests. */
export class WorkflowTestEngine {
  private ownNow: number
  private readonly clock: WorkflowClock | undefined
  readonly name: string
  readonly retries: number
  readonly caller: WorkflowCaller

  constructor(options: WorkflowTestEngineOptions) {
    this.ownNow = (options.now ?? new Date()).getTime()
    this.clock = options.clock
    this.name = options.name ?? "workflow"
    this.retries = options.retries ?? 3
    const workflow = options.workflow
    this.caller =
      typeof workflow === "function"
        ? workflow
        : async (body) => ({
            status: 200,
            body: await runWorkflow(workflow as Parameters<typeof runWorkflow>[0], body, {
              now: () => this.now,
            }),
          })
  }

  /** The virtual clock (ms since the epoch), or the shared clock's time. */
  get now(): number {
    return this.clock ? this.clock.now() : this.ownNow
  }

  set now(ms: number) {
    if (this.clock) this.clock.set(ms)
    else this.ownNow = ms
  }

  /** Starts an instance with `params`; `id` defaults to a random UUID. */
  create(params: unknown = null, options: { id?: string } = {}): WorkflowTestInstance {
    return new WorkflowTestInstance(
      this,
      JSON.parse(JSON.stringify(params ?? null)),
      new Date(this.now),
      options.id,
    )
  }
}
