import { describe, expect, it } from "vitest"
import { handleOpngw } from "../src/invocations.js"
import { MAX_INSTANCE_CALLS, WorkflowTestEngine } from "../src/testing/workflow-engine.js"
import {
  durationMs,
  NonRetryableError,
  runWorkflow,
  WorkflowEntrypoint,
  workflowHandler,
  WorkflowStepError,
  type WorkflowEvent,
  type WorkflowStep,
} from "../src/workflows.js"

const TOKEN = "invocation-token"
const START = new Date("2026-12-04T10:00:00.000Z")

interface Env {
  log: string[]
}

class Checkout extends WorkflowEntrypoint<Env, { order: number }> {
  async run(event: WorkflowEvent<{ order: number }>, step: WorkflowStep) {
    this.env.log.push("run")
    const reserved = await step.do("reserve", () => {
      this.env.log.push("reserve")
      return { id: event.payload.order * 10, at: new Date(0) }
    })
    await step.sleep("cool-off", "10 minutes")
    const approval = await step.waitForEvent<{ by: string }>("approval", {
      type: "approved",
      timeout: "1 day",
    })
    const paid = await step.do("pay", () => {
      this.env.log.push("pay")
      return `paid ${reserved.id} by ${approval.payload.by}`
    })
    return { paid, instance: event.instanceId === "" ? null : "set" }
  }
}

/** The engine's caller through the HTTP handler, as the runner calls a container. */
function viaHttp(env: Env, workflows = Checkout) {
  return async (body: Record<string, unknown>) => {
    const answer = await handleOpngw(
      new Request("http://checkout:8080/.opngw/v1/workflow", {
        method: "POST",
        headers: { authorization: `Bearer ${TOKEN}` },
        body: JSON.stringify(body),
      }),
      { token: TOKEN, env, workflows },
    )
    return { status: answer!.status, body: (await answer!.json()) as unknown }
  }
}

