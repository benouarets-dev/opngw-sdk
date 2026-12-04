/**
 * Durable workflows (opngw ADR-0087), shaped like Cloudflare Workflows: a class extending
 * {@link WorkflowEntrypoint} with `run(event, step)`, where `step.do`, `step.sleep`,
 * `step.sleepUntil` and `step.waitForEvent` mark the durable points.
 *
 * The control plane keeps all state. Each call (`POST /.opngw/v1/workflow`) carries the
 * instance's params and the recorded steps; the SDK runs `run` from the start, returns recorded
 * outputs without calling the step's function again, runs new steps until the first one that
 * sleeps, waits or throws, and answers with the steps it finished and what comes next.
 *
 * Code outside `step.do` runs on every call: keep side effects and anything non-deterministic
 * (time, random values) inside steps.
 */
import type { ExecutionContext, WorkflowCallHandler } from "./invocations.js"

/** The largest answer (the runner cuts after it); `MAX_INVOCATION_BODY` of invocations.ts. */
const MAX_INVOCATION_BODY = 1 << 20

/** Longest step name. */
export const MAX_STEP_NAME = 256
/** Largest output of one step (JSON text): the answer must fit in 1 MiB with its envelope. */
export const MAX_STEP_OUTPUT = MAX_INVOCATION_BODY - 4096
/** Once new steps of a call produced this much output, the next new step waits for a new call. */
const CALL_OUTPUT_BUDGET = 256 * 1024

/** A duration: milliseconds, or a text like `"10 seconds"`, `"5 minutes"`, `"1 day"`. */
export type WorkflowDuration = number | `${number} ${WorkflowDurationUnit}`

export type WorkflowDurationUnit =
  | "millisecond"
  | "milliseconds"
  | "second"
  | "seconds"
  | "minute"
  | "minutes"
  | "hour"
  | "hours"
  | "day"
  | "days"
  | "week"
  | "weeks"
  | "month"
  | "months"
  | "year"
  | "years"

export type WorkflowBackoff = "constant" | "linear" | "exponential"

/** A step's own settings, as on Cloudflare. */
export interface WorkflowStepConfig {
  /** Retries of the step; default: the component's `workflow.retries`, 10 s, exponential. */
  retries?: { limit: number; delay?: WorkflowDuration; backoff?: WorkflowBackoff }
  /** The longest one attempt may take; a slower attempt fails (and is retried). */
  timeout?: WorkflowDuration
}

/** The event `run` gets: the instance's params. */
export interface WorkflowEvent<P = unknown> {
  readonly payload: Readonly<P>
  /** When the instance was created. */
  readonly timestamp: Date
  readonly instanceId: string
}

/** What `step.waitForEvent` returns. */
export interface WorkflowStepEvent<T = unknown> {
  readonly type: string
  readonly payload: Readonly<T>
}

/** A JSON value, what step outputs and params are. */
export type Serializable =
  | string
  | number
  | boolean
  | null
  | readonly Serializable[]
  | { readonly [key: string]: Serializable }

export interface WorkflowStep {
  /** Runs `fn` once (with retries); later calls return its recorded output. */
  do<T>(name: string, fn: () => T | Promise<T>): Promise<T>
  do<T>(name: string, config: WorkflowStepConfig, fn: () => T | Promise<T>): Promise<T>
  /** Sleeps for `duration` (at most 365 days); nothing runs meanwhile. */
  sleep(name: string, duration: WorkflowDuration): Promise<void>
  /** Sleeps until `timestamp`. */
  sleepUntil(name: string, timestamp: Date | number): Promise<void>
  /**
   * Waits for an event of `type` sent to the instance (`POST …/instances/{id}/events`); throws
   * {@link WorkflowStepError} with the message `timeout` after `timeout` (default 24 hours).
   */
  waitForEvent<T = unknown>(
    name: string,
    options: { type: string; timeout?: WorkflowDuration },
  ): Promise<WorkflowStepEvent<T>>
}

/** Thrown in a step (or in `run`): the step is not retried, the instance fails unless caught. */
export class NonRetryableError extends Error {
  override readonly name: string = "NonRetryableError"
}

/**
 * A step that failed for good (its retries are used up, or its wait timed out), thrown again in
 * every later call at the step's place; `run` may catch it.
 */
