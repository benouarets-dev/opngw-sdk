import { createServer, type Server } from "node:http"
import type { AddressInfo } from "node:net"
import { afterEach, describe, expect, it } from "vitest"
import {
  handleOpngw,
  opngwMiddleware,
  sameToken,
  withOpngw,
  type ScheduledController,
} from "../src/invocations.js"

const TOKEN = "s3cret-token"

function fire(body: unknown, token: string | null = TOKEN, path = "/.opngw/v1/scheduled") {
  const headers: Record<string, string> = { "content-type": "application/json" }
  if (token !== null) headers.authorization = `Bearer ${token}`
  return new Request(`http://api:8080${path}`, {
    method: "POST",
    headers,
    body: typeof body === "string" ? body : JSON.stringify(body),
  })
}

describe("handleOpngw", () => {
  it("passes other requests on", async () => {
    expect(await handleOpngw(new Request("http://api/"), { token: TOKEN })).toBeNull()
    expect(
      await handleOpngw(new Request("http://api/.opngw/v1/scheduled"), { token: TOKEN }),
    ).toBeNull()
    expect(await handleOpngw(fire({}, TOKEN, "/.opngw/v1/other"), { token: TOKEN })).toBeNull()
  })

  it("calls scheduled with a Workers-like controller, env and ctx", async () => {
    const seen: { controller?: ScheduledController; env?: unknown; waited: boolean } = {
      waited: false,
    }
    const env = { name: "env" }
    const answer = await handleOpngw(fire({ cron: "*/5 * * * *", scheduled_time: 1796356800000 }), {
      token: TOKEN,
      env,
      scheduled(controller, e, ctx) {
        seen.controller = controller
        seen.env = e
        ctx.waitUntil(
          new Promise<void>((resolve) =>
            setTimeout(() => {
              seen.waited = true
              resolve()
            }, 10),
          ),
        )
      },
    })
    expect(answer?.status).toBe(200)
    expect(await answer?.json()).toEqual({ ok: true })
    expect(seen.controller?.cron).toBe("*/5 * * * *")
    expect(seen.controller?.scheduledTime).toBe(1796356800000)
    expect(seen.env).toBe(env)
    // The answer comes after what was passed to waitUntil.
    expect(seen.waited).toBe(true)
  })

  it("refuses a missing or wrong token in constant time, and any call without a token set", async () => {
    let calls = 0
    const scheduled = () => {
      calls++
    }
    for (const token of [null, "wrong", `${TOKEN}x`, ""]) {
      const answer = await handleOpngw(fire({ cron: "* * * * *" }, token), {
        token: TOKEN,
        scheduled,
      })
      expect(answer?.status).toBe(401)
      expect(answer?.headers.get("content-type")).toContain("application/json")
      expect(await answer?.json()).toMatchObject({ error: { code: "unauthorized" } })
    }
    const saved = process.env.OPNGW_INVOCATION_TOKEN
    delete process.env.OPNGW_INVOCATION_TOKEN
    try {
      const answer = await handleOpngw(fire({ cron: "* * * * *" }, ""), { scheduled })
      expect(answer?.status).toBe(401)
    } finally {
      if (saved !== undefined) process.env.OPNGW_INVOCATION_TOKEN = saved
    }
    expect(calls).toBe(0)
    expect(sameToken("abc", "abc")).toBe(true)
    expect(sameToken("abc", "abd")).toBe(false)
    expect(sameToken("abc", "abcd")).toBe(false)
  })

  it("reads the token from OPNGW_INVOCATION_TOKEN at call time", async () => {
    const saved = process.env.OPNGW_INVOCATION_TOKEN
    process.env.OPNGW_INVOCATION_TOKEN = "from-env"
    try {
      const answer = await handleOpngw(fire({ cron: "0 3 * * *" }, "from-env"), {
        scheduled() {},
      })
      expect(answer?.status).toBe(200)
    } finally {
      if (saved === undefined) delete process.env.OPNGW_INVOCATION_TOKEN
      else process.env.OPNGW_INVOCATION_TOKEN = saved
    }
  })

  it("answers bad bodies, missing handlers and failures like the isolate entry module", async () => {
    const bad = await handleOpngw(fire("not json"), { token: TOKEN, scheduled() {} })
    expect(bad?.status).toBe(400)
    const array = await handleOpngw(fire([1]), { token: TOKEN, scheduled() {} })
    expect(array?.status).toBe(400)
    const none = await handleOpngw(fire({ cron: "* * * * *" }), { token: TOKEN })
    expect(none?.status).toBe(501)
    expect(await none?.json()).toMatchObject({ error: { code: "no_handler" } })
    const failed = await handleOpngw(fire({ cron: "* * * * *" }), {
      token: TOKEN,
      scheduled() {
        throw new Error("x".repeat(5000))
      },
    })
    expect(failed?.status).toBe(500)
    const problem = (await failed?.json()) as { error: { code: string; message: string } }
    expect(problem.error.code).toBe("failed")
    expect(problem.error.message).toHaveLength(4096)
    const large = await handleOpngw(fire({ pad: "x".repeat(1 << 20) }), {
      token: TOKEN,
      scheduled() {},
    })
    expect(large?.status).toBe(413)
  })

  it("passes workflow calls to the workflow handler and answers its result", async () => {
    const answer = await handleOpngw(fire({ version: 1 }, TOKEN, "/.opngw/v1/workflow"), {
      token: TOKEN,
      workflow: (body) => ({ steps: [], next: { kind: "complete", output: body.version } }),
    })
    expect(answer?.status).toBe(200)
    expect(await answer?.json()).toEqual({ steps: [], next: { kind: "complete", output: 1 } })
  })
})