describe("workflows", () => {
  it("replays recorded steps, sleeps, waits for events and completes through the handler", async () => {
    const env: Env = { log: [] }
    const engine = new WorkflowTestEngine({ workflow: viaHttp(env), name: "checkout", now: START })
    const instance = engine.create({ order: 7 })
    await instance.run()
    // Ran reserve, slept 10 minutes (virtual), now waits for the event.
    expect(instance.status).toBe("waiting")
    expect(env.log).toEqual(["run", "reserve", "run"])
    expect(instance.answers[0]).toMatchObject({
      steps: [{ name: "reserve", output: { id: 70, at: "1970-01-01T00:00:00.000Z" } }],
      next: { kind: "sleep", name: "cool-off" },
    })
    expect(instance.answers[1]).toEqual({
      steps: [],
      next: { kind: "wait", name: "approval", event: "approved", timeout_ms: 86_400_000 },
    })
    instance.sendEvent("approved", { by: "ada" })
    await instance.run()
    expect(instance.status).toBe("complete")
    expect(instance.output).toEqual({ paid: "paid 70 by ada", instance: "set" })
    // reserve ran once although run() was replayed three times.
    expect(env.log).toEqual(["run", "reserve", "run", "run", "pay"])
    expect([...instance.steps.keys()]).toEqual(["reserve", "cool-off", "approval", "pay"])
  })

  it("computes sleeps from the clock and passes event payloads", async () => {
    const env: Env = { log: [] }
    const engine = new WorkflowTestEngine({
      workflow: new Checkout({ waitUntil() {}, passThroughOnException() {} }, env),
      now: START,
    })
    const instance = engine.create({ order: 1 })
    instance.sendEvent("approved", { by: "early" })
    await instance.run()
    expect(instance.answers[0]?.next).toEqual({
      kind: "sleep",
      name: "cool-off",
      until: "2026-12-04T10:10:00.000Z",
    })
    // The event came before the wait: taken at once.
    expect(instance.status).toBe("complete")
    expect(instance.output).toMatchObject({ paid: "paid 10 by early" })
    expect(engine.now).toBe(START.getTime() + 600_000)
  })

  it("retries a failing step with its own limit and backoff, then succeeds", async () => {
    let tries = 0
    const engine = new WorkflowTestEngine({
      workflow: {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          return step.do(
            "flaky",
            { retries: { limit: 3, delay: "2 seconds", backoff: "linear" } },
            () => {
              tries++
              if (tries < 3) throw new Error(`try ${tries} failed`)
              return tries
            },
          )
        },
      },
      now: START,
    })
    const instance = engine.create()
    await instance.run()
    expect(instance.status).toBe("complete")
    expect(instance.output).toBe(3)
    expect(instance.answers[0]?.next).toEqual({
      kind: "retry",
      name: "flaky",
      error: "try 1 failed",
      retries: { limit: 3, delay_ms: 2000, backoff: "linear" },
    })
    // Linear: 2 s after the first failure, 4 s after the second.
    expect(engine.now).toBe(START.getTime() + 6000)
    expect(instance.steps.get("flaky")).toMatchObject({ status: "complete", attempts: 3 })
  })

  it("throws a step's last error in run, which may catch it", async () => {
    const seen: unknown[] = []
    const engine = new WorkflowTestEngine({
      workflow: {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          try {
            await step.do("ship", { retries: { limit: 1, delay: 1000 } }, () => {
              throw new Error("no stock")
            })
          } catch (error) {
            seen.push(error)
            return step.do("refund", () => "refunded")
          }
          return "shipped"
        },
      },
      now: START,
    })
    const instance = engine.create()
    await instance.run()
    expect(instance.status).toBe("complete")
    expect(instance.output).toBe("refunded")
    expect(seen.at(-1)).toBeInstanceOf(WorkflowStepError)
    expect(seen.at(-1)).toMatchObject({ step: "ship", message: "no stock", attempts: 2 })
  })

  it("fails the instance on a NonRetryableError without retries, and on errors out of run", async () => {
    let calls = 0
    const engine = new WorkflowTestEngine({
      workflow: {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          await step.do("check", () => {
            calls++
            throw new NonRetryableError("invalid order")
          })
        },
      },
      now: START,
    })
    const instance = engine.create()
    await instance.run()
    expect(calls).toBe(1)
    expect(instance.answers[0]?.next).toMatchObject({ kind: "retry", retries: { limit: 0 } })
    expect(instance.status).toBe("errored")
    expect(instance.error).toBe("invalid order")

    const plain = new WorkflowTestEngine({
      workflow: {
        run() {
          throw new Error("boom")
        },
      },
    }).create()
    await plain.run()
    expect(plain.answers[0]?.next).toEqual({ kind: "fail", error: "boom" })
    expect(plain.status).toBe("errored")
  })

  it("never answers retry for a step whose retries are used up", async () => {
    let tries = 0
    const engine = new WorkflowTestEngine({
      workflow: {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          try {
            await step.do("pay", { retries: { limit: 2, delay: 0 } }, () => {
              tries++
              throw new Error("card declined")
            })
          } catch (error) {
            // Running the step again under the same name throws the recorded error again.
            await step.do("pay", () => "paid")
            throw error
          }
        },
      },
      now: START,
    })
    const instance = engine.create()
    await instance.run()
    expect(tries).toBe(3)
    expect(instance.answers.map((a) => a.next.kind)).toEqual(["retry", "retry", "retry", "fail"])
    expect(instance.status).toBe("errored")
    expect(instance.error).toBe("card declined")
    expect(instance.calls).toBe(4)
    // A delay of 0 is a second, growing exponentially: 1 s, then 2 s; the throw follows at once.
    expect(engine.now).toBe(START.getTime() + 3000)
  })

  it("ends an instance that answers retry after the limit, or never gets anywhere", async () => {
    const retry = new WorkflowTestEngine({
      workflow: () =>
        Promise.resolve({
          status: 200,
          body: {
            steps: [],
            next: { kind: "retry", name: "pay", error: "x", retries: { limit: 1 } },
          },
        }),
      now: START,
    }).create()
    await retry.run()
    expect(retry.status).toBe("errored")
    expect(retry.error).toMatch(/^retries_exhausted: step "pay" failed for good after 2 attempts/)
    expect(retry.calls).toBe(3)

    const engine = new WorkflowTestEngine({
      workflow: () =>
        Promise.resolve({ status: 200, body: { steps: [], next: { kind: "continue" } } }),
      now: START,
    })
    const idle = engine.create()
    await idle.run()
    expect(idle.status).toBe("errored")
    expect(idle.error).toMatch(/^invocation_limit: the instance was called 10000 times/)
    expect(idle.calls).toBe(MAX_INSTANCE_CALLS)
    // Without progress every next call waited a second.
    expect(engine.now).toBe(START.getTime() + MAX_INSTANCE_CALLS * 1000)
  })

  it("throws timeout when a wait for an event runs out", async () => {
    const engine = new WorkflowTestEngine({
      workflow: {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          try {
            await step.waitForEvent("approval", { type: "approved", timeout: 60_000 })
            return "approved"
          } catch (error) {
            return (error as Error).message
          }
        },
      },
      now: START,
    })
    const instance = engine.create()
    await instance.run()
    expect(instance.status).toBe("waiting")
    await instance.run({ timeouts: true })
    expect(instance.output).toBe("timeout")
    expect(engine.now).toBe(START.getTime() + 60_000)
  })

  it("keeps the outputs of parallel steps and runs a name used twice once", async () => {
    let runs = 0
    const answer = await runWorkflow(
      {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          const work = () => {
            runs++
            return runs
          }
          const [a, b, again] = await Promise.all([
            step.do("a", work),
            step.do("b", async () => {
              await new Promise((r) => setTimeout(r, 5))
              throw new Error("b failed")
            }),
            step.do("a", work),
          ])
          return [a, b, again]
        },
      },
      {
        version: 1,
        workflow: "w",
        instance: { id: "i", params: null, created_at: "x" },
        steps: {},
      },
    )
    expect(runs).toBe(1)
    expect(answer).toEqual({
      steps: [{ name: "a", output: 1 }],
      next: { kind: "retry", name: "b", error: "b failed" },
    })
  })

  it("splits large outputs over several calls and fails a step whose output is too large", async () => {
    const big = "x".repeat(200 * 1024)
    const engine = new WorkflowTestEngine({
      workflow: {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          for (let i = 0; i < 6; i++) await step.do(`part-${i}`, () => big)
          return "done"
        },
      },
    })
    const instance = engine.create()
    await instance.run()
    expect(instance.status).toBe("complete")
    for (const answer of instance.answers) {
      expect(JSON.stringify(answer).length).toBeLessThan(1 << 20)
    }
    expect(instance.answers.length).toBeGreaterThan(1)
    expect(instance.answers[0]?.next).toEqual({ kind: "continue" })

    const huge = await runWorkflow(
      {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          await step.do("huge", () => "y".repeat(1 << 20))
        },
      },
      { version: 1, workflow: "w", instance: { id: "i", params: null, created_at: "x" } },
    )
    expect(huge.next).toMatchObject({ kind: "retry", name: "huge", retries: { limit: 0 } })
  })

  it("is what an isolate's entry module calls: a default-exported class's workflow(body)", async () => {
    const env: Env = { log: [] }
    // The entry module does `new target(ctx, env).workflow(body)`.
    const instance = new Checkout({ waitUntil() {}, passThroughOnException() {} }, env)
    const answer = await instance.workflow({
      version: 1,
      workflow: "checkout",
      instance: { id: "i", params: { order: 2 }, created_at: START.toISOString() },
      steps: { reserve: { output: { id: 20 } }, "cool-off": { output: null } },
    })
    expect(env.log).toEqual(["run"])
    expect(answer.next).toMatchObject({ kind: "wait", name: "approval", event: "approved" })
  })

  it("picks the workflow by name and refuses unknown versions", async () => {
    const handler = workflowHandler<Env>({ checkout: Checkout })
    const ctx = { waitUntil() {}, passThroughOnException() {} }
    const body = {
      version: 1,
      workflow: "checkout",
      instance: { id: "i", params: { order: 1 }, created_at: START.toISOString() },
    }
    await expect(handler(body, { log: [] }, ctx)).resolves.toMatchObject({
      next: { kind: "sleep" },
    })
    expect(() => handler({ ...body, workflow: "other" }, { log: [] }, ctx)).toThrow(
      "no workflow named other",
    )
    await expect(handler({ ...body, version: 2 }, { log: [] }, ctx)).rejects.toThrow("version 2")
  })

  it("parses durations", () => {
    expect(durationMs(1500)).toBe(1500)
    expect(durationMs("10 seconds")).toBe(10_000)
    expect(durationMs("1 minute")).toBe(60_000)
    expect(durationMs("2 hours")).toBe(7_200_000)
    expect(durationMs("1 day")).toBe(86_400_000)
    expect(durationMs("1.5 weeks")).toBe(907_200_000)
    expect(() => durationMs("soon" as "1 day")).toThrow()
    expect(() => durationMs(-1)).toThrow()
  })
})

describe("step timeouts", () => {
  it("fails an attempt that takes longer than the step's timeout", async () => {
    const answer = await runWorkflow(
      {
        async run(_e: WorkflowEvent, step: WorkflowStep) {
          await step.do("slow", { timeout: 20 }, () => new Promise(() => undefined))
        },
      },
      { version: 1, workflow: "w", instance: { id: "i", params: null, created_at: "x" } },
    )
    expect(answer.next).toEqual({
      kind: "retry",
      name: "slow",
      error: "step slow took longer than 20 ms",
    })
  })
})