export class WorkflowStepError extends Error {
  override readonly name = "WorkflowStepError"
  readonly step: string
  readonly attempts: number

  constructor(step: string, message: string, attempts: number) {
    super(message)
    this.step = step
    this.attempts = attempts
  }
}

/** What comes after a call. */
export type WorkflowNext =
  | { kind: "continue" }
  | { kind: "sleep"; name: string; until: string }
  | { kind: "wait"; name: string; event: string; timeout_ms?: number }
  | {
      kind: "retry"
      name: string
      error: string
      retries?: { limit?: number; delay_ms?: number; backoff?: WorkflowBackoff }
    }
  | { kind: "complete"; output: unknown }
  | { kind: "fail"; error: string }

/** The answer to a workflow call. */
export interface WorkflowAnswer {
  steps: { name: string; output: unknown }[]
  next: WorkflowNext
}

/** A recorded step in a call's body. */
export interface RecordedStep {
  output?: unknown
  error?: string
  attempts?: number
}

/** The body of a workflow call. */
export interface WorkflowCall {
  version: number
  workflow: string
  instance: { id: string; params: unknown; created_at: string }
  steps?: Record<string, RecordedStep>
}

/** Anything with a `run(event, step)`. */
export interface WorkflowRunner<P = unknown> {
  run(event: WorkflowEvent<P>, step: WorkflowStep): unknown
}

/** A workflow class: constructed with `(ctx, env)` as on Cloudflare. */
export type WorkflowClass<E = unknown> = new (
  ctx: ExecutionContext,
  env: E,
) => WorkflowRunner<never>

/**
 * Base class of a workflow, as on Cloudflare:
 *
 * ```ts
 * export class Checkout extends WorkflowEntrypoint<Env, { order: number }> {
 *   async run(event: WorkflowEvent<{ order: number }>, step: WorkflowStep) {
 *     const reservation = await step.do("reserve", () => reserve(event.payload.order))
 *     await step.sleep("cool-off", "10 minutes")
 *     const approval = await step.waitForEvent("approval", { type: "approved", timeout: "1 day" })
 *     return step.do("pay", { retries: { limit: 5, delay: "30 seconds" } }, () => pay(reservation))
 *   }
 * }
 * ```
 *
 * In an isolate, `export default class extends WorkflowEntrypoint` is all that is needed: the
 * runner's entry module calls the instance's `workflow(body)`. In a container, pass the class to
 * `handleOpngw(request, { workflows: Checkout })`.
 */
export abstract class WorkflowEntrypoint<E = unknown, P = unknown> {
  protected readonly ctx: ExecutionContext
  protected readonly env: E

  constructor(ctx: ExecutionContext, env: E) {
    this.ctx = ctx
    this.env = env
  }

  abstract run(event: WorkflowEvent<P>, step: WorkflowStep): unknown

  /** Answers one call of the engine (what the isolate entry module calls). */
  workflow(body: Record<string, unknown>): Promise<WorkflowAnswer> {
    return runWorkflow(this as WorkflowRunner<P>, body)
  }
}

const UNITS: Record<string, number> = {
  millisecond: 1,
  second: 1000,
  minute: 60_000,
  hour: 3_600_000,
  day: 86_400_000,
  week: 7 * 86_400_000,
  month: 30 * 86_400_000,
  year: 365 * 86_400_000,
}

/** A duration in milliseconds. */
export function durationMs(duration: WorkflowDuration): number {
  if (typeof duration === "number") {
    if (!Number.isFinite(duration) || duration < 0) {
      throw new TypeError(`invalid duration ${duration}`)
    }
    return Math.round(duration)
  }
  const match = /^\s*(\d+(?:\.\d+)?)\s*([a-z]+?)s?\s*$/i.exec(duration)
  const unit = match ? UNITS[match[2]!.toLowerCase()] : undefined
  if (!match || unit === undefined) throw new TypeError(`invalid duration ${duration}`)
  return Math.round(Number(match[1]) * unit)
}

function checkName(name: unknown): string {
  if (typeof name !== "string" || name.length === 0 || name.length > MAX_STEP_NAME) {
    throw new TypeError(`step names are strings of 1–${MAX_STEP_NAME} characters`)
  }
  return name
}

function message(error: unknown): string {
  const text = error instanceof Error ? error.message : String(error)
  return text.slice(0, 4096)
}