describe("withOpngw", () => {
  it("serves a Workers-style module: invocations to scheduled, the rest to fetch", async () => {
    const env = { greeting: "hi" }
    const fired: string[] = []
    const worker = {
      prefix: "fired:",
      fetch(_request: Request, e: typeof env) {
        return new Response(e.greeting)
      },
      scheduled(this: { prefix: string }, controller: ScheduledController) {
        fired.push(this.prefix + controller.cron)
      },
    }
    const serve = withOpngw(worker, { env, token: TOKEN })
    expect(await (await serve(new Request("http://api/hello"))).text()).toBe("hi")
    const answer = await serve(fire({ cron: "0 * * * *" }))
    expect(answer.status).toBe(200)
    expect(fired).toEqual(["fired:0 * * * *"])
    // A public request with the invocation path but without the token never reaches scheduled.
    expect((await serve(fire({ cron: "x" }, null))).status).toBe(401)
  })
})

describe("opngwMiddleware", () => {
  let server: Server | undefined
  afterEach(() => {
    server?.close()
    server = undefined
  })

  async function listen(handler: Parameters<typeof createServer>[1]): Promise<string> {
    server = createServer(handler)
    await new Promise<void>((resolve) => server!.listen(0, "127.0.0.1", resolve))
    return `http://127.0.0.1:${(server.address() as AddressInfo).port}`
  }

  it("answers invocations on node:http and calls next for the rest", async () => {
    const crons: string[] = []
    const opngw = opngwMiddleware({
      token: TOKEN,
      scheduled: (controller) => {
        crons.push(controller.cron)
      },
    })
    const base = await listen((req, res) =>
      opngw(req, res, () => {
        res.end("app")
      }),
    )
    const answer = await fetch(`${base}/.opngw/v1/scheduled`, {
      method: "POST",
      headers: { authorization: `Bearer ${TOKEN}` },
      body: JSON.stringify({ cron: "*/15 * * * *", scheduled_time: 1 }),
    })
    expect(answer.status).toBe(200)
    expect(await answer.json()).toEqual({ ok: true })
    expect(crons).toEqual(["*/15 * * * *"])
    expect(await (await fetch(`${base}/anything`)).text()).toBe("app")
    const refused = await fetch(`${base}/.opngw/v1/scheduled`, {
      method: "POST",
      body: "{}",
    })
    expect(refused.status).toBe(401)
  })
})
