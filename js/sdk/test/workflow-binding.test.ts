import { describe, expect, it } from "vitest"
import { createEnv, workflow } from "../src/env.js"
import {
  InstanceBusyError,
  InstanceExistsError,
  InstanceFinishedError,
  InstanceNotFoundError,
  InvalidRequestError,
  NotFoundError,
  OpngwError,
  TooLargeError,
  WorkflowNotFoundError,
  WrongKindError,
} from "../src/errors.js"
import { isWorkflowInstanceId } from "../src/workflow-binding.js"
import { workflow as workerdWorkflow, type WrappedEnv } from "../src/workerd.js"

interface Seen {
  url: string
  method: string
  body: unknown
}

function problem(status: number, code: string): Response {
  return Response.json(
    { error: { code, message: code } },
    { status, headers: { "x-opngw-error": code } },
  )
}

/** A stand-in for the proxy's workflow calls with instances in memory. */
function fakeWorkflows() {
  const seen: Seen[] = []
  const instances = new Map<string, { status: string; params: unknown; events: unknown[] }>()
  let next = 0
  const fetch = async (input: string, init?: RequestInit) => {
    const method = init?.method ?? "GET"
    const text = init?.body ? await new Response(init.body).text() : ""
    const body: unknown = text ? JSON.parse(text) : undefined
    seen.push({ url: input, method, body })
    const path = new URL(input).pathname
    const m = /^\/v1\/workflow\/([^/]+)\/instances(?:\/([^/]+))?(?:\/([^/]+))?$/.exec(path)
    if (!m) return problem(404, "unknown_call")
    if (m[1] === "gone") return problem(404, "workflow_not_found")
    const id = m[2] ? decodeURIComponent(m[2]) : undefined
    const action = m[3]
    if (!id) {
      const input = (body ?? {}) as { id?: string; params?: unknown }
      const created = input.id ?? `generated-${++next}`
      if (instances.has(created)) return problem(409, "instance_exists")
      instances.set(created, { status: "queued", params: input.params, events: [] })
      return Response.json({ id: created, status: "queued" }, { status: 201 })
    }
    const instance = instances.get(id)
    if (!instance) return problem(404, "instance_not_found")
    if (!action) {
      return Response.json(
        id === "failed"
          ? { id, status: "errored", error: { name: "Error", message: "boom" } }
          : id === "odd"
            ? { id, status: "somethingNew" }
            : {
                id,
                status: instance.status,
                output: { params: instance.params, events: instance.events },
              },
      )
    }
    const finished = instance.status === "terminated"
    switch (action) {
      case "events":
        instance.events.push(body)
        return new Response(null, { status: 204 })
      case "pause":
      case "resume":
        if (finished) return problem(409, "instance_finished")
        instance.status = action === "pause" ? "paused" : "queued"
        break
      case "restart":
        if (id === "held") return problem(409, "busy")
        instance.status = "queued"
        break
      case "terminate":
        instance.status = "terminated"
        break
    }
    return Response.json({ id, status: instance.status })
  }
  return { seen, fetch, instances }
}

const vars = {
  OPNGW_BINDINGS_URL: "http://opngw-bindings",
  OPNGW_BINDINGS:
    '{"checkout":{"kind":"workflow","workflow":"checkout"},"gone":{"kind":"workflow"},"cache":{"kind":"sqlite"}}',
}