/** A step output as JSON text and back, so a first run returns what a replay will. */
function normalize(name: string, value: unknown): { text: string; value: unknown } {
  let text: string | undefined
  try {
    text = JSON.stringify(value)
  } catch (error) {
    throw new NonRetryableError(`the output of step ${name} is not JSON: ${message(error)}`)
  }
  text ??= "null"
  if (text.length > MAX_STEP_OUTPUT) {
    throw new NonRetryableError(`the output of step ${name} is larger than 1 MiB`)
  }
  return { text, value: JSON.parse(text) }
}

const NEVER = new Promise<never>(() => undefined)

function parseCall(body: Record<string, unknown>): WorkflowCall {
  const call = body as unknown as WorkflowCall
  if (call.version !== 1) {
    throw new Error(`workflow call version ${String(call.version)} is not supported`)
  }
  if (typeof call.instance !== "object" || call.instance === null) {
    throw new Error("the workflow call has no instance")
  }
  return call
}

/**
 * Answers one call of the engine: replays `workflow.run` against the recorded steps and runs new
 * work until the first step that sleeps, waits or fails.
 */
export async function runWorkflow<P>(
  workflow: WorkflowRunner<P>,
  body: Record<string, unknown>,
  options: { now?: () => number } = {},
): Promise<WorkflowAnswer> {
  const now = options.now ?? Date.now
  const call = parseCall(body)
  const recorded = call.steps ?? {}
  const done: { name: string; output: unknown; size: number }[] = []
  /** Outputs of steps finished in this call. */
  const outputs = new Map<string, unknown>()
  /** Steps started in this call, by name, so a name used twice runs once. */
  const started = new Map<string, Promise<unknown>>()
  /** Settles when the step's function has finished, whatever its step answers. */
  const settled: Promise<unknown>[] = []
  let spent = 0
  let next: WorkflowNext | undefined
  let wake!: () => void
  const suspended = new Promise<void>((resolve) => (wake = resolve))
  const suspend = (what: WorkflowNext): Promise<never> => {
    if (!next) {
      next = what
      wake()
    }
    return NEVER
  }
  const replayed = (name: string): { found: true; value: unknown } | { found: false } => {
    if (outputs.has(name)) return { found: true, value: outputs.get(name) }
    const step = Object.hasOwn(recorded, name) ? recorded[name] : undefined
    if (step && Object.hasOwn(step, "output")) return { found: true, value: step.output }
    if (step?.error !== undefined) {
      throw new WorkflowStepError(name, step.error, step.attempts ?? 1)
    }
    return { found: false }
  }

  const attempt = async <T>(
    name: string,
    config: WorkflowStepConfig,
    fn: () => T | Promise<T>,
  ): Promise<T> => {
    let timer: ReturnType<typeof setTimeout> | undefined
    let failure: WorkflowNext
    try {
      const work = Promise.resolve().then(fn)
      const bounded = config.timeout
        ? Promise.race([
            work,
            new Promise<never>((_, reject) => {
              const ms = durationMs(config.timeout!)
              timer = setTimeout(() => {
                reject(new Error(`step ${name} took longer than ${ms} ms`))
              }, ms)
            }),
          ])
        : work
      settled.push(bounded.catch(() => undefined))
      const value = await bounded
      const { text, value: output } = normalize(name, value)
      // Kept even when another step suspended the call meanwhile: it ran, its side effects
      // happened.
      done.push({ name, output, size: text.length + name.length + 32 })
      outputs.set(name, output)
      spent += text.length
      return output as T
    } catch (error) {
      const retries = config.retries
      // A NonRetryableError gets limit 0: the engine records the error at once and the next
      // call throws it here.
      failure =
        error instanceof NonRetryableError
          ? { kind: "retry", name, error: message(error), retries: { limit: 0 } }
          : {
              kind: "retry",
              name,
              error: message(error),
              ...(retries
                ? {
                    retries: {
                      limit: retries.limit,
                      ...(retries.delay !== undefined
                        ? { delay_ms: durationMs(retries.delay) }
                        : {}),
                      ...(retries.backoff ? { backoff: retries.backoff } : {}),
                    },
                  }
                : {}),
            }
    } finally {
      if (timer !== undefined) clearTimeout(timer)
    }
    return suspend(failure)
  }

  const step: WorkflowStep = {
    async do<T>(
      name: string,
      configOrFn: WorkflowStepConfig | (() => T | Promise<T>),
      maybeFn?: () => T | Promise<T>,
    ): Promise<T> {
      checkName(name)
      const fn = typeof configOrFn === "function" ? configOrFn : maybeFn
      const config = typeof configOrFn === "function" ? {} : configOrFn
      if (typeof fn !== "function") throw new TypeError(`step ${name} has no function`)
      const replay = replayed(name)
      if (replay.found) return Promise.resolve(replay.value as T)
      const running = started.get(name)
      if (running) return running as Promise<T>
      if (next) return NEVER
      // Enough output for one answer: the rest runs in the next call.
      if (spent >= CALL_OUTPUT_BUDGET) return suspend({ kind: "continue" })
      const promise = attempt(name, config, fn)
      started.set(name, promise)
      return promise
    },
    async sleep(name, duration) {
      checkName(name)
      if (replayed(name).found) return
      const until = new Date(now() + durationMs(duration))
      return suspend({ kind: "sleep", name, until: until.toISOString() })
    },
    async sleepUntil(name, timestamp) {
      checkName(name)
      if (replayed(name).found) return
      const until = new Date(timestamp)
      if (Number.isNaN(until.getTime())) throw new TypeError(`sleepUntil ${name}: invalid time`)
      return suspend({ kind: "sleep", name, until: until.toISOString() })
    },
    async waitForEvent<T>(name: string, options: { type: string; timeout?: WorkflowDuration }) {
      checkName(name)
      const type = options.type
      if (typeof type !== "string" || type.length === 0 || type.length > MAX_STEP_NAME) {
        throw new TypeError(`waitForEvent ${name}: a type of 1–${MAX_STEP_NAME} characters`)
      }
      const replay = replayed(name)
      if (replay.found) return { type, payload: replay.value as T }
      return suspend({
        kind: "wait",
        name,
        event: type,
        ...(options.timeout !== undefined ? { timeout_ms: durationMs(options.timeout) } : {}),
      })
    },
  }

  const event: WorkflowEvent<P> = {
    payload: call.instance.params as P,
    timestamp: new Date(call.instance.created_at),
    instanceId: call.instance.id,
  }
  type Outcome = { ok: true; value: unknown } | { ok: false; error: unknown } | null
  const finished: Promise<Outcome> = Promise.resolve()
    .then(() => workflow.run(event, step))
    .then(
      (value) => ({ ok: true as const, value }),
      (error: unknown) => ({ ok: false as const, error }),
    )
  const outcome = await Promise.race([finished, suspended.then(() => null)])
  // Steps still running finish first, so their outputs are kept.
  await Promise.allSettled(settled)

  let result: WorkflowNext
  if (next) result = next
  else if (outcome === null) result = { kind: "continue" }
  else if (outcome.ok) {
    try {
      result = { kind: "complete", output: normalize("output", outcome.value).value }
    } catch (error) {
      result = { kind: "fail", error: message(error) }
    }
  } else result = { kind: "fail", error: message(outcome.error) }

  // Keep the answer within 1 MiB: steps that do not fit run again in the next call.
  let size = done.reduce((n, s) => n + s.size, 0) + JSON.stringify(result).length + 64
  while (size > MAX_INVOCATION_BODY && done.length > 1) {
    size -= done.pop()!.size
    result = { kind: "continue" }
  }
  return { steps: done.map(({ name, output }) => ({ name, output })), next: result }
}

/**
 * A workflow handler for {@link handleOpngw} or a module's `workflow` export: one class (the
 * component's workflow) or several by workflow name.
 *
 * ```ts
 * export default { fetch, workflow: workflowHandler({ checkout: Checkout }) }
 * ```
 */
export function workflowHandler<E>(
  workflows: WorkflowClass<E> | Record<string, WorkflowClass<E>>,
): WorkflowCallHandler<E> {
  return (body, env, ctx) => {
    let Workflow: WorkflowClass<E> | undefined
    if (typeof workflows === "function") Workflow = workflows
    else {
      const name = typeof body.workflow === "string" ? body.workflow : ""
      Workflow = Object.hasOwn(workflows, name) ? workflows[name] : undefined
      if (!Workflow) throw new Error(`no workflow named ${name} in this component`)
    }
    return runWorkflow(new Workflow(ctx, env) as WorkflowRunner, body)
  }
}