describe("workflow bindings over the bindings RPC", () => {
  it("creates instances with and without an id and reads their status", async () => {
    const { seen, fetch } = fakeWorkflows()
    const checkout = workflow<{ order: number }>("checkout", createEnv({ vars, fetch }))
    expect(checkout.kind).toBe("workflow")
    const instance = await checkout.create({ id: "order-7", params: { order: 7 } })
    expect(instance.id).toBe("order-7")
    expect(seen[0]).toEqual({
      url: "http://opngw-bindings/v1/workflow/checkout/instances",
      method: "POST",
      body: { id: "order-7", params: { order: 7 } },
    })
    expect(await instance.status()).toEqual({
      status: "queued",
      output: { params: { order: 7 }, events: [] },
    })
    expect(seen[1]?.url).toBe("http://opngw-bindings/v1/workflow/checkout/instances/order-7")
    expect(seen[1]?.method).toBe("GET")

    const generated = await checkout.create()
    expect(generated.id).toBe("generated-1")
    expect(seen[2]?.body).toEqual({})
  })

  it("steers an instance and sends events", async () => {
    const { seen, fetch } = fakeWorkflows()
    const checkout = workflow("checkout", createEnv({ vars, fetch }))
    const instance = await checkout.create({ id: "a_1" })
    await instance.pause()
    expect((await instance.status()).status).toBe("paused")
    await instance.resume()
    expect((await instance.status()).status).toBe("queued")
    await instance.sendEvent({ type: "approved", payload: { by: "ops" } })
    await instance.sendEvent({ type: "nudge" })
    expect((await instance.status()).output).toEqual({
      events: [{ type: "approved", payload: { by: "ops" } }, { type: "nudge" }],
    })
    await instance.restart()
    await instance.terminate()
    expect((await instance.status()).status).toBe("terminated")
    await expect(instance.pause()).rejects.toBeInstanceOf(InstanceFinishedError)
    await expect(instance.resume()).rejects.toBeInstanceOf(InstanceFinishedError)
    const actions = seen
      .filter((s) => s.method === "POST" && !s.url.endsWith("/instances"))
      .map((s) => [s.url.split("/a_1/")[1], s.body])
    expect(actions).toEqual([
      ["pause", {}],
      ["resume", {}],
      ["events", { type: "approved", payload: { by: "ops" } }],
      ["events", { type: "nudge" }],
      ["restart", {}],
      ["terminate", {}],
      ["pause", {}],
      ["resume", {}],
    ])
  })

  it("maps the workflow codes to typed errors", async () => {
    const { fetch } = fakeWorkflows()
    const env = createEnv({ vars, fetch })
    const checkout = workflow("checkout", env)
    await checkout.create({ id: "taken" })
    const exists = await checkout.create({ id: "taken" }).catch((e: unknown) => e)
    expect(exists).toBeInstanceOf(InstanceExistsError)
    expect((exists as OpngwError).status).toBe(409)
    const missing = await checkout.get("nothing").catch((e: unknown) => e)
    expect(missing).toBeInstanceOf(InstanceNotFoundError)
    expect(missing).toBeInstanceOf(NotFoundError)
    expect((missing as OpngwError).code).toBe("instance_not_found")
    const gone = await workflow("gone", env)
      .create()
      .catch((e: unknown) => e)
    expect(gone).toBeInstanceOf(WorkflowNotFoundError)
    expect(gone).toBeInstanceOf(NotFoundError)
    await checkout.create({ id: "held" })
    const held = await checkout.get("held")
    await expect(held.restart()).rejects.toBeInstanceOf(InstanceBusyError)
    expect(() => workflow("cache", env)).toThrow(WrongKindError)
  })

  it("reads errors and unknown statuses like Cloudflare", async () => {
    const { fetch } = fakeWorkflows()
    const checkout = workflow("checkout", createEnv({ vars, fetch }))
    await checkout.createBatch([{ id: "failed" }, { id: "odd" }])
    const failed = await checkout.get("failed")
    expect(await failed.status()).toEqual({
      status: "errored",
      error: { name: "Error", message: "boom" },
    })
    expect(await (await checkout.get("odd")).status()).toEqual({ status: "unknown" })
  })

  it("checks ids, event types and sizes without a request", async () => {
    const { seen, fetch } = fakeWorkflows()
    const checkout = workflow("checkout", createEnv({ vars, fetch }))
    for (const id of ["", "-a", "a/b", "ä", "a".repeat(101)]) {
      expect(isWorkflowInstanceId(id)).toBe(false)
      await expect(checkout.create({ id })).rejects.toBeInstanceOf(InvalidRequestError)
      await expect(checkout.get(id)).rejects.toBeInstanceOf(InvalidRequestError)
    }
    for (const id of ["a", "_a-", "A9", "a".repeat(100)])
      expect(isWorkflowInstanceId(id)).toBe(true)
    await expect(checkout.create({ params: "x".repeat(1 << 20) })).rejects.toBeInstanceOf(
      TooLargeError,
    )
    await expect(checkout.create({ params: { n: 1n } })).rejects.toBeInstanceOf(InvalidRequestError)
    await expect(
      checkout.createBatch(Array.from({ length: 101 }, () => ({}))),
    ).rejects.toBeInstanceOf(InvalidRequestError)
    await expect(checkout.createBatch([{ id: "ok" }, { id: "-bad" }])).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
    expect(seen).toEqual([])
    const instance = await checkout.create({ id: "e" })
    await expect(instance.sendEvent({ type: "" })).rejects.toBeInstanceOf(InvalidRequestError)
    await expect(instance.sendEvent({ type: "t".repeat(257) })).rejects.toBeInstanceOf(
      InvalidRequestError,
    )
    await expect(
      instance.sendEvent({ type: "big", payload: "x".repeat(1 << 20) }),
    ).rejects.toBeInstanceOf(TooLargeError)
    expect(seen).toHaveLength(1)
  })

  it("createBatch creates one after another and is idempotent for taken ids", async () => {
    const { seen, fetch } = fakeWorkflows()
    const checkout = workflow("checkout", createEnv({ vars, fetch }))
    await checkout.create({ id: "first", params: 1 })
    const batch = await checkout.createBatch([
      { id: "first", params: 2 },
      { id: "second", params: 3 },
      { params: 4 },
    ])
    expect(batch.map((i) => i.id)).toEqual(["first", "second", "generated-1"])
    expect(seen.map((s) => s.body)).toEqual([
      { id: "first", params: 1 },
      { id: "first", params: 2 },
      { id: "second", params: 3 },
      { params: 4 },
    ])
    expect((await batch[0]?.status())?.output).toEqual({ params: 1, events: [] })
    expect(await checkout.createBatch([])).toEqual([])
  })

  it("is the workflow entrypoint of the isolates' bindings module", async () => {
    const urls: string[] = []
    const wrapped: WrappedEnv = {
      name: "checkout",
      rpc: {
        fetch: (input: string) => {
          urls.push(input)
          return Promise.resolve(Response.json({ id: "x", status: "queued" }, { status: 201 }))
        },
      },
    }
    const binding = workerdWorkflow(wrapped)
    expect(binding.kind).toBe("workflow")
    expect((await binding.create({ id: "x" })).id).toBe("x")
    expect(urls).toEqual(["http://opngw-bindings/v1/workflow/checkout/instances"])
    // createEnv({ vars: env }) hands out the binding the runtime built.
    expect(workflow("checkout", createEnv({ vars: { checkout: binding } }))).toBe(binding)
  })
})
